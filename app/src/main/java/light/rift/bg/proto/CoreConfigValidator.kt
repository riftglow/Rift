package light.rift.bg.proto

import libcore.Libcore
import light.rift.core.net.LocalResolverImpl
import light.rift.core.proxy.config.ConfigBean
import light.rift.database.DataStore
import light.rift.database.ProxyEntity
import light.rift.fmt.buildConfig
import light.rift.ktx.Logs
import light.rift.ktx.readableMessage
import org.json.JSONArray
import org.json.JSONObject

/**
 * 238：订阅更新后核心校验的两级判定（纯函数，单测覆盖）。
 *
 * 235 原版只做整组校验、被拒就无条件停机：纯 selector 模式下
 * （分组未开 isSelector、且没有规则引用本组时）真实构建只建
 * 选中一条链，组里一个非选中、也未被选中链引用的坏节点根本
 * 不进当前连接，却会把正在跑的好连接停掉。收窄为两级。两级的
 * 成员集合都以选中节点所在分组为界（选中不在被更新的组时
 * 根本不校验，见下「既有限制」）：
 * - 在用口径（validateGroup=false）：selector 只建选中链的展开
 *   集合（含链式成员/各级前置/分组 landing/front）；组模式
 *   （failover/urltest/balancer）建本组全部成员、每名成员同样
 *   展开，ConfigBuilder 真实构建本就整组建。这一级被拒才停机
 *   明示。注意它只是接近真实构建、不是等同：forTest 构建不含
 *   用户规则与 isSelector 整组 selector（见下「边界」），那
 *   两路带进来的坏成员这一级检不出、不会停机。
 * - 整组口径（validateGroup=true）：本组全部成员逐名展开建成
 *   出站（展开可带入组外被引用的链式成员/前置，不限于订阅
 *   本身的节点），只决定提示。在用口径过了、整组被拒，说明
 *   坏配置在整组展开集合里、在用集合之外，只进 notices 警告
 *   切换/重连风险，不打断当前连接（未连接时同样只提示）。
 *
 * 边界（只提示、不停机）：selector 模式下分组开了 isSelector、
 * 或规则模式下有规则（含服务分流）引用本组时，真实构建会把
 * 整组成员都建成出站，坏成员其实会进下一次连接的配置，切换
 * 到它或重连可能直接失败；但校验构建（forTest）不含这两路，
 * 在用口径检不出，只能靠整组级提示预警、连接启动失败明示
 * 兜底。规则引用的其它分组/节点同理不在校验集合内。
 *
 * 既有限制：选中节点不在被更新的组时，调用方根本不校验
 * （RawUpdater 的 groupId 门控，235 以来如此）——哪怕规则正
 * 引用这个组，坏成员也要等下次连接失败才暴露，这一格是静默
 * 的，不能声称「不静默」。同理 buildConfig 自身抛错时
 * validateOnce 只记日志返回 null，也不提示。
 */
enum class CoreValidationVerdict {
    /** 两级都收下。 */
    ACCEPTED,

    /** 在用口径被拒：坏配置在在用集合里，停机明示。 */
    IN_USE_REJECTED,

    /** 只有整组口径被拒：坏配置在整组展开集合里、在用集合之外，只提示不停机。 */
    GROUP_ONLY_REJECTED,
}

/** 组模式下在用口径已含整组展开集合，整组级是同一份配置、不必重验。 */
internal fun isWholeGroupInUseMode(mainMode: String): Boolean =
    mainMode == "failover" || mainMode == "urltest" || mainMode == "balancer"

/** 在用口径已被拒时短路（停机理由以在用口径为准、更准）；组模式整组级冗余。 */
internal fun needsGroupTier(mainMode: String, inUseRejection: String?): Boolean =
    inUseRejection == null && !isWholeGroupInUseMode(mainMode)

internal fun coreValidationVerdict(
    inUseRejection: String?,
    groupRejection: String?,
): CoreValidationVerdict = when {
    inUseRejection != null -> CoreValidationVerdict.IN_USE_REJECTED
    groupRejection != null -> CoreValidationVerdict.GROUP_ONLY_REJECTED
    else -> CoreValidationVerdict.ACCEPTED
}

/** 自定义配置保存前校验结论。 */
enum class CustomConfigVerdict {
    /** 核心确实收下。无从校验不再冒充这一档，见 UNVERIFIED。 */
    ACCEPTED,

    /** 候选被拒、已存基线能过：坏的是这次编辑，拦保存。 */
    REJECTED,

    /**
     * 没验成：候选被拒且基线同样被拒（坏的可能是节点本身），
     * 或根本无从校验（无选中节点、选中是整份自定义配置、
     * 构建本身抛错）。界面必须明示并让用户决定，不许静默
     * 放行当已校验保存。
     */
    UNVERIFIED,
}

/** 单次校验构建的结果：收下 / 核心拒绝 / 没验成（构建层问题）。 */
internal sealed interface CustomConfigOnceResult {
    data object Accepted : CustomConfigOnceResult
    data class Rejected(val reason: String) : CustomConfigOnceResult
    data class Unverifiable(val reason: String) : CustomConfigOnceResult
}

internal fun customConfigVerdict(
    candidate: CustomConfigOnceResult,
    baseline: CustomConfigOnceResult?,
): CustomConfigValidation = when (candidate) {
    CustomConfigOnceResult.Accepted ->
        CustomConfigValidation(CustomConfigVerdict.ACCEPTED, null)
    is CustomConfigOnceResult.Unverifiable ->
        CustomConfigValidation(CustomConfigVerdict.UNVERIFIED, candidate.reason)
    is CustomConfigOnceResult.Rejected ->
        if (baseline == CustomConfigOnceResult.Accepted) {
            CustomConfigValidation(CustomConfigVerdict.REJECTED, candidate.reason)
        } else {
            // 基线也拒/也没验成/没跑：分不清坏的是不是这次编辑。
            CustomConfigValidation(CustomConfigVerdict.UNVERIFIED, candidate.reason)
        }
}

/** verdict + 核心拒绝原因原文（ACCEPTED 时 rejection 为 null）。 */
data class CustomConfigValidation(
    val verdict: CustomConfigVerdict,
    val rejection: String?,
)

internal fun customConfigVerdict(
    candidateRejection: String?,
    baselineRejection: String?,
): CustomConfigValidation = when {
    candidateRejection == null ->
        CustomConfigValidation(CustomConfigVerdict.ACCEPTED, null)
    baselineRejection != null ->
        CustomConfigValidation(CustomConfigVerdict.UNVERIFIED, candidateRejection)
    else ->
        CustomConfigValidation(CustomConfigVerdict.REJECTED, candidateRejection)
}

/**
 * 校验构建是 forTest、无入站，候选里 `+inbounds`/`inbounds+`
 * 的 tun-in 补丁（常用项 TUN 三项就写这里）会被合并层当
 * 「无 TUN 可补」丢弃，核心根本看不到、坏值漏检到连接时才
 * 炸。校验前把补丁嫁接回一份假 tun-in 入站上让核心一并验；
 * 候选引用 tun-in（route/dns 规则 inbound）而构建里没有时
 * 同样补假入站，免得核心以未知入站误拒。候选写了整表
 * inbounds 时不动：整表已在构建里、核心验得到，补丁在真实
 * 合并里也可能被整表盖掉，嫁接反而验了份死配置。构建里
 * 已有 tun-in 也不动。解析失败抛给调用方判未校验，不静默
 * 跳过嫁接当已验。
 */
internal fun graftFakeTunInbound(configJson: String, candidate: String): String {
    if (candidate.isBlank()) return configJson
    val candidateRoot = JSONObject(candidate)
    if (candidateRoot.has("inbounds") && !candidateRoot.isNull("inbounds")) {
        return configJson
    }
    val patches = ArrayList<JSONObject>()
    for (key in listOf("+inbounds", "inbounds+")) {
        val list = candidateRoot.optJSONArray(key) ?: continue
        for (i in 0 until list.length()) {
            val entry = list.optJSONObject(i) ?: continue
            if (entry.optString("tag") == "tun-in") patches.add(entry)
        }
    }
    if (patches.isEmpty() && !candidate.contains("\"tun-in\"")) return configJson
    val root = JSONObject(configJson)
    val inbounds = root.optJSONArray("inbounds") ?: JSONArray().also {
        root.put("inbounds", it)
    }
    for (i in 0 until inbounds.length()) {
        if (inbounds.optJSONObject(i)?.optString("tag") == "tun-in") {
            return configJson
        }
    }
    val fake = JSONObject()
        .put("type", "tun")
        .put("tag", "tun-in")
        .put("mtu", 1400)
        .put("address", JSONArray(listOf("172.19.0.1/28")))
    // 补丁键盖到假入站上（同真实合并补丁盖生成 tun-in）；
    // type 也照盖，补丁写错 type 时核心该拒就拒。
    for (patch in patches) {
        for (key in patch.keys()) fake.put(key, patch.opt(key))
    }
    inbounds.put(fake)
    return root.toString()
}

/**
 * 235：订阅更新后校验当前组配置核心收不收（LxBox 模式）。
 * 以前更新带来核心不接受的节点，要等下次连接失败才知道，
 * 且只剩一条划走的 Snackbar。用测速同款一次性实例
 * （NewTestSingBoxInstance：不建 cache/Clash API）只建不启：
 * box.New 阶段核心就拒绝的配置在这里暴露，不打扰正在跑的连接。
 * 238 起分两级（见 CoreValidationVerdict）：在用口径决定停机，
 * 整组口径只决定提示。校验集合不含用户规则引用的分组/节点
 * （含引用本组）与 isSelector 整组 selector：选中在本组时，
 * 整组级提示能先把本组展开集合里的坏配置报出来、警告切换/
 * 重连风险，但不停机；选中不在本组时根本不校验（既有限制，
 * 见 CoreValidationVerdict），那一格只能靠连接时启动失败
 * 明示兜底——不能笼统声称「不静默」。
 */
object CoreConfigValidator {

    /** verdict + 核心拒绝原因原文（ACCEPTED 时 rejection 为 null）。 */
    data class Result(
        val verdict: CoreValidationVerdict,
        val rejection: String?,
    )

    fun validate(profile: ProxyEntity): Result {
        val mainMode = DataStore.groupOutboundMode(profile.groupId)
        val inUseRejection = validateOnce(profile, validateGroup = false)
        val groupRejection = if (needsGroupTier(mainMode, inUseRejection)) {
            validateOnce(profile, validateGroup = true)
        } else {
            null
        }
        val verdict = coreValidationVerdict(inUseRejection, groupRejection)
        if (verdict == CoreValidationVerdict.GROUP_ONLY_REJECTED) {
            Logs.w(
                "Core rejected a non-in-use group member after subscription " +
                    "update; connection left running: $groupRejection"
            )
        }
        return Result(verdict, inUseRejection ?: groupRejection)
    }

    /**
     * 自定义配置保存前校验（2026-12-21 夜批①）：把候选文本合并
     * 进当前选中节点的 forTest 构建，交给核心 box.New 验。
     * 无从校验一律判 UNVERIFIED 明示、由用户决定存不存，不再
     * 静默判 ACCEPTED 冒充已校验：没有选中节点、选中是整份
     * 自定义配置节点（ConfigBean type=0，全局自定义根本不
     * 参与它的构建；type=1 出站型自定义照常合并、照常验）、
     * 构建本身抛错。候选被拒时再验一遍已存文本作基线：基线
     * 能过说明坏的是这次编辑，REJECTED 拦保存；基线同样被拒
     * 或没验成说明分不清，判 UNVERIFIED（不因节点坏了就把
     * 自定义配置锁死改不了）。
     */
    fun validateCustomConfig(candidate: String): CustomConfigValidation {
        if (candidate.isBlank()) {
            return CustomConfigValidation(CustomConfigVerdict.ACCEPTED, null)
        }
        fun unverified(reason: String) =
            CustomConfigValidation(CustomConfigVerdict.UNVERIFIED, reason)
        val profile = try {
            light.rift.database.RiftDatabase.proxyDao.getById(DataStore.selectedProxy)
        } catch (e: Exception) {
            Logs.w("Custom config validation: no selected profile: ${e.readableMessage}")
            null
        } ?: return unverified("没有选中节点，无法用核心校验这份配置")
        val bean = runCatching { profile.requireBean() }.getOrNull()
        if (bean is ConfigBean && bean.type == 0) {
            return unverified(
                "当前选中是整份自定义配置节点，全局自定义不参与它的构建，无法校验"
            )
        }
        val candidateResult = validateCustomConfigOnce(profile, candidate)
        if (candidateResult !is CustomConfigOnceResult.Rejected) {
            return customConfigVerdict(candidateResult, null)
        }
        val baseline = validateCustomConfigOnce(profile, DataStore.globalCustomConfig)
        if (baseline !is CustomConfigOnceResult.Accepted) {
            Logs.w(
                "Custom config validation: baseline not accepted, " +
                    "candidate unverified: $baseline"
            )
        }
        return customConfigVerdict(candidateResult, baseline)
    }

    private fun validateCustomConfigOnce(
        profile: ProxyEntity,
        candidate: String,
    ): CustomConfigOnceResult {
        val config = try {
            val built = buildConfig(
                profile, forTest = true, globalCustomConfigOverride = candidate,
            )
            // TUN 补丁段嫁接回假 tun-in 再验（见 graftFakeTunInbound），
            // 不让 forTest 无入站把补丁吞掉漏检。
            graftFakeTunInbound(built.config, candidate)
        } catch (e: Exception) {
            // 构建本身抛错（节点前置缺失等）不是核心对候选的回复，
            // 不冒充拒绝、也不冒充已校验：判没验成交界面明示。
            Logs.w("Config build failed during custom config validation: ${e.readableMessage}")
            return CustomConfigOnceResult.Unverifiable(
                "构建当前节点配置失败，无法校验：${e.readableMessage}"
            )
        }
        return try {
            val box = Libcore.newTestSingBoxInstance(config, LocalResolverImpl)
            try {
                CustomConfigOnceResult.Accepted
            } finally {
                runCatching { box.close() }
            }
        } catch (e: Exception) {
            Logs.w("Core rejected custom config candidate: ${e.readableMessage}")
            CustomConfigOnceResult.Rejected(e.readableMessage)
        }
    }

    /**
     * 返回核心拒绝原因（原文），收下返回 null。
     * buildConfig 自身异常（前置缺失/DB 瞬时错误等）不是核心
     * 回复，不冒充、不停机，只记日志返回 null。
     */
    private fun validateOnce(profile: ProxyEntity, validateGroup: Boolean): String? {
        val config = try {
            buildConfig(profile, forTest = true, validateGroup = validateGroup)
        } catch (e: Exception) {
            Logs.w("Config build failed during core validation: ${e.readableMessage}")
            return null
        }
        return try {
            val box = Libcore.newTestSingBoxInstance(config.config, LocalResolverImpl)
            try {
                null
            } finally {
                runCatching { box.close() }
            }
        } catch (e: Exception) {
            Logs.w("Core rejected config after subscription update: ${e.readableMessage}")
            e.readableMessage
        }
    }
}

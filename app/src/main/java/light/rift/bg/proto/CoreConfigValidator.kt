package light.rift.bg.proto

import libcore.Libcore
import light.rift.core.net.LocalResolverImpl
import light.rift.database.DataStore
import light.rift.database.ProxyEntity
import light.rift.fmt.buildConfig
import light.rift.ktx.Logs
import light.rift.ktx.readableMessage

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
    /** 核心收下（或无从校验：无选中节点/选中是整份自定义配置）。 */
    ACCEPTED,

    /** 候选被拒、已存基线能过：坏的是这次编辑，拦保存。 */
    REJECTED,

    /**
     * 候选被拒且基线同样被拒：坏的可能是节点本身，分不清
     * 这次编辑有没有问题——未校验。界面必须明示并让用户
     * 决定，不许静默放行当已校验保存。
     */
    UNVERIFIED,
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
     * 进当前选中节点的 forTest 构建，交给核心 box.New 验。没有
     * 选中节点、选中是整份自定义配置节点（全局自定义根本不
     * 参与它的构建）时无从验，判 ACCEPTED 只靠 JSON 解析校验。
     * 候选被拒时再验一遍已存文本作基线：基线能过说明坏的是
     * 这次编辑，REJECTED 拦保存；基线同样被拒说明坏的可能
     * 是节点本身，分不清这次编辑有没有问题，判 UNVERIFIED
     * 交界面明示未校验、由用户决定存不存（不静默放行，也不
     * 因节点坏了就把自定义配置锁死改不了）。
     */
    fun validateCustomConfig(candidate: String): CustomConfigValidation {
        val accepted = CustomConfigValidation(CustomConfigVerdict.ACCEPTED, null)
        val profile = try {
            light.rift.database.RiftDatabase.proxyDao.getById(DataStore.selectedProxy)
        } catch (e: Exception) {
            Logs.w("Custom config validation: no selected profile: ${e.readableMessage}")
            null
        } ?: return accepted
        if (profile.type == light.rift.database.ProxyEntity.TYPE_CONFIG) {
            return accepted
        }
        val rejection = validateCustomConfigOnce(profile, candidate)
            ?: return accepted
        val baseline = validateCustomConfigOnce(profile, DataStore.globalCustomConfig)
        if (baseline != null) {
            Logs.w(
                "Custom config validation: baseline also rejected, " +
                    "candidate unverified: $baseline"
            )
        }
        return customConfigVerdict(rejection, baseline)
    }

    private fun validateCustomConfigOnce(profile: ProxyEntity, candidate: String): String? {
        val config = try {
            buildConfig(
                profile, forTest = true, globalCustomConfigOverride = candidate,
            )
        } catch (e: Exception) {
            // 构建本身抛错（节点前置缺失等）不是核心对候选的回复，
            // 不冒充拒绝、不拦保存，只记日志（与 validateOnce 同口径）。
            Logs.w("Config build failed during custom config validation: ${e.readableMessage}")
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
            Logs.w("Core rejected custom config candidate: ${e.readableMessage}")
            e.readableMessage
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

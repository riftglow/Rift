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
 * 235 原版只做整组校验、被拒就无条件停机：selector 模式真实构建
 * 只建选中一条链，组里一个非选中的坏节点根本不进当前连接，却会
 * 把正在跑的好连接停掉。收窄为两级：
 * - 在用口径（validateGroup=false，与真实构建同口径）：selector
 *   只建选中链（含链式成员/前置/分组 landing/front），组模式
 *   （failover/urltest/balancer）整组成员都在用、ConfigBuilder
 *   本就整组建。这一级被拒 = 坏配置真进当前连接，才停机明示。
 * - 整组口径（validateGroup=true）：只决定提示。在用口径过了、
 *   整组被拒，说明坏的是非在用成员，只进 notices，不打断连接；
 *   用户之后真切到那个节点，连接启动失败明示仍兜底。
 */
enum class CoreValidationVerdict {
    /** 两级都收下。 */
    ACCEPTED,

    /** 在用口径被拒：坏配置真进当前连接，停机明示。 */
    IN_USE_REJECTED,

    /** 只有整组口径被拒：坏的是非在用成员，只提示不停机。 */
    GROUP_ONLY_REJECTED,
}

/** 组模式下整组成员都在用，在用口径已含整组，整组级是同一份配置、不必重验。 */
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

/**
 * 235：订阅更新后校验当前组配置核心收不收（LxBox 模式）。
 * 以前更新带来核心不接受的节点，要等下次连接失败才知道，
 * 且只剩一条划走的 Snackbar。用测速同款一次性实例
 * （NewTestSingBoxInstance：不建 cache/Clash API）只建不启：
 * box.New 阶段核心就拒绝的配置在这里暴露，不打扰正在跑的连接。
 * 238 起分两级（见 CoreValidationVerdict）：在用口径决定停机，
 * 整组口径只决定提示。不含用户规则引用的其它分组/节点与
 * isSelector 整组 selector，那部分仍靠连接时启动失败明示兜底，
 * 且整组级提示会先把坏成员报出来（不静默）。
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

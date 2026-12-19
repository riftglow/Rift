package light.rift.bg.proto

import libcore.Libcore
import light.rift.core.net.LocalResolverImpl
import light.rift.database.ProxyEntity
import light.rift.fmt.buildConfig
import light.rift.ktx.Logs
import light.rift.ktx.readableMessage

/**
 * 235：订阅更新后校验当前组配置核心收不收（LxBox 模式）。
 * 以前更新带来核心不接受的节点，要等下次连接失败才知道，
 * 且只剩一条划走的 Snackbar。用测速同款一次性实例
 * （NewTestSingBoxInstance：不建 cache/Clash API）只建不启：
 * box.New 阶段核心就拒绝的配置在这里暴露，不打扰正在跑的连接。
 * validateGroup 整组成员都建成出站（forTest 只建选中一条链，
 * 非选中坏节点检不出来）；不含用户规则引用的其它分组，
 * 那部分仍靠连接时启动失败明示兜底。
 */
object CoreConfigValidator {

    /**
     * 返回核心拒绝原因（原文），收下返回 null。
     * buildConfig 自身异常（前置缺失/DB 瞬时错误等）不是核心
     * 回复，不冒充、不停机，只记日志返回 null。
     */
    fun validate(profile: ProxyEntity): String? {
        val config = try {
            buildConfig(profile, forTest = true, validateGroup = true)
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

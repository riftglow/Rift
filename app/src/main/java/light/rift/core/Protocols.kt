package light.rift.core

import android.content.Context
import light.rift.R
import light.rift.fmt.AbstractBean
import light.rift.ktx.app
import light.rift.ktx.getColorAttr
import light.rift.core.proxy.config.ConfigBean

// Settings for all protocols, built-in or plugin
object Protocols {

    // Deduplication

    /**
     * 去重键。bean 全字段比对（序列化不含 name），不是只比
     * 地址+端口+类型：机场常把许多不同节点挂在同一入口 host:port
     * 后，靠凭据/SNI/路径区分，旧键把它们全判重复（2026-12-13，
     * 花海云删重复全列表）。
     *
     * 审核 #9：实体层 frontProxyId/dnsServer 不在 bean 里，必须
     * 单独入键——仅前置或按节点 DNS 不同的两个节点不是重复，
     * 删重复不许删掉其中一个。[frontKey] 是前置的统一标识：已入库
     * 节点用 "id:<frontProxyId>"，未入库的导入批次用
     * "name:<前置名>"（dialer-proxy/detour 按名记账），无前置为空串。
     * 两边标识体系不同（id vs name）时判不重复，方向安全：宁可多留
     * 一个，也不误删带前置的节点。
     *
     * 审核 #20：键字节构造时算一次缓存，hashCode 预计算；equals
     * 只比字节，不再每次比较都重新 Kryo 序列化两边 bean。
     */
    class Deduplication(
        val bean: AbstractBean,
        val type: String,
        val frontKey: String = "",
        val dnsServer: String = "",
    ) {

        private val keyBytes: ByteArray = bean.dedupKeyBytes()
        private val precomputedHash: Int =
            ((keyBytes.contentHashCode() * 31 + type.hashCode()) * 31 +
                frontKey.hashCode()) * 31 + dnsServer.hashCode()

        override fun hashCode(): Int = precomputedHash

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false

            other as Deduplication

            return type == other.type && frontKey == other.frontKey &&
                dnsServer == other.dnsServer &&
                keyBytes.contentEquals(other.keyBytes)
        }

    }

    // Display

    fun Context.getProtocolColor(type: Int): Int {
        return getColorAttr(R.attr.accentOrTextSecondary)
    }

    // Test

    // 把启动/连接失败的原始报错映射成一句能指导下一步的短文案。
    // 命中不了的保持原样返回（调用方靠“变没变”判断是否兜底显示“不可用”），
    // 绝不把异常堆栈或整段 Go 报错原样贴给用户。
    fun genFriendlyMsg(msg: String): String {
        val msgL = msg.lowercase()
        return when {
            msgL.contains("timeout") || msgL.contains("deadline") -> {
                app.getString(R.string.connection_test_timeout)
            }

            msgL.contains("tls") || msgL.contains("handshake") ||
                msgL.contains("certificate") || msgL.contains("ssl") ||
                msgL.contains("alert") -> {
                app.getString(R.string.connection_test_tls)
            }

            msgL.contains("plugin") -> {
                app.getString(R.string.connection_test_plugin)
            }

            msgL.contains("cipher") || msgL.contains("unsupported") ||
                msgL.contains("unknown type") || msgL.contains("unknown method") ||
                msgL.contains("not supported") -> {
                app.getString(R.string.connection_test_unsupported)
            }

            msgL.contains("empty") || msgL.contains("missing") ||
                msgL.contains("required") || msgL.contains("invalid address") ||
                msgL.contains("invalid port") -> {
                app.getString(R.string.connection_test_config)
            }

            msgL.contains("refused") || msgL.contains("closed pipe") -> {
                app.getString(R.string.connection_test_refused)
            }

            msgL.contains("unreachable") || msgL.contains("no route") ||
                msgL.contains("reset") || msgL.contains("eof") ||
                msgL.contains("network is down") ||
                msgL.contains("connection aborted") -> {
                app.getString(R.string.connection_test_network)
            }

            else -> msg
        }
    }

}
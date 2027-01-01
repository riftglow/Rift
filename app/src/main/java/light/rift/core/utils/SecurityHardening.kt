package light.rift.core.utils

import light.rift.database.DataStore
import light.rift.ui.LocalProxyUsername
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.SecureRandom

/**
 * 安全加固（0.2.29 -26，俄罗斯 tr0mb1r hardening 的 Rift 版，只取官方核心支持的部分）：
 * - Clash API secret：随机 32 位 hex，应用内自己带上，对用户透明。
 * - 本地代理强制认证：mixed 入口 users，用户名默认 "rift"（373 起设置里可改），密码随机 16 位 hex，设置里可见。
 * - 随机端口：mixedPort 若仍是默认 2080，随机一次、固定下来（不每次变），已手动改过的端口不动。
 * 幂等：只在值缺失时生成。由 ConfigBuilder.buildConfig 在后台线程调用；恶意应用扫描不搬
 * （tr0mb1r 的名单是俄罗斯专用的，对这边没用、误报风险大）。
 */
object SecurityHardening {
    private val random = SecureRandom()

    private fun randomHex(chars: Int): String {
        val bytes = ByteArray(chars / 2)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    // 随机端口试绑：先试占一下，被占了就换一个，最多试 10 次。
    // 试绑地址要跟 mixed 入站实际监听地址一致（DataStore.mixedListenLan：
    // allowAccess 与本地代理鉴权同时开着时是 0.0.0.0，否则只绑 127.0.0.1
    // 测不出非回环网卡上的占用）；10 次都失败返回 -1，
    // 调用方保留旧端口，不再返回未经试绑的端口。
    // 试绑只能排除“当时已被占用”的端口，不能保证 sing-box bind 时仍空闲，
    // 试绑通过、起服务时被抢占的死局由 BaseService 启动失败时重置端口来破。
    private fun pickFreePort(): Int {
        val host = if (DataStore.mixedListenLan) "0.0.0.0" else "127.0.0.1"
        repeat(10) {
            val port = 10000 + random.nextInt(50000)
            try {
                ServerSocket().use { it.bind(InetSocketAddress(host, port)) }
                return port
            } catch (_: IOException) {
                // 被占用，换一个再试。
            }
        }
        return -1
    }

    /** 指定端口现在能不能绑。供启动失败时判断冲突的到底是不是 mixed 端口：
     * 若 mixed 端口能绑上，说明冲突的是别的 listen（比如 Clash API 的固定
     * 9090），这时绝不能去重置 mixed 端口。 */
    fun isPortFree(port: Int): Boolean {
        val host = if (DataStore.mixedListenLan) "0.0.0.0" else "127.0.0.1"
        return try {
            ServerSocket().use { it.bind(InetSocketAddress(host, port)) }
            true
        } catch (_: IOException) {
            false
        }
    }

    fun ensureInitialized() {
        if (DataStore.clashApiSecret.isBlank()) {
            DataStore.clashApiSecret = randomHex(32)
        }
        if (DataStore.mixedInboundPass.isBlank()) {
            DataStore.mixedInboundPass = randomHex(16)
        }
        // 用户名自愈（373 审核）：设置页保存时已校验，但备份
        // 恢复等路径能带进空/冒号/空白/超长的非法存值，照原样
        // 进 mixed 入站 users 与各处 SOCKS5 认证会两边对不上。
        // 非法回退 "rift"、合法写回 trim 后值；没变不写，
        // ensureInitialized 每次建配置都跑。
        val healedUser = LocalProxyUsername.healed(DataStore.mixedInboundUser)
        if (healedUser != DataStore.mixedInboundUser) {
            DataStore.mixedInboundUser = healedUser
        }
        // 端口只随机一次：仍是本 profile 的默认端口才换；用户手动改过的端口不动。
        // 默认端口是 2080 + userIndex（副 profile 下不是 2080，旧代码用 == 2080
        // 判断会漏掉副 profile，试绑完全不跑）。
        if (DataStore.mixedPort == DataStore.defaultMixedPort) {
            val port = pickFreePort()
            if (port > 0) {
                DataStore.mixedPort = port
                DataStore.mixedPortAuto = true
            }
        }
    }
}

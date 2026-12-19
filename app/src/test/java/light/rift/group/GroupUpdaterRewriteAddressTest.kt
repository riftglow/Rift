package light.rift.group

import light.rift.database.GroupManager
import light.rift.database.ProxyGroup
import light.rift.database.SubscriptionBean
import light.rift.fmt.v2ray.VMessBean
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetAddress

/**
 * I18：rewriteAddress（forceResolve）的族系选择单测：双栈输入下
 * ipv6First=true 取 IPv6、false 取 IPv4（与 OwnBox 同函数一致）。
 *
 * 只覆盖纯排序逻辑，不碰 DataStore / 网络 / Room，可在 JVM 单测里跑：
 * rewriteAddress 是 GroupUpdater 的 protected 方法，测试类本身继承
 * GroupUpdater 后直接调（doUpdate 只是为满足抽象类留的空实现）。
 */
class GroupUpdaterRewriteAddressTest : GroupUpdater() {

    override suspend fun doUpdate(
        proxyGroup: ProxyGroup,
        subscription: SubscriptionBean,
        userInterface: GroupManager.Interface?,
        byUser: Boolean
    ): Boolean = false

    private fun dualStackBean(): VMessBean = VMessBean().apply {
        name = "dual-test"
        serverAddress = "example.com"
        serverPort = 443
        security = "tls"
        sni = ""
    }

    @Test
    fun ipv6First_prefersIpv6() {
        val bean = dualStackBean()
        val v4 = InetAddress.getByName("93.184.216.34")
        val v6 = InetAddress.getByName("2606:4700:4700::1111")
        rewriteAddress(bean, listOf(v4, v6), true)
        // Inet6Address.hostAddress 不压缩零段（展开为 ...:0:0:0:0:1111），
        // 按地址等值断言，不绑字符串格式。
        assertEquals(v6, InetAddress.getByName(bean.serverAddress))
        // SNI 取自原域名，不随地址改写而丢。
        assertEquals("example.com", bean.sni)
    }

    @Test
    fun ipv6FirstFalse_prefersIpv4() {
        val bean = dualStackBean()
        val v4 = InetAddress.getByName("93.184.216.34")
        val v6 = InetAddress.getByName("2606:4700:4700::1111")
        rewriteAddress(bean, listOf(v6, v4), false)
        assertEquals("93.184.216.34", bean.serverAddress)
        assertEquals("example.com", bean.sni)
    }
}

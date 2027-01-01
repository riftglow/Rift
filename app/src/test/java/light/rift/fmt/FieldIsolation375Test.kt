package light.rift.fmt

import light.rift.database.ProxyEntity
import light.rift.fmt.http.HttpBean
import light.rift.fmt.trojan.TrojanBean
import light.rift.fmt.v2ray.VMessBean
import light.rift.core.proxy.anytls.AnyTLSBean
import org.junit.Assert.assertEquals
import org.junit.Test

/** 375 字段隔离：标准链接丢 mux/ECH 的判定只报真正生效的。 */
class FieldIsolation375Test {

    @Test
    fun muxAndEchEffective_bothReported() {
        val bean = VMessBean().apply {
            alterId = -1
            security = "tls"
            enableMux = true
            enableECH = true
        }
        assertEquals(
            listOf("mux", "ech"),
            ProxyEntity().putBean(bean).standardLinkDroppedFields()
        )
    }

    @Test
    fun echWithReality_notEffective_notReported() {
        val bean = VMessBean().apply {
            alterId = -1
            security = "tls"
            realityPubKey = "pk"
            enableECH = true
        }
        assertEquals(
            emptyList<String>(),
            ProxyEntity().putBean(bean).standardLinkDroppedFields()
        )
    }

    @Test
    fun httpMux_notEffective_echReported() {
        val bean = HttpBean().apply {
            security = "tls"
            enableMux = true
            enableECH = true
        }
        assertEquals(
            listOf("ech"),
            ProxyEntity().putBean(bean).standardLinkDroppedFields()
        )
    }

    @Test
    fun anyTlsEch_carriedNotReported() {
        // 377：AnyTLS 链接带 ech，不再报丢。
        val bean = AnyTLSBean().apply { echConfig = "cfg" }
        assertEquals(
            emptyList<String>(),
            ProxyEntity().putBean(bean).standardLinkDroppedFields()
        )
    }

    @Test
    fun vmessReality_reported_trojanRealityNot() {
        val vmess = VMessBean().apply {
            security = "reality"
            realityPubKey = "pk"
        }
        assertEquals(
            listOf("reality"),
            ProxyEntity().putBean(vmess).standardLinkDroppedFields()
        )
        val trojan = TrojanBean().apply {
            security = "tls"
            realityPubKey = "pk"
        }
        assertEquals(
            emptyList<String>(),
            ProxyEntity().putBean(trojan).standardLinkDroppedFields()
        )
    }

    @Test
    fun trojanMux_reported_noTlsEchNot() {
        val bean = TrojanBean().apply {
            security = "none"
            enableMux = true
            enableECH = true
        }
        assertEquals(
            listOf("mux"),
            ProxyEntity().putBean(bean).standardLinkDroppedFields()
        )
    }
}

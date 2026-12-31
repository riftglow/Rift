package light.rift.fmt

import light.rift.core.proxy.anytls.AnyTLSBean
import light.rift.fmt.hysteria.HysteriaBean
import light.rift.fmt.masque.MasqueBean
import light.rift.fmt.sudoku.SudokuBean
import light.rift.ktx.byteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * 各 Bean 的 Kryo 往返单测：模拟“编辑-保存-重读”里的保存/重读两步
 * （serialize() 写库 blob → deserialize() 从库读回），断言未绑定字段
 * 在往返后不变。编辑页那一步（UI serialize() 只改绑定字段）由
 * ProfileSettingsActivity.saveAndExit() 的保存前快照断言在运行时守。
 *
 * 只覆盖 Kryo 序列化本身，不涉及 Android API，可在 JVM 单测里跑：
 * 往返路径只经过 KryoConverters / ByteBuffer 流 / 纯 Kotlin 的
 * initializeDefaultValues（JavaUtil.isNullOrBlank / isMultiPort 均为
 * 纯字符串操作），不调 Parcel、Log 或 libcore。
 */
class BeanKryoRoundTripTest {

    @Test
    fun hysteria_unboundFieldsSurviveRoundTrip() {
        val bean = HysteriaBean().apply {
            name = "hy2-test"
            serverAddress = "example.com"
            serverPort = 443
            serverPorts = "443"
            hopPorts = "24000-32000"
            authPayload = "secret"
            hopInterval = 10
            hopIntervalMax = 30
            bbrProfile = "cubic"
            disableChromeParrot = true
            brutalDebug = true
            streamReceiveWindow = 12345
            connectionReceiveWindow = 67890
            disableMtuDiscovery = true
            authPayloadType = HysteriaBean.TYPE_STRING
            alpn = "h3"
            certificateSha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        }
        val restored = KryoConverters.deserialize(HysteriaBean(), KryoConverters.serialize(bean))

        assertEquals("24000-32000", restored.hopPorts)
        assertEquals(30, restored.hopIntervalMax)
        assertEquals("cubic", restored.bbrProfile)
        assertEquals(true, restored.disableChromeParrot)
        assertEquals(true, restored.brutalDebug)
        assertEquals(12345, restored.streamReceiveWindow)
        assertEquals(67890, restored.connectionReceiveWindow)
        assertEquals(true, restored.disableMtuDiscovery)
        assertEquals(HysteriaBean.TYPE_STRING, restored.authPayloadType)
        assertEquals("h3", restored.alpn)
        // -114 A2：v10 新增字段同样往返无损。
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            restored.certificateSha256
        )
        // 绑定字段同样往返无损（对照组）。
        assertEquals("example.com", restored.serverAddress)
        assertEquals(443, restored.serverPort)
        assertEquals("443", restored.serverPorts)
        assertEquals("secret", restored.authPayload)
    }

    @Test
    fun hysteria_clonePreservesUnboundFields() {
        // saveAndExit() 的快照就是 clone()：它本身也是一次 Kryo 往返，
        // 快照若丢字段，断言会误报。直接断言 clone() 的保真度。
        val bean = HysteriaBean().apply {
            hopPorts = "24000-32000"
            hopIntervalMax = 30
            bbrProfile = "cubic"
            disableChromeParrot = true
            brutalDebug = true
        }
        val snapshot = bean.clone()
        assertEquals("24000-32000", snapshot.hopPorts)
        assertEquals(30, snapshot.hopIntervalMax)
        assertEquals("cubic", snapshot.bbrProfile)
        assertEquals(true, snapshot.disableChromeParrot)
        assertEquals(true, snapshot.brutalDebug)
    }

    @Test
    fun anytls_unboundFieldsSurviveRoundTrip() {
        val bean = AnyTLSBean().apply {
            name = "anytls-test"
            serverAddress = "example.com"
            serverPort = 443
            password = "secret"
            clientCertificate = "-----BEGIN CERTIFICATE-----\ntest\n-----END CERTIFICATE-----"
            clientKey = "-----BEGIN PRIVATE KEY-----\ntest\n-----END PRIVATE KEY-----"
            echConfig = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA="
            idleSessionCheckInterval = 60
            idleSessionTimeout = 300
            minIdleSession = 2
        }
        val restored = KryoConverters.deserialize(AnyTLSBean(), KryoConverters.serialize(bean))

        assertEquals(
            "-----BEGIN CERTIFICATE-----\ntest\n-----END CERTIFICATE-----",
            restored.clientCertificate
        )
        assertEquals(
            "-----BEGIN PRIVATE KEY-----\ntest\n-----END PRIVATE KEY-----",
            restored.clientKey
        )
        assertEquals("AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=", restored.echConfig)
        assertEquals(60, restored.idleSessionCheckInterval)
        assertEquals(300, restored.idleSessionTimeout)
        assertEquals(2, restored.minIdleSession)
        // 绑定字段同样往返无损（对照组）。
        assertEquals("example.com", restored.serverAddress)
        assertEquals(443, restored.serverPort)
        assertEquals("secret", restored.password)
    }

    @Test
    fun anytls_clonePreservesUnboundFields() {
        val bean = AnyTLSBean().apply {
            clientCertificate = "-----BEGIN CERTIFICATE-----\ntest\n-----END CERTIFICATE-----"
            clientKey = "-----BEGIN PRIVATE KEY-----\ntest\n-----END PRIVATE KEY-----"
            echConfig = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA="
            idleSessionCheckInterval = 60
            idleSessionTimeout = 300
            minIdleSession = 2
        }
        val snapshot = bean.clone()
        assertEquals(
            "-----BEGIN CERTIFICATE-----\ntest\n-----END CERTIFICATE-----",
            snapshot.clientCertificate
        )
        assertEquals(
            "-----BEGIN PRIVATE KEY-----\ntest\n-----END PRIVATE KEY-----",
            snapshot.clientKey
        )
        assertEquals("AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=", snapshot.echConfig)
        assertEquals(60, snapshot.idleSessionCheckInterval)
        assertEquals(300, snapshot.idleSessionTimeout)
        assertEquals(2, snapshot.minIdleSession)
    }

    @Test
    fun sudokuV2FieldsSurviveRoundTrip() {
        val bean = SudokuBean().apply {
            name = "sudoku-v2-test"
            serverAddress = "example.com"
            serverPort = 8443
            key = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            serverKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
            tableType = "prefer_entropy"
            paddingRate = 0.25
            udpMode = "force"
            conns = 4
            httpmaskDisable = false
            httpmaskMode = ""
            httpmaskTls = "true"
            httpmaskHost = "cdn.example.com"
        }
        val restored = KryoConverters.deserialize(
            SudokuBean(), KryoConverters.serialize(bean)
        )
        assertTrue(restored.isV2)
        assertEquals(bean.key, restored.key)
        assertEquals(bean.serverKey, restored.serverKey)
        assertEquals("prefer_entropy", restored.tableType)
        assertEquals(0.25, restored.paddingRate, 0.0)
        assertEquals("force", restored.udpMode)
        assertEquals(4, restored.conns)
        assertEquals(false, restored.httpmaskDisable)
        assertEquals("true", restored.httpmaskTls)
        assertEquals("cdn.example.com", restored.httpmaskHost)
        assertEquals("sudoku-v2-test", restored.name)
    }

    @Test
    fun sudokuV1StoredBytesReadWithV2Defaults() {
        // v1 存量样本造不出真字节（337/338 的落库 blob 不在
        // 仓里），按 337 的 serialize 顺序手写 version 1
        // 字节构造：version + AbstractBean(server/port) +
        // v1 字段 + serializeToBuffer 的尾段（extraVersion/
        // name/customOutboundJson/customConfigJson）。读回后
        // v1 字段原样、新字段走默认（serverKey 空=v1）。
        val out = ByteArrayOutputStream()
        val buffer = out.byteBuffer()
        buffer.writeInt(1) // SudokuBean version 1
        buffer.writeString("example.com")
        buffer.writeInt(8443)
        buffer.writeString("fake-key")
        buffer.writeString("aes-128-gcm")
        buffer.writeString("prefer_ascii")
        buffer.writeString("xpxvvpvv")
        buffer.writeString("")
        buffer.writeInt(5)
        buffer.writeInt(15)
        buffer.writeBoolean(false)
        buffer.writeString("auto")
        buffer.writeBoolean(false)
        buffer.writeString("ws")
        buffer.writeString("true")
        buffer.writeString("cdn.example.com")
        buffer.writeString("aabbcc")
        buffer.writeInt(1) // AbstractBean extraVersion
        buffer.writeString("sudoku-v1-stored")
        buffer.writeString("")
        buffer.writeString("")
        buffer.flush()
        buffer.close()

        val restored = KryoConverters.deserialize(
            SudokuBean(), out.toByteArray()
        )
        assertFalse(restored.isV2)
        assertEquals("example.com", restored.serverAddress)
        assertEquals(8443, restored.serverPort)
        assertEquals("fake-key", restored.key)
        assertEquals("aes-128-gcm", restored.aeadMethod)
        assertEquals("prefer_ascii", restored.tableType)
        assertEquals("xpxvvpvv", restored.customTable)
        assertEquals(5, restored.paddingMin)
        assertEquals(15, restored.paddingMax)
        assertEquals(false, restored.enablePureDownlink)
        assertEquals("auto", restored.multiplex)
        assertEquals("ws", restored.httpmaskMode)
        assertEquals("aabbcc", restored.httpmaskPathRoot)
        assertEquals("sudoku-v1-stored", restored.name)
        // version 2 新字段走默认。
        assertEquals("", restored.serverKey)
        assertEquals(0.0, restored.paddingRate, 0.0)
        assertEquals("on", restored.udpMode)
        assertEquals(2, restored.conns)
    }

    @Test
    fun masque_certificateFieldsSurviveRoundTrip() {
        // 368 Issue #1：v2 尾追加字段往返无损（备份/SN
        // Link 同走 Kryo 序列化，字段随节点一起走）。
        val bean = MasqueBean().apply {
            name = "cert-node"
            serverAddress = "masque.example.com"
            serverPort = 443
            protocol = "cf-connect-ip"
            headers = "Host: example.com"
            address = "172.16.0.2/32"
            mtu = 1280
            clientCertificate = "FAKECERT"
            clientKey = "FAKEKEY"
            certificatePublicKeySha256 =
                "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="
            // 369：v3 尾追加五字段同往返。
            http2ConnectMode = "plain"
            disableVersionFallback = true
            disableCapsuleContextId = true
            tlsEngine = "go"
            tlsAlpn = "h2"
        }
        val restored = KryoConverters.deserialize(
            MasqueBean(), KryoConverters.serialize(bean)
        )
        assertEquals("cf-connect-ip", restored.protocol)
        assertEquals("Host: example.com", restored.headers)
        assertEquals("172.16.0.2/32", restored.address)
        assertEquals(1280, restored.mtu)
        assertEquals("FAKECERT", restored.clientCertificate)
        assertEquals("FAKEKEY", restored.clientKey)
        assertEquals(
            bean.certificatePublicKeySha256,
            restored.certificatePublicKeySha256,
        )
        assertEquals("plain", restored.http2ConnectMode)
        assertTrue(restored.disableVersionFallback)
        assertTrue(restored.disableCapsuleContextId)
        assertEquals("go", restored.tlsEngine)
        assertEquals("h2", restored.tlsAlpn)
    }
}

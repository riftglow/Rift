package light.rift.fmt.masque

import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import light.rift.fmt.AbstractBean
import light.rift.fmt.KryoConverters

// 第 6 批 MASQUE：核心里 MASQUE 是 endpoint（"masque-client"，
// option/masque.go MASQUEClientEndpointOptions），不是 outbound。
// 认证是 HTTP Basic（username/password）；TLS 必开（MASQUE 跑在
// HTTP/3 + QUIC 上）；path 为空时核心用默认模板路径
// /.well-known/masque/ip/{target}/{ipproto}/；version 0 = 核心默认 3。
class MasqueBean : AbstractBean() {

    var username: String = ""
    var password: String = ""
    var serverName: String = ""
    var allowInsecure: Boolean = false
    var path: String = ""
    var version: Int = 3 // 1-3
    // 368 Issue #1：证书认证型 MASQUE 节点字段（sing-box
    // beta.7 masque-client 原生支持）。此前 Bean 存不下，
    // 整份 JSON 导入把 protocol/headers/address/mtu 与
    // tls.client_certificate/client_key/
    // certificate_public_key_sha256 明示丢弃，节点导进来
    // 没认证、没隧道地址，永远连不上。
    // protocol 为空 = 核心默认 connect-ip；headers 一行一个
    // "Key: Value"（同 Naive extraHeaders 口径，可能含认证
    // 头，按凭据对待）；address 一行一个隧道 CIDR；
    // mtu 0 = 不发、走核心默认 1280；证书/私钥为 PEM 内容
    // 只存内容不存路径（同 AnyTLS 先例）；
    // certificatePublicKeySha256 一行一个公钥 pin
    // （Base64 或 64 位 hex，构建期统一发 Base64）。
    var protocol: String = ""
    var headers: String = ""
    var address: String = ""
    var mtu: Int = 0
    var clientCertificate: String = ""
    var clientKey: String = ""
    var certificatePublicKeySha256: String = ""
    // 369 Issue #1 第二轮：提出者验过 368 后报的剩余丢弃
    // 字段（beta.7 option/masque.go、option/tls.go 原生）。
    // http2ConnectMode "" = 核心默认 extended，H2 节点
    // 需 plain；disableVersionFallback 关版本回退；
    // disableCapsuleContextId 关 capsule context ID；
    // tlsEngine "" = 核心默认 go（核心 enum 还有
    // apple/windows，安卓不支持，validateBean 点名
    // 拒）；tlsAlpn 一行一个 ALPN 协议名。均非凭据。
    var http2ConnectMode: String = ""
    var disableVersionFallback: Boolean = false
    var disableCapsuleContextId: Boolean = false
    var tlsEngine: String = ""
    var tlsAlpn: String = ""

    // 导入期暂存的 on_demand=false 明示（不序列化）：
    // parseMasqueEntry 先记这里，validateBean 通过后
    // 才写进 skipped——校验没过的节点整条跳过，
    // 不能留一条「已按 on_demand=true 导入」的假明示。
    @Transient
    var onDemandImportNote: String = ""

    // MASQUE 跑在 QUIC/UDP 上，TCP 拨测速必失败（与 Hysteria2/TUIC 同理）。
    override fun canTCPing(): Boolean {
        return false
    }

    override fun initializeDefaultValues() {
        if (serverPort == 0) serverPort = 443
        if (username == null) username = ""
        if (password == null) password = ""
        if (serverName == null) serverName = ""
        if (allowInsecure == null) allowInsecure = false
        if (path == null) path = ""
        if (version == null) version = 3
        if (protocol == null) protocol = ""
        if (headers == null) headers = ""
        if (address == null) address = ""
        if (mtu == null) mtu = 0
        if (clientCertificate == null) clientCertificate = ""
        if (clientKey == null) clientKey = ""
        if (certificatePublicKeySha256 == null) {
            certificatePublicKeySha256 = ""
        }
        if (http2ConnectMode == null) http2ConnectMode = ""
        if (disableVersionFallback == null) {
            disableVersionFallback = false
        }
        if (disableCapsuleContextId == null) {
            disableCapsuleContextId = false
        }
        if (tlsEngine == null) tlsEngine = ""
        if (tlsAlpn == null) tlsAlpn = ""

        super.initializeDefaultValues()
    }

    override fun serialize(output: ByteBufferOutput) {
        output.writeInt(3) // version
        super.serialize(output)
        output.writeString(username)
        output.writeString(password)
        output.writeString(serverName)
        output.writeBoolean(allowInsecure)
        output.writeString(path)
        output.writeInt(version)
        // v2 尾追加（368）：旧版读新数据只读它认识的
        // v1 字段、尾部字节忽略，降级不崩（备份 v4
        // 容忍口径）；新版读旧数据（version<2）这批
        // 字段走默认值。
        output.writeString(protocol)
        output.writeString(headers)
        output.writeString(address)
        output.writeInt(mtu)
        output.writeString(clientCertificate)
        output.writeString(clientKey)
        output.writeString(certificatePublicKeySha256)
        // v3 尾追加（369）：同 v2 口径，旧版读到 v2 字段
        // 即止、尾部忽略；新版读旧数据走默认值。
        output.writeString(http2ConnectMode)
        output.writeBoolean(disableVersionFallback)
        output.writeBoolean(disableCapsuleContextId)
        output.writeString(tlsEngine)
        output.writeString(tlsAlpn)
    }

    override fun deserialize(input: ByteBufferInput) {
        val version = input.readInt()
        super.deserialize(input)
        username = input.readString()
        password = input.readString()
        serverName = input.readString()
        allowInsecure = input.readBoolean()
        path = input.readString()
        this.version = input.readInt()
        if (version >= 2) {
            protocol = input.readString()
            headers = input.readString()
            address = input.readString()
            mtu = input.readInt()
            clientCertificate = input.readString()
            clientKey = input.readString()
            certificatePublicKeySha256 = input.readString()
        } else {
            protocol = ""
            headers = ""
            address = ""
            mtu = 0
            clientCertificate = ""
            clientKey = ""
            certificatePublicKeySha256 = ""
        }
        if (version >= 3) {
            http2ConnectMode = input.readString()
            disableVersionFallback = input.readBoolean()
            disableCapsuleContextId = input.readBoolean()
            tlsEngine = input.readString()
            tlsAlpn = input.readString()
        } else {
            http2ConnectMode = ""
            disableVersionFallback = false
            disableCapsuleContextId = false
            tlsEngine = ""
            tlsAlpn = ""
        }
    }

    override fun clone(): MasqueBean {
        return KryoConverters.deserialize(MasqueBean(), KryoConverters.serialize(this))
    }

    companion object {
        @JvmField
        val CREATOR = object : CREATOR<MasqueBean>() {
            override fun newInstance(): MasqueBean {
                return MasqueBean()
            }

            override fun newArray(size: Int): Array<MasqueBean?> {
                return arrayOfNulls(size)
            }
        }
    }
}

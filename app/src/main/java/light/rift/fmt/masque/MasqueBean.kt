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

        super.initializeDefaultValues()
    }

    override fun serialize(output: ByteBufferOutput) {
        output.writeInt(2) // version
        super.serialize(output)
        output.writeString(username)
        output.writeString(password)
        output.writeString(serverName)
        output.writeBoolean(allowInsecure)
        output.writeString(path)
        output.writeInt(version)
        // v2 尾追加（368）：旧版读新数据读到 version 即止、
        // 尾部字节忽略，降级不崩（备份 v4 容忍口径）；
        // 新版读旧数据 version=1 走默认值。
        output.writeString(protocol)
        output.writeString(headers)
        output.writeString(address)
        output.writeInt(mtu)
        output.writeString(clientCertificate)
        output.writeString(clientKey)
        output.writeString(certificatePublicKeySha256)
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

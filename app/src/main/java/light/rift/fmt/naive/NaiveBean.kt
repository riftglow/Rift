package light.rift.fmt.naive

import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import light.rift.fmt.AbstractBean
import light.rift.fmt.KryoConverters

// NaiveProxy（321）：核心 sing-box 原生 naive 出站（cronet 网络栈，
// with_naive_outbound 构建标签）。字段口径对 option.NaiveOutboundOptions：
// proto https = HTTP/2、quic = HTTP/3（quic=true）；TLS 恒开且核心
// 不支持 insecure/disable_sni/alpn/uTLS，故无对应开关。
class NaiveBean : AbstractBean() {

    var proto: String = "https" // "https", "quic"
    var username: String = ""
    var password: String = ""
    var sni: String = ""
    var certificates: String = "" // PEM 内容，空 = 系统根证书
    var extraHeaders: String = "" // 一行一个 "Key: Value"
    var insecureConcurrency: Int = 0
    var udpOverTcp: Boolean = false

    // quic = HTTP/3 over UDP，TCP 拨测速必失败（与 TUIC/MASQUE
    // 同理）；https = HTTP/2 over TCP，照常可测。
    override fun canTCPing(): Boolean =
        proto?.trim()?.lowercase() != "quic"

    override fun initializeDefaultValues() {
        if (serverPort == 0) serverPort = 443
        if (proto == null || proto.isBlank()) proto = "https"
        if (username == null) username = ""
        if (password == null) password = ""
        if (sni == null) sni = ""
        if (certificates == null) certificates = ""
        if (extraHeaders == null) extraHeaders = ""
        if (insecureConcurrency == null) insecureConcurrency = 0
        if (udpOverTcp == null) udpOverTcp = false

        super.initializeDefaultValues()
    }

    override fun serialize(output: ByteBufferOutput) {
        output.writeInt(1) // version
        super.serialize(output)
        output.writeString(proto)
        output.writeString(username)
        output.writeString(password)
        output.writeString(sni)
        output.writeString(certificates)
        output.writeString(extraHeaders)
        output.writeInt(insecureConcurrency)
        output.writeBoolean(udpOverTcp)
    }

    override fun deserialize(input: ByteBufferInput) {
        val version = input.readInt()
        super.deserialize(input)
        proto = input.readString()
        username = input.readString()
        password = input.readString()
        sni = input.readString()
        certificates = input.readString()
        extraHeaders = input.readString()
        insecureConcurrency = input.readInt()
        if (version >= 1) {
            udpOverTcp = input.readBoolean()
        }
    }

    override fun clone(): NaiveBean {
        return KryoConverters.deserialize(NaiveBean(), KryoConverters.serialize(this))
    }

    companion object {
        @JvmField
        val CREATOR = object : CREATOR<NaiveBean>() {
            override fun newInstance(): NaiveBean {
                return NaiveBean()
            }

            override fun newArray(size: Int): Array<NaiveBean?> {
                return arrayOfNulls(size)
            }
        }
    }
}

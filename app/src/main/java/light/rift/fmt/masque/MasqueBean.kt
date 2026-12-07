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

        super.initializeDefaultValues()
    }

    override fun serialize(output: ByteBufferOutput) {
        output.writeInt(1) // version
        super.serialize(output)
        output.writeString(username)
        output.writeString(password)
        output.writeString(serverName)
        output.writeBoolean(allowInsecure)
        output.writeString(path)
        output.writeInt(version)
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

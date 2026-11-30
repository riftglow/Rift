package light.rift.fmt.snell

import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import light.rift.fmt.AbstractBean
import light.rift.fmt.KryoConverters

class SnellBean : AbstractBean() {

    var psk: String = ""
    var userKey: String = ""
    var version: Int = 4 // 1-6
    var obfsMode: String = "" // "", "http", "tls"
    var obfsHost: String = ""
    var mode: String = "default" // v6: "", "default", "unshaped", "unsafe-raw"
    var reuse: Boolean = false
    var network: String = "" // "tcp", "udp", "tcp,udp"

    override fun initializeDefaultValues() {
        if (serverPort == 0) serverPort = 443
        if (psk == null) psk = ""
        if (userKey == null) userKey = ""
        if (version == null) version = 4
        if (obfsMode == null) obfsMode = ""
        if (obfsHost == null) obfsHost = ""
        if (mode == null || mode.isEmpty()) mode = "default"
        if (reuse == null) reuse = false
        if (network == null) network = ""

        super.initializeDefaultValues()
    }

    override fun serialize(output: ByteBufferOutput) {
        output.writeInt(3) // version
        super.serialize(output)
        output.writeString(psk)
        output.writeInt(version)
        output.writeString(obfsMode)
        output.writeString(obfsHost)
        output.writeBoolean(reuse)
        output.writeString(network)
        output.writeString(userKey)
        output.writeString(mode)
    }

    override fun deserialize(input: ByteBufferInput) {
        val version = input.readInt()
        super.deserialize(input)
        psk = input.readString()
        this.version = input.readInt()
        obfsMode = input.readString()
        obfsHost = input.readString()
        reuse = input.readBoolean()
        if (version >= 2) {
            network = input.readString()
        }
        if (version >= 3) {
            userKey = input.readString()
            mode = input.readString()
        }
    }

    override fun clone(): SnellBean {
        return KryoConverters.deserialize(SnellBean(), KryoConverters.serialize(this))
    }

    companion object {
        @JvmField
        val CREATOR = object : CREATOR<SnellBean>() {
            override fun newInstance(): SnellBean {
                return SnellBean()
            }

            override fun newArray(size: Int): Array<SnellBean?> {
                return arrayOfNulls(size)
            }
        }
    }
}

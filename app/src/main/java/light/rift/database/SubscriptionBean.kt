package light.rift.database

import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import light.rift.fmt.Serializable

class SubscriptionBean : Serializable() {

    var type: Int = 0
    var link: String = ""
    var token: String = ""
    var forceResolve: Boolean = false
    var deduplication: Boolean = false
    var updateWhenConnectedOnly: Boolean = false
    var customUserAgent: String = ""
    var autoUpdate: Boolean = false
    var autoUpdateDelay: Int = 1440
    var lastUpdated: Int = 0

    // SIP008

    var bytesUsed: Long = 0L
    var bytesRemaining: Long = 0L

    // Open Online Config

    var username: String = ""
    var expiryDate: Int = 0
    var protocols: List<String> = ArrayList()


    // https://github.com/crossutility/Quantumult/blob/master/extra-subscription-feature.md

    var subscriptionUserinfo: String = ""

    override fun serializeToBuffer(output: ByteBufferOutput) {
        output.writeInt(2)

        output.writeInt(type!!)

        output.writeString(link)

        output.writeBoolean(forceResolve!!)
        output.writeBoolean(deduplication!!)
        output.writeBoolean(updateWhenConnectedOnly!!)
        output.writeString(customUserAgent)
        output.writeBoolean(autoUpdate!!)
        output.writeInt(autoUpdateDelay!!)
        output.writeInt(lastUpdated!!)

        output.writeString(subscriptionUserinfo)

        // v2（-108 G29）：末尾追加此前漏写的六个字段。v1 数据无此段，读侧按版本分流。
        output.writeString(token)
        output.writeLong(bytesUsed)
        output.writeLong(bytesRemaining)
        output.writeString(username)
        output.writeInt(expiryDate)
        output.writeInt(protocols.size)
        for (protocol in protocols) {
            output.writeString(protocol)
        }
    }

    fun serializeForShare(output: ByteBufferOutput) {
        output.writeInt(0)

        output.writeInt(type!!)

        output.writeString(link)

        output.writeBoolean(forceResolve!!)
        output.writeBoolean(deduplication!!)
        output.writeBoolean(updateWhenConnectedOnly!!)
        output.writeString(customUserAgent)
    }

    override fun deserializeFromBuffer(input: ByteBufferInput) {
        val version = input.readInt()

        type = input.readInt()
        link = input.readString()
        forceResolve = input.readBoolean()
        deduplication = input.readBoolean()
        updateWhenConnectedOnly = input.readBoolean()
        customUserAgent = input.readString()
        autoUpdate = input.readBoolean()
        autoUpdateDelay = input.readInt()
        lastUpdated = input.readInt()
        subscriptionUserinfo = input.readString()

        // v2（-108 G29）：与 serialize 末尾顺序一致；v1 数据无此段，补默认。
        if (version >= 2) {
            token = input.readString()
            bytesUsed = input.readLong()
            bytesRemaining = input.readLong()
            username = input.readString()
            expiryDate = input.readInt()
            val protocolCount = input.readInt()
            val protocolList = ArrayList<String>()
            for (i in 0 until protocolCount) {
                protocolList.add(input.readString())
            }
            protocols = protocolList
        } else {
            token = ""
            bytesUsed = 0L
            bytesRemaining = 0L
            username = ""
            expiryDate = 0
            protocols = ArrayList()
        }
    }

    fun deserializeFromShare(input: ByteBufferInput) {
        val version = input.readInt()

        type = input.readInt()
        link = input.readString()
        forceResolve = input.readBoolean()
        deduplication = input.readBoolean()
        updateWhenConnectedOnly = input.readBoolean()
        customUserAgent = input.readString()
    }

    override fun initializeDefaultValues() {
        if (type == null) type = 0
        if (link == null) link = ""
        if (token == null) token = ""
        if (forceResolve == null) forceResolve = false
        if (deduplication == null) deduplication = false
        if (updateWhenConnectedOnly == null) updateWhenConnectedOnly = false
        if (customUserAgent == null) customUserAgent = ""
        if (autoUpdate == null) autoUpdate = false
        if (autoUpdateDelay == null) autoUpdateDelay = 1440
        if (lastUpdated == null) lastUpdated = 0

        if (bytesUsed == null) bytesUsed = 0L
        if (bytesRemaining == null) bytesRemaining = 0L

        if (username == null) username = ""
        if (expiryDate == null) expiryDate = 0
        if (protocols == null) protocols = ArrayList()
    }

    companion object {
        @JvmField
        val CREATOR = object : CREATOR<SubscriptionBean>() {
            override fun newInstance(): SubscriptionBean {
                return SubscriptionBean()
            }

            override fun newArray(size: Int): Array<SubscriptionBean?> {
                return arrayOfNulls(size)
            }
        }
    }
}

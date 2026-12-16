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
    // 186：订阅过滤正则，更新时排除名称匹配的节点；空 = 不过滤。
    var excludeRegex: String = ""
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
        // v3（186）：末尾追加 excludeRegex。只能追加末尾，中间插入
        // 会错位后面所有字段；旧备份 v<=2 读侧补默认空串。
        // v4 冻结（201 第 1 批）：本二进制格式不再加字段——订阅
        // 新数据（多镜像、不安全过滤等）一律走 JSON 旁路
        // （DataStore.subscriptionExtras / 备份 subscriptionExtras
        // 段），加字段会重蹈升顶层 version、旧版整包拒绝。
        output.writeInt(3)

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
        // v3（186）：过滤正则追加在末尾。
        output.writeString(excludeRegex)
    }

    fun serializeForShare(output: ByteBufferOutput) {
        // 分享 v1（186）：末尾追加 excludeRegex；旧版读新分享忽略尾部。
        output.writeInt(1)

        output.writeInt(type!!)

        output.writeString(link)

        output.writeBoolean(forceResolve!!)
        output.writeBoolean(deduplication!!)
        output.writeBoolean(updateWhenConnectedOnly!!)
        output.writeString(customUserAgent)
        output.writeString(excludeRegex)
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
        // v3（186）：旧数据无此段，补默认空串 = 不过滤。
        excludeRegex = if (version >= 3) input.readString() ?: "" else ""
    }

    fun deserializeFromShare(input: ByteBufferInput) {
        val version = input.readInt()

        type = input.readInt()
        link = input.readString()
        forceResolve = input.readBoolean()
        deduplication = input.readBoolean()
        updateWhenConnectedOnly = input.readBoolean()
        customUserAgent = input.readString()
        excludeRegex = if (version >= 1) input.readString() ?: "" else ""
    }

    override fun initializeDefaultValues() {
        if (type == null) type = 0
        if (link == null) link = ""
        if (token == null) token = ""
        if (forceResolve == null) forceResolve = false
        if (deduplication == null) deduplication = false
        if (excludeRegex == null) excludeRegex = ""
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

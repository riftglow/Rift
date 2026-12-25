package light.rift.fmt.shadowsocks

import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import light.rift.core.utils.JavaUtil
import light.rift.fmt.AbstractBean
import light.rift.fmt.KryoConverters

class ShadowsocksBean : AbstractBean() {

    var method: String = "aes-256-gcm"
    var password: String = ""
    var plugin: String = ""

    var sUoT: Boolean = false

    // ShadowTLS 合成单节点（327）：ss 链接/Clash 的 shadow-tls
    // plugin 不再拆成兄弟节点，host/password/version/fingerprint
    // 存本节点附加字段，列表只一个节点，生成配置时内部拆
    // ss + shadowtls 两出站 detour 串联（ConfigBuilder）。
    // 旧双节点数据（SS + ShadowTLS 兄弟 + frontProxyId）不动，
    // 照常走节点级前置。
    var shadowTlsEnabled: Boolean = false
    var shadowTlsHost: String = ""
    var shadowTlsPassword: String = ""
    var shadowTlsVersion: Int = 2
    var shadowTlsFingerprint: String = ""

    /** ShadowTLS 层是否生效：开关开且伪装 host 非空。 */
    val shadowTlsActive: Boolean
        get() = shadowTlsEnabled && shadowTlsHost.isNotBlank()

    // -115 A10：method 为 none/plain/空时不加密（sing-box 的明文 cipher；
    // Clash 导入把 dummy 映成 none，见 RawUpdater.clashCipher）。
    override fun insecureReason(): String? =
        if (method.trim().lowercase() in setOf("none", "plain", "")) {
            AbstractBean.REASON_UNENCRYPTED
        } else {
            null
        }

    override fun initializeDefaultValues() {
        super.initializeDefaultValues()

        if (JavaUtil.isNullOrBlank(method)) method = "aes-256-gcm"
        if (method == null) method = ""
        if (password == null) password = ""
        if (plugin == null) plugin = ""
        if (sUoT == null) sUoT = false
        if (shadowTlsEnabled == null) shadowTlsEnabled = false
        if (shadowTlsHost == null) shadowTlsHost = ""
        if (shadowTlsPassword == null) shadowTlsPassword = ""
        if (shadowTlsVersion == null) shadowTlsVersion = 2
        if (shadowTlsFingerprint == null) shadowTlsFingerprint = ""
    }

    override fun serialize(output: ByteBufferOutput) {
        // v3（327）尾部追加 ShadowTLS 附加字段：旧版读 v3 只读
        // 到 sUoT、尾部字节忽略，导入成普通 SS 节点（少
        // ShadowTLS 层但不报错，备份容忍口径）；新版读 v2
        // 旧数据走默认值（未启用）。
        output.writeInt(3)
        super.serialize(output)
        output.writeString(method)
        output.writeString(password)
        output.writeString(plugin)
        output.writeBoolean(sUoT!!)
        output.writeBoolean(shadowTlsEnabled)
        output.writeString(shadowTlsHost)
        output.writeString(shadowTlsPassword)
        output.writeInt(shadowTlsVersion)
        output.writeString(shadowTlsFingerprint)
    }

    override fun deserialize(input: ByteBufferInput) {
        val version = input.readInt()
        super.deserialize(input)
        method = input.readString()
        password = input.readString()
        plugin = input.readString()
        sUoT = input.readBoolean()
        if (version >= 3) {
            shadowTlsEnabled = input.readBoolean()
            shadowTlsHost = input.readString()
            shadowTlsPassword = input.readString()
            shadowTlsVersion = input.readInt()
            shadowTlsFingerprint = input.readString()
        }
    }

    override fun clone(): ShadowsocksBean {
        return KryoConverters.deserialize(ShadowsocksBean(), KryoConverters.serialize(this))
    }

    companion object {
        @JvmField
        val CREATOR = object : CREATOR<ShadowsocksBean>() {
            override fun newInstance(): ShadowsocksBean {
                return ShadowsocksBean()
            }

            override fun newArray(size: Int): Array<ShadowsocksBean?> {
                return arrayOfNulls(size)
            }
        }
    }
}

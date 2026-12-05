package light.rift.fmt.v2ray

import light.rift.core.utils.JavaUtil
import light.rift.fmt.AbstractBean
import light.rift.fmt.KryoConverters

class VMessBean : StandardV2RayBean() {

    var alterId: Int = 0 // alterID == -1 --> VLESS

    // -115 A10：VLESS（alterId == -1）且 security 为 none/空时无 TLS/Reality，
    // 就是明文；VMess 自带 AEAD 加密，没有 TLS 也不标。
    // VLESS 的 encryption 字段是 flow（xtls-rprx-vision 等），与是否加密无关。
    override fun insecureReason(): String? =
        if (isVLESS && (security.isNullOrBlank() || security.equals("none", ignoreCase = true))) {
            AbstractBean.REASON_PLAINTEXT
        } else {
            null
        }

    override fun initializeDefaultValues() {
        super.initializeDefaultValues()

        alterId = alterId ?: 0

        if (alterId == -1) {
            encryption = if (JavaUtil.isNotBlank(encryption)) encryption else ""
        } else {
            encryption = if (JavaUtil.isNotBlank(encryption)) encryption else "auto"
        }
    }

    override fun clone(): VMessBean {
        return KryoConverters.deserialize(VMessBean(), KryoConverters.serialize(this))
    }

    companion object {
        @JvmField
        val CREATOR = object : CREATOR<VMessBean>() {
            override fun newInstance(): VMessBean {
                return VMessBean()
            }

            override fun newArray(size: Int): Array<VMessBean?> {
                return arrayOfNulls(size)
            }
        }
    }
}

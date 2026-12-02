package light.rift.database

import android.os.Parcel
import android.os.Parcelable

/**
 * see: https://youtrack.jetbrains.com/issue/KT-19853
 *
 * RuleEntity 是 @Parcelize 生成 CREATOR 的，编译期 kotlinc 看不到它
 * （-18 直接写 RuleEntity.CREATOR 在 #5 编译失败：Unresolved
 * reference 'CREATOR'），但 CREATOR 字段确实生成在字节码里；这里用
 * 反射取它——读的还是 @Parcelize 自己生成的 CREATOR，wire 格式与导
 * 出侧（直接 writeToParcel 写字段）完全一致。
 *
 * 不能用 parcel.readParcelable()：导出是直接 writeToParcel 写字段，
 * parcel 里没有 readParcelable 要读的类名头，读到的全是垃圾字节，
 * 带规则的备份必崩（ClassNotFoundException: Invalid name）。
 * 节点/分组/设置三处用的是手写 CREATOR，所以能直接写 X.CREATOR。
 *
 * 载荷版本头：规则备份现在先写 magic + 版本号，再写 @Parcelize 字段。
 * 以后 RuleEntity 加字段时，读侧按版本号分流，不至于把旧备份静默读错。
 * 旧备份（没有版本头）继续认：第一个 int 是 id（Long）的低 32 位，
 * 几乎不可能恰好等于 magic，读到不是 magic 就倒回开头按旧格式读。
 *
 * 版本 2（2026-12-02，服务地图）：RuleEntity 末尾追加 family 字段。
 * v1 备份是 v2 的严格前缀（只缺末尾一个 String），读 v1 时在
 * marshalled 字节末尾补 4 个零字节（一个空 String 的 Parcel 编码），
 * 再用现行 CREATOR 读，family 读到 ""——不用手写 v1 各字段的 wire
 * 格式，旧备份仍可导进；新备份导不进旧版（属版本机制本身）。
 */
object ParcelizeBridge {

    const val RULE_PAYLOAD_MAGIC = 0x52554C45 // "RULE"
    const val RULE_PAYLOAD_VERSION = 2

    // CREATOR 反射只做一次：之前每次导规则都反射一次，慢。
    private val ruleCreator: Parcelable.Creator<RuleEntity> by lazy {
        @Suppress("UNCHECKED_CAST")
        RuleEntity::class.java.getField("CREATOR").get(null)
            as Parcelable.Creator<RuleEntity>
    }

    /** 写一条规则：先写 magic + 版本头，再写 @Parcelize 字段。 */
    fun writeRule(parcel: Parcel, rule: RuleEntity) {
        parcel.writeInt(RULE_PAYLOAD_MAGIC)
        parcel.writeInt(RULE_PAYLOAD_VERSION)
        rule.writeToParcel(parcel, 0)
    }

    // v1 / 无版本头备份都是现行布局的严格前缀（只缺末尾一个 String）：
    // 在 marshalled 字节末尾补 4 个零字节（一个空 String 的 Parcel 编码），
    // 再用现行 CREATOR 从 start 处读，family 读到 ""。
    private fun readPadded(parcel: Parcel, start: Int): RuleEntity {
        val bytes = parcel.marshall()
        val padded = bytes.copyOf(bytes.size + 4)
        val v2parcel = Parcel.obtain()
        try {
            v2parcel.unmarshall(padded, 0, padded.size)
            v2parcel.setDataPosition(start)
            return ruleCreator.createFromParcel(v2parcel)
        } finally {
            v2parcel.recycle()
        }
    }

    @JvmStatic
    fun createRule(parcel: Parcel): RuleEntity {
        val first = parcel.readInt()
        if (first == RULE_PAYLOAD_MAGIC) {
            val version = parcel.readInt()
            when (version) {
                RULE_PAYLOAD_VERSION -> {
                    // v2：现行布局，直接读。
                }
                1 -> return readPadded(parcel, parcel.dataPosition())
                else -> error("Unsupported rule payload version: $version")
            }
        } else {
            // 旧格式（无版本头）：倒回开头，同样按前缀补尾读。
            return readPadded(parcel, 0)
        }
        return ruleCreator.createFromParcel(parcel)
    }
}

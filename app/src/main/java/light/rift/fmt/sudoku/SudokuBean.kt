package light.rift.fmt.sudoku

import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import light.rift.fmt.AbstractBean
import light.rift.fmt.KryoConverters

// Sudoku v1（337）：核心 sing-box-extended sudoku 出站
// （with_sudoku 构建标签）。字段口径对 mihomo / extended 的
// SudokuOption：key 是 Ed25519 私钥 hex 或 UUID/共享密钥；
// aead_method / table_type / padding / enable_pure_downlink
// 两端必须一致；httpmask 默认启用 legacy。带 server-key 的
// v2（tsudoku）不在此列，导入期点名跳过（见 SudokuFmt）。
// 默认值核对 mihomo DefaultConfig 与 extended 文档：
// padding 10/30、enable_pure_downlink=true、
// table_type=prefer_entropy、multiplex=off。

val SUDOKU_AEAD_METHODS = setOf("chacha20-poly1305", "aes-128-gcm", "none")
val SUDOKU_TABLE_TYPES = setOf(
    "prefer_entropy", "prefer_ascii",
    "up_ascii_down_entropy", "up_entropy_down_ascii",
)
val SUDOKU_MULTIPLEX_MODES = setOf("off", "auto", "on")
val SUDOKU_HTTPMASK_MODES = setOf("legacy", "stream", "poll", "auto", "ws")

/** custom_table 合法形：8 字符，恰好 2 个 x、2 个 p、4 个 v。 */
fun isValidSudokuCustomTable(table: String): Boolean {
    val t = table.trim().lowercase()
    return t.length == 8 &&
        t.count { it == 'x' } == 2 &&
        t.count { it == 'p' } == 2 &&
        t.count { it == 'v' } == 4
}

class SudokuBean : AbstractBean() {

    var key: String = ""
    var aeadMethod: String = "chacha20-poly1305"
    var tableType: String = "prefer_entropy"
    var customTable: String = ""
    // 一行一个布局（与编辑页多行输入一致）；非空时覆盖
    // customTable（mihomo 口径），出站两个都写、核心自选。
    var customTables: String = ""
    var paddingMin: Int = 10
    var paddingMax: Int = 30
    var enablePureDownlink: Boolean = true
    var multiplex: String = "off" // "off", "auto", "on"
    var httpmaskDisable: Boolean = false
    var httpmaskMode: String = "legacy"
    // 三态："" = 不指定（核心按端口推断）、"true" 强制 HTTPS、
    // "false" 强制 HTTP。用 Boolean 存会把"没写"与"强制 HTTP"
    // 混成一谈，导入 tls:false 再导出就变推断，语义漂移。
    var httpmaskTls: String = ""
    var httpmaskHost: String = ""
    var httpmaskPathRoot: String = ""

    // 导入期无法用字段值表达的非法输入（如布尔字段写了
    // 字符串 "yes"、v2 的 server-key）：记在这里，validateBean
    // 点名跳过。不进序列化——导入校验在入库前跑，克隆/落库
    // 后此标记无意义（同 333 非法值不静默改写的口径）。
    @Transient
    var importError: String = ""

    // aead_method=none 无 AEAD 保护，列表打不安全徽标、
    // 订阅过滤不安全节点时一并滤掉（同 SS none 口径）。
    override fun insecureReason(): String? =
        if (aeadMethod?.trim()?.lowercase() == "none") {
            AbstractBean.REASON_UNENCRYPTED
        } else {
            null
        }

    override fun initializeDefaultValues() {
        if (serverPort == 0) serverPort = 443
        if (key == null) key = ""
        if (aeadMethod == null || aeadMethod.isBlank()) {
            aeadMethod = "chacha20-poly1305"
        }
        if (tableType == null || tableType.isBlank()) {
            tableType = "prefer_entropy"
        }
        if (customTable == null) customTable = ""
        if (customTables == null) customTables = ""
        if (paddingMin == null) paddingMin = 10
        if (paddingMax == null) paddingMax = 30
        if (enablePureDownlink == null) enablePureDownlink = true
        if (multiplex == null || multiplex.isBlank()) multiplex = "off"
        if (httpmaskDisable == null) httpmaskDisable = false
        if (httpmaskMode == null || httpmaskMode.isBlank()) {
            httpmaskMode = "legacy"
        }
        if (httpmaskTls == null) httpmaskTls = ""
        if (httpmaskHost == null) httpmaskHost = ""
        if (httpmaskPathRoot == null) httpmaskPathRoot = ""

        super.initializeDefaultValues()
    }

    override fun serialize(output: ByteBufferOutput) {
        output.writeInt(1) // version
        super.serialize(output)
        output.writeString(key)
        output.writeString(aeadMethod)
        output.writeString(tableType)
        output.writeString(customTable)
        output.writeString(customTables)
        output.writeInt(paddingMin)
        output.writeInt(paddingMax)
        output.writeBoolean(enablePureDownlink)
        output.writeString(multiplex)
        output.writeBoolean(httpmaskDisable)
        output.writeString(httpmaskMode)
        output.writeString(httpmaskTls)
        output.writeString(httpmaskHost)
        output.writeString(httpmaskPathRoot)
    }

    override fun deserialize(input: ByteBufferInput) {
        val version = input.readInt()
        super.deserialize(input)
        key = input.readString()
        aeadMethod = input.readString()
        tableType = input.readString()
        customTable = input.readString()
        customTables = input.readString()
        paddingMin = input.readInt()
        paddingMax = input.readInt()
        enablePureDownlink = input.readBoolean()
        multiplex = input.readString()
        httpmaskDisable = input.readBoolean()
        httpmaskMode = input.readString()
        httpmaskTls = input.readString()
        httpmaskHost = input.readString()
        httpmaskPathRoot = input.readString()
        if (version < 1) {
            // version 1 是首版，无更旧格式；此分支只为将来
            // 升 version 时有落点，不读不存在的字段。
        }
    }

    override fun clone(): SudokuBean {
        return KryoConverters.deserialize(SudokuBean(), KryoConverters.serialize(this))
    }

    companion object {
        @JvmField
        val CREATOR = object : CREATOR<SudokuBean>() {
            override fun newInstance(): SudokuBean {
                return SudokuBean()
            }

            override fun newArray(size: Int): Array<SudokuBean?> {
                return arrayOfNulls(size)
            }
        }
    }
}

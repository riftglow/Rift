package light.rift.fmt.sudoku

import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import light.rift.fmt.AbstractBean
import light.rift.fmt.KryoConverters

// Sudoku v1 + v2（337 落 v1，339 补 v2 server-key 应用层
// 贯通）：核心 sing-box-extended sudoku 出站（with_sudoku
// 构建标签）。有 server_key 即 v2（tsudoku）：key 与
// server_key 都是 43 字符 base64url（32 字节），table 只
// prefer_ascii（默认）/ prefer_entropy，httpmask 写出才开
// 且只认 disable/tls/host；aead/custom/multiplex/
// pure-downlink/padding_min/max 为 v1 专属。padding_rate
// （0..1，默认 0）两版通用；udp_mode（on/off/force，默认
// on）与 conns（默认 2）为 v2 字段。v1 字段口径对 mihomo /
// extended 的 SudokuOption：key 是 Ed25519 私钥 hex 或
// UUID/共享密钥；aead_method / table_type / padding /
// enable_pure_downlink 两端必须一致；httpmask 默认启用
// legacy。v1 默认值核对 mihomo DefaultConfig 与 extended
// 文档：padding 10/30、enable_pure_downlink=true、
// table_type=prefer_entropy、multiplex=off，339 不动。

val SUDOKU_AEAD_METHODS = setOf("chacha20-poly1305", "aes-128-gcm", "none")
val SUDOKU_TABLE_TYPES = setOf(
    "prefer_entropy", "prefer_ascii",
    "up_ascii_down_entropy", "up_entropy_down_ascii",
)
val SUDOKU_TABLE_TYPES_V2 = setOf("prefer_ascii", "prefer_entropy")
val SUDOKU_MULTIPLEX_MODES = setOf("off", "auto", "on")
val SUDOKU_HTTPMASK_MODES = setOf("legacy", "stream", "poll", "auto", "ws")
val SUDOKU_UDP_MODES = setOf("on", "off", "force")

/**
 * v2 httpmask host 合法形（与核心 validateMaskAuthority
 * 同一把尺子，348 M1 共用测试向量）：domain / IPv4 /
 * 裸或 [方括号] IPv6，可选 :port（纯 ASCII 数字
 * 1-65535，"+443"/全角数字都不算）；方括号内只许 IPv6
 * 字面量（[example.com]/[192.0.2.4] 非法）；空合法
 * （用 server 地址）。
 */
fun isValidSudokuMaskAuthority(host: String): Boolean {
    val text = host.trim()
    if (text.isEmpty()) return true
    if (text.any { it <= ' ' || it == '\u007f' }) return false
    fun validPort(port: String): Boolean =
        port.isNotEmpty() && port.all { it in '0'..'9' } &&
            (port.toIntOrNull()?.let { it in 1..65535 } == true)
    var name = text
    if (text.startsWith("[")) {
        val close = text.indexOf(']')
        if (close < 0) return false
        name = text.substring(1, close)
        val rest = text.substring(close + 1)
        if (rest.isNotEmpty()) {
            if (!rest.startsWith(":")) return false
            if (!validPort(rest.substring(1))) return false
        }
        return isStrictIPv6Literal(name)
    }
    if (text.contains(':')) {
        // 裸 IPv6 字面量（如从 server/detour 地址抄来）合法，
        // 核心会补括号与 server 端口；两个以上冒号只按
        // IPv6 判，不当 host:port 拆。
        if (text.count { it == ':' } >= 2) {
            return isStrictIPv6Literal(text)
        }
        val parts = text.split(':')
        if (parts.size != 2) return false
        if (!validPort(parts[1])) return false
        name = parts[0]
    }
    return name.isNotEmpty() &&
        name.all { it.isLetterOrDigit() && it.code < 128 || it in "-._" }
}

/**
 * 严格 IPv6 字面量（同 Go net.ParseIP 口径）：:: 至多一处
 * 且至少压缩一组、每组 1-4 位 hex、末组可为点分 IPv4
 * （四段纯数字、无前导零、0-255，占两组），无 zone（%）。
 * 旧版只查字符集，"1:2:3"/"[xyz::1]" 都能混过导入、
 * 到核心才被拒（348 M1）。
 */
internal fun isStrictIPv6Literal(text: String): Boolean {
    if (text.isEmpty() || text.contains('%')) return false
    if (text.contains(":::")) return false
    val compressAt = text.indexOf("::")
    if (compressAt >= 0 &&
        text.indexOf("::", compressAt + 2) >= 0
    ) {
        return false
    }
    fun groupCount(side: String, allowIPv4Tail: Boolean): Int? {
        if (side.isEmpty()) return 0
        val groups = side.split(':')
        var count = 0
        for ((index, group) in groups.withIndex()) {
            if (group.contains('.')) {
                if (!allowIPv4Tail || index != groups.lastIndex) {
                    return null
                }
                val parts = group.split('.')
                if (parts.size != 4) return null
                for (part in parts) {
                    if (part.isEmpty() || part.length > 3 ||
                        !part.all { it in '0'..'9' } ||
                        (part.length > 1 && part.startsWith("0")) ||
                        part.toInt() > 255
                    ) {
                        return null
                    }
                }
                count += 2
            } else {
                if (group.isEmpty() || group.length > 4 ||
                    !group.all {
                        it in '0'..'9' || it in 'a'..'f' ||
                            it in 'A'..'F'
                    }
                ) {
                    return null
                }
                count += 1
            }
        }
        return count
    }
    return if (compressAt >= 0) {
        // IPv4 尾只许在 :: 之后那侧的末尾（::ffff:1.2.3.4）；
        // :: 前出现点分（1.2.3.4::）Go 同样拒绝。
        val head = groupCount(
            text.substring(0, compressAt), allowIPv4Tail = false,
        ) ?: return false
        val tail = groupCount(
            text.substring(compressAt + 2), allowIPv4Tail = true,
        ) ?: return false
        head + tail < 8
    } else {
        groupCount(text, allowIPv4Tail = true) == 8
    }
}

/** custom_table 合法形：8 字符，恰好 2 个 x、2 个 p、4 个 v。 */
fun isValidSudokuCustomTable(table: String): Boolean {
    val t = table.trim().lowercase()
    return t.length == 8 &&
        t.count { it == 'x' } == 2 &&
        t.count { it == 'p' } == 2 &&
        t.count { it == 'v' } == 4
}

/**
 * v2 的 key / server_key 合法形：43 字符 base64url（无
 * padding）恰好解出 32 字节。末字符只剩 4 个有效位，
 * 低 2 位非零是非规范写法（核心 RawURLEncoding 会拒），
 * 一并判非法，让 validateBean 给可读报错而不是连不上。
 */
fun isValidSudokuV2KeyFormat(key: String): Boolean {
    val text = key.trim()
    if (text.length != 43) return false
    var buffer = 0
    var bits = 0
    var bytes = 0
    for (c in text) {
        val value = when (c) {
            in 'A'..'Z' -> c - 'A'
            in 'a'..'z' -> c - 'a' + 26
            in '0'..'9' -> c - '0' + 52
            '-' -> 62
            '_' -> 63
            else -> return false
        }
        buffer = (buffer shl 6) or value
        bits += 6
        if (bits >= 8) {
            bits -= 8
            bytes++
        }
    }
    // 43*6=258 位 = 32 字节 + 2 位 padding，padding 须为 0。
    return bytes == 32 && bits == 2 && (buffer and 0b11) == 0
}

/**
 * 编辑页 serverKey 由空变非空（手动新建/改 v1 节点切
 * v2）时要翻到的 v2 默认形态。纯函数供单测，编辑页
 * 只负责读缓存值、把翻转写回对应行。
 */
data class SudokuV2DefaultFlip(
    val tableType: String,
    val httpmaskDisable: Boolean,
    val httpmaskMode: String,
    val httpmaskTls: String,
)

/**
 * 手动新建默认是 v1 形态（table=prefer_entropy、
 * httpmask 启用 legacy）。347 起手动新建默认开伪装：
 * serverKey 首次由空变非空时，仍是 v1 默认形态的项
 * 翻 v2 默认（httpmask 保持开、mode 置空——v2 无
 * mode、table prefer_ascii）；用户已改过的值（mask 填了
 * host/tls、换了 mode、已关 mask、table 选了别的）
 * 不翻——prefer_entropy 与 v1 默认不可区分，按默认翻。
 * 非空变非空/清空返回 null，不动存值。导入路径不走
 * 这里（buildSudokuBean 已按版本落默认）。
 *
 * 348 H2：伪装默认开 + tls 未填 = 明文 HTTP 隧道，端口
 * 443 时尤其误导（看着像 HTTPS、实际明文 443）。手动
 * 切 v2 时端口 443、伪装开、tls 未填（空）默认翻
 * tls=true；显式填了 false 是用户选择，不翻，编辑页
 * 明文提示兜底。非 443 端口不猜（CDN 明文回源常见），
 * 同样靠提示。
 */
fun sudokuV2DefaultsOnServerKeyFilled(
    oldServerKey: String,
    newServerKey: String,
    tableType: String,
    httpmaskDisable: Boolean,
    httpmaskMode: String,
    httpmaskHost: String,
    httpmaskTls: String,
    serverPort: Int = 0,
): SudokuV2DefaultFlip? {
    if (oldServerKey.isNotBlank() || newServerKey.isBlank()) {
        return null
    }
    val maskIsV1Default = !httpmaskDisable &&
        httpmaskMode.trim().lowercase() == "legacy" &&
        httpmaskHost.isBlank() && httpmaskTls.isBlank()
    return SudokuV2DefaultFlip(
        tableType = if (
            tableType.trim().lowercase() == "prefer_entropy"
        ) {
            "prefer_ascii"
        } else {
            tableType
        },
        // 347：手动新建默认开伪装，v1 默认形态不翻关。
        httpmaskDisable = httpmaskDisable,
        httpmaskMode = if (maskIsV1Default) "" else httpmaskMode,
        httpmaskTls = if (!httpmaskDisable &&
            httpmaskTls.isBlank() && serverPort == 443
        ) {
            "true"
        } else {
            httpmaskTls
        },
    )
}

/**
 * 编辑页明文提示判定（348 H2 兜底）：v2 + 伪装开 +
 * tls 不是 true（未填或显式 false）时隧道是明文 HTTP，
 * 开关行下明说，不让 443 端口冒充 HTTPS。纯函数供单测。
 */
fun sudokuMaskPlaintextHint(
    isV2: Boolean,
    httpmaskDisable: Boolean,
    httpmaskTls: String,
): Boolean = isV2 && !httpmaskDisable &&
    httpmaskTls.trim().lowercase() != "true"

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
    // 三态："" = 不指定（核心默认 HTTP，同 mihomo 无端口
    // 推断）、"true" HTTPS、"false" 显式 HTTP。用 Boolean
    // 存会把"没写"与"显式 HTTP"混成一谈，往返语义漂移。
    var httpmaskTls: String = ""
    var httpmaskHost: String = ""
    var httpmaskPathRoot: String = ""

    // v2（339）：serverKey 是服务端公钥（非凭据，匿名备份
    // 保留，见 BackupContent）；非空即 v2。paddingRate 两版
    // 通用，>0 时出站不写 padding_min/max。udpMode/conns
    // 只 v2 写出；force（原生 QUIC）核心未实现会明确报错，
    // 应用层照常保存/写出不拦截（报错留给核心明示）。
    var serverKey: String = ""
    var paddingRate: Double = 0.0
    var udpMode: String = "on" // "on", "off", "force"
    var conns: Int = 2

    val isV2: Boolean
        get() = serverKey?.isNotBlank() == true

    // 导入期无法用字段值表达的非法输入（如布尔字段写了
    // 字符串 "yes"、v2 节点带非默认 v1 专属字段）：记在这里，
    // validateBean 点名跳过。不进序列化——导入校验在入库前
    // 跑，克隆/落库后此标记无意义（同 333 非法值不静默
    // 改写的口径）。
    @Transient
    var importError: String = ""

    // aead_method=none 无 AEAD 保护，列表打不安全徽标、
    // 订阅过滤不安全节点时一并滤掉（同 SS none 口径）。
    // v2 不用 aead，存量 none 不打徽标。
    override fun insecureReason(): String? =
        if (!isV2 && aeadMethod?.trim()?.lowercase() == "none") {
            AbstractBean.REASON_UNENCRYPTED
        } else {
            null
        }

    override fun initializeDefaultValues() {
        if (serverPort == 0) serverPort = 443
        if (key == null) key = ""
        // 先定版本，后面 table/httpmaskMode 空值默认按版本落。
        if (serverKey == null) serverKey = ""
        if (aeadMethod == null || aeadMethod.isBlank()) {
            aeadMethod = "chacha20-poly1305"
        }
        if (tableType == null || tableType.isBlank()) {
            // table 缺省按版本：v1 prefer_entropy、v2
            // prefer_ascii（导入落默认后 initialize 不能翻回去）。
            tableType = if (isV2) "prefer_ascii" else "prefer_entropy"
        }
        if (customTable == null) customTable = ""
        if (customTables == null) customTables = ""
        if (paddingMin == null) paddingMin = 10
        if (paddingMax == null) paddingMax = 30
        if (enablePureDownlink == null) enablePureDownlink = true
        if (multiplex == null || multiplex.isBlank()) multiplex = "off"
        if (httpmaskDisable == null) httpmaskDisable = false
        if (!isV2 && (httpmaskMode == null || httpmaskMode.isBlank())) {
            // v2 mode 置空是形态本身（只认 disable/tls/host），
            // initialize 不能补回 v1 的 legacy。
            httpmaskMode = "legacy"
        }
        if (httpmaskMode == null) httpmaskMode = ""
        if (httpmaskTls == null) httpmaskTls = ""
        if (httpmaskHost == null) httpmaskHost = ""
        if (httpmaskPathRoot == null) httpmaskPathRoot = ""
        if (paddingRate == null) paddingRate = 0.0
        if (udpMode == null || udpMode.isBlank()) udpMode = "on"
        if (conns == null) conns = 2

        super.initializeDefaultValues()
    }

    override fun serialize(output: ByteBufferOutput) {
        output.writeInt(2) // version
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
        // version 2（339）新字段追加末尾，v1 存量字节序不变。
        output.writeString(serverKey)
        output.writeDouble(paddingRate)
        output.writeString(udpMode)
        output.writeInt(conns)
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
        if (version >= 2) {
            serverKey = input.readString()
            paddingRate = input.readDouble()
            udpMode = input.readString()
            conns = input.readInt()
        } else {
            // v1 存量（337/338 落库）无新字段，走默认：
            // serverKey 空 = v1，rate 0、udp on、conns 2。
            serverKey = ""
            paddingRate = 0.0
            udpMode = "on"
            conns = 2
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

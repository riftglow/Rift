package light.rift.core.utils

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import light.rift.BuildConfig
import light.rift.R
import light.rift.RiftApp
import light.rift.ktx.Logs
import light.rift.ktx.app
import light.rift.utils.CrashHandler
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

object SendLog {
    // 脱敏提示：导出的日志已自动隐藏敏感信息，应用内查看的原始日志不动。
    private const val REDACT_NOTICE = "本日志已自动隐藏 IP、节点地址、UUID、订阅链接等敏感信息。\n"

    // -110：logcat 有界读的上限。logd 侧 `-d -t 5000` 先取末尾 5000 行，
    // 这里再按字节封顶 1MB，双保险；5000 行典型约 0.5–1MB，正常导出不受影响。
    private const val MAX_LOGCAT_BYTES = 1024 * 1024L
    private const val LOGCAT_TAIL_LINES = 5000
    private const val READ_BUF_SIZE = 8 * 1024
    private const val STAGE_BUF_SIZE = 64 * 1024

    private val uuidRegex =
        Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    // 无连字符形 UUID（32 位十六进制，vmess id 偶见此形）：
    // 与标准形同口径掩盖。独立词边界锚定，sha256 等更长
    // 哈希串不误伤（64 位整串不匹配）。
    private val uuidCompactRegex = Regex("\\b[0-9a-fA-F]{32}\\b")
    // naive 导出恒写 naive+https:// / naive+quic://（NaiveFmt
    // toUri），两种复合 scheme 必须排在裸 naive 前，否则
    // naive 后跟 + 不匹配 ://，整条带凭据链接明文进导出日志。
    // 373 审核：snell:// 导出链接 psk 在 userinfo 位、
    // userkey 在 query，旧表没有 snell 整条明文；排在
    // sn 前，否则 sn 先匹配后 :// 对不上又回退不到。
    // 373 终轮：scheme 大小写不敏感（VLESS://、SS:// 实测
    // 整条明文），补 wireguard/wg；替换保留原文 scheme。
    private val proxyLinkRegex =
        Regex("(?i)(vmess|vless|trojan|ssr|ss|trojan-go|naive\\+https|naive\\+quic|naive|sudoku|masque|mieru|hysteria2?|hy2|tuic|anytls|shadowtls|socks5?|socks4a?|snell|sn|clash|wireguard|wg)://\\S+")
    private val httpUrlRegex = Regex("(?i)https?://[^\\s\"'<>]+")
    // 通用 scheme 的 userinfo（ftp/grpc/ws 等带
    // user:pass@ 的链接）：只掩 userinfo、留 host，与
    // http 口径一致；协议相对形 //user:pass@host 同掩。
    // 排在 proxyLink/http 之后跑，那两类已先处理。
    private val genericUserinfoRegex =
        Regex("(?i)([a-z][a-z0-9+.\\-]*://|//)[^\\s/@:\"'<>]+(?::[^\\s/@\"'<>]*)?@")
    private val ipv4Regex = Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b")
    private val ipv6Regex = Regex("\\b(?:[0-9a-fA-F]{0,4}:){2,7}[0-9a-fA-F]{0,4}\\b")
    // -79 D-1：key 部分加 [\w-]* 后缀。原先只认 password/passwd/pwd/
    // token/secret 五个整词，SSH 的 private_key_passphrase、auth_str
    // 这类带后缀的 key 漏网——ProxyInstance 每建一次实例就把整份配
    // 置 JSON 打进日志，口令明文外泄。后缀用 [\w-]* 而不用 .*，避免
    // 吞掉后面的冒号；替换仍是 "$1=***"（$1 只含 key 的词干）。
    // 339：server[_-]?key（v2 服务端公钥，备份保留但日志
    // 掩盖——能标识具体服务器，排障不需要原文）与裸 key
    // （Sudoku 私钥/共享密钥）一并进掩盖；server[_-]?key
    // 排在 key 前，$1 捕获完整字段名。
    // api[-_]?key / cookie 锚定：naive extra_headers 里的
    // X-Api-Key、Cookie 头不带上面任何词干，旧表整行漏网；
    // api[-_]?key 排在裸 key 前，$1 捕获完整字段名。
    // 值前可带 Bearer/Basic 方案词（Authorization: Bearer xxx）：
    // 只掩第一个词会把 token 本体留在后面，方案词一并吃掉。
    // 373 审核全协议扫出站/端点字段补漏（与下面 JSON 形
    // 同一批）：Snell psk/userkey 是真凭据；REALITY/WG
    // public_key、short_id 与 Sudoku server_key 同口径
    // （能标识具体服务器、排障不需原文）一并掩；username
    // 是凭据的另一半（常是机场账号名）掩，SSH 的 user
    // 只认整词（user_id 这类 uid 排障字段不误伤）；uuid
    // 词干兜非标准形 UUID（标准形 uuidRegex 已掩）；
    // certificate 词干带 certificate_sha256 等 pin 与
    // certificate_path；mac_key 是 ACME 外部账号密钥。
    // obfs 只认整词：Hy1 的 obfs 字符串是混淆口令，而
    // Snell obfs_mode/obfs_host 是模式与域名，保留排障；
    // host_key 同理整词，host_key_algorithms 保留。
    // 373 H1 同类坑（平铺形）：值里含引号（JSON 转义形
    // \" 或裸引号）时旧 [^\s,;"']+ 在引号处停，尾段明文
    // 漏出。值改三支：\\. 吃转义对、普通字符、引号仅当
    // 后面还跟非分隔字符时才吃（内部引号，后面是尾段；
    // 收尾引号后跟空白/逗号/分号/} 不吃，免吞相邻结构）。
    // 373 终轮平铺补漏：license（WARP license 本体，
    // license_bound 是布尔状态不掩）、credential/bearer/
    // subscription 词干；连字符变体 user-key/user-name/
    // client-key/pre-shared-key 与下划线形同掩；值可为
    // 带空格的引号串（password = "a b" 旧写法在空格处
    // 停、尾段明文），引号串整段吃。cert 词干（clash 形
    // CA PEM 与 cert_path）。key 本身不带引号：带引号的
    // "password" = x 形走下面 quotedKeyRegex——若在这里
    // 放宽收尾引号，JSON 的 "host_key_algorithms":[...]
    // 会被 key 词干从中间截胡整段误掩（实测）。
    private val credentialRegex =
        Regex("(?i)((?:obfs|user|ech|host[_-]?key)(?=\\s*[:=])|(?:password|passwd|pwd|token|secret|passphrase|auth|private|pre[-_]?shared[-_]?key|client[-_]?key|client[-_]?certificate|certificate|server[_-]?key|api[-_]?key|cookie|psk|user[-_]?key|user[-_]?name|public[_-]?key|short[_-]?id|uuid|mac[_-]?key|license(?![_-]bound\\b)|credential|bearer|subscription|cert|key)[\\w-]*)\\s*[:=]\\s*(?:(?:Bearer|Basic|Token)\\s+)?(?:\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|(?:\\\\.|[^\\s,;\"']|[\"'](?=[^\\s,;}\\]]))+)")
    // 引号 key 平铺形（"password" = x / 'password': x）：
    // 开闭引号都要求有，词干表与 credentialRegex 同。
    // 只认 = 分隔与单引号 key：双引号+冒号是标准 JSON
    // 形，已由结构化扫描掩成 "key":"***"，这里再碰会
    // 把 JSON 形改写成平铺形。
    private val quotedKeyEqRegex =
        Regex("(?i)[\"']((?:obfs|user|ech|host[_-]?key)|(?:password|passwd|pwd|token|secret|passphrase|auth|private|pre[-_]?shared[-_]?key|client[-_]?key|client[-_]?certificate|certificate|server[_-]?key|api[-_]?key|cookie|psk|user[-_]?key|user[-_]?name|public[_-]?key|short[_-]?id|uuid|mac[_-]?key|license(?![_-]bound\\b)|credential|bearer|subscription|cert|key)[\\w-]*)[\"']\\s*=\\s*(?:(?:Bearer|Basic|Token)\\s+)?(?:\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|(?:\\\\.|[^\\s,;\"']|[\"'](?=[^\\s,;}\\]]))+)")
    private val singleQuotedKeyRegex =
        Regex("(?i)'((?:obfs|user|ech|host[_-]?key)|(?:password|passwd|pwd|token|secret|passphrase|auth|private|pre[-_]?shared[-_]?key|client[-_]?key|client[-_]?certificate|certificate|server[_-]?key|api[-_]?key|cookie|psk|user[-_]?key|user[-_]?name|public[_-]?key|short[_-]?id|uuid|mac[_-]?key|license(?![_-]bound\\b)|credential|bearer|subscription|cert|key)[\\w-]*)'\\s*:\\s*(?:(?:Bearer|Basic|Token)\\s+)?(?:\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|(?:\\\\.|[^\\s,;\"']|[\"'](?=[^\\s,;}\\]]))+)")
    // Authorization 平铺头整行掩盖：Digest 形参数在逗号后
    // （response="..."），Token 形方案词不在 Bearer/Basic
    // 表里，只掩首词都漏尾段。掩到分号/行尾；JSON 形
    // "authorization":"..." 已由结构化扫描掩盖，引号
    // 前缀的 key 不进这里，免吞同行相邻字段。
    private val authHeaderRegex =
        Regex("(?i)(?<![\"'\\w])(authorization\\s*[:=]\\s*)[^\\n;]+")
    // Cookie 平铺形是分号分隔的多对（Cookie: a=b; c=d），
    // credentialRegex 的值在第一个分号就停，第二对起明文；
    // 整串掩盖，先于 credentialRegex 跑。值同 credentialRegex
    // 认转义/内部引号：带引号的 cookie 值（session="a\"b"）
    // 旧写法在开引号处就停、整段明文；每对尾再吃一个可选
    // 收尾引号，否则收尾引号挡在分号前、后一对接不上漏网。
    private val cookieRegex =
        Regex("(?i)(\\bcookie\\s*[:=]\\s*)(?:\\\\.|[^\\s,;\"']|[\"'](?=[^\\s,;}\\]]))+[\"']?(?:\\s*;\\s*(?:\\\\.|[^\\s,;\"']|[\"'](?=[^\\s,;}\\]]))+[\"']?)*")
    // JSON 形式凭证："password": "xxx" / "secret": "..." —— 上面那条
    // 要求 key 后直接跟 : 或 =，撞上 key 与冒号之间的引号就匹配不上，
    // 而 rift.log 里的 [ProxyInstance] 配置转储正是 JSON 形式，Hysteria2
    // 密码与 Clash secret 会从这里漏出去。先于 credentialRegex 跑。
    // -79 D-1：key 部分加 [^"]* 后缀，private_key_passphrase（private_?key
    // + "_passphrase"）、auth_str（auth + "_str"）都进掩盖；passphrase
    // 单独出现时也掩盖。263 复核 M4：WireGuard pre_shared_key
    // （含 conf 的 PresharedKey）两条都补。$1 仍是 `"key": "` 整体，替换 "$1***$2" 不变。
    private val jsonCredentialRegex =
        // 337：裸 "key" 是 Sudoku 出站的私钥/共享密钥字段，
        // 配置转储里必须掩盖；误掩其它 key 字段无排障损失。
        // 339：server[_-]?key（v2 公钥）同掩盖，理由同上。
        // [^"]*(?:api[-_]?key|cookie) 兜 X-Api-Key / session_cookie
        // 这类带前缀的头名（词干不在引号后第一位）。
        // 373 审核：NodeJsonView 只靠本表遮盖，全协议扫
        // 出站/端点实际发出字段后补漏——Snell psk/userkey
        // （真凭据，原整段明文）、REALITY/WG public_key 与
        // short_id（同 server_key 口径）、username（凭据
        // 另一半）与 SSH user（整词）、uuid 词干（兜非
        // 标准形）、certificate 词干（CA PEM 本体、
        // certificate_sha256 / certificate_public_key_sha256
        // pin 的字符串形、certificate_path）、mac_key。
        // 子串支扩到 password/token/secret/psk/uuid/
        // public_?key：access_token、shadow_tls_password、
        // peer_public_key 这类词干不在首位的也进掩盖，
        // token_type 之类误掩无排障损失。整词支：host_key
        // （不误伤 host_key_algorithms）、obfs（Hy1 混淆
        // 口令；不误伤 Snell obfs_mode/obfs_host）、
        // obfs_param/protocol_param（SSR 参数可带 uid）、
        // reserved（WG 三字节 client_id 字符串形）、user。
        // x_padding_key/session_key/seq_key/uplink_data_key
        // 是 XHTTP 参数名而非密钥，不进表（词干不在首位、
        // 也不含子串支的词，天然保留）。
        // 373 H1：值必须按 JSON 字符串结构匹配
        // (?:\\.|[^"\\])*（与 extraHeaders/pemArray 同写法）——
        // 旧 [^"]* 撞上密码/用户名里的转义引号 \" 就停，
        // 引号后的尾段明文漏进节点 JSON 与导出日志；
        // 值尾的 \\ 同理不能误当转义收尾引号。
        // 373 终轮：连字符变体（private-key/public-key/
        // short-id/user-key/user-name 等）与 license/
        // credential/bearer/cert/ca 补进表；非字符串值与
        // 嵌套形由下方结构化扫描 maskJsonCredentialValues
        // 主掩，本正则作字符串形兜底。
        Regex("(?i)(\"(?:[^\"]*(?:password|token|secret|psk|uuid|public[-_]?key|api[-_]?key|cookie|certificate|credential)|(?:passwd|pwd|private[-_]?key|pre[-_]?shared[-_]?key|passphrase|auth|client[-_]?key|client[-_]?certificate|server[_-]?key|mac[-_]?key|user[-_]?key|user[-_]?name|short[-_]?id|license(?!_bound)|bearer|key)[^\"]*|host[-_]?key|obfs|obfs_param|protocol_param|reserved|user|cert|ca)\"\\s*:\\s*\")(?:\\\\.|[^\"\\\\])*(\")")

    // naive extra_headers / MASQUE headers 整体掩盖：配置
    // 转储里是字符串→字符串（或字符串数组，Listable 形）
    // 的对象，头名任意（Authorization / X-Api-Key /
    // Cookie / 自定义签名头），逐个锚定词干总有漏的，
    // 对象整体掩盖；字符串形（extraHeaders/headers 多行
    // 文本转储）同样整段掩盖。MASQUE 的字段名就叫
    // headers（368），不加它自定义头名整行漏网。
    // 对象形按 JSON 字符串结构匹配（"键":"值" 逐对，转义
    // 认 \\.）：值里含花括号（签名头常见）不会在第一个 }
    // 截断把后半截明文留下，旧 [^{}]* 写法正是这么漏的。
    // 先于 jsonCredentialRegex 跑。
    private val extraHeadersRegex =
        Regex(
            "(?i)(\"(?:extra_headers|extra-headers|extraHeaders|headers)\"\\s*:\\s*)" +
                "(?:\\{(?:\\s*\"(?:\\\\.|[^\"\\\\])*\"\\s*:\\s*" +
                "(?:\"(?:\\\\.|[^\"\\\\])*\"" +
                "|\\[(?:\\s*\"(?:\\\\.|[^\"\\\\])*\"" +
                "(?:\\s*,\\s*\"(?:\\\\.|[^\"\\\\])*\")*)?\\s*\\])" +
                "(?:\\s*,\\s*\"(?:\\\\.|[^\"\\\\])*\"\\s*:\\s*" +
                "(?:\"(?:\\\\.|[^\"\\\\])*\"" +
                "|\\[(?:\\s*\"(?:\\\\.|[^\"\\\\])*\"" +
                "(?:\\s*,\\s*\"(?:\\\\.|[^\"\\\\])*\")*)?\\s*\\]))*)?\\s*\\}" +
                "|\"(?:\\\\.|[^\"\\\\])*\")"
        )

    // MASQUE 证书/私钥的 Listable 数组形：
    // "client_key":["-----BEGIN...","..."]。jsonCredentialRegex
    // 只认字符串值，数组形逐行 PEM 会整段漏网；数组整体
    // 掩盖，先于 jsonCredentialRegex 跑。
    // 373 审核：同为 Listable/数组形的凭据与标识字段
    // 一并进整词表——certificate（CA PEM 数组形）、
    // certificate_sha256（Hy2 pin）、
    // certificate_public_key_sha256（MASQUE pin）、
    // host_key（SSH 主机公钥；host_key_algorithms 是
    // 算法名不在表内）、short_id（入站 REALITY 列表形）、
    // key（入站 TLS/ECH 私钥 PEM 行）、reserved（WG
    // 三字节 client_id 整数数组形，元素可为裸数字）。
    private val pemArrayRegex =
        Regex(
            "(?i)(\"(?:client_?certificate|client_?key|certificate|" +
                "certificate_sha256|certificate_public_key_sha256|" +
                "host_?key|short_?id|reserved|key)\"\\s*:\\s*)" +
                "\\[(?:\\s*(?:\"(?:\\\\.|[^\"\\\\])*\"|-?\\d+(?:\\.\\d+)?)" +
                "(?:\\s*,\\s*(?:\"(?:\\\\.|[^\"\\\\])*\"|-?\\d+(?:\\.\\d+)?))*)?\\s*\\]"
        )

    // 373 终轮结构化遮盖（选它不选纯正则的理由）：
    // 凭据值的非字符串形——数组（"password":[...]）、
    // 数字（"uuid":123）、对象（"password":{...}）、
    // headers 的数组/数字/嵌套值形、证书数组里混对象——
    // 正则要逐形枚举且嵌套深度无界，实测整段明文漏出；
    // NodeJsonView 单独结构化又盖不住导出日志里的配置
    // 转储（同一批字段）。故在 SendLog 共用层做线性扫描：
    // 认出 JSON 形 "key": 后按 key 名判定，值按 JSON
    // 结构平衡扫描（字符串认转义、数组/对象认嵌套）整段
    // 掩盖。key 名先归一化（小写、去 -/_、解 \uXXXX），
    // 连字符/下划线/驼峰变体一并命中；排障字段靠精确
    // 排除表保留（host_key_algorithms 算法名、obfs_mode/
    // obfs_host、user_id、license_bound 布尔、XHTTP 的
    // x_padding_key/session_key 等参数名）。headers 类
    // key（headers/header/
    // extra_headers/custom_headers）任意值形整体掩盖。
    private val jsonKeyRegex = Regex("\"((?:\\\\.|[^\"\\\\])*)\"\\s*:\\s*")
    private val unicodeEscapeRegex = Regex("\\\\u([0-9a-fA-F]{4})")

    private fun isCredentialJsonKey(rawKey: String): Boolean {
        val unescaped = unicodeEscapeRegex.replace(rawKey) {
            it.groupValues[1].toInt(16).toChar().toString()
        }
        val key = unescaped.lowercase().filter { it != '-' && it != '_' }
        if (key in setOf(
                "hostkeyalgorithms", "licensebound", "userid",
                "xpaddingkey", "sessionkey", "seqkey",
                "uplinkdatakey", "downlinkdatakey",
            )
        ) return false
        if (key == "headers" || key == "header" ||
            key.endsWith("headers")
        ) return true
        if (key in setOf(
                "hostkey", "obfs", "obfsparam", "protocolparam",
                "reserved", "user", "ca", "ech",
            )
        ) return true
        // 词干不在首位也掩：access_token、ca_certificate、
        // peer_public_key、shadow_tls_password 等。
        if (listOf(
                "password", "token", "secret", "psk", "uuid",
                "publickey", "apikey", "cookie", "certificate",
                "credential", "echconfig", "cert",
            ).any { key.contains(it) }
        ) return true
        // 词干在首位：private_key_passphrase、auth_str、
        // license_key、key_path 等带后缀形。
        return listOf(
            "passwd", "pwd", "private", "presharedkey",
            "passphrase", "auth", "clientkey",
            "clientcertificate", "serverkey", "mackey",
            "userkey", "username", "shortid", "license",
            "bearer", "subscription", "cert", "key",
        ).any { key.startsWith(it) }
    }

    // 从 start 处扫一个 JSON 值，返回其结束下标（不含）。
    // 字符串认转义；数组/对象平衡嵌套（内部字符串不计
    // 括号）；数字/true/false/null 扫到分隔符为止。
    // 扫不到完整值（截断行）返回文本末尾——宁可多掩
    // 本行尾段，不留半截凭据。
    private fun jsonValueEnd(text: String, start: Int): Int {
        if (start >= text.length) return start
        when (text[start]) {
            '"' -> {
                var i = start + 1
                while (i < text.length) {
                    when (text[i]) {
                        '\\' -> i += 2
                        '"' -> return i + 1
                        else -> i++
                    }
                }
                return text.length
            }
            '[', '{' -> {
                var depth = 0
                var i = start
                while (i < text.length) {
                    when (text[i]) {
                        '"' -> i = jsonValueEnd(text, i)
                        '[', '{' -> { depth++; i++ }
                        ']', '}' -> {
                            depth--; i++
                            if (depth == 0) return i
                        }
                        else -> i++
                    }
                }
                return text.length
            }
            else -> {
                var i = start
                while (i < text.length &&
                    text[i] !in ",}] \t\r\n"
                ) i++
                return i
            }
        }
    }

    private fun maskJsonCredentialValues(text: String): String {
        val out = StringBuilder(text.length)
        var copied = 0
        for (match in jsonKeyRegex.findAll(text)) {
            if (match.range.first < copied) continue
            if (!isCredentialJsonKey(match.groupValues[1])) continue
            val valueStart = match.range.last + 1
            val valueEnd = jsonValueEnd(text, valueStart)
            if (valueEnd <= valueStart) continue
            out.append(text, copied, valueStart)
            // 字符串值保留引号形（"key":"***"），其余值形
            // 整段换 ***（与 pemArray/extraHeaders 同形）。
            if (text[valueStart] == '"') out.append("\"***\"")
            else out.append("***")
            copied = valueEnd
        }
        if (copied == 0) return text
        out.append(text, copied, text.length)
        return out.toString()
    }

    // 日志脱敏：掩盖公网 IP、UUID、节点链接与带凭证的 URL；内网 / Fake-IP 段与回环保留（排障要看 DNS 走了哪段）。
    // 保留时间戳、级别、错误信息、协议名与出口标签，脱敏后的日志照样能定位问题。
    internal fun redactLog(text: String): String {
        var redacted = text
        // 代理协议链接整条掩盖，只留协议名（链接里常带 UUID 与服务器地址）
        redacted = proxyLinkRegex.replace(redacted) { "${it.groupValues[1]}://***" }
        // http(s) 链接：查询串一律掩盖，单段长令牌路径（如订阅链接）整段掩盖，短路径保留
        redacted = httpUrlRegex.replace(redacted) { redactHttpUrl(it.value) }
        // 其余 scheme 与协议相对形的 userinfo 只掩凭据段。
        redacted = genericUserinfoRegex.replace(redacted, "$1***@")
        redacted = uuidRegex.replace(redacted, "********-****-****-****-************")
        redacted = uuidCompactRegex.replace(
            redacted, "********************************"
        )
        redacted = ipv4Regex.replace(redacted) { match ->
            if (isPrivateOrReservedIpv4(match.value)) match.value else "***.***.***.***"
        }
        redacted = ipv6Regex.replace(redacted) { match ->
            val ip = match.value
            // 时分秒（只有 2 个冒号、无十六进制字母、无 ::）不是 IPv6，不动
            if (!ip.contains("::") && ip.count { it == ':' } < 4 &&
                ip.none { it in 'a'..'f' || it in 'A'..'F' }
            ) {
                ip
            } else if (ip == "::1" || ip.startsWith("fe80:") || ip.startsWith("fc") ||
                ip.startsWith("fd")
            ) {
                ip
            } else {
                "***"
            }
        }
        // 结构化扫描主掩 JSON 形凭据值（任意值形/嵌套），
        // 下面三条正则作兜底（扫描认不出的残形）。
        redacted = maskJsonCredentialValues(redacted)
        redacted = extraHeadersRegex.replace(redacted, "$1***")
        redacted = pemArrayRegex.replace(redacted, "$1***")
        redacted = jsonCredentialRegex.replace(redacted, "$1***$2")
        redacted = cookieRegex.replace(redacted, "$1***")
        redacted = authHeaderRegex.replace(redacted, "$1***")
        redacted = quotedKeyEqRegex.replace(redacted, "$1=***")
        redacted = singleQuotedKeyRegex.replace(redacted, "$1=***")
        redacted = credentialRegex.replace(redacted, "$1=***")
        return redacted
    }

    private fun redactHttpUrl(url: String): String {
        // 查询串一律掩盖；路径段一律掩盖，只留 host。短路径 token（如订阅
        // 链接 https://host/sub/AbC123）只看“单段、无点、够长”会漏网，
        // 路径本身又不是排障必需的（host 已够定位），索性全掩。
        val beforeQuery = url.substringBefore('?')
        val masked = if (beforeQuery != url) "$beforeQuery?***" else url
        val schemeEnd = masked.indexOf("://")
        if (schemeEnd < 0) return masked
        // 373 审核顺带：http(s) 代理链接的 userinfo
        // （http://user:pass@host/）是凭据，旧写法整段
        // 当 host 保留明文；只留 host，userinfo 掩盖。
        val authorityEnd = masked.indexOf('/', schemeEnd + 3)
            .let { if (it < 0) masked.length else it }
        val at = masked.lastIndexOf('@', authorityEnd - 1)
        val stripped = if (at > schemeEnd + 2) {
            masked.substring(0, schemeEnd + 3) + "***@" +
                masked.substring(at + 1)
        } else {
            masked
        }
        val hostEnd = stripped.indexOf('/', schemeEnd + 3)
        if (hostEnd < 0) return stripped
        return stripped.substring(0, hostEnd + 1) + "***"
    }

    private fun isPrivateOrReservedIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return true
        val a = parts[0].toIntOrNull() ?: return true
        val b = parts[1].toIntOrNull() ?: return true
        return a == 0 || a == 10 || a == 127 || (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) || (a == 198 && (b == 18 || b == 19)) ||
            (a == 169 && b == 254) || a >= 224
    }

    // -77：大块内容分段写。00:57 那份 -76 导出停在 logcat 之后、
    // 核心日志段之前：1MB 整块 out.write 到 SAF 输出流时坏了，
    // 后面的尾行也写不进去。改 64KB 一段、每段 flush；同时记一
    // 行诊断，万一再断，下次导出的 logcat 里能看到断在哪一段。
    private fun writeChunked(out: OutputStream, bytes: ByteArray) {
        val chunk = 64 * 1024
        var off = 0
        while (off < bytes.size) {
            val len = minOf(chunk, bytes.size - off)
            out.write(bytes, off, len)
            out.flush()
            off += len
        }
    }

    // logcat 有界读的结果：读了多少字节、是不是被封顶截断、读失败的原因。
    // 读失败只记原因不停写（已读到的行照常写出，调用方再补一行错误）；
    // out 写失败不进这里，直接抛给调用方按 copy 失败处理。
    internal data class BoundedLogcatResult(
        val bytesRead: Long,
        val truncated: Boolean,
        val readError: String?
    )

    // 有界尾读 + 按行脱敏 + 流式写出 logcat 段。
    // -110：logd 缓冲白天能攒到几百 MB（本次导出 Toast：待分配 927416968
    // 字节，堆上限 512MB），无上限 readBytes() + 整串 toString + 整串正则
    // 直接 OOM。改法：`logcat -d -t 5000` 在 logd 侧先取末尾 5000 行，
    // 这里再按字节封顶 [maxBytes]，超了停读并在段内留一行截断记录；
    // 脱敏按行做（各模式本来就是行内匹配，-78 注释已写明，按行切不丢掩盖），
    // 攒满 64KB 才往 out 写一次（-77：别一次写大块到 SAF 流）；
    // logcat 段堆里最多一行（≤1MB 封顶）+ 一个 64KB stage；rift.log 段仍一次
    // 性持有 1MB（约 4–6MB 瞬时，见 getRiftLog + joinToString），远低于堆上限。
    // 不碰 Logs（JVM 单测可跑，见 SendLogBoundedLogcatTest）。
    internal fun writeBoundedLogcat(
        input: InputStream,
        out: OutputStream,
        maxBytes: Long = MAX_LOGCAT_BYTES
    ): BoundedLogcatResult {
        var bytesRead = 0L
        var hitCap = false
        var readError: String? = null
        val stage = ByteArrayOutputStream()
        val line = ByteArrayOutputStream()
        val buf = ByteArray(READ_BUF_SIZE)

        fun flushStage() {
            if (stage.size() > 0) {
                writeChunked(out, stage.toByteArray())
                stage.reset()
            }
        }

        fun emitLine(lineBytes: ByteArray) {
            stage.write(redactLog(lineBytes.toString(Charsets.UTF_8)).toByteArray())
            stage.write('\n'.code)
            if (stage.size() >= STAGE_BUF_SIZE) flushStage()
        }

        while (!hitCap) {
            val remaining = maxBytes - bytesRead
            if (remaining <= 0) {
                hitCap = true
                break
            }
            // 只读不抛：读失败记 readError 后停读，已读到的行照常写出。
            val n = try {
                input.read(buf, 0, minOf(READ_BUF_SIZE.toLong(), remaining).toInt())
            } catch (e: IOException) {
                readError = "${e.javaClass.simpleName}: ${e.message}"
                break
            }
            if (n <= 0) break
            bytesRead += n
            var start = 0
            for (i in 0 until n) {
                if (buf[i] == '\n'.code.toByte()) {
                    line.write(buf, start, i - start)
                    emitLine(line.toByteArray())
                    line.reset()
                    start = i + 1
                }
            }
            if (start < n) line.write(buf, start, n - start)
        }
        // 残行（末尾无换行的最后一行）也写出。
        if (line.size() > 0) {
            emitLine(line.toByteArray())
            line.reset()
        }
        // 正好读满不算截断：探一字节，有数据才算真截断。
        // 仅适用于 -d 有限转储（输入迟早到 EOF）；别复用到流式源上。
        val truncated = if (hitCap) {
            try {
                input.read() >= 0
            } catch (_: IOException) {
                false
            }
        } else {
            false
        }
        if (truncated) {
            stage.write("[logcat truncated at $maxBytes bytes]\n".toByteArray())
        }
        flushStage()
        return BoundedLogcatResult(bytesRead, truncated, readError)
    }

    // Write the same full log that sendLog shares: report header + logcat + rift.log.
    // Used by both the share path and the local-export path so they never diverge.
    // 出口脱敏（0.2.29 -13）：分享与本地导出都走这里；报告头里含设置转储
    // （CrashHandler.buildReportHeader），一样要过 redactLog 做第二道防线，
    // 不能只靠报告头自己的过滤。
    // 返回 rift.log 段的结果（"rift.log: N bytes" 或 "rift.log: …失败原因"），
    // 调用方据此告诉用户核心日志到底有没有导出来。
    fun writeFullLog(out: OutputStream): String {
        // -110：流式写出，不再拼整份 ByteArrayOutputStream。-78 的内存拼装
        // 在 logcat 几百 MB 时直接 OOM（堆上限 512MB，本次导出 Toast 已证实
        // 待分配 927416968 字节）：logcat -d 无上限 readBytes() + 整串
        // toString + 整串正则，约 460MB 文本在堆里翻倍。改法：① logcat
        // 用 `-d -t 5000`（logd 侧只取末尾 5000 行）再加流式 1MB 字节封顶，
        // 双保险；② 头、logcat、rift.log 各段直接往 out 写（64KB 分块、
        // 定期 flush，-77 教训），logcat 段堆里最多一行（≤1MB 封顶）+ 一个
        // 64KB stage；rift.log 段仍一次性持有 1MB（约 4–6MB 瞬时，见
        // getRiftLog + joinToString），远低于堆上限；③ -78 的
        // 保证不变：每种结果都在文件尾留一行状态，失败返回给调用方明说，
        // 分享路径失败时不分享（成功正则 `rift\.log: \d+ bytes` 不动）。
        var riftStatus = "rift.log: missing (unknown)"
        // 写 out 中途断了（SAF 断流等）才置位；内容段自身的失败（logcat
        // 读不到、rift.log 读空/脱敏失败）仍走各自的状态行，不进这里。
        var copyFailure: String? = null
        try {
            writeChunked(out, REDACT_NOTICE.toByteArray())
            writeChunked(out, redactLog(CrashHandler.buildReportHeader()).toByteArray())
            writeChunked(out, "Logcat: \n\n".toByteArray())
            writeChunked(out, "以下仅为 logcat 末尾 5000 行，更早的行由系统丢弃。\n".toByteArray())
            // logcat 段：exec 失败单独记一行；读失败由 writeBoundedLogcat
            // 以 readError 返回、同样记一行；out 写失败直接抛到外层。
            val proc = try {
                Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", LOGCAT_TAIL_LINES.toString()))
            } catch (e: IOException) {
                Logs.w(e)
                writeChunked(out, redactLog("Export logcat error: " + CrashHandler.formatThrowable(e)).toByteArray())
                null
            }
            if (proc != null) {
                try {
                    proc.inputStream.use { stream ->
                        val result = writeBoundedLogcat(stream, out)
                        Logs.d("SendLog: writing logcat ${result.bytesRead} bytes (truncated=${result.truncated})")
                        if (result.readError != null) {
                            writeChunked(out, redactLog("Export logcat error: ${result.readError}").toByteArray())
                        }
                    }
                } finally {
                    try {
                        proc.waitFor()
                    } catch (_: Exception) {
                    }
                    proc.destroy()
                }
                writeChunked(out, "\n".toByteArray())
            }
            writeChunked(out, "\n".toByteArray())
            // rift.log 段：每种结果都在文件尾留一行状态（-74），写失败要返回给
            // 调用方在界面上明说，不能只在文件里赌一把。
            try {
                val riftBytes = getRiftLog(1024 * 1024)
                if (riftBytes.isEmpty()) {
                    val size = try {
                        val f = File(RiftApp.application.cacheDir, "rift.log")
                        if (f.exists()) f.length() else -1L
                    } catch (_: Throwable) {
                        -2L
                    }
                    riftStatus = "rift.log: read empty (file size=${size} bytes)"
                } else {
                    // 按行脱敏：整段 1MB 一次过正则，万一某一行让某个模式失控，
                    // 卡住的是整段；按行切开后最多只影响一行。各模式本来就是
                    // 行内匹配（链接、IP、UUID、凭证都不跨行），按行切不丢掩盖。
                    val riftText = try {
                        // 先整段跑结构化扫描：pretty JSON 的数组/
                        // 对象值跨行时，逐行脱敏会漏掉中间行的
                        // 凭据元素；扫描是线性的，整段跑安全，
                        // 其余正则仍逐行（防单行失控卡整段）。
                        maskJsonCredentialValues(
                            riftBytes.toString(Charsets.UTF_8)
                        ).lineSequence()
                            .joinToString("\n") { redactLog(it) }
                    } catch (t: Throwable) {
                        Logs.w(t)
                        riftStatus =
                            "rift.log: redact failed (${t.javaClass.simpleName}), dropped ${riftBytes.size} raw bytes"
                        null
                    }
                    if (riftText != null) {
                        val riftOutBytes = riftText.toByteArray()
                        Logs.d("SendLog: writing rift.log ${riftBytes.size} raw bytes as ${riftOutBytes.size} redacted bytes")
                        writeChunked(out, riftOutBytes)
                        riftStatus = "rift.log: ${riftBytes.size} bytes"
                    }
                }
            } catch (t: Throwable) {
                // 唯一能到这里的 IOException 是上面 writeChunked 写 out 失败：
                // 那是 copy 失败，不是 rift.log 的错，重新抛给外层按 copy 处理。
                if (t is IOException) throw t
                Logs.w(t)
                riftStatus = "rift.log: write failed (${t.javaClass.simpleName}: ${t.message})"
            }
        } catch (t: Throwable) {
            // 到这里的 IOException 只能是 out 写失败（其他 IO 源各有自己的
            // catch / 返回值）；内容拼装失败（报告头抛错等）不是写失败，
            // 按旧语义记 export failed。
            Logs.w(t)
            if (t is IOException) {
                copyFailure = "export copy failed (${t.javaClass.simpleName}: ${t.message})"
            } else {
                riftStatus = "export failed: ${t.javaClass.simpleName}: ${t.message}"
            }
        }
        // 尾行：一定尽力写进文件（哪怕上面哪步失败了），缺段一眼就能看见。
        // out 已断时这里也会失败——那就按旧语义报 copy 失败，状态照常
        // 返回给调用方，不再伪装成缺段。
        val finalStatus = if (copyFailure != null) "$copyFailure; $riftStatus" else riftStatus
        return try {
            writeChunked(out, redactLog("[${finalStatus}]\n").toByteArray())
            out.flush()
            finalStatus
        } catch (t: Throwable) {
            Logs.w(t)
            // out 中途已断时，报第一次断流的异常（copyFailure），而不是尾行这次的。
            if (copyFailure != null) finalStatus else "export copy failed (${t.javaClass.simpleName}: ${t.message}); $riftStatus"
        }
    }

    // Create full log and send
    fun sendLog(context: Context, title: String) {
        val logFile = File.createTempFile(
            "$title ",
            ".log",
            File(app.cacheDir, "log").also { it.mkdirs() })

        val status = try {
            FileOutputStream(logFile).use { writeFullLog(it) }
        } catch (e: Exception) {
            Logs.w(e)
            "export failed (${e.javaClass.simpleName}: ${e.message})"
        }
        // -79 D-2：分享路径以前丢弃 writeFullLog 的返回值，拷失败也照常
        // 拉起分享，用户收到截断/空文件还以为成功了。成功态形如
        // "rift.log: 123456 bytes"（与 LogcatFragment 的 SAF 导出同一
        // 判据）；失败时只 Toast 报错，不分享。
        if (!status.matches(Regex("rift\\.log: \\d+ bytes"))) {
            Toast.makeText(context, status, Toast.LENGTH_LONG).show()
            return
        }

        context.startActivity(
            Intent.createChooser(
                Intent(Intent.ACTION_SEND).setType("text/x-log")
                    .setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .putExtra(
                        Intent.EXTRA_STREAM, FileProvider.getUriForFile(
                            context, BuildConfig.APPLICATION_ID + ".cache", logFile
                        )
                    ), context.getString(R.string.abc_shareactionprovider_share_with)
            )
        )
    }

    // Get log bytes from rift.log. Missing/unreadable log is an empty
    // result, never a stack trace disguised as log content.
    // 已知局限：导出读文件时 Go 侧可能正在截断（满 2MB 时保留后半段），
    // 读到的可能是截断前后的混合内容（缺几行或多几行），不影响排障；
    // 截断窗口极小，不上跨进程锁。
    fun getRiftLog(max: Long): ByteArray {
        return try {
            val file = File(
                RiftApp.application.cacheDir,
                "rift.log"
            )
            val len = file.length()
            FileInputStream(file).use { stream ->
                // max <= 0 = 读整个文件（保留全读兼容，当前调用方只传正数）；
                // 0 < max < len = 只读末尾 max 字节。
                // 用显式比较，不用 `max in 1 until len` 的区间写法，避免歧义。
                if (max > 0 && max < len) {
                    var toSkip = len - max
                    while (toSkip > 0) {
                        val skipped = stream.skip(toSkip)
                        if (skipped <= 0) break
                        toSkip -= skipped
                    }
                }
                stream.readBytes()
            }
        } catch (e: Exception) {
            Logs.w(e)
            ByteArray(0)
        }
    }
}

package light.rift.fmt.sudoku

import light.rift.core.SingBoxOptions

fun buildSingBoxOutboundSudokuBean(bean: SudokuBean): SingBoxOptions.Outbound_SudokuOptions {
    return SingBoxOptions.Outbound_SudokuOptions().apply {
        type = "sudoku"
        server = bean.serverAddress
        server_port = bean.serverPort
        key = bean.key
        if (bean.isV2) {
            // v2（339）：只写 server/key/server_key/table_type/
            // padding_rate(>0)/udp_mode/conns/httpmask，v1 专属
            // 字段（aead/custom/multiplex/pure-downlink/
            // padding_min/max）一个不写，存量非默认值也不带。
            server_key = bean.serverKey.trim()
            table_type = bean.tableType?.trim()?.lowercase()
                ?.takeIf { it.isNotEmpty() } ?: "prefer_ascii"
            val rate = bean.paddingRate ?: 0.0
            if (rate > 0.0) padding_rate = rate
            // udp_mode/conns 显式写（含默认值），不赌核心默认；
            // force（原生 QUIC）核心未实现会明确报错，
            // 应用层照常写出不拦截。
            udp_mode = bean.udpMode?.trim()?.lowercase()
                ?.takeIf { it.isNotEmpty() } ?: "on"
            conns = bean.conns ?: 2
            // v2 httpmask 写出才开：关时整个不写；开时只写
            // tls/host（disable/mode/path_root 不写）。
            if (bean.httpmaskDisable != true) {
                httpmask = SingBoxOptions.SudokuHttpMaskOptions().apply {
                    when (bean.httpmaskTls?.trim()?.lowercase()) {
                        "true" -> tls = true
                        "false" -> tls = false
                    }
                    if (!bean.httpmaskHost.isNullOrBlank()) {
                        host = bean.httpmaskHost.trim()
                    }
                }
            }
            return@apply
        }
        // 语义字段一律显式写：enable_pure_downlink 默认 true、
        // httpmask 默认启用，省略时要赌核心默认值与 Rift 一致，
        // 显式写则两端口径由配置本身定死（337 规格）。
        // v1 输出与 338 逐字节一致：padding_rate=0 不写，
        // server_key/udp_mode/conns 不写（null 省略）。
        aead_method = bean.aeadMethod?.trim()?.lowercase()
            ?.takeIf { it.isNotEmpty() } ?: "chacha20-poly1305"
        table_type = bean.tableType?.trim()?.lowercase()
            ?.takeIf { it.isNotEmpty() } ?: "prefer_entropy"
        if (!bean.customTable.isNullOrBlank()) {
            custom_table = bean.customTable.trim().lowercase()
        }
        val tables = bean.customTables?.lineSequence()
            ?.map { it.trim().lowercase() }
            ?.filter { it.isNotEmpty() }
            ?.toMutableList()
        if (!tables.isNullOrEmpty()) custom_tables = tables
        // padding_rate 两版通用（339）：>0 时只写 rate，
        // 不写 padding_min/max（核心以 rate 为准）。
        val rate = bean.paddingRate ?: 0.0
        if (rate > 0.0) {
            padding_rate = rate
        } else {
            padding_min = bean.paddingMin ?: 10
            padding_max = bean.paddingMax ?: 30
        }
        enable_pure_downlink = bean.enablePureDownlink ?: true
        multiplex = bean.multiplex?.trim()?.lowercase()
            ?.takeIf { it.isNotEmpty() } ?: "off"
        httpmask = SingBoxOptions.SudokuHttpMaskOptions().apply {
            disable = bean.httpmaskDisable ?: false
            mode = bean.httpmaskMode?.trim()?.lowercase()
                ?.takeIf { it.isNotEmpty() } ?: "legacy"
            // tls 三态：空 = 不写（核心默认 HTTP），true/false 显式。
            when (bean.httpmaskTls?.trim()?.lowercase()) {
                "true" -> tls = true
                "false" -> tls = false
            }
            if (!bean.httpmaskHost.isNullOrBlank()) {
                host = bean.httpmaskHost.trim()
            }
            if (!bean.httpmaskPathRoot.isNullOrBlank()) {
                path_root = bean.httpmaskPathRoot.trim()
            }
        }
    }
}

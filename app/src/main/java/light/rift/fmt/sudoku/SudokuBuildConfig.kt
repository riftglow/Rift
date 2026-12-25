package light.rift.fmt.sudoku

import light.rift.core.SingBoxOptions

fun buildSingBoxOutboundSudokuBean(bean: SudokuBean): SingBoxOptions.Outbound_SudokuOptions {
    return SingBoxOptions.Outbound_SudokuOptions().apply {
        type = "sudoku"
        server = bean.serverAddress
        server_port = bean.serverPort
        key = bean.key
        // 语义字段一律显式写：enable_pure_downlink 默认 true、
        // httpmask 默认启用，省略时要赌核心默认值与 Rift 一致，
        // 显式写则两端口径由配置本身定死（337 规格）。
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
        padding_min = bean.paddingMin ?: 10
        padding_max = bean.paddingMax ?: 30
        enable_pure_downlink = bean.enablePureDownlink ?: true
        multiplex = bean.multiplex?.trim()?.lowercase()
            ?.takeIf { it.isNotEmpty() } ?: "off"
        httpmask = SingBoxOptions.SudokuHttpMaskOptions().apply {
            disable = bean.httpmaskDisable ?: false
            mode = bean.httpmaskMode?.trim()?.lowercase()
                ?.takeIf { it.isNotEmpty() } ?: "legacy"
            // tls 三态：空 = 不写（核心推断），true/false 显式。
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

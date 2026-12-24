package light.rift.fmt.naive

import light.rift.core.SingBoxOptions

fun buildSingBoxOutboundNaiveBean(bean: NaiveBean): SingBoxOptions.Outbound_NaiveOptions {
    return SingBoxOptions.Outbound_NaiveOptions().apply {
        type = "naive"
        server = bean.serverAddress
        server_port = bean.serverPort
        if (!bean.username.isNullOrBlank()) username = bean.username
        if (!bean.password.isNullOrBlank()) password = bean.password
        if ((bean.insecureConcurrency ?: 0) > 0) {
            insecure_concurrency = bean.insecureConcurrency
        }
        // extraHeaders 一行一个 "Key: Value"；无冒号的行丢弃，
        // 不把坏行下发给核心（核心解析失败会整份配置起不来）。
        val headers = mutableMapOf<String, String>()
        bean.extraHeaders?.lineSequence()?.forEach { line ->
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim()
                val value = line.substring(colon + 1).trim()
                if (key.isNotEmpty()) headers[key] = value
            }
        }
        if (headers.isNotEmpty()) extra_headers = headers
        if (bean.udpOverTcp == true) {
            udp_over_tcp = SingBoxOptions.UDPOverTCPOptions().apply {
                enabled = true
            }
        }
        if (bean.proto?.trim()?.lowercase() == "quic") {
            quic = true
        }
        tls = SingBoxOptions.OutboundTLSOptions().apply {
            enabled = true
            if (!bean.sni.isNullOrBlank()) server_name = bean.sni
            if (!bean.certificates.isNullOrBlank()) certificate = bean.certificates
        }
    }
}

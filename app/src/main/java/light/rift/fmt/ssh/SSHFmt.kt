package light.rift.fmt.ssh

import light.rift.core.SingBoxOptions
import light.rift.core.utils.listByLineOrComma

// SSH 没有生态统一的分享链接格式，Rift 不新造 ssh:// scheme：
// 节点分享走通用 sn:// 链接（UniversalFmt），导入同理，
// haveStandardLink 对 SSH 返回 false。此文件只负责把 Bean
// 翻成 sing-box 出站（去 NekoBox 化阶段 2 自有实现）。
fun buildSingBoxOutboundSSHBean(bean: SSHBean): SingBoxOptions.Outbound_SSHOptions {
    val outbound = SingBoxOptions.Outbound_SSHOptions()
    outbound.type = "ssh"
    outbound.server = bean.serverAddress
    outbound.server_port = bean.serverPort
    outbound.user = bean.username

    // 主机公钥（host key 校验）可填多条，逗号或换行分隔。
    if (bean.publicKey.isNotBlank()) {
        outbound.host_key =
            bean.publicKey.listByLineOrComma().toMutableList()
    }

    // 私钥认证带口令；其余（含无认证）走密码字段，与旧版口径一致。
    if (bean.authType == SSHBean.AUTH_TYPE_PRIVATE_KEY) {
        outbound.private_key = bean.privateKey
        outbound.private_key_passphrase = bean.privateKeyPassphrase
    } else {
        outbound.password = bean.password
    }
    return outbound
}

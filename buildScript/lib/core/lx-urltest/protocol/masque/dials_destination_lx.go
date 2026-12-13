package masque

// lx:begin SPEC 054 / SPEC 138
//
// MASQUE 以 CONNECT-IP 承载 IP 包、每条连接都由会话的 gVisor 栈
// 自己打开：站点拒绝时回 RST、打开报 ECONNREFUSED——那是站点的
// 回答，不是节点死了。lx 原版挂在 Outbound 上；上游 alpha.15+
// MASQUE 已拆为 endpoint（ClientEndpoint），故挂在这里。注：
// siteOnOpenLx 本就把 endpoint 一律算作直拨目的地，本方法与之
// 同向，只是把语义写明在类型上。

import "github.com/sagernet/sing-box/adapter"

var _ adapter.DestinationDialerLx = (*ClientEndpoint)(nil)

func (o *ClientEndpoint) DialsDestinationLx() bool { return true }

// lx:end SPEC 054 / SPEC 138

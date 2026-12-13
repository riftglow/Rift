package dialer

import (
	"context"

	"github.com/sagernet/sing-box/adapter"
	N "github.com/sagernet/sing/common/network"
)

// recordCarrierLx 把 detour 解析到的出站记为本次拨号的载体
// （lx: SPEC 060）：ctx 里没有 CarrierRecord 时是 no-op；组不
// 记录、由组拨号时经 ResolveChainLeaf 记它选中的成员。
// 与 lx 原版的差异：原版还剥掉 sniff-guard 的 attempt 上下文，
// Rift 未嫁接 sniff guard，故只记录、原样返回 ctx。目前 Rift
// 内没有 CarrierRecord 的消费者（lx 的 QUIC sniff decoy 未
// 嫁接），本缝先补齐生产方，语义与 lx 一致、行为无变化。
func (d *DetourDialer) recordCarrierLx(ctx context.Context, dialer N.Dialer) context.Context {
	if outbound, isOutbound := dialer.(adapter.Outbound); isOutbound {
		adapter.RecordCarrier(ctx, outbound)
	}
	return ctx
}

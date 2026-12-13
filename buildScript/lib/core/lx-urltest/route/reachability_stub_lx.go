// lx:begin SPEC 020 探针门控（stub）
package route

import "github.com/sagernet/sing-box/adapter"

// Rift 未嫁接 lx 的 idle-suspend（with_lx_idle_suspend）：没有
// endpoint 会被挂起，探针门控就不该生效——与 lx 无该 tag 构建
// 的 route/idle_suspend_stub_lx.go 同语义，恒报可达。真实可达
// 性走查（route/reachability_lx.go，约 340 行）只在 lx 的
// idle-suspend 构建里编译；为省探针单独搬它风险大于收益
// （走查判错会让 failover 探针停摆、节点状态冻结），故不搬。
// 注册 stub 使缝显式存在：group 的失效通知有落点、门控判定
// 有明确答案，而不是靠 nil 静默跳过。

var (
	_ adapter.ReachabilityReporter    = (*Router)(nil)
	_ adapter.ReachabilityInvalidator = (*Router)(nil)
)

// OutboundReachable 恒 true：无 idle-suspend 时探针永不门控。
func (r *Router) OutboundReachable(tag string) bool { return true }

// SelectionRefs 无 build budget 要排名，恒 (0, 0)。
func (r *Router) SelectionRefs(tag string) (manual int, auto int) { return 0, 0 }

// InvalidateReachability 无缓存要失效，no-op。
func (r *Router) InvalidateReachability() {}

// lx:end SPEC 020 探针门控（stub）

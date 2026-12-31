package libcore

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"libcore/device"
	"log"
	"math"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"runtime"
	"runtime/debug"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"golang.org/x/net/http2"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/experimental/v2rayapi"
	"github.com/sagernet/sing-box/protocol/group"
	R "github.com/sagernet/sing-box/route/rule"

	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/constant"
	sblog "github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/pause"
)

var mainInstance atomic.Pointer[BoxInstance]

// mainProtectMu serialises mainInstance changes together with the
// protect service's start/stop (A7). Previously Close()'s CAS+stop and
// SetAsMain()'s Store+start ran under no common lock, so an old
// instance's Close could stop the protect service of a newer main
// instance that had already stored itself. goServeProtect itself
// takes protectCloserMu; the lock order here is always
// mainProtectMu -> protectCloserMu, never the reverse.
var mainProtectMu sync.Mutex
var boxInstanceSequence atomic.Uint64
var lastUrlTestGc atomic.Int64

type boxLifecycleState uint8

const (
	boxStateNew boxLifecycleState = iota
	boxStateStarting
	boxStateStarted
	boxStateStartFailed
	boxStateClosing
	boxStateClosed
)

func (s boxLifecycleState) String() string {
	switch s {
	case boxStateNew:
		return "new"
	case boxStateStarting:
		return "starting"
	case boxStateStarted:
		return "started"
	case boxStateStartFailed:
		return "start-failed"
	case boxStateClosing:
		return "closing"
	case boxStateClosed:
		return "closed"
	default:
		return fmt.Sprintf("unknown(%d)", s)
	}
}

func VersionBox() string {
	version := []string{
		"sing-box: " + constant.Version,
		runtime.Version() + "@" + runtime.GOOS + "/" + runtime.GOARCH,
	}

	var tags string
	debugInfo, loaded := debug.ReadBuildInfo()
	if loaded {
		for _, setting := range debugInfo.Settings {
			switch setting.Key {
			case "-tags":
				tags = setting.Value
			}
		}
	}

	if tags != "" {
		version = append(version, tags)
	}

	return strings.Join(version, "\n")
}

func ResetAllConnections(system bool) {
	// 官方无 conntrack；等价能力是 NetworkManager.ResetNetwork()：
	// CloseAll 连接 + 通知 endpoint/inbound/outbound.InterfaceUpdated()
	// （hy2/quic 等会丢弃死路径上的会话，下次拨号重建）。
	// 正常切网由 interfaceMonitor → notifyInterfaceUpdate 自动 ResetNetwork
	// （对齐官方 libbox，app 侧不应再叠一层）。本函数仅供手动
	// Action.RESET_UPSTREAM_CONNECTIONS / wakeResetConnections 等显式入口。
	b := mainInstance.Load()
	if b == nil || b.Box == nil {
		log.Println("ResetAllConnections: no main instance, skip system=", system)
		return
	}
	b.Network().ResetNetwork(context.Background())
	log.Println("ResetAllConnections: Network.ResetNetwork() done system=", system)
}

type BoxInstance struct {
	access sync.Mutex

	// lifecycleMu serialises the upstream box.Start/box.Close calls
	// against each other (and against SetV2rayStats' AppendTracker).
	// access only guards state transitions and must never be held
	// across a multi-second upstream call: a Start used to block
	// every other access user (e.g. SetV2rayStats) for its whole
	// duration.
	lifecycleMu sync.Mutex

	*box.Box
	cancel context.CancelFunc
	ctx    context.Context
	state  boxLifecycleState

	startBox func() error
	closeBox func() error
	startErr error

	v2api        *v2rayapi.StatsService
	selector     *group.Selector
	pauseManager pause.Manager

	diagnosticID  uint64
	diagnosticTag string
	isURLTest     bool
	// traceEnabled gates urlTestTrace formatting (358): traces only
	// emit when the config log level is debug/trace, so the default
	// panic level pays no Sprintf per probe/dial. Raising the log
	// level in settings brings the traces back for diagnosis.
	traceEnabled bool
}

func (b *BoxInstance) urlTestTrace(stage string, format string, args ...any) {
	if b == nil || !b.isURLTest || !b.traceEnabled {
		return
	}
	prefix := fmt.Sprintf("URLTestTrace goId=%d tag=%q stage=%s ", b.diagnosticID, b.diagnosticTag, stage)
	log.Printf(prefix+format, args...)
}

func (b *BoxInstance) lifecycleTrace(stage string, format string, args ...any) {
	if b == nil || b.isURLTest {
		return
	}
	prefix := fmt.Sprintf("BoxLifecycleTrace goId=%d stage=%s ", b.diagnosticID, stage)
	log.Printf(prefix+format, args...)
}

func NewSingBoxInstance(config string, localTransport LocalDNSTransport) (b *BoxInstance, err error) {
	return newSingBoxInstance(config, localTransport, true)
}

// NewTestSingBoxInstance 供 URL 测速等一次性实例使用：不注册 PlatformLogWriter。
// 官方内核在 PlatformLogWriter != nil 时无条件创建 CacheFile 与
// trafficManager/clashMode（官方 box.go needCacheFile 分支；ClashServer
// 只看配置 clash_api）：主进程批量测速并发创建的大量实例曾共享默认
// cache.db（bbolt）把 freelist 写坏，并在 bbolt 定时器 goroutine 里
// panic 导致主进程闪退；即便退而求其次做文件隔离也是纯浪费——测速
// 实例根本不需要 cache。置 nil 后不再强制创建（配置自带
// cache_file.enabled/clash_api 的仍按配置建）；核心日志被丢弃
// （DefaultWriter=Discard），debug 排障靠 URLTestTrace。
func NewTestSingBoxInstance(config string, localTransport LocalDNSTransport) (b *BoxInstance, err error) {
	return newSingBoxInstance(config, localTransport, false)
}

func newSingBoxInstance(config string, localTransport LocalDNSTransport, platformLog bool) (b *BoxInstance, err error) {
	defer device.DeferPanicToError("NewSingBoxInstance", func(err_ error) { err = err_ })
	diagnosticID := boxInstanceSequence.Add(1)
	createStarted := time.Now()

	// create box context
	ctx, cancel := context.WithCancel(context.Background())
	ctx = box.Context(ctx,
		riftAndroidInboundRegistry(), riftAndroidOutboundRegistry(), riftAndroidEndpointRegistry(),
		riftAndroidDNSTransportRegistry(localTransport), riftAndroidServiceRegistry(),
		riftAndroidCertificateProviderRegistry(),
	)
	ctx = service.ContextWithDefaultRegistry(ctx)
	// 每 box 注册独立的 PlatformInterface 实例（对齐官方 libbox 结构）。
	// 若用进程级单例，并发测速时各 box 的 Initialize 会互相覆盖 wrapper.networkManager，
	// 导致 interfaceMonitor.UpdateDefaultInterface 里 UpdateInterfaces() 刷的是"最新 box"
	// 的 NetworkManager 缓存，落选 box 自己的接口缓存永远为空 → 所有拨号秒报
	// "no available network interface"（见 platform_box.go 批注）。
	platformWrapper := &boxPlatformInterfaceWrapper{
		diagnosticID: diagnosticID,
		isURLTest:    !platformLog,
	}
	service.MustRegister[adapter.PlatformInterface](ctx, platformWrapper)

	// parse options
	var options option.Options
	err = options.UnmarshalJSONContext(ctx, []byte(config))
	if err != nil {
		cancel()
		if !platformLog {
			log.Printf("URLTestTrace goId=%d stage=parse-config failed elapsed=%s error=%v", diagnosticID, time.Since(createStarted), err)
		}
		return nil, fmt.Errorf("decode config: %v", err)
	}
	// Trace gate (358): explicit debug/trace log level only.
	// Generated configs always write a level; a custom config
	// without one gets no traces (core logs are discarded for
	// test instances either way). An invalid level is reported
	// by box.New below.
	traceEnabled := false
	if options.Log != nil && options.Log.Level != "" {
		if parsedLevel, parseErr := sblog.ParseLevel(options.Log.Level); parseErr == nil {
			traceEnabled = parsedLevel >= sblog.LevelDebug
		}
	}
	platformWrapper.traceEnabled = traceEnabled
	if !platformLog && traceEnabled {
		log.Printf("URLTestTrace goId=%d stage=parse-config ok elapsed=%s", diagnosticID, time.Since(createStarted))
	}

	// Local rule-sets point straight at .srs files (2026-10-31 migration):
	// only validate them here. A missing/corrupt file falls back to a
	// versioned backup inside checkLocalRuleSets; anything else fails
	// startup loudly rather than routing with empty rules.
	if options.Route != nil {
		err = checkLocalRuleSets(options.Route.RuleSet)
		if err != nil {
			cancel()
			if !platformLog {
				log.Printf("URLTestTrace goId=%d stage=check-rulesets failed elapsed=%s error=%v", diagnosticID, time.Since(createStarted), err)
			}
			return nil, fmt.Errorf("check rule-sets: %v", err)
		}
	}

	// 173: dashboard files must exist before the box (and its Clash API
	// server) starts. The InitCore background extraction is async and runs
	// once per :bg process, so a connect can otherwise reach Start with a
	// yacd dir that is non-empty but has no index.html and 404 forever
	// (the server only downloads when the dir is completely empty).
	// Test instances have no Clash API and skip this.
	if platformLog {
		ensureYacd()
	}

	// create box
	// 测速实例（platformLog=false）传 nil：见 NewTestSingBoxInstance 批注。
	var logWriter sblog.PlatformWriter
	if platformLog {
		logWriter = boxPlatformLogWriter
		// 官方内核的 PlatformWriter 通道不做级别过滤（observable.go 无条件
		// 转发所有级别），在此记录配置级别供 WriteMessage 侧过滤；
		// 空级别对齐官方默认 trace。级别非法时 box.New 会报同样的错，此处忽略。
		if options.Log != nil && options.Log.Level != "" {
			if parsedLevel, parseErr := sblog.ParseLevel(options.Log.Level); parseErr == nil {
				setPlatformLogLevel(parsedLevel)
			}
		} else {
			setPlatformLogLevel(sblog.LevelTrace)
		}
	}
	instance, err := box.New(box.Options{
		Options:           options,
		Context:           ctx,
		PlatformLogWriter: logWriter,
	})
	if err != nil {
		cancel()
		if !platformLog {
			log.Printf("URLTestTrace goId=%d stage=create-box failed elapsed=%s error=%v", diagnosticID, time.Since(createStarted), err)
		}
		return nil, fmt.Errorf("create service: %v", err)
	}
	diagnosticTag := ""
	if defaultOutbound := instance.Outbound().Default(); defaultOutbound != nil {
		diagnosticTag = defaultOutbound.Tag()
	}
	platformWrapper.diagnosticTag = diagnosticTag

	b = &BoxInstance{
		Box:           instance,
		cancel:        cancel,
		ctx:           ctx,
		startBox:      instance.Start,
		closeBox:      instance.Close,
		pauseManager:  service.FromContext[pause.Manager](ctx),
		diagnosticID:  diagnosticID,
		diagnosticTag: diagnosticTag,
		isURLTest:     !platformLog,
		traceEnabled:  traceEnabled,
	}
	b.urlTestTrace("create-box", "ok elapsed=%s", time.Since(createStarted))

	// selector
	if proxy, ok := b.Outbound().Outbound("proxy"); ok {
		if selector, ok := proxy.(*group.Selector); ok {
			b.selector = selector
		}
	}
	if b.selector == nil {
		for _, outbound := range b.Outbound().Outbounds() {
			if selector, ok := outbound.(*group.Selector); ok {
				b.selector = selector
				break
			}
		}
	}

	return b, nil
}

func (b *BoxInstance) Start() (err error) {
	started := time.Now()
	b.urlTestTrace("box-start", "begin")
	b.access.Lock()
	b.lifecycleTrace("start", "begin state=%s", b.state)

	if b.state != boxStateNew {
		b.lifecycleTrace("start", "rejected state=%s elapsed=%s", b.state, time.Since(started))
		b.access.Unlock()
		return errors.New("already started")
	}

	b.state = boxStateStarting
	b.access.Unlock()
	defer func() {
		b.access.Lock()
		defer b.access.Unlock()
		if err != nil {
			// A Close may have intervened while starting: do not
			// resurrect a closing/closed instance as failed.
			if b.state == boxStateStarting {
				b.state = boxStateStartFailed
				b.startErr = err
			}
			b.urlTestTrace("box-start", "failed elapsed=%s error=%v", time.Since(started), err)
			b.lifecycleTrace("start", "failed state=%s elapsed=%s error=%v", b.state, time.Since(started), err)
			// A7: a failed start must not leave this instance as
			// main. ProxyInstance.launch() calls SetAsMain() before
			// Start(), so without this the failed instance would
			// keep the main slot (and its protect service) until
			// something else replaced or closed it. Only clear it
			// if it is still the current main — a newer instance
			// that already took over must never be cleared here.
			mainProtectMu.Lock()
			if mainInstance.Load() == b {
				mainInstance.Store(nil)
				goServeProtect(false)
			}
			mainProtectMu.Unlock()
		} else {
			if b.state == boxStateStarting {
				b.state = boxStateStarted
			}
			b.urlTestTrace("box-start", "ok elapsed=%s", time.Since(started))
			b.lifecycleTrace("start", "success state=%s elapsed=%s", b.state, time.Since(started))
		}
	}()
	defer device.DeferPanicToError("box.Start", func(err_ error) { err = err_ })

	// The upstream call runs under lifecycleMu only, so access is
	// free for state readers while the box starts.
	b.lifecycleMu.Lock()
	defer b.lifecycleMu.Unlock()
	if b.startBox != nil {
		err = b.startBox()
	} else if b.Box != nil {
		err = b.Box.Start()
	} else {
		err = errors.New("box is nil")
	}
	return err
}

func (b *BoxInstance) Close() (err error) {
	started := time.Now()
	b.access.Lock()
	b.urlTestTrace("box-close", "begin state=%s", b.state)
	b.lifecycleTrace("close", "begin state=%s", b.state)

	if b.state == boxStateClosed {
		b.urlTestTrace("box-close", "skip already-closed elapsed=%s", time.Since(started))
		b.lifecycleTrace("close", "skip already-closed elapsed=%s", time.Since(started))
		b.access.Unlock()
		return nil
	}
	previousState := b.state
	b.state = boxStateClosing
	b.access.Unlock()
	defer func() {
		b.access.Lock()
		defer b.access.Unlock()
		b.state = boxStateClosed
		if errors.Is(err, os.ErrClosed) {
			b.urlTestTrace("box-close", "normalized already-closed previous=%s elapsed=%s", previousState, time.Since(started))
			b.lifecycleTrace("close", "normalized already-closed previous=%s elapsed=%s startError=%v", previousState, time.Since(started), b.startErr)
			err = nil
		}
		b.urlTestTrace("box-close", "done state=%s elapsed=%s error=%v", b.state, time.Since(started), err)
		b.lifecycleTrace("close", "done state=%s previous=%s elapsed=%s error=%v", b.state, previousState, time.Since(started), err)
	}()
	defer device.DeferPanicToError("box.Close", func(err_ error) { err = err_ })

	// clear main instance
	mainProtectMu.Lock()
	if mainInstance.CompareAndSwap(b, nil) {
		goServeProtect(false)
	}
	mainProtectMu.Unlock()

	// The upstream call runs under lifecycleMu only, so access is
	// free for state readers while the box closes. A Start racing
	// us waits here until our upstream close returns, so it can
	// never resurrect a closing instance.
	b.lifecycleMu.Lock()
	defer b.lifecycleMu.Unlock()
	// close box
	if b.cancel != nil {
		b.cancel()
	}
	if b.closeBox != nil {
		err = b.closeBox()
	} else if b.Box != nil {
		err = b.Box.Close()
	}
	if b.isURLTest {
		// CAS throttle: concurrent batch closes must not each
		// launch a GC+FreeOSMemory (358).
		now := time.Now().UnixMilli()
		for {
			last := lastUrlTestGc.Load()
			if now-last <= 2000 {
				break
			}
			if lastUrlTestGc.CompareAndSwap(last, now) {
				go func() {
					runtime.GC()
					debug.FreeOSMemory()
				}()
				break
			}
		}
	}
	return err
}

func (b *BoxInstance) Sleep() {
	if b.pauseManager != nil {
		b.pauseManager.DevicePause()
	}
	// _ = b.Box.Router().ResetNetwork()
}

func (b *BoxInstance) Wake() {
	if b.pauseManager != nil {
		b.pauseManager.DeviceWake()
	}
}

func (b *BoxInstance) SetAsMain() {
	mainProtectMu.Lock()
	defer mainProtectMu.Unlock()
	mainInstance.Store(b)
	goServeProtect(true)
}

func (b *BoxInstance) SetV2rayStats(outbounds string) {
	b.access.Lock()
	if b.v2api != nil {
		log.Println("duplicate call of SetV2rayStats")
		b.access.Unlock()
		return
	}
	// 官方 experimental/v2rayapi 的 StatsService 即 adapter.ConnectionTracker
	v2api := v2rayapi.NewStatsService(option.V2RayStatsServiceOptions{
		Enabled:   true,
		Outbounds: strings.Split(outbounds, "\n"),
	})
	b.v2api = v2api
	b.access.Unlock()
	// AppendTracker touches the live router: serialise it against
	// upstream Start/Close via lifecycleMu, like Start/Close do.
	b.lifecycleMu.Lock()
	b.Box.Router().AppendTracker(v2api)
	b.lifecycleMu.Unlock()
}

func (b *BoxInstance) QueryStats(tag, direct string) int64 {
	// Pair with SetV2rayStats' write under b.access: copy the pointer
	// out under the lock instead of reading b.v2api bare.
	b.access.Lock()
	v2api := b.v2api
	b.access.Unlock()
	if v2api == nil {
		return 0
	}
	resp, err := v2api.GetStats(context.Background(), &v2rayapi.GetStatsRequest{
		Name:   fmt.Sprintf("outbound>>>%s>>>traffic>>>%s", tag, direct),
		Reset_: true,
	})
	if err != nil || resp.Stat == nil {
		return 0
	}
	return resp.Stat.Value
}

func (b *BoxInstance) SelectOutbound(tag string) bool {
	if b.selector != nil {
		if b.selector.SelectOutbound(tag) {
			// 替代原分叉核心的 Selector_OnProxySelected 钩子。
			// 注意：仅覆盖 app 内的切换路径；通过 Clash API（yacd 面板）
			// 切换不会触发该回调（官方内核无此钩子，待有具体案例再修）。
			if intfRift != nil {
				intfRift.Selector_OnProxySelected(b.selector.Tag(), tag)
			}
			return true
		}
	}
	return false
}

// SelectGroupOutbound switches the member of a selector group at runtime
// ( -131 D2). Only selector groups can be switched — the Clash API has the
// same rule (PUT /proxies/{name} on a non-selector group returns 400
// "Must be a Selector"). A failover/urltest group has no manual pin in v1:
// switch its mode back to selector or force a retest instead.
// The Selector_OnProxySelected callback is deliberately NOT fired here:
// it drives the notification title (the main node), and a rule group's
// member switch must not rewrite it — same as a Clash API switch.
func (b *BoxInstance) SelectGroupOutbound(groupTag string, tag string) bool {
	if b == nil || b.Box == nil {
		return false
	}
	detour, ok := b.Outbound().Outbound(groupTag)
	if !ok || detour == nil {
		return false
	}
	selector, ok := detour.(*group.Selector)
	if !ok {
		return false
	}
	return selector.SelectOutbound(tag)
}

func (b *BoxInstance) GetActiveOutboundTag(groupTag string) string {
	if b == nil || b.Box == nil {
		return ""
	}
	var detour adapter.Outbound
	if groupTag != "" {
		var ok bool
		detour, ok = b.Outbound().Outbound(groupTag)
		if !ok {
			return ""
		}
	} else {
		var ok bool
		detour, ok = b.Outbound().Outbound("proxy")
		if !ok {
			detour = b.Outbound().Default()
		}
	}
	if detour == nil {
		return ""
	}
	return resolveRealTag(detour, "tcp")
}

func resolveRealTag(detour adapter.Outbound, network string) string {
	visited := make(map[string]bool)
	for detour != nil {
		tag := detour.Tag()
		if visited[tag] {
			return tag
		}
		visited[tag] = true
		group, isGroup := detour.(adapter.OutboundGroup)
		if !isGroup {
			return tag
		}
		selected := group.Selected(network)
		if selected == nil {
			return tag
		}
		detour = selected
	}
	return ""
}

const (
	defaultFallbackURL = "https://www.gstatic.com/generate_204"
	cloudflareProbeURL = "https://cp.cloudflare.com/generate_204"
	// 备用探针预算：两阶段（预热+复用测 RTT）与主探同口径，
	// 4 秒足够慢节点完成 TLS 握手+两发请求。
	fallbackProbeTimeoutMs = 4000
	browserUserAgent       = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
)

// fallbackProbeLink 给主探地址选一个不同 host 的备用探针：
// 主探默认是明文 http://cp.cloudflare.com/，部分机场节点对
// 80 端口处理异常、探针挂满超时但节点本身可用（2026-12-20
// 花海云 55 节点批量测速一片超时、手动连接全正常实证）。
// 备用走 https generate_204 绕开这类问题；主探已是 gstatic
// 时换 Cloudflare，避免同 host 重试无意义。
func fallbackProbeLink(link string) string {
	if strings.Contains(link, "gstatic.com") {
		return cloudflareProbeURL
	}
	return defaultFallbackURL
}

// urlTestWithFallback 主探失败后换备用地址重试一次。
// 备用成功报的是备用地址的实测延迟（同为两阶段复用连接
// RTT 口径，真实测量不造假；节点延迟本就是经该节点的往返，
// 换探针 host 只换落点不换路径）。主备都失败返回主探原始
// 错误，弹窗里仍可查主探失败原因；例外：任一失败是
// endpoint 未就绪时返回那个未就绪错误，Kotlin 侧落未知
// 态不判死（隧道没建好不证明节点死了）。
// 369/370 Issue #1：MASQUE endpoint 隧道建立慢（真机
// 实测好节点 6–11 秒），测速实例刚启动就发探针会撞
// "endpoint is not ready yet" 或在探针 ctx 里等满
// deadline 被误判不可用（选中连接却正常）。
// 现行改法（正式版前审核）：等就绪与探针拆开。判定
// 分两档（endpointWaitOf）：确定档（选中链含
// masque-client，或 urltest fastest/failover 任一
// 成员链含——拨号失败/重选会落到非选中成员，预热
// 与探针都可能实际走 MASQUE 链）先预热拨号
// （prewarmEndpoint，独立 15 秒等就绪窗，不计入
// 延迟；窗是上限，拨号落普通活成员时立刻返回、
// 不必等满）；不确定档（balancer 逐连接选成员、
// 或 selector 暂无选中，任一成员链含
// masque-client）预热窗缩短到 min(timeout,3s)。
// selector 只跟选中链判定——组里未选中的 MASQUE
// 不预热普通选中节点，选中普通死节点照常主探
// timeout + 备用 4s 判死，不拖预热窗、不落未知。
// fastest/failover 选中普通但组内有 MASQUE 时则
// 反过来：整组黑洞会落未知不清组（见下取舍），
// 换拨号落 MASQUE 时不被短窗误判。预热失败一律
// 降级走正常主备探针、不短路：预热拨主探 host:80
// 失败（含 80 端口异常挂满窗的哨兵）时备用
// https 探针仍有
// 机会救活。主备全败才定性：探针撞 not-ready 落
// 未知；确定档预热哨兵落未知——这是取舍不是能
// 区分：链含 MASQUE 时整链黑洞（前置普通节点
// 黑洞、MASQUE 服务器黑洞、隧道慢）拨号都只会
// 挂满窗，分不清，一律落未知不判死，代价是真死
// 的 MASQUE 链清不掉。不确定档的预热哨兵不作数
// （可能拨的是普通成员），主备普通失败照常判死。
// 预热成功后主备探针只给原始 timeout，慢节点不再
// 被探针 deadline 判死，阶段二黑洞也只拖原始
// timeout。自定义配置无 on_demand 时核心立刻报
// not-ready，预热与探针两处都保留短间隔退避重试
// 到窗满。普通节点不预热，只保留 min(timeout,3s)
// 内 not-ready 退避，且每轮 attemptTimeout 按主
// 预算剩余收缩，主探总耗时封顶 timeout、主备总
// 封顶 timeout+4s（不含预热窗）。
// interval 做成 var 供单测缩短。
var endpointReadyRetryInterval = 400 * time.Millisecond

const (
	endpointReadyWaitCapMs = 3000
	// 预热等就绪窗：覆盖实测 6–11 秒建隧道，封顶与
	// 上游 waitReady 的 TCPTimeout 15 秒一致。
	endpointWaitWindowMs = 15000
)

// errEndpointNotReady 是等就绪超时的哨兵错误：消息含
// "endpoint is not ready yet"，Kotlin 侧
// NodeFilter.isEndpointNotReady 据此落未知态。
var errEndpointNotReady = errors.New("endpoint is not ready yet")

func isEndpointNotReadyError(err error) bool {
	return err != nil &&
		(errors.Is(err, errEndpointNotReady) ||
			strings.Contains(err.Error(), "endpoint is not ready yet"))
}

// endpointWaitKind 是测速预热判定档位：none 不预热；
// definite 拨号会（或失败重选后会）落 masque-client
// 链——选中链含，或 fastest/failover 任一成员链含
// （15 秒预热窗、预热哨兵可定性落未知）；uncertain
// 逐连接选成员定不下来但任一成员链含
// masque-client（预热窗缩短、预热哨兵不作数，
// 见 urlTestWithFallback）。
type endpointWaitKind uint8

const (
	endpointWaitNone endpointWaitKind = iota
	endpointWaitUncertain
	endpointWaitDefinite
)

func (k endpointWaitKind) String() string {
	switch k {
	case endpointWaitUncertain:
		return "uncertain"
	case endpointWaitDefinite:
		return "definite"
	default:
		return "none"
	}
}

// prewarmWindowMs 给 UrlTest 预热窗：确定档满窗
// 15 秒覆盖建隧道；不确定档缩短到 min(timeout,3s)，
// 普通成员黑洞最多多拖这一截就降级探针判死。
func prewarmWindowMs(kind endpointWaitKind, timeout int32) int32 {
	if kind == endpointWaitDefinite {
		return endpointWaitWindowMs
	}
	if timeout > 0 && timeout < endpointReadyWaitCapMs {
		return timeout
	}
	return endpointReadyWaitCapMs
}

// endpointWaitOf 判断默认出站的链是否含 masque-client
// （隧道建立慢、测速要先预热等就绪）及档位。
// selector 只跟 Selected 成员链判定：组内未选中的
// MASQUE 不预热普通选中节点（选中普通死节点须
// 照常 3s+4s 判死，不拖 15 秒、不落未知）；
// selector 暂无选中时任一成员判定、封顶不确定档。
// urltest fastest/failover 拨号会落非选中成员
// （failover 顺序试下一成员、fastest 重选后落点
// 随之变），任一成员链含 masque 即确定档——哪怕
// Selected 是普通节点，预热/探针实际都可能走
// MASQUE 链，须给满 15 秒窗；暂无选中同理。
// balancer 逐连接选成员、Selected 只是上次落点，
// 定不下来：任一成员链含 masque 即算，但封顶
// 不确定档。非组出站沿 Dependencies() 递归
// （链式前置是 detour 依赖），各依赖取最高档。
// WireGuard 不在此列：它没有 on_demand 等就绪
// 语义，死 WG 不该被拖预热窗。resolve 按 tag 查
// 出站（OutboundManager.Outbound，endpoint 也查
// 得到）；成员全查不到时退回看 Selected（档位
// 仍按该组模式封顶）。memo 记每节点本征档位
// （封顶在祖先处做），visiting 防环，深度封顶
// 防空 tag 环。
func endpointWaitOf(detour adapter.Outbound, resolve func(tag string) (adapter.Outbound, bool)) endpointWaitKind {
	memo := make(map[string]endpointWaitKind)
	visiting := make(map[string]bool)
	var walk func(node adapter.Outbound, depth int) endpointWaitKind
	// anyMember 任一成员链判定，结果封顶 cap：balancer
	// 与暂无选中的 selector 封顶不确定档（成员含
	// masque 也不能把预热哨兵套到可能实际拨的普通
	// 成员头上）；fastest/failover 封顶确定档（拨号
	// 会落非选中成员，见 endpointWaitOf 头注释）。
	anyMember := func(node adapter.Outbound, selected adapter.Outbound, depth int, cap endpointWaitKind) endpointWaitKind {
		result := endpointWaitNone
		for _, dependency := range node.Dependencies() {
			if resolve == nil {
				break
			}
			next, ok := resolve(dependency)
			if !ok || next == nil {
				continue
			}
			if kind := walk(next, depth+1); kind > result {
				result = kind
			}
		}
		// Selected 本就是成员之一（成员全查不到时靠它
		// 兜底）；一并取最高档，防 Selected 不在
		// Dependencies 里时漏掉选中链的 masque。
		if selected != nil {
			if kind := walk(selected, depth+1); kind > result {
				result = kind
			}
		}
		if result > cap {
			result = cap
		}
		return result
	}
	walk = func(node adapter.Outbound, depth int) endpointWaitKind {
		if node == nil || depth > 64 {
			return endpointWaitNone
		}
		tag := node.Tag()
		if tag != "" {
			if kind, ok := memo[tag]; ok {
				return kind
			}
			if visiting[tag] {
				return endpointWaitNone
			}
			visiting[tag] = true
			defer delete(visiting, tag)
		}
		result := endpointWaitNone
		if node.Type() == constant.TypeMASQUEClient {
			result = endpointWaitDefinite
		} else if group, isGroup := node.(adapter.OutboundGroup); isGroup {
			selected := group.Selected("tcp")
			// Mode 由 lx 嫁接导出。balancer 逐连接
			// 选成员：Selected 定不下下一拨落谁，
			// 任一成员判定、封顶不确定。
			// fastest/failover 拨号会落非选中成员：
			// 任一成员判定、封顶确定（选中普通但
			// 组内有 MASQUE 也给满窗）。其余
			// （selector、未知模式）只跟 Selected，
			// 暂无选中才任一成员判定、封顶不确定。
			moder, hasMode := node.(interface{ Mode() string })
			mode := ""
			if node.Type() == constant.TypeURLTest && hasMode {
				mode = moder.Mode()
			}
			switch mode {
			case constant.URLTestModeBalancer:
				result = anyMember(node, selected, depth, endpointWaitUncertain)
			case constant.URLTestModeFastest, constant.URLTestModeFailover:
				result = anyMember(node, selected, depth, endpointWaitDefinite)
			default:
				if selected != nil {
					result = walk(selected, depth+1)
				} else {
					result = anyMember(node, nil, depth, endpointWaitUncertain)
				}
			}
		} else {
			for _, dependency := range node.Dependencies() {
				if resolve == nil {
					break
				}
				next, ok := resolve(dependency)
				if !ok || next == nil {
					continue
				}
				if kind := walk(next, depth+1); kind > result {
					result = kind
				}
			}
		}
		if tag != "" {
			memo[tag] = result
		}
		return result
	}
	return walk(detour, 0)
}

// probeHostPort 从探针链接取预热拨号目标 host:port；
// 链接为空/坏时退回默认探针。端口缺省按 scheme。
func probeHostPort(link string) string {
	if link == "" {
		link = defaultFallbackURL
	}
	linkURL, err := url.Parse(link)
	if err != nil || linkURL.Hostname() == "" {
		linkURL, _ = url.Parse(defaultFallbackURL)
	}
	port := linkURL.Port()
	if port == "" {
		if linkURL.Scheme == "http" {
			port = "80"
		} else {
			port = "443"
		}
	}
	return net.JoinHostPort(linkURL.Hostname(), port)
}

// prewarmEndpoint 经默认出站拨一次探针 host:port 把
// endpoint 隧道建起来，等就绪与探针计时拆开。独立
// ctx 给满 window（UrlTest 确定档 15 秒、不确定档
// 缩短；DownloadTest 取剩余预算与档位窗的较小者）：
// on_demand 时核心 WaitReady 在窗内等隧道；无
// on_demand（自定义配置）立刻报 not-ready，短间隔
// 退避重试到窗满。窗满仍未就绪返回
// errEndpointNotReady 哨兵；其它拨号错误（认证
// 失败、目标拒绝等）原样返回。两类失败都不在此
// 定性，调用方一律降级走正常探针/下载再定性
// （见 urlTestWithFallback）。成功即关连接——隧道
// 本身保持就绪，探针随后走已建好的隧道。
func prewarmEndpoint(outbound adapter.Outbound, link string, window time.Duration, debugLog bool) error {
	if outbound == nil {
		return E.New("no default outbound")
	}
	target := probeHostPort(link)
	deadline := time.Now().Add(window)
	rounds := 0
	for {
		rounds++
		ctx, cancel := context.WithTimeout(context.Background(), time.Until(deadline))
		conn, err := outbound.DialContext(ctx, N.NetworkTCP, M.ParseSocksaddr(target))
		ctxErr := ctx.Err()
		cancel()
		if err == nil {
			_ = conn.Close()
			if debugLog {
				boxPlatformLogWriter.WriteMessage(sblog.LevelDebug, fmt.Sprintf("box.prewarmEndpoint ready target=%s rounds=%d", target, rounds))
			}
			return nil
		}
		if isEndpointNotReadyError(err) {
			if time.Now().Add(endpointReadyRetryInterval).After(deadline) {
				if debugLog {
					boxPlatformLogWriter.WriteMessage(sblog.LevelDebug, fmt.Sprintf("box.prewarmEndpoint not ready target=%s rounds=%d err=%v", target, rounds, err))
				}
				return fmt.Errorf("%w: tunnel did not become ready within %s", errEndpointNotReady, window)
			}
			time.Sleep(endpointReadyRetryInterval)
			continue
		}
		// 自己的等就绪 ctx 到期：哨兵。分不清是隧道
		// 慢、MASQUE 服务器黑洞，还是链内前置普通
		// 节点黑洞——拨号都只会挂满窗。确定档整链
		// 黑洞落未知不判死是取舍（见
		// urlTestWithFallback 头注释），不宣称能
		// 区分；链内更短的拨号超时先于窗满返回，
		// 原样返回走降级探针定性。
		if ctxErr == context.DeadlineExceeded {
			if debugLog {
				boxPlatformLogWriter.WriteMessage(sblog.LevelDebug, fmt.Sprintf("box.prewarmEndpoint wait timeout target=%s rounds=%d err=%v", target, rounds, err))
			}
			return fmt.Errorf("%w: tunnel did not become ready within %s", errEndpointNotReady, window)
		}
		if debugLog {
			boxPlatformLogWriter.WriteMessage(sblog.LevelDebug, fmt.Sprintf("box.prewarmEndpoint failed target=%s rounds=%d err=%v", target, rounds, err))
		}
		return err
	}
}

// probeWaitingEndpoint 发一轮探针；撞 not-ready（无
// on_demand 的自定义配置、或隧道中途掉线）时短间隔
// 退避重试，但只在 retryDeadline 前开新一轮，且每轮
// attemptTimeout 按 budgetDeadline 剩余收缩——整轮
// 总耗时封顶 timeout，不因重试叠加。其它错误不重试。
func probeWaitingEndpoint(probe func(link string, timeout int32) (int32, error), link string, timeout int32, retryDeadline time.Time, budgetDeadline time.Time, debugLog bool) (int32, error) {
	rounds := 0
	for {
		rounds++
		attemptTimeout := timeout
		if remaining := time.Until(budgetDeadline); remaining < time.Duration(timeout)*time.Millisecond {
			// 向上取整到毫秒：首轮 remaining 只差
			// 亚毫秒执行耗时，向下截断会把原始
			// timeout 平白少 1ms。
			attemptTimeout = int32((remaining + time.Millisecond - 1) / time.Millisecond)
		}
		if attemptTimeout <= 0 {
			return 0, fmt.Errorf("%w: probe budget exhausted", errEndpointNotReady)
		}
		latency, err := probe(link, attemptTimeout)
		if err == nil || !isEndpointNotReadyError(err) {
			if debugLog && rounds > 1 {
				boxPlatformLogWriter.WriteMessage(sblog.LevelDebug, fmt.Sprintf("box.probeWaitingEndpoint link=%s rounds=%d latency=%dms err=%v", link, rounds, latency, err))
			}
			return latency, err
		}
		if time.Now().Add(endpointReadyRetryInterval).After(retryDeadline) ||
			!time.Now().Before(budgetDeadline) {
			if debugLog {
				boxPlatformLogWriter.WriteMessage(sblog.LevelDebug, fmt.Sprintf("box.probeWaitingEndpoint not ready link=%s rounds=%d err=%v", link, rounds, err))
			}
			return latency, err
		}
		time.Sleep(endpointReadyRetryInterval)
	}
}

// prewarmSentinelAuthoritative 为真（确定档）时预热
// 哨兵在主备全败后定性落未知；不确定档为假，哨兵
// 不作数、主备普通失败照常判死。
func urlTestWithFallback(probe func(link string, timeout int32) (int32, error), prewarm func(link string) error, link string, timeout int32, prewarmSentinelAuthoritative bool, debugLog bool) (int32, error) {
	// 链含 masque-client 先预热等就绪（独立窗、不计
	// 延迟）；预热失败不短路，降级走正常主备探针：
	// 预热拨主探 host:80 失败（80 端口异常、目标
	// 拒绝、挂满窗哨兵）时备用 https 探针仍可救活，
	// 探针成功报实测延迟。失败原因先记下，主备全败
	// 再按档位定性（见函数尾）。
	var prewarmErr error
	if prewarm != nil {
		prewarmErr = prewarm(link)
		if prewarmErr != nil && debugLog {
			boxPlatformLogWriter.WriteMessage(sblog.LevelDebug, fmt.Sprintf("box.UrlTest prewarm failed, degrading to probes: %v", prewarmErr))
		}
	}
	// not-ready 退避窗 min(timeout,3s)；主探总预算
	// timeout、备用总预算 fallbackProbeTimeoutMs，
	// 每轮 attemptTimeout 按剩余收缩（见上）。
	retryWaitMs := timeout
	if retryWaitMs > endpointReadyWaitCapMs {
		retryWaitMs = endpointReadyWaitCapMs
	}
	now := time.Now()
	latency, err := probeWaitingEndpoint(probe, link, timeout,
		now.Add(time.Duration(retryWaitMs)*time.Millisecond),
		now.Add(time.Duration(timeout)*time.Millisecond), debugLog)
	if err == nil {
		return latency, nil
	}
	fallback := fallbackProbeLink(link)
	if debugLog {
		boxPlatformLogWriter.WriteMessage(sblog.LevelDebug, fmt.Sprintf("box.UrlTest primary failed: %v, trying fallback: %s", err, fallback))
	}
	fallbackNow := time.Now()
	fallbackLatency, fallbackErr := probeWaitingEndpoint(probe, fallback, fallbackProbeTimeoutMs,
		fallbackNow.Add(time.Duration(endpointReadyWaitCapMs)*time.Millisecond),
		fallbackNow.Add(time.Duration(fallbackProbeTimeoutMs)*time.Millisecond), debugLog)
	if fallbackErr != nil {
		// 主备任一未就绪：返回未就绪错误落未知，
		// 不被另一发的普通失败盖成判死。
		if isEndpointNotReadyError(err) {
			return 0, err
		}
		if isEndpointNotReadyError(fallbackErr) {
			return 0, fallbackErr
		}
		// 确定档预热哨兵 + 主备全败：整链黑洞落未知
		// 不判死（取舍，分不清黑洞在哪一环，见头
		// 注释）。不确定档哨兵不作数，落到主探
		// 普通错误判死。
		if prewarmSentinelAuthoritative &&
			isEndpointNotReadyError(prewarmErr) {
			return 0, prewarmErr
		}
		return 0, err
	}
	return fallbackLatency, nil
}

func UrlTest(i *BoxInstance, link string, timeout int32) (latency int32, err error) {
	defer device.DeferPanicToError("box.UrlTest", func(err_ error) { err = err_ })
	if i == nil {
		i = mainInstance.Load()
	}
	// 358: test-instance debug lines follow the trace gate, not
	// the global platform level (whose initial value is trace and
	// which test instances no longer overwrite).
	debugLog := i == nil || !i.isURLTest || i.traceEnabled
	if debugLog {
		boxPlatformLogWriter.WriteMessage(sblog.LevelDebug, fmt.Sprintf("box.UrlTest link=%s timeout=%dms instance=%v", link, timeout, i != nil))
	}

	if i == nil {
		// 无实例不再静默直连测速：直连会暴露真实 IP。调用方必须传一个
		// 已建好的 box（BaseService 与 TestInstance 都保证这一点）。
		return 0, errors.New("box not running")
	}
	// 批量（TestInstance，5s）与单点（BaseService，3s）共用此路，
	// 主探失败自动备用重试，探针总耗时封顶主预算+4s；拨号
	// 可能落 masque-client 链时探针前另加预热等就绪窗
	// （确定档 15 秒、不确定档缩短，不计延迟，见
	// urlTestWithFallback）。档位判定见 endpointWaitOf：
	// selector 未选中的 MASQUE 不触发，fastest/failover
	// 任一成员含 MASQUE 即确定档，balancer 不确定档。
	waitKind := endpointWaitOf(i.Outbound().Default(), i.Outbound().Outbound)
	endpointWait := waitKind != endpointWaitNone
	if debugLog {
		boxPlatformLogWriter.WriteMessage(sblog.LevelDebug, fmt.Sprintf("box.UrlTest endpointWait=%s", waitKind))
	}
	var prewarm func(link string) error
	if endpointWait {
		windowMs := prewarmWindowMs(waitKind, timeout)
		prewarm = func(probeLink string) error {
			return prewarmEndpoint(i.Outbound().Default(), probeLink,
				time.Duration(windowMs)*time.Millisecond, debugLog)
		}
	}
	latency, err = urlTestWithFallback(func(probeLink string, probeTimeout int32) (int32, error) {
		return urlTest(i, probeLink, probeTimeout, endpointWait)
	}, prewarm, link, timeout, waitKind == endpointWaitDefinite, debugLog)
	if debugLog {
		boxPlatformLogWriter.WriteMessage(sblog.LevelDebug, fmt.Sprintf("box.UrlTest result latency=%dms err=%v", latency, err))
	}
	return
}

// UrlTestFull 对齐官方 sing-box 与 Throne 真实 TTFB 测速标准（与 UrlTest 保持一致的单次请求 TTFB 算法）。
func UrlTestFull(i *BoxInstance, link string, timeout int32) (latency int32, err error) {
	return UrlTest(i, link, timeout)
}

// urlTest 对齐 Throne 及业界基准（两阶段 Keep-Alive 预热探测）：
// 阶段一（预热）：通过 outbound 建立代理隧道并完成目标端 HTTP 握手，将保活长连接推入连接池；
// 两个阶段均为 GET 请求（无 HEAD 探测）：第一次 GET 预热建连，第二次 GET 复用
// 连接池中已就绪的长连接发送探测，测得纯 1-RTT 网络往返时延（~150-250ms），
// 彻底消除冷启动握手与 TLS 重建带来的额外虚高延迟，且严格保持真实低延迟水平不退化。
// endpointWait（链含 masque-client）时阶段二失败不回退
// 阶段一耗时：阶段一可能含隧道重建等待，回退会把建
// 隧道时间报成延迟；报错让备用探针接手。
func urlTest(instance *BoxInstance, link string, timeout int32, endpointWait bool) (int32, error) {
	outbound := instance.Outbound().Default()
	if outbound == nil {
		return 0, E.New("no default outbound")
	}

	if link == "" {
		link = defaultFallbackURL
	}
	linkURL, err := url.Parse(link)
	if err != nil {
		return 0, E.Cause(err, "parse test link")
	}
	hostname := linkURL.Hostname()

	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeout)*time.Millisecond)
	defer cancel()

	transport := &http.Transport{
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			return outbound.DialContext(ctx, network, M.ParseSocksaddr(addr))
		},
		TLSClientConfig: &tls.Config{
			ServerName: hostname,
			NextProtos: []string{"h2", "http/1.1"},
		},
		ForceAttemptHTTP2: true,
		DisableKeepAlives: false,
		MaxIdleConns:      5,
		IdleConnTimeout:   10 * time.Second,
	}
	_ = http2.ConfigureTransport(transport)
	defer transport.CloseIdleConnections()

	client := &http.Client{
		Transport: transport,
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}

	req1, err := http.NewRequestWithContext(ctx, http.MethodGet, link, nil)
	if err != nil {
		return 0, err
	}
	req1.Header.Set("User-Agent", browserUserAgent)

	start1 := time.Now()
	resp1, err := client.Do(req1)
	if err == nil {
		_, _ = io.CopyN(io.Discard, resp1.Body, 8192)
		_ = resp1.Body.Close()
		if resp1.StatusCode >= 500 {
			err = fmt.Errorf("HTTP error %d", resp1.StatusCode)
		}
	}

	if err != nil {
		return 0, err
	}
	pass1 := time.Since(start1)

	// 阶段二：复用保活连接，测得纯 1-RTT 真实低延迟
	req2, err2 := http.NewRequestWithContext(ctx, http.MethodGet, link, nil)
	if err2 == nil {
		req2.Header.Set("User-Agent", browserUserAgent)
		start2 := time.Now()
		resp2, err2Do := client.Do(req2)
		if err2Do == nil {
			_, _ = io.CopyN(io.Discard, resp2.Body, 8192)
			_ = resp2.Body.Close()
			if resp2.StatusCode < 500 {
				latency := int32(time.Since(start2).Milliseconds())
				if latency <= 0 {
					latency = 1
				}
				return latency, nil
			}
			err2 = fmt.Errorf("HTTP error %d", resp2.StatusCode)
		} else {
			err2 = err2Do
		}
	}
	if endpointWait {
		// 不回退阶段一（见函数头注释）；阶段二错误
		// 原样返回，备用探针再试一发。
		if err2 != nil {
			return 0, err2
		}
		return 0, E.New("url test second pass failed")
	}

	// 备选回退：若远端不支持 Keep-Alive，则使用第一阶段耗时
	latency := int32(pass1.Milliseconds())
	if latency <= 0 {
		latency = 1
	}
	return latency, nil
}

// routeMatchResult 是 RouteMatch 的 JSON 返回体（gomobile 只导出基础类型，
// 故用 JSON 字符串；Kotlin 侧按字段解析）。
type routeMatchResult struct {
	Rule       string `json:"rule"`        // 命中规则的描述（rule.String()），未命中任何规则时为空
	RuleIndex  int    `json:"rule_index"`  // 命中规则在路由表中的下标，未命中时为 -1
	Action     string `json:"action"`      // route | bypass | reject | hijack-dns | final
	Outbound   string `json:"outbound"`    // 动作指向的出口 tag（已解到真实节点；reject/hijack-dns 为空）
	ResolvedIP string `json:"resolved_ip"` // 域名输入解析到的 IP（优先 IPv4）；IP 输入时回显该 IP
}

// RouteMatch 离线查询一条目标（域名或 IP + 端口）会命中哪条路由规则。
// 做法是对照 route.Router.matchRule 的终态选择逻辑复刻匹配循环：按顺序取第一条
// 动作是终态（route / bypass 带出口 / reject / hijack-dns）的规则；sniff 与
// resolve 是非终态动作，直接跳过（sniff 无报文可嗅，resolve 由本函数在匹配前
// 代做，见下）。
//
// 为什么不用 Router.PreMatch（调研报告的原方案，逐条核对后推翻）：
//   - PreMatchResult 里根本没有规则字段，规则描述只出现在 debug 日志里，
//     调 PreMatch 拿不到“命中了哪条规则”；
//   - Rift 规则表以无条件的 sniff 规则开头，PreMatch 在 TCP 且无首包时遇到
//     sniff 动作直接返回 PreMatchContinue，不再往下匹配；
//   - preMatchFlow 对未解析的域名目的地址同样直接返回 Continue。
//     所以 PreMatch 是给 TUN 真实流量用的，离线查询必须自己走 Rules() 循环。
//
// 域名输入先解析再匹配（对应配置里无条件生成的 resolve 规则：geoip/ip_cidr
// 类规则是纯 IP 匹配，域名不先解析成 IP 就永远判不上）。Box 没有 DNS()
// 出口，解析走默认出站：经出站向 8.8.8.8:53（失败换 1.1.1.1）发 TCP DNS
// 查询，拿到的是经隧道出口看到的 IP，与真实流量的 resolve 语义一致。
// 解析失败直接报错——与真实流量一致（resolve 失败时连接直接失败，不走 final）。
//
// 局限（已核实，改不了）：
//   - rule_set 类规则的描述只到 tag 一级（RuleSetItem.String() 只返回
//     rule_set=<tag>），内层具体命中哪一行取不到——RuleSet.Match 只返回 bool；
//   - 查询没有来源（无源 IP/入站/进程信息），带 source/inbound/package_name
//     条件的规则不会命中；协议由端口映射（constant.PortProtocols，53=dns、
//     443=quic、3478=stun、123=ntp），无报文可嗅。
//   - 服务没连时跑不了（与 urlTest 一致，须传已建好的 box）。
func RouteMatch(i *BoxInstance, target string, port int32) (result string, err error) {
	defer device.DeferPanicToError("box.RouteMatch", func(err_ error) { err = err_ })
	if i == nil {
		i = mainInstance.Load()
	}
	if i == nil || i.Box == nil {
		return "", errors.New("box not running")
	}
	if port <= 0 {
		port = 443
	}
	if port > 65535 {
		return "", E.New("invalid port: ", port)
	}
	target = strings.TrimSpace(target)
	if target == "" {
		return "", errors.New("empty target")
	}

	var isIP bool
	var ipAddr netip.Addr
	var domain string
	var addresses []netip.Addr
	if parsed, parseErr := netip.ParseAddr(target); parseErr == nil {
		isIP = true
		ipAddr = parsed
		addresses = []netip.Addr{ipAddr}
	} else {
		domain = strings.TrimSuffix(target, ".")
		if domain == "" || strings.ContainsAny(domain, " /") || strings.Contains(domain, "..") {
			return "", E.New("invalid target: ", target)
		}
		outbound := i.Outbound().Default()
		if outbound == nil {
			return "", E.New("no default outbound")
		}
		resolveCtx, resolveCancel := context.WithTimeout(context.Background(), 8*time.Second)
		defer resolveCancel()
		resolved, resolveErr := resolveDomainViaOutbound(resolveCtx, outbound, domain)
		if resolveErr != nil {
			return "", E.Cause(resolveErr, "resolve ", domain)
		}
		addresses = resolved
	}

	// 首选 IPv4 作为展示与 IPVersion 依据（与 fake-ip 段同为 IPv4 的惯例一致）。
	primary := addresses[0]
	for _, addr := range addresses {
		if addr.Is4() {
			primary = addr
			break
		}
	}

	metadata := adapter.InboundContext{
		Network:              N.NetworkTCP,
		Protocol:             constant.PortProtocols[uint16(port)],
		DestinationAddresses: addresses,
	}
	if primary.Is4() {
		metadata.IPVersion = 4
	} else if primary.Is6() {
		metadata.IPVersion = 6
	}
	if isIP {
		metadata.Destination = M.Socksaddr{Addr: ipAddr, Port: uint16(port)}
	} else {
		metadata.Destination = M.Socksaddr{Fqdn: domain, Port: uint16(port)}
		metadata.Domain = domain
	}

	matched := routeMatchResult{RuleIndex: -1, ResolvedIP: primary.String()}
	for index, currentRule := range i.Router().Rules() {
		metadata.ResetRuleCache()
		if !currentRule.Match(&metadata) {
			continue
		}
		switch action := currentRule.Action().(type) {
		case *R.RuleActionSniff:
			// 无报文可嗅；协议已按端口预填，跳过。
			continue
		case *R.RuleActionResolve:
			// 域名已在匹配前解析过，等价于执行了这条 resolve。
			continue
		case *R.RuleActionRouteOptions:
			applyRouteMatchOverride(&metadata, action)
			continue
		case *R.RuleActionRoute:
			applyRouteMatchOverride(&metadata, &action.RuleActionRouteOptions)
			matched.Rule = currentRule.String()
			matched.RuleIndex = index
			matched.Action = action.Type()
			matched.Outbound = routeMatchOutboundTag(i, action.Outbound)
			return marshalRouteMatchResult(matched)
		case *R.RuleActionBypass:
			if action.Outbound == "" {
				// 与 matchRule 一致：无出口的 bypass 不选中，继续往下找。
				continue
			}
			applyRouteMatchOverride(&metadata, &action.RuleActionRouteOptions)
			matched.Rule = currentRule.String()
			matched.RuleIndex = index
			matched.Action = action.Type()
			matched.Outbound = routeMatchOutboundTag(i, action.Outbound)
			return marshalRouteMatchResult(matched)
		case *R.RuleActionReject:
			matched.Rule = currentRule.String()
			matched.RuleIndex = index
			matched.Action = action.Type()
			return marshalRouteMatchResult(matched)
		case *R.RuleActionHijackDNS:
			matched.Rule = currentRule.String()
			matched.RuleIndex = index
			matched.Action = action.Type()
			return marshalRouteMatchResult(matched)
		default:
			// evaluate 等非终态动作：继续往下找。
			continue
		}
	}
	// 未命中任何规则：走 final（未显式设 final 时即默认出站）。
	matched.Action = "final"
	matched.Outbound = routeMatchOutboundTag(i, "")
	return marshalRouteMatchResult(matched)
}

func marshalRouteMatchResult(result routeMatchResult) (string, error) {
	out, err := json.Marshal(result)
	if err != nil {
		return "", err
	}
	return string(out), nil
}

// resolveDomainViaOutbound 经默认出站向公共解析器发 TCP DNS 查询。
// 强制 TCP：UDP 经出站不稳定；解析结果只用于规则匹配，不走系统 DNS、不泄漏。
func resolveDomainViaOutbound(ctx context.Context, outbound adapter.Outbound, domain string) ([]netip.Addr, error) {
	var lastErr error
	for _, server := range []string{"8.8.8.8:53", "1.1.1.1:53"} {
		resolver := &net.Resolver{
			PreferGo: true,
			Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
				return outbound.DialContext(ctx, "tcp", M.ParseSocksaddr(server))
			},
		}
		addresses, err := resolver.LookupNetIP(ctx, "ip", domain)
		if err == nil && len(addresses) > 0 {
			return addresses, nil
		}
		if err != nil {
			lastErr = err
		} else {
			lastErr = E.New("no address for ", domain)
		}
	}
	return nil, lastErr
}

// applyRouteMatchOverride 是 sing-box route.applyRouteOptionsOverride
// （route/route.go:444）中影响后续规则匹配的部分（改写目的地址/端口）。
// UDPTimeout 只影响 UDP 超时，与 TCP 查询无关，不搬。
func applyRouteMatchOverride(metadata *adapter.InboundContext, routeOptions *R.RuleActionRouteOptions) {
	if routeOptions.OverrideAddress.IsValid() {
		metadata.Destination = M.Socksaddr{
			Addr: routeOptions.OverrideAddress.Addr,
			Port: metadata.Destination.Port,
			Fqdn: routeOptions.OverrideAddress.Fqdn,
		}
		// 与 matchRule 一致：改写地址后旧解析结果作废；新地址是 IP 则直接可用。
		metadata.DestinationAddresses = nil
		if routeOptions.OverrideAddress.Addr.IsValid() {
			metadata.DestinationAddresses = []netip.Addr{routeOptions.OverrideAddress.Addr}
		}
	}
	if routeOptions.OverridePort > 0 {
		metadata.Destination = M.Socksaddr{
			Addr: metadata.Destination.Addr,
			Port: routeOptions.OverridePort,
			Fqdn: metadata.Destination.Fqdn,
		}
	}
}

// routeMatchOutboundTag 把动作指向的出口 tag 解到真实节点 tag
// （selector 这类分组出站要按当前选中解一层，与 GetActiveOutboundTag 同路）。
// tag 为空即默认出站；查不到的 tag 原样返回，不报错。
func routeMatchOutboundTag(instance *BoxInstance, tag string) string {
	var detour adapter.Outbound
	if tag == "" {
		detour = instance.Outbound().Default()
	} else {
		var ok bool
		detour, ok = instance.Outbound().Outbound(tag)
		if !ok {
			return tag
		}
	}
	if detour == nil {
		return tag
	}
	if real := resolveRealTag(detour, "tcp"); real != "" {
		return real
	}
	return tag
}

type downloadTestResult struct {
	Bytes   int64   `json:"bytes"`   // 实际下载字节数
	Ms      int64   `json:"ms"`      // 耗时毫秒
	Mbps    float64 `json:"mbps"`    // 速度 Mbit/s（保留两位小数）
	Timeout bool    `json:"timeout"` // 是否撞上 maxSeconds 上限（此时 bytes/ms 仍是有效下限值）
}

const defaultDownloadTestURL = "https://speed.cloudflare.com/__down?bytes=5000000"

// DownloadTest 经默认出站对 link 做一次限量下载测速：GET 后最多读 maxBytes
// 字节、最多等 maxSeconds 秒，返回 JSON（bytes/ms/mbps/timeout）。
// 写法照 urlTest：同一条 Outbound().Default() 直拨 + http.Transport + h2。
// maxBytes<=0 默认 5MB，maxSeconds<=0 默认 30 秒（与工具页测速同值）；
// link 为空默认 Cloudflare 测速地址；HTTP 状态 >=400 按失败算（量错误页没有意义）。
func DownloadTest(i *BoxInstance, link string, maxBytes int64, maxSeconds int32) (result string, err error) {
	defer device.DeferPanicToError("box.DownloadTest", func(err_ error) { err = err_ })
	if i == nil {
		i = mainInstance.Load()
	}
	if i == nil || i.Box == nil {
		return "", errors.New("box not running")
	}
	outbound := i.Outbound().Default()
	if outbound == nil {
		return "", E.New("no default outbound")
	}
	if link == "" {
		link = defaultDownloadTestURL
	}
	linkURL, err := url.Parse(link)
	if err != nil {
		return "", E.Cause(err, "parse test link")
	}
	hostname := linkURL.Hostname()
	if maxBytes <= 0 {
		maxBytes = 5000000
	}
	if maxSeconds <= 0 {
		maxSeconds = 30
	}

	deadline := time.Now().Add(time.Duration(maxSeconds) * time.Second)
	ctx, cancel := context.WithDeadline(context.Background(), deadline)
	defer cancel()
	debugLog := !i.isURLTest || i.traceEnabled
	waitKind := endpointWaitOf(outbound, i.Outbound().Outbound)
	if debugLog {
		boxPlatformLogWriter.WriteMessage(sblog.LevelDebug, fmt.Sprintf("box.DownloadTest link=%s maxSeconds=%d endpointWait=%s", link, maxSeconds, waitKind))
	}
	// 拨号可能落 masque-client 链时先预热等就绪再
	// 起表，速度不含建隧道时间（同 UrlTest 预热
	// 口径，档位见 endpointWaitOf）；预热窗取剩余
	// 预算与档位窗（确定档 15 秒、不确定档 3 秒）
	// 较小者。预热后（成功或降级）剩余不足 2 秒
	// 一律报未就绪哨兵落未知，不拿残余时间测出
	// 假速度、也不凭残余窗判死。预热失败不短路，
	// 降级直接下载再定性（同 UrlTest H3 口径）：
	// 确定档预热哨兵在下载普通失败后定性落未知，
	// 不确定档哨兵不作数；降级时下载拨号可能在
	// Do 里等隧道建好，计时改从响应头到达起算
	// （见下），mbps 只含 body 传输、不含等隧道。
	var prewarmErr error
	if waitKind != endpointWaitNone {
		windowCap := endpointWaitWindowMs * time.Millisecond
		if waitKind == endpointWaitUncertain {
			windowCap = endpointReadyWaitCapMs * time.Millisecond
		}
		window := time.Until(deadline)
		if window > windowCap {
			window = windowCap
		}
		prewarmErr = prewarmEndpoint(outbound, link, window, debugLog)
		if prewarmErr != nil && debugLog {
			boxPlatformLogWriter.WriteMessage(sblog.LevelDebug, fmt.Sprintf("box.DownloadTest prewarm failed, degrading to download: %v", prewarmErr))
		}
		if time.Until(deadline) < 2*time.Second {
			if waitKind == endpointWaitDefinite &&
				isEndpointNotReadyError(prewarmErr) {
				return "", prewarmErr
			}
			return "", fmt.Errorf("%w: less than 2s left after prewarm", errEndpointNotReady)
		}
	}

	transport := &http.Transport{
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			return outbound.DialContext(ctx, network, M.ParseSocksaddr(addr))
		},
		TLSClientConfig: &tls.Config{
			ServerName: hostname,
			NextProtos: []string{"h2", "http/1.1"},
		},
		ForceAttemptHTTP2: true,
		DisableKeepAlives: false,
		MaxIdleConns:      5,
		IdleConnTimeout:   10 * time.Second,
	}
	_ = http2.ConfigureTransport(transport)
	defer transport.CloseIdleConnections()

	client := &http.Client{
		Transport: transport,
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}

	// 无 on_demand 的自定义配置（或隧道中途掉线）撞
	// not-ready 立刻失败：退避重试到 ctx 封顶，start
	// 随每轮重置，速度不含等就绪；重试后剩余不足
	// 2 秒报未就绪哨兵，不测假速度。预热降级
	// （prewarmErr != nil）时成功那轮的 Do 可能在
	// 拨号里等隧道建好（on_demand），start 改在
	// 响应头到达后起算，mbps 不含等隧道时间；
	// 预热成功/无预热时维持发请求起算。
	var resp *http.Response
	var start time.Time
	rounds := 0
	for {
		rounds++
		req, reqErr := http.NewRequestWithContext(ctx, http.MethodGet, link, nil)
		if reqErr != nil {
			return "", reqErr
		}
		req.Header.Set("User-Agent", browserUserAgent)
		start = time.Now()
		resp, err = client.Do(req)
		if err == nil {
			if prewarmErr != nil {
				// 预热降级：本轮 Do 可能含等隧道
				// 建好，计时从响应头到达起算。
				start = time.Now()
			}
			break
		}
		if !isEndpointNotReadyError(err) || ctx.Err() != nil {
			if waitKind == endpointWaitDefinite &&
				isEndpointNotReadyError(prewarmErr) &&
				!isEndpointNotReadyError(err) {
				return "", prewarmErr
			}
			return "", err
		}
		if debugLog {
			boxPlatformLogWriter.WriteMessage(sblog.LevelDebug, fmt.Sprintf("box.DownloadTest not ready round=%d err=%v", rounds, err))
		}
		select {
		case <-ctx.Done():
			return "", fmt.Errorf("%w: tunnel did not become ready within %ds", errEndpointNotReady, maxSeconds)
		case <-time.After(endpointReadyRetryInterval):
		}
		if time.Until(deadline) < 2*time.Second {
			return "", fmt.Errorf("%w: less than 2s left after waiting for tunnel", errEndpointNotReady)
		}
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 400 {
		return "", fmt.Errorf("HTTP error %d", resp.StatusCode)
	}
	n, copyErr := io.CopyN(io.Discard, resp.Body, maxBytes)
	elapsed := time.Since(start)
	timedOut := false
	if copyErr != nil && copyErr != io.EOF {
		if errors.Is(copyErr, context.DeadlineExceeded) {
			timedOut = true
		} else {
			return "", copyErr
		}
	}
	ms := elapsed.Milliseconds()
	if ms <= 0 {
		ms = 1
	}
	mbps := math.Round(float64(n)*8/(float64(ms)/1000)/1000000*100) / 100
	out, err := json.Marshal(downloadTestResult{Bytes: n, Ms: ms, Mbps: mbps, Timeout: timedOut})
	if err != nil {
		return "", err
	}
	return string(out), nil
}

var protectCloser io.Closer
var protectCloserMu sync.Mutex

func goServeProtect(start bool) {
	protectCloserMu.Lock()
	defer protectCloserMu.Unlock()
	if protectCloser != nil {
		protectCloser.Close()
		protectCloser = nil
	}
	if start {
		protectCloser = serveProtect(GetProtectSocketPath(), func(fd int) {
			intfBox.AutoDetectInterfaceControl(int32(fd))
		})
	}
}

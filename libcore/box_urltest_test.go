package libcore

import (
	"context"
	"errors"
	"io"
	"net"
	"strings"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/constant"
	M "github.com/sagernet/sing/common/metadata"
)

// 248：主探（明文 cp.cloudflare）失败后换备用 https 地址重试，
// 备用成功报实测延迟；主探成功不触发备用；双失败保留主探错误。
func TestUrlTestWithFallback(t *testing.T) {
	primaryErr := errors.New("Get \"http://cp.cloudflare.com/\": context deadline exceeded")

	t.Run("primary success skips fallback", func(t *testing.T) {
		calls := 0
		latency, err := urlTestWithFallback(func(link string, timeout int32) (int32, error) {
			calls++
			if link != "http://cp.cloudflare.com/" || timeout != 5000 {
				t.Fatalf("unexpected probe %s %d", link, timeout)
			}
			return 68, nil
		}, nil, "http://cp.cloudflare.com/", 5000, false, false)
		if err != nil || latency != 68 || calls != 1 {
			t.Fatalf("latency=%d err=%v calls=%d", latency, err, calls)
		}
	})

	t.Run("fallback success reports measured latency", func(t *testing.T) {
		var links []string
		var timeouts []int32
		latency, err := urlTestWithFallback(func(link string, timeout int32) (int32, error) {
			links = append(links, link)
			timeouts = append(timeouts, timeout)
			if len(links) == 1 {
				return 0, primaryErr
			}
			return 87, nil
		}, nil, "http://cp.cloudflare.com/", 5000, false, false)
		if err != nil || latency != 87 {
			t.Fatalf("latency=%d err=%v", latency, err)
		}
		if len(links) != 2 || links[1] != defaultFallbackURL {
			t.Fatalf("links=%v", links)
		}
		if timeouts[0] != 5000 || timeouts[1] != fallbackProbeTimeoutMs {
			t.Fatalf("timeouts=%v", timeouts)
		}
	})

	t.Run("both fail keeps primary error", func(t *testing.T) {
		latency, err := urlTestWithFallback(func(link string, timeout int32) (int32, error) {
			if link == defaultFallbackURL {
				return 0, errors.New("fallback also failed")
			}
			return 0, primaryErr
		}, nil, "http://cp.cloudflare.com/", 5000, false, false)
		if latency != 0 || !errors.Is(err, primaryErr) {
			t.Fatalf("latency=%d err=%v", latency, err)
		}
	})

	t.Run("either not-ready wins over ordinary failure", func(t *testing.T) {
		oldInterval := endpointReadyRetryInterval
		endpointReadyRetryInterval = time.Millisecond
		defer func() { endpointReadyRetryInterval = oldInterval }()
		notReady := errors.New(`Get "http://cp.cloudflare.com/": endpoint is not ready yet`)
		// 主探未就绪、备用普通失败：返回未就绪落未知。
		_, err := urlTestWithFallback(func(link string, timeout int32) (int32, error) {
			if link == defaultFallbackURL {
				return 0, errors.New("fallback also failed")
			}
			return 0, notReady
		}, nil, "http://cp.cloudflare.com/", 100, false, false)
		if !errors.Is(err, notReady) {
			t.Fatalf("err=%v", err)
		}
		// 主探普通失败、备用未就绪：同样返回未就绪。
		_, err = urlTestWithFallback(func(link string, timeout int32) (int32, error) {
			if link == defaultFallbackURL {
				return 0, notReady
			}
			return 0, primaryErr
		}, nil, "http://cp.cloudflare.com/", 100, false, false)
		if !errors.Is(err, notReady) {
			t.Fatalf("err=%v", err)
		}
	})

	t.Run("gstatic primary falls back to cloudflare", func(t *testing.T) {
		if got := fallbackProbeLink(defaultFallbackURL); got != cloudflareProbeURL {
			t.Fatalf("fallback=%s", got)
		}
		if got := fallbackProbeLink(""); got != defaultFallbackURL {
			t.Fatalf("fallback=%s", got)
		}
	})
}

// 369 Issue #1：endpoint 未就绪时退避重试同一探针，
// 就绪后报实测延迟；其它错误不重试；一直未就绪到
// 重试窗满返回原错误，不无限等。每轮 attemptTimeout
// 按总预算剩余收缩，整轮封顶 timeout。
func TestProbeWaitingEndpoint(t *testing.T) {
	oldInterval := endpointReadyRetryInterval
	endpointReadyRetryInterval = time.Millisecond
	defer func() { endpointReadyRetryInterval = oldInterval }()

	notReady := errors.New(`Get "http://cp.cloudflare.com/": endpoint is not ready yet`)

	t.Run("retries until endpoint ready", func(t *testing.T) {
		calls := 0
		now := time.Now()
		latency, err := probeWaitingEndpoint(
			func(link string, timeout int32) (int32, error) {
				calls++
				if calls < 3 {
					return 0, notReady
				}
				return 174, nil
			}, "http://cp.cloudflare.com/", 5000,
			now.Add(3*time.Second), now.Add(5*time.Second), false)
		if err != nil || latency != 174 || calls != 3 {
			t.Fatalf("latency=%d err=%v calls=%d", latency, err, calls)
		}
	})

	t.Run("other errors do not retry", func(t *testing.T) {
		calls := 0
		now := time.Now()
		_, err := probeWaitingEndpoint(
			func(link string, timeout int32) (int32, error) {
				calls++
				return 0, errors.New("context deadline exceeded")
			}, "http://cp.cloudflare.com/", 5000,
			now.Add(3*time.Second), now.Add(5*time.Second), false)
		if err == nil || calls != 1 {
			t.Fatalf("err=%v calls=%d", err, calls)
		}
	})

	t.Run("gives up at retry cap", func(t *testing.T) {
		calls := 0
		now := time.Now()
		_, err := probeWaitingEndpoint(
			func(link string, timeout int32) (int32, error) {
				calls++
				return 0, notReady
			}, "http://cp.cloudflare.com/", 50,
			now.Add(50*time.Millisecond), now.Add(50*time.Millisecond), false)
		if !errors.Is(err, notReady) {
			t.Fatalf("err=%v", err)
		}
		// 50ms 预算、1ms 间隔：重试数十次量级，
		// 不无限循环（窗放宽防 CI 调度抖动误杀）。
		if calls < 2 || calls > 100 {
			t.Fatalf("calls=%d", calls)
		}
	})

	t.Run("attempt timeout shrinks with remaining budget", func(t *testing.T) {
		var timeouts []int32
		now := time.Now()
		_, err := probeWaitingEndpoint(
			func(link string, timeout int32) (int32, error) {
				timeouts = append(timeouts, timeout)
				// 每轮耗 30ms 再报未就绪，下一轮预算变小。
				time.Sleep(30 * time.Millisecond)
				return 0, notReady
			}, "http://cp.cloudflare.com/", 100,
			now.Add(90*time.Millisecond), now.Add(100*time.Millisecond), false)
		if !errors.Is(err, notReady) {
			t.Fatalf("err=%v timeouts=%v", err, timeouts)
		}
		if len(timeouts) < 2 || timeouts[0] > 100 {
			t.Fatalf("timeouts=%v", timeouts)
		}
		for i := 1; i < len(timeouts); i++ {
			if timeouts[i] >= timeouts[i-1] {
				t.Fatalf("timeouts not shrinking: %v", timeouts)
			}
		}
	})
}

// 预热与探针拆开：预热成功后探针只给原始 timeout
// （不再延长 ctx 等隧道）。预热失败不短路，降级
// 主备探针：80 端口异常（预热普通失败或挂满窗
// 哨兵）时备用 https 能救活；主备全败才定性——
// 确定档哨兵落未知，不确定档哨兵不作数照常判死。
func TestUrlTestPrewarm(t *testing.T) {
	primaryErr := errors.New("Get \"http://cp.cloudflare.com/\": context deadline exceeded")

	t.Run("probe gets original timeout after prewarm", func(t *testing.T) {
		prewarmed := false
		var timeouts []int32
		latency, err := urlTestWithFallback(
			func(link string, timeout int32) (int32, error) {
				timeouts = append(timeouts, timeout)
				return 215, nil
			},
			func(link string) error {
				prewarmed = true
				return nil
			},
			"http://cp.cloudflare.com/", 3000, true, false)
		if err != nil || latency != 215 || !prewarmed {
			t.Fatalf("latency=%d err=%v prewarmed=%v", latency, err, prewarmed)
		}
		if len(timeouts) != 1 || timeouts[0] != 3000 {
			t.Fatalf("timeouts=%v", timeouts)
		}
	})

	t.Run("prewarm ordinary failure fallback rescues", func(t *testing.T) {
		// 预热拨主探 host:80 被拒、主探同样失败，
		// 备用 https 成功救活（80 端口异常节点）。
		var links []string
		latency, err := urlTestWithFallback(
			func(link string, timeout int32) (int32, error) {
				links = append(links, link)
				if link == defaultFallbackURL {
					return 190, nil
				}
				return 0, primaryErr
			},
			func(link string) error {
				return errors.New("dial tcp cp.cloudflare.com:80: connection refused")
			},
			"http://cp.cloudflare.com/", 3000, true, false)
		if err != nil || latency != 190 || len(links) != 2 {
			t.Fatalf("latency=%d err=%v links=%v", latency, err, links)
		}
	})

	t.Run("prewarm sentinel fallback rescues", func(t *testing.T) {
		// 预热拨 80 挂满窗哨兵，备用 https 仍救活，
		// 不被哨兵短路成未知。
		latency, err := urlTestWithFallback(
			func(link string, timeout int32) (int32, error) {
				if link == defaultFallbackURL {
					return 205, nil
				}
				return 0, primaryErr
			},
			func(link string) error {
				return errEndpointNotReady
			},
			"http://cp.cloudflare.com/", 3000, true, false)
		if err != nil || latency != 205 {
			t.Fatalf("latency=%d err=%v", latency, err)
		}
	})

	t.Run("definite sentinel all probes fail is unknown", func(t *testing.T) {
		probeCalls := 0
		_, err := urlTestWithFallback(
			func(link string, timeout int32) (int32, error) {
				probeCalls++
				return 0, primaryErr
			},
			func(link string) error {
				return errEndpointNotReady
			},
			"http://cp.cloudflare.com/", 3000, true, false)
		if !isEndpointNotReadyError(err) || probeCalls != 2 {
			t.Fatalf("err=%v probeCalls=%d", err, probeCalls)
		}
		if !strings.Contains(err.Error(), "endpoint is not ready yet") {
			t.Fatalf("err=%v", err)
		}
	})

	t.Run("uncertain sentinel all probes fail is dead", func(t *testing.T) {
		// 不确定档预热可能拨的是普通成员，哨兵不
		// 套普通成员：主备普通失败返回主探错误判死。
		_, err := urlTestWithFallback(
			func(link string, timeout int32) (int32, error) {
				return 0, primaryErr
			},
			func(link string) error {
				return errEndpointNotReady
			},
			"http://cp.cloudflare.com/", 3000, false, false)
		if !errors.Is(err, primaryErr) {
			t.Fatalf("err=%v", err)
		}
	})

	t.Run("prewarm ordinary failure all probes fail is dead", func(t *testing.T) {
		_, err := urlTestWithFallback(
			func(link string, timeout int32) (int32, error) {
				return 0, primaryErr
			},
			func(link string) error {
				return errors.New("authentication failed")
			},
			"http://cp.cloudflare.com/", 3000, true, false)
		// 定性看探针：主探原始错误，不被预热错误盖。
		if !errors.Is(err, primaryErr) {
			t.Fatalf("err=%v", err)
		}
	})

	t.Run("prewarm window by kind", func(t *testing.T) {
		if got := prewarmWindowMs(endpointWaitDefinite, 3000); got != endpointWaitWindowMs {
			t.Fatalf("definite window=%d", got)
		}
		if got := prewarmWindowMs(endpointWaitUncertain, 5000); got != endpointReadyWaitCapMs {
			t.Fatalf("uncertain window=%d", got)
		}
		if got := prewarmWindowMs(endpointWaitUncertain, 2000); got != 2000 {
			t.Fatalf("uncertain small timeout window=%d", got)
		}
	})
}

// fakeOutbound 是 endpointWaitOf/prewarmEndpoint
// 单测用的最小 adapter.Outbound。
type fakeOutbound struct {
	typ  string
	tag  string
	deps []string
	dial func(ctx context.Context) (net.Conn, error)
}

func (f *fakeOutbound) Type() string           { return f.typ }
func (f *fakeOutbound) Tag() string            { return f.tag }
func (f *fakeOutbound) Network() []string      { return []string{"tcp", "udp"} }
func (f *fakeOutbound) Dependencies() []string { return f.deps }
func (f *fakeOutbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	if f.dial != nil {
		return f.dial(ctx)
	}
	return nil, errors.New("no dial")
}
func (f *fakeOutbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return nil, errors.New("no listen")
}

type fakeGroup struct {
	*fakeOutbound
	all      []string
	selected adapter.Outbound
	mode     string
}

func (g *fakeGroup) All() []string                           { return g.all }
func (g *fakeGroup) Selected(network string) adapter.Outbound { return g.selected }
func (g *fakeGroup) Mode() string                            { return g.mode }
func (g *fakeGroup) AttachConnection(closer io.Closer) func() {
	return func() {}
}

func TestEndpointWaitOf(t *testing.T) {
	masque := &fakeOutbound{typ: constant.TypeMASQUEClient, tag: "masque-out"}
	wg := &fakeOutbound{typ: constant.TypeWireGuard, tag: "wg-out"}
	vless := &fakeOutbound{typ: "vless", tag: "vless-out"}
	chain := &fakeOutbound{typ: "vless", tag: "chain-out", deps: []string{"masque-out"}}
	chainWg := &fakeOutbound{typ: "vless", tag: "chain-wg", deps: []string{"wg-out"}}
	byTag := map[string]adapter.Outbound{
		"masque-out": masque, "wg-out": wg, "vless-out": vless,
		"chain-out": chain,
	}
	resolve := func(tag string) (adapter.Outbound, bool) {
		outbound, ok := byTag[tag]
		return outbound, ok
	}
	group := func(typ, tag, mode string, selected adapter.Outbound) *fakeGroup {
		return &fakeGroup{
			fakeOutbound: &fakeOutbound{
				typ: typ, tag: tag,
				deps: []string{"vless-out", "masque-out"},
			},
			all:      []string{"vless-out", "masque-out"},
			selected: selected,
			mode:     mode,
		}
	}

	if kind := endpointWaitOf(nil, resolve); kind != endpointWaitNone {
		t.Fatalf("nil kind=%s", kind)
	}
	if kind := endpointWaitOf(masque, resolve); kind != endpointWaitDefinite {
		t.Fatalf("direct masque kind=%s", kind)
	}
	// WireGuard 移出等就绪：死 WG 不拖预热窗。
	if kind := endpointWaitOf(wg, resolve); kind != endpointWaitNone {
		t.Fatalf("wireguard kind=%s", kind)
	}
	if kind := endpointWaitOf(vless, resolve); kind != endpointWaitNone {
		t.Fatalf("plain vless kind=%s", kind)
	}
	// 链式前置 MASQUE 沿 Dependencies 查到，确定档。
	if kind := endpointWaitOf(chain, resolve); kind != endpointWaitDefinite {
		t.Fatalf("chain via masque kind=%s", kind)
	}
	if kind := endpointWaitOf(chainWg, resolve); kind != endpointWaitNone {
		t.Fatalf("chain via wireguard kind=%s", kind)
	}
	// selector 只跟 Selected：选中普通节点时组内未
	// 选中 MASQUE 不触发预热（选中普通死节点照常
	// 3s+4s 判死）；选中 MASQUE/链到 MASQUE 确定档；
	// 暂无选中任一成员判定、封顶不确定档。
	if kind := endpointWaitOf(
		group(constant.TypeSelector, "sel-plain", "", vless), resolve,
	); kind != endpointWaitNone {
		t.Fatalf("selector selected plain kind=%s", kind)
	}
	if kind := endpointWaitOf(
		group(constant.TypeSelector, "sel-masque", "", masque), resolve,
	); kind != endpointWaitDefinite {
		t.Fatalf("selector selected masque kind=%s", kind)
	}
	if kind := endpointWaitOf(
		group(constant.TypeSelector, "sel-chain", "", chain), resolve,
	); kind != endpointWaitDefinite {
		t.Fatalf("selector selected chain kind=%s", kind)
	}
	if kind := endpointWaitOf(
		group(constant.TypeSelector, "sel-none", "", nil), resolve,
	); kind != endpointWaitUncertain {
		t.Fatalf("selector no selected kind=%s", kind)
	}
	// urltest fastest/failover 拨号会落非选中成员：
	// 选中普通但任一成员含 MASQUE 即确定档（满
	// 15 秒预热窗），暂无选中同理；成员全普通才
	// 不预热。selector 选中普通仍 none（见上）。
	for _, mode := range []string{
		constant.URLTestModeFastest, constant.URLTestModeFailover,
	} {
		if kind := endpointWaitOf(
			group(constant.TypeURLTest, "ut-plain-"+mode, mode, vless), resolve,
		); kind != endpointWaitDefinite {
			t.Fatalf("urltest %s selected plain with masque member kind=%s", mode, kind)
		}
		if kind := endpointWaitOf(
			group(constant.TypeURLTest, "ut-masque-"+mode, mode, masque), resolve,
		); kind != endpointWaitDefinite {
			t.Fatalf("urltest %s selected masque kind=%s", mode, kind)
		}
		if kind := endpointWaitOf(
			group(constant.TypeURLTest, "ut-none-"+mode, mode, nil), resolve,
		); kind != endpointWaitDefinite {
			t.Fatalf("urltest %s no selected kind=%s", mode, kind)
		}
		plainMembers := &fakeGroup{
			fakeOutbound: &fakeOutbound{
				typ: constant.TypeURLTest, tag: "ut-no-masque-" + mode,
				deps: []string{"vless-out", "wg-out"},
			},
			all:      []string{"vless-out", "wg-out"},
			selected: vless,
			mode:     mode,
		}
		if kind := endpointWaitOf(plainMembers, resolve); kind != endpointWaitNone {
			t.Fatalf("urltest %s without masque kind=%s", mode, kind)
		}
		// 成员是链到 MASQUE 的普通节点同样确定档。
		chainMember := &fakeGroup{
			fakeOutbound: &fakeOutbound{
				typ: constant.TypeURLTest, tag: "ut-chain-member-" + mode,
				deps: []string{"vless-out", "chain-out"},
			},
			all:      []string{"vless-out", "chain-out"},
			selected: vless,
			mode:     mode,
		}
		if kind := endpointWaitOf(chainMember, resolve); kind != endpointWaitDefinite {
			t.Fatalf("urltest %s chain member kind=%s", mode, kind)
		}
	}
	// balancer 逐连接选成员：任一成员含 masque 即
	// 不确定档，哪怕 Selected（上次落点）是 MASQUE
	// 也不升确定档；成员无 masque 不预热。
	if kind := endpointWaitOf(
		group(constant.TypeURLTest, "bal-plain",
			constant.URLTestModeBalancer, vless), resolve,
	); kind != endpointWaitUncertain {
		t.Fatalf("balancer selected plain kind=%s", kind)
	}
	if kind := endpointWaitOf(
		group(constant.TypeURLTest, "bal-masque",
			constant.URLTestModeBalancer, masque), resolve,
	); kind != endpointWaitUncertain {
		t.Fatalf("balancer selected masque kind=%s", kind)
	}
	balancerPlain := &fakeGroup{
		fakeOutbound: &fakeOutbound{
			typ: constant.TypeURLTest, tag: "bal-no-masque",
			deps: []string{"vless-out", "wg-out"},
		},
		all:      []string{"vless-out", "wg-out"},
		selected: vless,
		mode:     constant.URLTestModeBalancer,
	}
	if kind := endpointWaitOf(balancerPlain, resolve); kind != endpointWaitNone {
		t.Fatalf("balancer without masque kind=%s", kind)
	}
	// selector 选中 balancer（成员含 masque）：选中链
	// 定到 balancer 为止，档位不确定。
	balancer := group(constant.TypeURLTest, "bal-nested",
		constant.URLTestModeBalancer, vless)
	byTag["bal-nested"] = balancer
	selectorBalancer := &fakeGroup{
		fakeOutbound: &fakeOutbound{
			typ: constant.TypeSelector, tag: "sel-bal",
			deps: []string{"bal-nested"},
		},
		all:      []string{"bal-nested"},
		selected: balancer,
	}
	if kind := endpointWaitOf(selectorBalancer, resolve); kind != endpointWaitUncertain {
		t.Fatalf("selector selected balancer kind=%s", kind)
	}
	// 环不死循环。
	ringA := &fakeOutbound{typ: "vless", tag: "ring-a", deps: []string{"ring-b"}}
	ringB := &fakeOutbound{typ: "vless", tag: "ring-b", deps: []string{"ring-a"}}
	ringResolve := func(tag string) (adapter.Outbound, bool) {
		switch tag {
		case "ring-a":
			return ringA, true
		case "ring-b":
			return ringB, true
		}
		return nil, false
	}
	if kind := endpointWaitOf(ringA, ringResolve); kind != endpointWaitNone {
		t.Fatalf("ring without masque kind=%s", kind)
	}
	// resolve 缺失时 selector 退回看 Selected（确定
	// 档）；balancer 成员查不到退回 Selected 仍封顶
	// 不确定档；fastest 成员查不到只剩 Selected
	// 可判（选中 MASQUE 确定档、选中普通 none，
	// 查不到的成员含不含 MASQUE 无从得知）。
	groupNoResolve := &fakeGroup{
		fakeOutbound: &fakeOutbound{typ: constant.TypeSelector, tag: "proxy2"},
		all:          []string{"masque-out"},
		selected:     masque,
	}
	if kind := endpointWaitOf(groupNoResolve, nil); kind != endpointWaitDefinite {
		t.Fatalf("selector selected masque no resolve kind=%s", kind)
	}
	balancerNoResolve := &fakeGroup{
		fakeOutbound: &fakeOutbound{typ: constant.TypeURLTest, tag: "proxy3"},
		all:          []string{"masque-out"},
		selected:     masque,
		mode:         constant.URLTestModeBalancer,
	}
	if kind := endpointWaitOf(balancerNoResolve, nil); kind != endpointWaitUncertain {
		t.Fatalf("balancer selected masque no resolve kind=%s", kind)
	}
	fastestNoResolve := &fakeGroup{
		fakeOutbound: &fakeOutbound{typ: constant.TypeURLTest, tag: "proxy4"},
		all:          []string{"masque-out"},
		selected:     masque,
		mode:         constant.URLTestModeFastest,
	}
	if kind := endpointWaitOf(fastestNoResolve, nil); kind != endpointWaitDefinite {
		t.Fatalf("fastest selected masque no resolve kind=%s", kind)
	}
	fastestNoResolvePlain := &fakeGroup{
		fakeOutbound: &fakeOutbound{typ: constant.TypeURLTest, tag: "proxy5"},
		all:          []string{"vless-out"},
		selected:     vless,
		mode:         constant.URLTestModeFastest,
	}
	if kind := endpointWaitOf(fastestNoResolvePlain, nil); kind != endpointWaitNone {
		t.Fatalf("fastest selected plain no resolve kind=%s", kind)
	}
}

func TestPrewarmEndpoint(t *testing.T) {
	oldInterval := endpointReadyRetryInterval
	endpointReadyRetryInterval = time.Millisecond
	defer func() { endpointReadyRetryInterval = oldInterval }()

	t.Run("ready dial succeeds", func(t *testing.T) {
		outbound := &fakeOutbound{
			typ: constant.TypeMASQUEClient, tag: "m",
			dial: func(ctx context.Context) (net.Conn, error) {
				client, server := net.Pipe()
				_ = server.Close()
				return client, nil
			},
		}
		if err := prewarmEndpoint(outbound, "http://cp.cloudflare.com/", time.Second, false); err != nil {
			t.Fatalf("err=%v", err)
		}
	})

	t.Run("not-ready retries until window then sentinel", func(t *testing.T) {
		calls := 0
		outbound := &fakeOutbound{
			typ: constant.TypeMASQUEClient, tag: "m",
			dial: func(ctx context.Context) (net.Conn, error) {
				calls++
				return nil, errors.New("endpoint is not ready yet")
			},
		}
		err := prewarmEndpoint(outbound, "http://cp.cloudflare.com/", 20*time.Millisecond, false)
		if !isEndpointNotReadyError(err) || calls < 2 {
			t.Fatalf("err=%v calls=%d", err, calls)
		}
	})

	t.Run("wait timeout becomes sentinel", func(t *testing.T) {
		outbound := &fakeOutbound{
			typ: constant.TypeMASQUEClient, tag: "m",
			dial: func(ctx context.Context) (net.Conn, error) {
				<-ctx.Done()
				return nil, ctx.Err()
			},
		}
		err := prewarmEndpoint(outbound, "http://cp.cloudflare.com/", 20*time.Millisecond, false)
		if !isEndpointNotReadyError(err) {
			t.Fatalf("err=%v", err)
		}
	})

	t.Run("real dial error returned as-is", func(t *testing.T) {
		dialErr := errors.New("authentication failed")
		outbound := &fakeOutbound{
			typ: constant.TypeMASQUEClient, tag: "m",
			dial: func(ctx context.Context) (net.Conn, error) {
				return nil, dialErr
			},
		}
		err := prewarmEndpoint(outbound, "http://cp.cloudflare.com/", time.Second, false)
		if !errors.Is(err, dialErr) {
			t.Fatalf("err=%v", err)
		}
	})

	t.Run("probe host port", func(t *testing.T) {
		if got := probeHostPort("http://cp.cloudflare.com/"); got != "cp.cloudflare.com:80" {
			t.Fatalf("got=%s", got)
		}
		if got := probeHostPort("https://www.gstatic.com/generate_204"); got != "www.gstatic.com:443" {
			t.Fatalf("got=%s", got)
		}
		if got := probeHostPort(""); got != "www.gstatic.com:443" {
			t.Fatalf("got=%s", got)
		}
	})
}

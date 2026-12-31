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
		}, nil, "http://cp.cloudflare.com/", 5000, false)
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
		}, nil, "http://cp.cloudflare.com/", 5000, false)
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
		}, nil, "http://cp.cloudflare.com/", 5000, false)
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
		}, nil, "http://cp.cloudflare.com/", 100, false)
		if !errors.Is(err, notReady) {
			t.Fatalf("err=%v", err)
		}
		// 主探普通失败、备用未就绪：同样返回未就绪。
		_, err = urlTestWithFallback(func(link string, timeout int32) (int32, error) {
			if link == defaultFallbackURL {
				return 0, notReady
			}
			return 0, primaryErr
		}, nil, "http://cp.cloudflare.com/", 100, false)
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
// （不再延长 ctx 等隧道）；预热哨兵直接返回、不发
// 探针，Kotlin 落未知不判死。
func TestUrlTestPrewarm(t *testing.T) {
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
			"http://cp.cloudflare.com/", 3000, false)
		if err != nil || latency != 215 || !prewarmed {
			t.Fatalf("latency=%d err=%v prewarmed=%v", latency, err, prewarmed)
		}
		if len(timeouts) != 1 || timeouts[0] != 3000 {
			t.Fatalf("timeouts=%v", timeouts)
		}
	})

	t.Run("prewarm sentinel skips probe", func(t *testing.T) {
		probeCalls := 0
		_, err := urlTestWithFallback(
			func(link string, timeout int32) (int32, error) {
				probeCalls++
				return 215, nil
			},
			func(link string) error {
				return errEndpointNotReady
			},
			"http://cp.cloudflare.com/", 3000, false)
		if !isEndpointNotReadyError(err) || probeCalls != 0 {
			t.Fatalf("err=%v probeCalls=%d", err, probeCalls)
		}
		if !strings.Contains(err.Error(), "endpoint is not ready yet") {
			t.Fatalf("err=%v", err)
		}
	})
}

// fakeOutbound 是 isEndpointOutbound/prewarmEndpoint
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
}

func (g *fakeGroup) All() []string                        { return g.all }
func (g *fakeGroup) Selected(network string) adapter.Outbound { return g.selected }
func (g *fakeGroup) AttachConnection(closer io.Closer) func() {
	return func() {}
}

func TestIsEndpointOutbound(t *testing.T) {
	masque := &fakeOutbound{typ: constant.TypeMASQUEClient, tag: "masque-out"}
	wg := &fakeOutbound{typ: constant.TypeWireGuard, tag: "wg-out"}
	vless := &fakeOutbound{typ: "vless", tag: "vless-out"}
	chain := &fakeOutbound{typ: "vless", tag: "chain-out", deps: []string{"masque-out"}}
	chainWg := &fakeOutbound{typ: "vless", tag: "chain-wg", deps: []string{"wg-out"}}
	byTag := map[string]adapter.Outbound{
		"masque-out": masque, "wg-out": wg, "vless-out": vless,
	}
	resolve := func(tag string) (adapter.Outbound, bool) {
		outbound, ok := byTag[tag]
		return outbound, ok
	}

	if isEndpointOutbound(nil, resolve) {
		t.Fatal("nil must be false")
	}
	if !isEndpointOutbound(masque, resolve) {
		t.Fatal("direct masque must be true")
	}
	// WireGuard 移出等就绪：死 WG 不拖预热窗。
	if isEndpointOutbound(wg, resolve) {
		t.Fatal("wireguard must be false")
	}
	if isEndpointOutbound(vless, resolve) {
		t.Fatal("plain vless must be false")
	}
	// 链式前置 MASQUE 沿 Dependencies 查到。
	if !isEndpointOutbound(chain, resolve) {
		t.Fatal("chain via masque must be true")
	}
	if isEndpointOutbound(chainWg, resolve) {
		t.Fatal("chain via wireguard must be false")
	}
	// 组模式任一成员链含 masque 即算（哪怕当前选中
	// 的是普通节点）。
	group := &fakeGroup{
		fakeOutbound: &fakeOutbound{
			typ: "selector", tag: "proxy",
			deps: []string{"vless-out", "masque-out"},
		},
		all:      []string{"vless-out", "masque-out"},
		selected: vless,
	}
	if !isEndpointOutbound(group, resolve) {
		t.Fatal("group with masque member must be true")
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
	if isEndpointOutbound(ringA, ringResolve) {
		t.Fatal("ring without masque must be false")
	}
	// resolve 缺失时分组退回看 Selected。
	groupNoResolve := &fakeGroup{
		fakeOutbound: &fakeOutbound{typ: "selector", tag: "proxy2"},
		all:          []string{"masque-out"},
		selected:     masque,
	}
	if !isEndpointOutbound(groupNoResolve, nil) {
		t.Fatal("group selected masque must be true")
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

package libcore

import (
	"errors"
	"testing"
	"time"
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
		}, "http://cp.cloudflare.com/", 5000, false, false)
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
		}, "http://cp.cloudflare.com/", 5000, false, false)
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
		}, "http://cp.cloudflare.com/", 5000, false, false)
		if latency != 0 || !errors.Is(err, primaryErr) {
			t.Fatalf("latency=%d err=%v", latency, err)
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
// 等待封顶返回原错误，不无限等。
func TestProbeWaitingEndpoint(t *testing.T) {
	oldInterval := endpointReadyRetryInterval
	endpointReadyRetryInterval = time.Millisecond
	defer func() { endpointReadyRetryInterval = oldInterval }()

	notReady := errors.New(`Get "http://cp.cloudflare.com/": endpoint is not ready yet`)

	t.Run("retries until endpoint ready", func(t *testing.T) {
		calls := 0
		latency, err := probeWaitingEndpoint(
			func(link string, timeout int32) (int32, error) {
				calls++
				if calls < 3 {
					return 0, notReady
				}
				return 174, nil
			}, "http://cp.cloudflare.com/", 5000, time.Now().Add(3*time.Second), false)
		if err != nil || latency != 174 || calls != 3 {
			t.Fatalf("latency=%d err=%v calls=%d", latency, err, calls)
		}
	})

	t.Run("other errors do not retry", func(t *testing.T) {
		calls := 0
		_, err := probeWaitingEndpoint(
			func(link string, timeout int32) (int32, error) {
				calls++
				return 0, errors.New("context deadline exceeded")
			}, "http://cp.cloudflare.com/", 5000, time.Now().Add(3*time.Second), false)
		if err == nil || calls != 1 {
			t.Fatalf("err=%v calls=%d", err, calls)
		}
	})

	t.Run("gives up at wait cap", func(t *testing.T) {
		calls := 0
		_, err := probeWaitingEndpoint(
			func(link string, timeout int32) (int32, error) {
				calls++
				return 0, notReady
			}, "http://cp.cloudflare.com/", 5, time.Now().Add(5*time.Millisecond), false)
		if !errors.Is(err, notReady) {
			t.Fatalf("err=%v", err)
		}
		// 5ms 预算、1ms 间隔：重试数个位数，不无限循环。
		if calls < 2 || calls > 10 {
			t.Fatalf("calls=%d", calls)
		}
	})
}

// 370 Issue #1：endpoint 型出站探针 ctx 延长到剩余
// 等待窗+探针超时（on_demand WaitReady 在窗内等隧道
// 6–11 秒）；普通节点不延长。主备共享同一等待窗，
// 主探耗尽窗后备用不再延长。
func TestEndpointWaitWindow(t *testing.T) {
	oldInterval := endpointReadyRetryInterval
	endpointReadyRetryInterval = time.Millisecond
	defer func() { endpointReadyRetryInterval = oldInterval }()

	t.Run("endpoint probe ctx extended by wait window", func(t *testing.T) {
		var timeouts []int32
		latency, err := urlTestWithFallback(func(link string, timeout int32) (int32, error) {
			timeouts = append(timeouts, timeout)
			return 215, nil
		}, "http://cp.cloudflare.com/", 3000, false, true)
		if err != nil || latency != 215 {
			t.Fatalf("latency=%d err=%v", latency, err)
		}
		// 3000 探针 + 约 15000 等待窗，容忍执行耗时。
		if len(timeouts) != 1 || timeouts[0] < 17000 || timeouts[0] > 18000 {
			t.Fatalf("timeouts=%v", timeouts)
		}
	})

	t.Run("fallback shares exhausted window", func(t *testing.T) {
		var timeouts []int32
		notReady := errors.New(`Get "http://cp.cloudflare.com/": endpoint is not ready yet`)
		_, err := probeWaitingEndpoint(
			func(link string, timeout int32) (int32, error) {
				timeouts = append(timeouts, timeout)
				return 0, notReady
			}, "http://cp.cloudflare.com/", 4000,
			time.Now().Add(-time.Second), true)
		if !errors.Is(err, notReady) {
			t.Fatalf("err=%v", err)
		}
		// 窗已耗尽：不延长、不重试。
		if len(timeouts) != 1 || timeouts[0] != 4000 {
			t.Fatalf("timeouts=%v", timeouts)
		}
	})
}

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
		}, "http://cp.cloudflare.com/", 5000, false)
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
		}, "http://cp.cloudflare.com/", 5000, false)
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
		}, "http://cp.cloudflare.com/", 5000, false)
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
			}, "http://cp.cloudflare.com/", 5000)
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
			}, "http://cp.cloudflare.com/", 5000)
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
			}, "http://cp.cloudflare.com/", 5)
		if !errors.Is(err, notReady) {
			t.Fatalf("err=%v", err)
		}
		// 5ms 预算、1ms 间隔：重试数个位数，不无限循环。
		if calls < 2 || calls > 10 {
			t.Fatalf("calls=%d", calls)
		}
	})
}

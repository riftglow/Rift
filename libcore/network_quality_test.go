package libcore

import (
	"context"
	"crypto/tls"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

// 245：空闲/抖动探针必须复用同一条连接测往返，不许每发新建
// 连接（那是上游口径，美国节点显 700ms+ 的根源）。
func TestMeasureIdleJitterReusesConnection(t *testing.T) {
	var newConns atomic.Int32
	server := httptest.NewUnstartedServer(http.HandlerFunc(
		func(w http.ResponseWriter, r *http.Request) {
			_, _ = w.Write([]byte("fl=1\nloc=US\n"))
		},
	))
	server.Config.ConnState = func(_ net.Conn, state http.ConnState) {
		if state == http.StateNew {
			newConns.Add(1)
		}
	}
	server.StartTLS()
	defer server.Close()
	client := &http.Client{Transport: &http.Transport{
		TLSClientConfig: &tls.Config{InsecureSkipVerify: true}, //nolint:gosec // 本地测试服务器自签证书
	}}
	idleMs, jitterMs, err := measureIdleJitter(
		context.Background(), client, server.URL+"/cdn-cgi/trace",
	)
	if err != nil {
		t.Fatalf("measureIdleJitter() error = %v", err)
	}
	if idleMs < 0 || jitterMs < 0 {
		t.Fatalf("idle/jitter = %d/%d, want >= 0", idleMs, jitterMs)
	}
	if got := newConns.Load(); got != 1 {
		t.Fatalf("server saw %d connections, want 1 reused", got)
	}
}

// 预热首拨失败（链路冷启动）重试一次，不整项放弃。
func TestMeasureIdleJitterWarmupRetry(t *testing.T) {
	var requests atomic.Int32
	server := httptest.NewTLSServer(http.HandlerFunc(
		func(w http.ResponseWriter, r *http.Request) {
			if requests.Add(1) == 1 {
				conn, _, err := w.(http.Hijacker).Hijack()
				if err == nil {
					_ = conn.Close()
				}
				return
			}
			_, _ = w.Write([]byte("fl=1\nloc=US\n"))
		},
	))
	defer server.Close()
	client := &http.Client{Transport: &http.Transport{
		TLSClientConfig: &tls.Config{InsecureSkipVerify: true}, //nolint:gosec // 本地测试服务器自签证书
	}}
	if _, _, err := measureIdleJitter(
		context.Background(), client, server.URL+"/cdn-cgi/trace",
	); err != nil {
		t.Fatalf("measureIdleJitter() error = %v, want warmup retry to succeed", err)
	}
}

// 服务端每发都关连接时样本永不复用，尝试封顶后报错不空转。
func TestMeasureIdleJitterNoReuse(t *testing.T) {
	server := httptest.NewTLSServer(http.HandlerFunc(
		func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Connection", "close")
			_, _ = w.Write([]byte("fl=1\nloc=US\n"))
		},
	))
	defer server.Close()
	client := &http.Client{Transport: &http.Transport{
		TLSClientConfig: &tls.Config{InsecureSkipVerify: true}, //nolint:gosec // 本地测试服务器自签证书
	}}
	if _, _, err := measureIdleJitter(
		context.Background(), client, server.URL+"/cdn-cgi/trace",
	); err == nil {
		t.Fatal("measureIdleJitter() error = nil, want no-reuse failure")
	}
}

func TestMeasureIdleJitterFailure(t *testing.T) {
	client := &http.Client{Transport: &http.Transport{}}
	if _, _, err := measureIdleJitter(
		context.Background(), client, "http://127.0.0.1:1/cdn-cgi/trace",
	); err == nil {
		t.Fatal("measureIdleJitter() error = nil, want failure")
	}
}

func TestIdleJitterStats(t *testing.T) {
	idleMs, jitterMs := idleJitterStats([]time.Duration{
		100 * time.Millisecond,
		300 * time.Millisecond,
		200 * time.Millisecond,
	})
	if idleMs != 200 {
		t.Fatalf("idleMs = %d, want median 200", idleMs)
	}
	// 总体标准差 sqrt((100^2+100^2+0)/3) ≈ 81.6 → 82。
	if jitterMs != 82 {
		t.Fatalf("jitterMs = %d, want 82", jitterMs)
	}
}

// 246：测速后出口健康检查——通则 true，不通（连接拒绝）false，
// 取消不算不健康。
func TestCheckExitHealthy(t *testing.T) {
	server := httptest.NewTLSServer(http.HandlerFunc(
		func(w http.ResponseWriter, r *http.Request) {
			_, _ = w.Write([]byte("fl=1\nloc=US\n"))
		},
	))
	defer server.Close()
	client := &http.Client{Transport: &http.Transport{
		TLSClientConfig: &tls.Config{InsecureSkipVerify: true}, //nolint:gosec // 本地测试服务器自签证书
	}}
	if !checkExitHealthy(context.Background(), client, server.URL+"/cdn-cgi/trace") {
		t.Fatal("checkExitHealthy() = false, want true for live server")
	}
	dead := &http.Client{Transport: &http.Transport{}}
	if checkExitHealthy(context.Background(), dead, "http://127.0.0.1:1/cdn-cgi/trace") {
		t.Fatal("checkExitHealthy() = true, want false for dead endpoint")
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if !checkExitHealthy(ctx, dead, "http://127.0.0.1:1/cdn-cgi/trace") {
		t.Fatal("checkExitHealthy() = false on cancel, want true (not unhealthy)")
	}
}

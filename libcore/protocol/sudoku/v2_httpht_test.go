package sudoku

// The httpht test server is written from the protocol
// specification (token layout, push numbering with reordering,
// pull rotation), so the client is checked against an independent
// reading of the wire format, the same way v2TestServer checks
// the handshake.

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"path"
	"strings"
	"sync"
	"testing"
	"time"

	"golang.org/x/crypto/sha3"

	M "github.com/sagernet/sing/common/metadata"
)

type httphtTestServer struct {
	key     []byte
	accepts chan net.Conn

	mu    sync.Mutex
	conns map[[16]byte]*httphtServerConn
}

func newHTTPHTTestServer(serverKey string) *httphtTestServer {
	k := sha256.Sum256([]byte("tsudoku httpht" + serverKey))
	return &httphtTestServer{
		key:     k[:],
		accepts: make(chan net.Conn, 8),
		conns:   make(map[[16]byte]*httphtServerConn),
	}
}

func (s *httphtTestServer) parseToken(text string) (sid [16]byte, kind byte, seq uint32, ok bool) {
	b, err := base64.RawURLEncoding.DecodeString(text)
	if err != nil || len(b) < 12+21+8 || len(b) > 12+21+8+15 {
		return sid, 0, 0, false
	}
	mac := hmac.New(sha256.New, s.key)
	mac.Write(b[:33])
	if !hmac.Equal(mac.Sum(nil)[:8], b[33:41]) {
		return sid, 0, 0, false
	}
	fields := append([]byte(nil), b[12:33]...)
	shake := sha3.NewShake256()
	shake.Write(s.key)
	shake.Write(b[:12])
	ks := make([]byte, len(fields))
	_, _ = shake.Read(ks)
	for i := range fields {
		fields[i] ^= ks[i]
	}
	copy(sid[:], fields[:16])
	return sid, fields[16], binary.BigEndian.Uint32(fields[17:]), fields[16] <= 1
}

func (s *httphtTestServer) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	sid, kind, seq, ok := s.parseToken(path.Base(r.URL.Path))
	if !ok || r.Method != http.MethodPost {
		http.NotFound(w, r)
		return
	}
	s.mu.Lock()
	c := s.conns[sid]
	if c == nil {
		if seq != 0 && !(kind == httphtPush && seq < httphtWindow) {
			s.mu.Unlock()
			http.NotFound(w, r)
			return
		}
		c = &httphtServerConn{
			early:    make(map[uint32][]byte),
			wakeUp:   make(chan struct{}, 1),
			wakeDown: make(chan struct{}, 1),
			done:     make(chan struct{}),
		}
		s.conns[sid] = c
		s.accepts <- c
	}
	s.mu.Unlock()

	if kind == httphtPull {
		c.pull(w, r, seq)
		return
	}
	body, err := io.ReadAll(io.LimitReader(r.Body, httphtMaxPush+1))
	if err != nil || len(body) > httphtMaxPush || !c.push(seq, body) {
		w.WriteHeader(http.StatusBadRequest)
	}
}

type httphtServerConn struct {
	mu     sync.Mutex
	up     []byte
	early  map[uint32][]byte
	next   uint32
	down   []byte
	pulls  uint32
	closed bool
	// wakeUp and wakeDown are separate single-slot signals: the
	// echo reader waits on wakeUp, the pull handler on wakeDown.
	// Sharing one channel let either waiter consume the other's
	// wakeup and sleep on with data queued until the pull
	// rotation (30s) happened to notify again — the occasional
	// 20s big-echo timeout (local, CI #419). One channel per
	// waiter class makes a consumed signal always reach a waiter
	// that can act on it; state is re-checked under mu, so a
	// coalesced signal is safe.
	wakeUp   chan struct{}
	wakeDown chan struct{}
	done     chan struct{}
}

func (c *httphtServerConn) notifyUp() {
	select {
	case c.wakeUp <- struct{}{}:
	default:
	}
}

func (c *httphtServerConn) notifyDown() {
	select {
	case c.wakeDown <- struct{}{}:
	default:
	}
}

func (c *httphtServerConn) push(seq uint32, body []byte) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed || seq-c.next >= httphtWindow {
		return false
	}
	c.early[seq] = body
	for b, ok := c.early[c.next]; ok; b, ok = c.early[c.next] {
		delete(c.early, c.next)
		c.up = append(c.up, b...)
		c.next++
	}
	c.notifyUp()
	return true
}

// pull streams downstream bytes, rotating after a short first
// pull so the client's pull sequencing is exercised.
func (c *httphtServerConn) pull(w http.ResponseWriter, r *http.Request, seq uint32) {
	c.mu.Lock()
	if seq < c.pulls {
		c.mu.Unlock()
		http.NotFound(w, r)
		return
	}
	c.pulls = seq + 1
	c.mu.Unlock()
	c.notifyDown() // wake a superseded pull so it exits
	w.Header().Set("Content-Type", "application/octet-stream")
	w.WriteHeader(http.StatusOK)
	flusher, _ := w.(http.Flusher)
	if flusher != nil {
		flusher.Flush()
	}
	rotate := 30 * time.Second
	if seq == 0 {
		rotate = 250 * time.Millisecond
	}
	end := time.NewTimer(rotate)
	defer end.Stop()
	for {
		c.mu.Lock()
		if c.pulls != seq+1 || c.closed {
			c.mu.Unlock()
			c.notifyDown()
			return
		}
		b := c.down
		c.down = nil
		c.mu.Unlock()
		if len(b) > 0 {
			if _, err := w.Write(b); err != nil {
				c.Close()
				return
			}
			if flusher != nil {
				flusher.Flush()
			}
			continue
		}
		select {
		case <-c.wakeDown:
		case <-end.C:
			return
		case <-r.Context().Done():
			return
		case <-c.done:
			return
		}
	}
}

func (c *httphtServerConn) Read(p []byte) (int, error) {
	for {
		c.mu.Lock()
		if len(c.up) > 0 {
			n := copy(p, c.up)
			c.up = append(c.up[:0], c.up[n:]...)
			c.mu.Unlock()
			return n, nil
		}
		closed := c.closed
		c.mu.Unlock()
		if closed {
			return 0, io.EOF
		}
		select {
		case <-c.wakeUp:
		case <-c.done:
		}
	}
}

func (c *httphtServerConn) Write(p []byte) (int, error) {
	c.mu.Lock()
	if c.closed {
		c.mu.Unlock()
		return 0, net.ErrClosed
	}
	c.down = append(c.down, p...)
	c.mu.Unlock()
	c.notifyDown()
	return len(p), nil
}

func (c *httphtServerConn) Close() error {
	c.mu.Lock()
	if !c.closed {
		c.closed = true
		close(c.done)
	}
	c.mu.Unlock()
	c.notifyUp()
	c.notifyDown()
	return nil
}

func (c *httphtServerConn) LocalAddr() net.Addr              { return httphtAddr("httpht") }
func (c *httphtServerConn) RemoteAddr() net.Addr             { return httphtAddr("httpht") }
func (c *httphtServerConn) SetDeadline(time.Time) error      { return nil }
func (c *httphtServerConn) SetReadDeadline(time.Time) error  { return nil }
func (c *httphtServerConn) SetWriteDeadline(time.Time) error { return nil }

// Full v2 session (handshake + mux + datagrams) over the httpht
// tunnel, against the spec-reading test server.
func TestHTTPHTV2SessionEcho(t *testing.T) {
	serverPriv, _, serverPub := genV2Key(t)
	userPriv, userPrivStr, _ := genV2Key(t)
	cfg, err := newV2Config(userPrivStr, serverPub, layoutDense, 0.1)
	if err != nil {
		t.Fatal(err)
	}
	server := &v2TestServer{
		priv:        serverPriv,
		userPub:     userPriv.PublicKey(),
		layout:      layoutDense,
		expectedUID: cfg.uid,
	}
	tunnelServer := newHTTPHTTestServer(serverPub)
	httpServer := httptest.NewServer(tunnelServer)
	defer httpServer.Close()
	go func() {
		for raw := range tunnelServer.accepts {
			go serveV2Echo(raw, server)
		}
	}()

	addr := strings.TrimPrefix(httpServer.URL, "http://")
	dialer := newHTTPHTDialer(
		v2MaskOptions{enabled: true},
		addr,
		serverPub,
		func(ctx context.Context) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "tcp", addr)
		},
	)
	defer dialer.close()
	pool := newV2Pool(cfg, 2, func(ctx context.Context) (net.Conn, error) {
		return dialer.dial(ctx)
	})
	defer pool.close()

	addrBuf, err := encodeSocksaddr(M.Socksaddr{Addr: netip.MustParseAddr("127.0.0.1"), Port: 80})
	if err != nil {
		t.Fatal(err)
	}
	st, err := pool.open(context.Background(), kindStream, addrBuf)
	if err != nil {
		t.Fatal(err)
	}
	_ = st.SetDeadline(time.Now().Add(20 * time.Second))
	if _, err := st.Write([]byte("hello httpht")); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 12)
	if _, err := io.ReadFull(st, buf); err != nil || string(buf) != "hello httpht" {
		t.Fatalf("echo = %q, %v", buf, err)
	}
	// 600KiB crosses push bodies (256KiB), the mux window and the
	// first pull rotation.
	big := make([]byte, 600<<10)
	for i := range big {
		big[i] = byte(i*31 + i>>11)
	}
	writeErr := make(chan error, 1)
	go func() {
		_, err := st.Write(big)
		writeErr <- err
	}()
	echo := make([]byte, len(big))
	if _, err := io.ReadFull(st, echo); err != nil {
		t.Fatalf("big read: %v", err)
	}
	if err := <-writeErr; err != nil {
		t.Fatalf("big write: %v", err)
	}
	if !bytes.Equal(echo, big) {
		t.Fatal("big echo mismatch")
	}
	st.Close()

	dst, err := pool.open(context.Background(), kindDatagram, nil)
	if err != nil {
		t.Fatal(err)
	}
	pc := &v2PacketConn{stream: dst}
	_ = pc.SetReadDeadline(time.Now().Add(10 * time.Second))
	target := &net.UDPAddr{IP: net.ParseIP("8.8.8.8"), Port: 53}
	if _, err := pc.WriteTo([]byte("dns-query"), target); err != nil {
		t.Fatal(err)
	}
	n, from, err := pc.ReadFrom(buf)
	if err != nil || string(buf[:n]) != "dns-query" || from.String() != "8.8.8.8:53" {
		t.Fatalf("udp echo = %q from %v, %v", buf[:n], from, err)
	}
	pc.Close()
}

// Bulk echo stress: several tunnel connections push and pull
// megabytes concurrently, crossing many push bodies and the
// first pull rotation. Regression net for the
// occasional big-echo stall (a wakeup consumed by the wrong
// waiter slept until pull rotation): any lost wakeup in either
// direction now trips the per-connection deadline instead of
// passing on a lucky schedule.
func TestHTTPHTBulkEchoStress(t *testing.T) {
	_, _, serverPub := genV2Key(t)
	tunnelServer := newHTTPHTTestServer(serverPub)
	httpServer := httptest.NewServer(tunnelServer)
	defer httpServer.Close()
	go func() {
		for raw := range tunnelServer.accepts {
			go func() { _, _ = io.Copy(raw, raw) }()
		}
	}()
	addr := strings.TrimPrefix(httpServer.URL, "http://")
	dialer := newHTTPHTDialer(v2MaskOptions{enabled: true}, addr, serverPub,
		func(ctx context.Context) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "tcp", addr)
		})
	defer dialer.close()

	const conns = 4
	const size = 2 << 20
	errs := make(chan error, conns)
	for i := 0; i < conns; i++ {
		go func(seed byte) {
			conn, err := dialer.dial(context.Background())
			if err != nil {
				errs <- err
				return
			}
			defer conn.Close()
			_ = conn.SetDeadline(time.Now().Add(20 * time.Second))
			data := make([]byte, size)
			for j := range data {
				data[j] = byte(j*31+j>>11) ^ seed
			}
			writeErr := make(chan error, 1)
			go func() {
				_, err := conn.Write(data)
				writeErr <- err
			}()
			echo := make([]byte, size)
			if _, err := io.ReadFull(conn, echo); err != nil {
				errs <- err
				return
			}
			if err := <-writeErr; err != nil {
				errs <- err
				return
			}
			if !bytes.Equal(echo, data) {
				errs <- io.ErrUnexpectedEOF
				return
			}
			errs <- nil
		}(byte(i))
	}
	for i := 0; i < conns; i++ {
		if err := <-errs; err != nil {
			t.Fatalf("bulk echo conn: %v", err)
		}
	}
}

// One connection rides one transport generation for its whole
// life: dial snapshots the current generation, pull and push
// share that snapshot, and a later rotate only affects new
// dials. (346 compile-check: pull/dial generation mismatch.)
func TestHTTPHTGenerationSnapshot(t *testing.T) {
	_, _, serverPub := genV2Key(t)
	tunnelServer := newHTTPHTTestServer(serverPub)
	httpServer := httptest.NewServer(tunnelServer)
	defer httpServer.Close()
	addr := strings.TrimPrefix(httpServer.URL, "http://")
	dialer := newHTTPHTDialer(v2MaskOptions{enabled: true}, addr, serverPub,
		func(ctx context.Context) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "tcp", addr)
		})
	defer dialer.close()

	first, err := dialer.dial(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	defer first.Close()
	firstConn := first.(*httphtConn)
	if firstConn.hc != dialer.gen.hc {
		t.Fatal("dial did not snapshot the current generation")
	}
	dialer.rotate()
	if firstConn.hc == dialer.gen.hc {
		t.Fatal("rotate changed a live connection's generation")
	}
	second, err := dialer.dial(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	defer second.Close()
	if second.(*httphtConn).hc != dialer.gen.hc {
		t.Fatal("new dial did not take the rotated generation")
	}
	// The pre-rotate connection still works on its snapshot.
	_ = first.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := first.Write([]byte("x")); err != nil {
		t.Fatalf("pre-rotate conn write: %v", err)
	}
}

// A server that does not speak httpht (plain 404) must fail the
// dial itself (H1: first pull never answers 200), so the pool's
// negative cache engages instead of a fake-success session; and
// a read deadline must fire on an idle tunnel.
func TestHTTPHTFailureAndDeadline(t *testing.T) {
	_, _, serverPub := genV2Key(t)
	httpServer := httptest.NewServer(http.NotFoundHandler())
	defer httpServer.Close()
	addr := strings.TrimPrefix(httpServer.URL, "http://")
	dialTCP := func(ctx context.Context) (net.Conn, error) {
		var d net.Dialer
		return d.DialContext(ctx, "tcp", addr)
	}
	dialer := newHTTPHTDialer(v2MaskOptions{enabled: true}, addr, serverPub, dialTCP)
	defer dialer.close()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if _, err := dialer.dial(ctx); err == nil ||
		!strings.Contains(err.Error(), "404") {
		t.Fatalf("dial to 404 server err = %v, want 404 status", err)
	}

	// Idle tunnel: read deadline fires, then clearing it and
	// closing ends the read with an error.
	tunnelServer := newHTTPHTTestServer(serverPub)
	httpServer2 := httptest.NewServer(tunnelServer)
	defer httpServer2.Close()
	addr2 := strings.TrimPrefix(httpServer2.URL, "http://")
	dialer2 := newHTTPHTDialer(v2MaskOptions{enabled: true}, addr2, serverPub,
		func(ctx context.Context) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "tcp", addr2)
		})
	defer dialer2.close()
	conn2, err := dialer2.dial(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	_ = conn2.SetReadDeadline(time.Now().Add(200 * time.Millisecond))
	_, err = conn2.Read(make([]byte, 1))
	var netErr net.Error
	if err == nil || !strings.Contains(err.Error(), "timeout") {
		t.Fatalf("idle read err = %v, want timeout", err)
	}
	_ = netErr
	conn2.Close()
	if _, err := conn2.Write([]byte("x")); err == nil {
		t.Fatal("write after close succeeded")
	}
}

// H1: a server that accepts TCP but never answers the pull must
// not hang the dial past ctx; the ctx error is what the pool
// negative-caches.
func TestHTTPHTDialContextCancel(t *testing.T) {
	_, _, serverPub := genV2Key(t)
	release := make(chan struct{})
	httpServer := httptest.NewServer(http.HandlerFunc(
		func(w http.ResponseWriter, r *http.Request) {
			<-release
		}))
	defer httpServer.Close()
	defer close(release)
	addr := strings.TrimPrefix(httpServer.URL, "http://")
	dialer := newHTTPHTDialer(v2MaskOptions{enabled: true}, addr, serverPub,
		func(ctx context.Context) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "tcp", addr)
		})
	defer dialer.close()
	ctx, cancel := context.WithTimeout(context.Background(), 300*time.Millisecond)
	defer cancel()
	start := time.Now()
	if _, err := dialer.dial(ctx); err == nil ||
		!strings.Contains(err.Error(), "deadline") {
		t.Fatalf("dial to silent server err = %v, want ctx deadline", err)
	}
	if time.Since(start) > 5*time.Second {
		t.Fatal("dial ignored ctx and hung")
	}
}

// M8: after close() the dialer refuses new sessions instead of
// resurrecting them on a shut-down outbound; rotate (network
// change) is not close and keeps dialing.
func TestHTTPHTDialerClosed(t *testing.T) {
	_, _, serverPub := genV2Key(t)
	tunnelServer := newHTTPHTTestServer(serverPub)
	httpServer := httptest.NewServer(tunnelServer)
	defer httpServer.Close()
	addr := strings.TrimPrefix(httpServer.URL, "http://")
	dialer := newHTTPHTDialer(v2MaskOptions{enabled: true}, addr, serverPub,
		func(ctx context.Context) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "tcp", addr)
		})
	dialer.rotate()
	conn, err := dialer.dial(context.Background())
	if err != nil {
		t.Fatalf("dial after rotate: %v", err)
	}
	conn.Close()
	dialer.close()
	if _, err := dialer.dial(context.Background()); err == nil {
		t.Fatal("dial after close succeeded")
	}
}

// M8: push/pull requests carry GetBody so the transport can
// replay an unwritten request on a fresh connection; the replay
// yields the same bytes and ContentLength matches.
func TestHTTPHTRequestGetBody(t *testing.T) {
	_, _, serverPub := genV2Key(t)
	dialer := newHTTPHTDialer(v2MaskOptions{enabled: true}, "example.com", serverPub,
		func(ctx context.Context) (net.Conn, error) { return nil, net.ErrClosed })
	defer dialer.close()
	c := &httphtConn{d: dialer, ctx: context.Background()}
	body := []byte("push-bytes")
	req, err := c.newPostRequest(httphtPush, 3, body)
	if err != nil {
		t.Fatal(err)
	}
	if req.GetBody == nil {
		t.Fatal("GetBody is nil: request cannot be replayed")
	}
	if req.ContentLength != int64(len(body)) {
		t.Fatalf("ContentLength = %d, want %d", req.ContentLength, len(body))
	}
	for i := 0; i < 2; i++ {
		rc, err := req.GetBody()
		if err != nil {
			t.Fatal(err)
		}
		got, err := io.ReadAll(rc)
		rc.Close()
		if err != nil || string(got) != string(body) {
			t.Fatalf("GetBody replay %d = %q, %v", i, got, err)
		}
	}
}

// H3: a request-construction failure must not leak the token
// URL into the error (it reaches logs). An unparseable mask host
// makes NewRequestWithContext fail with the full token URL in a
// *url.Error; post must strip it like the round-trip path does.
func TestHTTPHTTokenNotInError(t *testing.T) {
	_, _, serverPub := genV2Key(t)
	dialer := newHTTPHTDialer(
		v2MaskOptions{enabled: true, host: "exa mple.com"},
		"127.0.0.1:443", serverPub,
		func(ctx context.Context) (net.Conn, error) { return nil, net.ErrClosed })
	defer dialer.close()
	c := &httphtConn{d: dialer, hc: dialer.gen.hc, ctx: context.Background()}
	_, err := c.post(httphtPull, 0, nil)
	if err == nil {
		t.Fatal("post with unparseable host succeeded")
	}
	if strings.Contains(err.Error(), "://") ||
		strings.Contains(err.Error(), "exa") {
		t.Fatalf("error leaks token URL: %v", err)
	}
}

package sudoku

// httpht: the sudoku v2 HTTP tunnel. One session connection rides
// plain HTTP(S) requests so it can pass a CDN or reverse proxy:
// upstream bytes go in POST bodies ("pushes", numbered, several in
// flight, the server reorders), downstream bytes stream back in the
// body of one long-lived POST at a time ("pulls", numbered, each
// taking over where the last ended). Every request path is a fresh
// token that hides the session id, kind and sequence:
//
//	token  = base64url(nonce(12) | masked(21) | tag(8) | padding(0..15))
//	masked = sid(16) | kind(1) | seq(4)   XOR SHAKE256(k | nonce)
//	tag    = HMAC-SHA256(k, nonce | masked)[:8]
//	k      = SHA-256("tsudoku httpht" | server public key, as configured)
//
// kind 0 is a push, kind 1 a pull. A push body is at most 256KiB,
// at most 16 pushes may be unanswered, and the server answers a
// pull for 20-40 seconds before ending it. Written from the
// protocol specification for wire compatibility with
// mihomo/tsudoku; the connection plumbing is Rift's own.

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.org/x/crypto/sha3"
)

const (
	httphtPush = 0
	httphtPull = 1

	httphtMaxPush   = 256 << 10 // bytes per push body
	httphtMaxBuffer = 1 << 20   // queued bytes per direction before writers wait
	httphtWindow    = 16        // pushes allowed unanswered
	httphtPushers   = 4         // push requests in flight per connection
)

type errHTTPHTStatus struct{ code int }

func (e errHTTPHTStatus) Error() string {
	return "sudoku: httpmask tunnel: unexpected HTTP status " + strconv.Itoa(e.code) +
		" (server may not have HTTP mask enabled)"
}

// httphtDialer opens tunnel connections to one server. All of them
// share one HTTP client, so over HTTP/2 they share one TCP
// connection. The transport dials through dialTCP (the outbound's
// configured dialer, detour included) whatever host the URL names:
// host is only the Host header and TLS SNI, the connection always
// goes to the configured server.
type httphtDialer struct {
	base    string // scheme://host/ prefix, token appended per request
	key     []byte
	mask    v2MaskOptions
	host    string
	dialTCP func(ctx context.Context) (net.Conn, error)

	mu     sync.Mutex
	gen    *httphtGen
	closed bool // close() ran: no new sessions (M8)
}

// httphtGen is one generation of HTTP client/transport. Rotating
// to a fresh generation (network change, idle release) keeps new
// sessions off connections bound to the old network while live
// sessions finish on theirs.
type httphtGen struct {
	hc *http.Client
	tr *http.Transport
}

func newHTTPHTDialer(mask v2MaskOptions, serverAddr string, serverKey string, dialTCP func(ctx context.Context) (net.Conn, error)) *httphtDialer {
	scheme := "http"
	if mask.tls {
		scheme = "https"
	}
	host := mask.host
	if host == "" {
		host = serverAddr
	}
	// A bare IPv6 literal is not a URL authority; bracket it so
	// the request line and Host header stay well-formed.
	if ip := net.ParseIP(host); ip != nil && strings.Contains(host, ":") {
		host = "[" + host + "]"
	}
	k := sha256.Sum256([]byte("tsudoku httpht" + strings.TrimSpace(serverKey)))
	d := &httphtDialer{
		base:    scheme + "://" + host + "/",
		key:     k[:],
		mask:    mask,
		host:    host,
		dialTCP: dialTCP,
	}
	d.gen = d.newGen()
	return d
}

func (d *httphtDialer) newGen() *httphtGen {
	tr := &http.Transport{
		Proxy:               nil,
		ForceAttemptHTTP2:   true,
		MaxIdleConnsPerHost: 2*httphtPushers + 2,
		IdleConnTimeout:     90 * time.Second,
		DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
			return d.dialTCP(ctx)
		},
	}
	if d.mask.tls {
		tr.TLSClientConfig = &tls.Config{
			MinVersion: tls.VersionTLS12,
			ServerName: hostOnly(d.host),
		}
	}
	return &httphtGen{
		tr: tr,
		hc: &http.Client{
			Transport: tr,
			// A redirect would drop the token path; fail
			// on the status instead of following it.
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return http.ErrUseLastResponse
			},
		},
	}
}

// rotate swaps in a fresh transport generation and closes the old
// one's idle connections, now and again after in-flight requests
// have had time to unwind back into its pool.
func (d *httphtDialer) rotate() {
	d.mu.Lock()
	old := d.gen
	d.gen = d.newGen()
	d.mu.Unlock()
	old.tr.CloseIdleConnections()
	time.AfterFunc(5*time.Second, old.tr.CloseIdleConnections)
}

// hostOnly strips an optional :port from a host[:port] override for
// use as TLS SNI. IPv6 literals keep their brackets off.
func hostOnly(host string) string {
	if h, _, err := net.SplitHostPort(host); err == nil {
		return h
	}
	return strings.Trim(host, "[]")
}

// close ends the dialer for good (outbound shutdown): later
// dials fail instead of resurrecting sessions on a dead outbound.
// Network changes and idle release use rotate, not close.
func (d *httphtDialer) close() {
	d.mu.Lock()
	d.closed = true
	d.mu.Unlock()
	d.rotate()
}

var errHTTPHTDialerClosed = errors.New("sudoku: httpmask tunnel: dialer closed")

// dial opens a tunnel connection and waits for the first pull to
// answer 200 before returning (H1). Returning at once made every
// dial look successful: the pool installed the session, its
// negative cache never engaged, and a server without the mask (or
// a dead middlebox) was retried at full rate by every open while
// the real failure surfaced late on read/write. Waiting for the
// first pull's response head proves the tunnel is up; a failure
// or ctx ending fails the dial, so the pool's dial-error cache
// (muxDialErrTTL) shares it with later opens as backoff.
func (d *httphtDialer) dial(ctx context.Context) (net.Conn, error) {
	d.mu.Lock()
	gen := d.gen
	closed := d.closed
	d.mu.Unlock()
	if closed {
		return nil, errHTTPHTDialerClosed
	}
	c := &httphtConn{
		d:     d,
		hc:    gen.hc,
		acks:  make(map[uint32]bool),
		ready: make(chan error, 1),
	}
	if _, err := rand.Read(c.sid[:]); err != nil {
		return nil, err
	}
	c.ctx, c.cancel = context.WithCancel(context.Background())
	c.cond.L = &c.mu
	c.rcond.L = &c.mu
	go c.pullLoop()
	for i := 0; i < httphtPushers; i++ {
		go c.pushLoop()
	}
	select {
	case err := <-c.ready:
		if err != nil {
			c.Close()
			return nil, err
		}
		return c, nil
	case <-ctx.Done():
		c.Close()
		return nil, fmt.Errorf(
			"sudoku: httpmask tunnel: dial: %w "+
				"(server may not have HTTP mask enabled)", ctx.Err())
	}
}

func (d *httphtDialer) token(sid [16]byte, kind byte, seq uint32) string {
	var nonce [12]byte
	_, _ = rand.Read(nonce[:])
	fields := make([]byte, 0, 21)
	fields = append(fields, sid[:]...)
	fields = append(fields, kind)
	fields = binary.BigEndian.AppendUint32(fields, seq)
	shake := sha3.NewShake256()
	shake.Write(d.key)
	shake.Write(nonce[:])
	ks := make([]byte, len(fields))
	_, _ = shake.Read(ks)
	for i := range fields {
		fields[i] ^= ks[i]
	}
	body := append(nonce[:], fields...)
	mac := hmac.New(sha256.New, d.key)
	mac.Write(body)
	body = mac.Sum(body)[:len(body)+8]
	var pad [1]byte
	_, _ = rand.Read(pad[:])
	n := int(pad[0] & 15)
	body = append(body, make([]byte, n)...)
	_, _ = rand.Read(body[len(body)-n:])
	return base64.RawURLEncoding.EncodeToString(body)
}

// httphtConn is one carried session connection.
type httphtConn struct {
	d      *httphtDialer
	hc     *http.Client
	sid    [16]byte
	ctx    context.Context
	cancel context.CancelFunc

	// ready receives the first pull's outcome exactly once
	// (nil on its 200 head); dial waits on it (H1).
	ready     chan error
	readyOnce sync.Once

	mu    sync.Mutex
	cond  sync.Cond // write side: queue room, acks, failure
	rcond sync.Cond // read side: data, failure, deadline
	wbuf  []byte    // written, not yet pushed
	seq   uint32    // next push sequence
	low   uint32    // oldest push not yet answered
	acks  map[uint32]bool
	rbuf  []byte // pulled, not yet read
	err   error

	readDeadline  time.Time
	writeDeadline time.Time
}

// stripTokenURL unwraps a *url.Error to its cause: the URL it
// carries embeds the session token and must never reach a log
// (H3). Both request construction and the round trip can produce
// one, so both go through here.
func stripTokenURL(err error) error {
	var urlErr *url.Error
	if errors.As(err, &urlErr) {
		return urlErr.Err
	}
	return err
}

// newPostRequest builds one push/pull request. GetBody is set
// from the in-memory body so the transport can replay the
// request when a pooled connection turns out dead (M8): without
// it a push on a stale HTTP/2 connection failed the whole
// session instead of retrying on a fresh one. The transport
// only replays a POST it has not written yet, so the reused
// token never reaches the server twice.
func (c *httphtConn) newPostRequest(kind byte, seq uint32, body []byte) (*http.Request, error) {
	var reader io.Reader
	if body != nil {
		reader = bytes.NewReader(body)
	}
	req, err := http.NewRequestWithContext(c.ctx, http.MethodPost,
		c.d.base+c.d.token(c.sid, kind, seq), reader)
	if err != nil {
		return nil, fmt.Errorf(
			"sudoku: httpmask tunnel: %w "+
				"(server may not have HTTP mask enabled)",
			stripTokenURL(err))
	}
	req.ContentLength = int64(len(body))
	req.GetBody = func() (io.ReadCloser, error) {
		return io.NopCloser(bytes.NewReader(body)), nil
	}
	req.Header.Set("Content-Type", "application/octet-stream")
	req.Header.Set("Accept", "*/*")
	req.Header.Set("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36")
	return req, nil
}

func (c *httphtConn) post(kind byte, seq uint32, body []byte) (*http.Response, error) {
	req, err := c.newPostRequest(kind, seq, body)
	if err != nil {
		return nil, err
	}
	resp, err := c.hc.Do(req)
	if err != nil {
		return nil, fmt.Errorf(
			"sudoku: httpmask tunnel: %w "+
				"(server may not have HTTP mask enabled)",
			stripTokenURL(err))
	}
	if resp.StatusCode != http.StatusOK {
		resp.Body.Close()
		return nil, errHTTPHTStatus{code: resp.StatusCode}
	}
	return resp, nil
}

// signalReady reports the first pull's outcome to a waiting
// dial, exactly once (H1). Later pulls and failures after a
// successful first pull are no-ops here.
func (c *httphtConn) signalReady(err error) {
	if c.ready == nil {
		return // not dialed (tests construct conns directly)
	}
	c.readyOnce.Do(func() { c.ready <- err })
}

// pullLoop keeps one pull open at a time. A pull that ends cleanly
// (the server rotates them) is followed by the next sequence; any
// failure ends the connection.
func (c *httphtConn) pullLoop() {
	buf := make([]byte, 32<<10)
	for seq := uint32(0); ; seq++ {
		started := time.Now()
		resp, err := c.post(httphtPull, seq, nil)
		if err == nil {
			// 200 head received: the tunnel is up, dial may
			// return before any downstream byte arrives.
			c.signalReady(nil)
			for {
				var n int
				n, err = resp.Body.Read(buf)
				if n > 0 {
					c.mu.Lock()
					for len(c.rbuf) >= httphtMaxBuffer && c.err == nil {
						c.rcond.Wait()
					}
					if c.err != nil {
						c.mu.Unlock()
						resp.Body.Close()
						return
					}
					c.rbuf = append(c.rbuf, buf[:n]...)
					c.rcond.Broadcast()
					c.mu.Unlock()
				}
				if err != nil {
					break
				}
			}
			resp.Body.Close()
			if err == io.EOF {
				// A pull that ends almost at once is a
				// middlebox answering empty 200s, not the
				// server's 20-40s rotation: back off
				// instead of spinning POSTs.
				if time.Since(started) < time.Second {
					select {
					case <-time.After(time.Second):
					case <-c.ctx.Done():
						c.fail(net.ErrClosed)
						return
					}
				}
				continue
			}
		}
		c.fail(err)
		return
	}
}

// pushLoop sends queued bytes, one push at a time; httphtPushers
// loops keep that many in flight, never past the server window.
func (c *httphtConn) pushLoop() {
	for {
		c.mu.Lock()
		for (len(c.wbuf) == 0 || c.seq-c.low >= httphtWindow) && c.err == nil {
			c.cond.Wait()
		}
		if c.err != nil {
			c.mu.Unlock()
			return
		}
		n := min(len(c.wbuf), httphtMaxPush)
		body := bytes.Clone(c.wbuf[:n])
		seq := c.seq
		c.wbuf = append(c.wbuf[:0], c.wbuf[n:]...)
		c.seq++
		c.cond.Broadcast() // room for writers
		c.mu.Unlock()

		resp, err := c.post(httphtPush, seq, body)
		if err != nil {
			c.fail(err)
			return
		}
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 64<<10))
		resp.Body.Close()
		c.answered(seq)
	}
}

func (c *httphtConn) answered(seq uint32) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.acks[seq] = true
	for c.acks[c.low] {
		delete(c.acks, c.low)
		c.low++
	}
	c.cond.Broadcast()
}

func (c *httphtConn) fail(err error) {
	// A push failure before the first pull answers must also
	// unblock a waiting dial (H1), with the real cause.
	c.signalReady(err)
	c.mu.Lock()
	if c.err == nil {
		c.err = err
		c.cancel()
		c.cond.Broadcast()
		c.rcond.Broadcast()
	}
	c.mu.Unlock()
}

func (c *httphtConn) Read(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	for len(c.rbuf) == 0 {
		if c.err != nil {
			return 0, c.err
		}
		if !c.readDeadline.IsZero() {
			remain := time.Until(c.readDeadline)
			if remain <= 0 {
				return 0, errHTTPHTTimeout{}
			}
			timer := time.AfterFunc(remain, func() {
				c.mu.Lock()
				c.rcond.Broadcast()
				c.mu.Unlock()
			})
			c.rcond.Wait()
			timer.Stop()
		} else {
			c.rcond.Wait()
		}
	}
	n := copy(p, c.rbuf)
	c.rbuf = append(c.rbuf[:0], c.rbuf[n:]...)
	c.rcond.Broadcast() // room for the pull loop
	return n, nil
}

// Write queues p for the pushers, waiting while too much is queued.
func (c *httphtConn) Write(p []byte) (int, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if !c.writeDeadline.IsZero() && !time.Now().Before(c.writeDeadline) {
		return 0, errHTTPHTTimeout{}
	}
	for len(c.wbuf) >= httphtMaxBuffer && c.err == nil {
		if !c.writeDeadline.IsZero() {
			remain := time.Until(c.writeDeadline)
			if remain <= 0 {
				return 0, errHTTPHTTimeout{}
			}
			timer := time.AfterFunc(remain, func() {
				c.mu.Lock()
				c.cond.Broadcast()
				c.mu.Unlock()
			})
			c.cond.Wait()
			timer.Stop()
		} else {
			c.cond.Wait()
		}
	}
	if c.err != nil {
		return 0, c.err
	}
	c.wbuf = append(c.wbuf, p...)
	c.cond.Broadcast()
	return len(p), nil
}

func (c *httphtConn) Close() error {
	c.fail(net.ErrClosed)
	return nil
}

func (c *httphtConn) LocalAddr() net.Addr  { return httphtAddr("httpht") }
func (c *httphtConn) RemoteAddr() net.Addr { return httphtAddr(c.d.base) }

func (c *httphtConn) SetDeadline(t time.Time) error {
	c.mu.Lock()
	c.readDeadline = t
	c.writeDeadline = t
	c.rcond.Broadcast()
	c.cond.Broadcast()
	c.mu.Unlock()
	return nil
}

func (c *httphtConn) SetReadDeadline(t time.Time) error {
	c.mu.Lock()
	c.readDeadline = t
	c.rcond.Broadcast()
	c.mu.Unlock()
	return nil
}

func (c *httphtConn) SetWriteDeadline(t time.Time) error {
	c.mu.Lock()
	c.writeDeadline = t
	c.cond.Broadcast()
	c.mu.Unlock()
	return nil
}

type httphtAddr string

func (a httphtAddr) Network() string { return "httpht" }
func (a httphtAddr) String() string  { return string(a) }

type errHTTPHTTimeout struct{}

func (errHTTPHTTimeout) Error() string   { return "sudoku: httpmask tunnel: i/o timeout" +
		" (server may not have HTTP mask enabled)" }
func (errHTTPHTTimeout) Timeout() bool   { return true }
func (errHTTPHTTimeout) Temporary() bool { return true }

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
	"io"
	"net"
	"net/http"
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

var errHTTPHTStatus = errors.New("sudoku: httpmask tunnel: unexpected HTTP status")

// httphtDialer opens tunnel connections to one server. All of them
// share one HTTP client, so over HTTP/2 they share one TCP
// connection. The transport dials through dialTCP (the outbound's
// configured dialer, detour included) whatever host the URL names:
// host is only the Host header and TLS SNI, the connection always
// goes to the configured server.
type httphtDialer struct {
	base string // scheme://host/ prefix, token appended per request
	key  []byte
	hc   *http.Client
	tr   *http.Transport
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
	tr := &http.Transport{
		Proxy:               nil,
		ForceAttemptHTTP2:   true,
		MaxIdleConnsPerHost: 2*httphtPushers + 2,
		IdleConnTimeout:     90 * time.Second,
		DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
			return dialTCP(ctx)
		},
	}
	if mask.tls {
		tr.TLSClientConfig = &tls.Config{
			MinVersion: tls.VersionTLS12,
			ServerName: hostOnly(host),
		}
	}
	k := sha256.Sum256([]byte("tsudoku httpht" + strings.TrimSpace(serverKey)))
	return &httphtDialer{
		base: scheme + "://" + host + "/",
		key:  k[:],
		hc: &http.Client{
			Transport: tr,
			// A redirect would drop the token path; fail
			// on the status instead of following it.
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return http.ErrUseLastResponse
			},
		},
		tr: tr,
	}
}

// hostOnly strips an optional :port from a host[:port] override for
// use as TLS SNI. IPv6 literals keep their brackets off.
func hostOnly(host string) string {
	if h, _, err := net.SplitHostPort(host); err == nil {
		return h
	}
	return strings.Trim(host, "[]")
}

func (d *httphtDialer) close() {
	d.tr.CloseIdleConnections()
}

// dial returns a tunnel connection at once; the requests run in the
// background and failures surface on Read and Write.
func (d *httphtDialer) dial() (net.Conn, error) {
	c := &httphtConn{d: d, acks: make(map[uint32]bool)}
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
	return c, nil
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
	sid    [16]byte
	ctx    context.Context
	cancel context.CancelFunc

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

func (c *httphtConn) post(kind byte, seq uint32, body []byte) (*http.Response, error) {
	var reader io.Reader
	if body != nil {
		reader = bytes.NewReader(body)
	}
	req, err := http.NewRequestWithContext(c.ctx, http.MethodPost,
		c.d.base+c.d.token(c.sid, kind, seq), reader)
	if err != nil {
		return nil, err
	}
	if body == nil {
		req.ContentLength = 0
	}
	req.Header.Set("Content-Type", "application/octet-stream")
	req.Header.Set("Accept", "*/*")
	req.Header.Set("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36")
	resp, err := c.d.hc.Do(req)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode != http.StatusOK {
		resp.Body.Close()
		return nil, errHTTPHTStatus
	}
	return resp, nil
}

// pullLoop keeps one pull open at a time. A pull that ends cleanly
// (the server rotates them) is followed by the next sequence; any
// failure ends the connection.
func (c *httphtConn) pullLoop() {
	buf := make([]byte, 32<<10)
	for seq := uint32(0); ; seq++ {
		resp, err := c.post(httphtPull, seq, nil)
		if err == nil {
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

func (errHTTPHTTimeout) Error() string   { return "sudoku: httpmask tunnel: i/o timeout" }
func (errHTTPHTTimeout) Timeout() bool   { return true }
func (errHTTPHTTimeout) Temporary() bool { return true }

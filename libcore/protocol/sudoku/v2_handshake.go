package sudoku

// Sudoku v2 handshake: a Noise-style transcript over X25519.
//
// key is the user's private key and server_key the server's public
// key, both raw 32 bytes in base64 RawURLEncoding (43 chars). The
// UID naming the user is SHA256(private key)[:8].
//
//	client hello: E | masked head | masked body | tag, ASCII encoded
//	  head = uid(8) | uint16be len(body)
//	  body = uint64be unixMilli | extensions (0x00 | len | padding)
//	server hello: F | masked head | masked body | tag, ASCII encoded
//	  head = uint16be len(body), body = extensions
//
// The client sends its hello with its first data and never waits
// for the server hello (0-RTT); the server hello is verified on the
// first read. c2s is known once the client hello is built, s2c once
// the server hello verifies; both key the packed data plane.

import (
	"context"
	"crypto/ecdh"
	"crypto/hmac"
	crand "crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"strings"
	"sync"
	"time"

	"golang.org/x/crypto/hkdf"
	"golang.org/x/crypto/sha3"
)

const (
	tsuTagSize    = 16
	tsuMaxBody    = 1024
	v2HelloWait   = 15 * time.Second
	v2WriteChunk  = 32 << 10
	tsuProtocolID = "tsudoku/1"
)

var errV2Auth = errors.New("sudoku: v2 handshake failed")

// v2Config is everything a v2 client needs, derived once at
// outbound construction.
type v2Config struct {
	priv           *ecdh.PrivateKey
	serverPub      *ecdh.PublicKey
	serverPubBytes []byte
	uid            [8]byte
	ss             []byte // X25519(userPriv, serverPub), fixed per node
	layout         tsuLayout
	rate           float64
	upASCII        *tsuASCII
	downASCII      *tsuASCII
}

func parseV2Key(field, s string) ([]byte, error) {
	b, err := base64.RawURLEncoding.Strict().DecodeString(strings.TrimSpace(s))
	if err != nil || len(b) != 32 {
		return nil, fmt.Errorf("sudoku: %s must be a 32-byte X25519 key in base64url (43 chars)", field)
	}
	return b, nil
}

func newV2Config(key, serverKey string, layout tsuLayout, rate float64) (*v2Config, error) {
	privBytes, err := parseV2Key("key", key)
	if err != nil {
		return nil, err
	}
	priv, err := ecdh.X25519().NewPrivateKey(privBytes)
	if err != nil {
		return nil, fmt.Errorf("sudoku: key: %w", err)
	}
	pubBytes, err := parseV2Key("server_key", serverKey)
	if err != nil {
		return nil, err
	}
	serverPub, err := ecdh.X25519().NewPublicKey(pubBytes)
	if err != nil {
		return nil, fmt.Errorf("sudoku: server_key: %w", err)
	}
	ss, err := priv.ECDH(serverPub)
	if err != nil {
		return nil, fmt.Errorf("sudoku: server_key is not a usable X25519 public key: %w", err)
	}
	sum := sha256.Sum256(privBytes)
	cfg := &v2Config{
		priv:           priv,
		serverPub:      serverPub,
		serverPubBytes: pubBytes,
		ss:             ss,
		layout:         layout,
		rate:           rate,
		upASCII:        newTsuASCII(pubBytes, "tsudoku ascii up"),
		downASCII:      newTsuASCII(pubBytes, "tsudoku ascii down"),
	}
	copy(cfg.uid[:], sum[:8])
	return cfg, nil
}

// tsuTranscript is the Noise symmetric state: h hashes everything
// sent, ck chains every Diffie-Hellman result.
type tsuTranscript struct {
	h, ck []byte
}

func newTsuTranscript(serverPub []byte) *tsuTranscript {
	sum := sha256.Sum256(append([]byte(tsuProtocolID), serverPub...))
	return &tsuTranscript{
		h:  append([]byte(nil), sum[:]...),
		ck: append([]byte(nil), sum[:]...),
	}
}

func (t *tsuTranscript) absorb(b []byte) {
	h := sha256.New()
	h.Write(t.h)
	h.Write(b)
	t.h = h.Sum(nil)
}

// mix chains a Diffie-Hellman result into ck and returns a fresh
// key: prk = HKDF-Extract(salt=ck, IKM=dh), ck = Expand(prk,"ck"),
// key = Expand(prk,"k").
func (t *tsuTranscript) mix(dh []byte) []byte {
	prk := hkdf.Extract(sha256.New, dh, t.ck)
	t.ck = tsuExpand(prk, "ck")
	return tsuExpand(prk, "k")
}

func (t *tsuTranscript) key(label string) []byte {
	return tsuExpand(t.ck, label)
}

// tag authenticates the transcript so far plus b.
func (t *tsuTranscript) tag(k, b []byte) []byte {
	m := hmac.New(sha256.New, k)
	m.Write(t.h)
	m.Write(b)
	return m.Sum(nil)[:tsuTagSize]
}

func tsuExpand(prk []byte, label string) []byte {
	k := make([]byte, 32)
	io.ReadFull(hkdf.Expand(sha256.New, prk, []byte(label)), k)
	return k
}

// tsuXor masks b in place with SHAKE256(label || k). Every k masks
// one message only, so no nonce is needed.
func tsuXor(k []byte, label string, b []byte) {
	s := sha3.NewShake256()
	s.Write([]byte(label))
	s.Write(k)
	ks := make([]byte, len(b))
	s.Read(ks)
	for i := range b {
		b[i] ^= ks[i]
	}
}

// v2Hello is a built client hello plus the means to verify the
// server's answer.
type v2Hello struct {
	wire []byte // ASCII-encoded client hello, sent with first data
	c2s  []byte
	// finish verifies the server hello read from r and returns the
	// s2c key and any raw bytes read past the hello (already part
	// of the packed stream, possibly a partial group).
	finish func(r io.Reader) (s2c, rest []byte, err error)
}

func (c *v2Config) buildHello() (*v2Hello, error) {
	eph, err := ecdh.X25519().GenerateKey(crand.Reader)
	if err != nil {
		return nil, err
	}
	var pad [1]byte
	if _, err := io.ReadFull(crand.Reader, pad[:]); err != nil {
		return nil, err
	}
	return c.helloWith(eph, time.Now().UnixMilli(), int(pad[0]))
}

// helloWith builds a client hello from a given ephemeral key,
// timestamp and extension padding length (0..255). Split out so
// tests can inject fixed values.
func (c *v2Config) helloWith(eph *ecdh.PrivateKey, unixMilli int64, extPad int) (*v2Hello, error) {
	es, err := eph.ECDH(c.serverPub)
	if err != nil {
		return nil, err
	}
	body := make([]byte, 8+2+extPad)
	binary.BigEndian.PutUint64(body, uint64(unixMilli))
	body[8] = 0x00 // padding extension
	body[9] = byte(extPad)

	t := newTsuTranscript(c.serverPubBytes)
	msg := append([]byte(nil), eph.PublicKey().Bytes()...)
	t.absorb(msg)
	k := t.mix(es)
	head := binary.BigEndian.AppendUint16(append([]byte(nil), c.uid[:]...), uint16(len(body)))
	tsuXor(k, "head", head)
	t.absorb(head)
	k = t.mix(c.ss)
	tsuXor(k, "body", body)
	tag := t.tag(k, body)
	msg = append(append(append(msg, head...), body...), tag...)
	t.absorb(msg[32+10:]) // masked body || tag
	c2s := t.key("c2s")

	finish := func(r io.Reader) ([]byte, []byte, error) {
		tt := *t // absorb/mix replace h and ck; the copy is safe
		reader := &tsuASCIIReader{r: r, dec: c.downASCII.newDecoder(c.layout)}
		m := make([]byte, 34)
		if err := reader.full(m); err != nil {
			return nil, nil, err
		}
		serverEph, err := ecdh.X25519().NewPublicKey(m[:32])
		if err != nil {
			return nil, nil, errV2Auth
		}
		tt.absorb(m[:32])
		ee, err1 := eph.ECDH(serverEph)
		se, err2 := c.priv.ECDH(serverEph)
		if err1 != nil || err2 != nil {
			return nil, nil, errV2Auth
		}
		tt.mix(ee)
		k := tt.mix(se)
		tt.absorb(m[32:]) // masked head
		head := append([]byte(nil), m[32:]...)
		tsuXor(k, "head", head)
		n := int(binary.BigEndian.Uint16(head))
		if n > tsuMaxBody {
			return nil, nil, errV2Auth
		}
		body := make([]byte, n+tsuTagSize)
		if err := reader.full(body); err != nil {
			return nil, nil, err
		}
		if !hmac.Equal(tt.tag(k, body[:n]), body[n:]) {
			return nil, nil, errV2Auth
		}
		tt.absorb(body)
		return tt.key("s2c"), reader.rest(), nil
	}
	return &v2Hello{
		wire:   c.upASCII.newEncoder(c.layout, c.rate).append(nil, msg),
		c2s:    c2s,
		finish: finish,
	}, nil
}

// tsuASCIIReader decodes exactly the plaintext of one ASCII message
// from a stream and keeps the raw bytes read past it.
type tsuASCIIReader struct {
	r   io.Reader
	dec *tsuASCIIDecoder
	raw []byte
	buf [4096]byte
}

func (a *tsuASCIIReader) full(dst []byte) error {
	for got := 0; got < len(dst); {
		if len(a.raw) == 0 {
			n, err := a.r.Read(a.buf[:])
			if n == 0 {
				if err == nil || err == io.EOF {
					err = io.ErrUnexpectedEOF
				}
				return err
			}
			a.raw = a.buf[:n]
		}
		n, used, err := a.dec.decode(dst[got:], a.raw)
		if err != nil {
			return err
		}
		got += n
		a.raw = a.raw[used:]
	}
	return nil
}

func (a *tsuASCIIReader) rest() []byte {
	if len(a.raw) == 0 {
		return nil
	}
	return append([]byte(nil), a.raw...)
}

// v2SessionConn is one established (or establishing) v2 session: a
// net.Conn whose payload travels through the packed codec. The
// client hello rides in front of the first write; the server hello
// is verified by the first read.
//
// The handshake read carries a deadline (15s, or the dial context's
// if sooner) set as a read deadline only, so the 0-RTT write path
// is never cut by it; it is cleared once the server hello verifies.
// A session whose server never answers is then also caught by the
// mux keepalive (ping unanswered for 30s).
type v2SessionConn struct {
	net.Conn
	cfg   *v2Config
	enc   *tsuPackedEncoder
	dec   *tsuPackedDecoder // nil until the server hello verifies
	hello *v2Hello

	wmu sync.Mutex
	out []byte // encoded output; holds the client hello until sent

	rmu     sync.Mutex
	in      []byte // raw bytes read along with the server hello
	part    []byte // raw partial group (<5 bytes)
	extra   []byte // decoded bytes a short read could not take
	readErr error  // error to report once extra is drained
	readBuf []byte
	decBuf  []byte
}

func newV2SessionConn(raw net.Conn, cfg *v2Config, ctx context.Context) (*v2SessionConn, error) {
	hello, err := cfg.buildHello()
	if err != nil {
		return nil, err
	}
	deadline := time.Now().Add(v2HelloWait)
	if ctxDeadline, ok := ctx.Deadline(); ok && ctxDeadline.Before(deadline) {
		deadline = ctxDeadline
	}
	_ = raw.SetReadDeadline(deadline)
	return &v2SessionConn{
		Conn:    raw,
		cfg:     cfg,
		enc:     newTsuPackedEncoder(hello.c2s, "tsudoku packed up", hello.c2s, false, cfg.layout, cfg.rate),
		hello:   hello,
		out:     hello.wire,
		readBuf: make([]byte, 32<<10),
		decBuf:  make([]byte, 32<<10+64),
	}, nil
}

func (c *v2SessionConn) Write(p []byte) (int, error) {
	c.wmu.Lock()
	defer c.wmu.Unlock()
	if len(p) == 0 {
		if len(c.out) > 0 {
			if err := writeAll(c.Conn, c.out); err != nil {
				return 0, err
			}
			c.out = c.out[:0]
		}
		return 0, nil
	}
	// Writes of one chunk at most are blurred; bulk writes are cut
	// into segments by TCP anyway and stay free of the cost.
	blur := len(p) <= v2WriteChunk
	written := 0
	for written < len(p) {
		chunk := p[written:min(len(p), written+v2WriteChunk)]
		c.out = c.enc.append(c.out, chunk, blur)
		if err := writeAll(c.Conn, c.out); err != nil {
			return written, err
		}
		c.out = c.out[:0]
		written += len(chunk)
	}
	return written, nil
}

func (c *v2SessionConn) Read(p []byte) (int, error) {
	c.rmu.Lock()
	defer c.rmu.Unlock()
	if len(p) == 0 {
		return 0, nil
	}
	if c.dec == nil {
		s2c, rest, err := c.hello.finish(c.Conn)
		if err != nil {
			return 0, err
		}
		c.dec = newTsuPackedDecoder(s2c, "tsudoku packed down", c.hello.c2s, true, c.cfg.layout)
		c.in = rest
		_ = c.Conn.SetReadDeadline(time.Time{})
	}
	for {
		if len(c.extra) > 0 {
			n := copy(p, c.extra)
			c.extra = c.extra[n:]
			return n, nil
		}
		if c.readErr != nil {
			return 0, c.readErr
		}
		var chunk []byte
		var rerr error
		if len(c.in) > 0 {
			chunk, c.in = c.in, nil
		} else {
			n, err := c.Conn.Read(c.readBuf)
			chunk, rerr = c.readBuf[:n], err
		}
		if len(chunk) > 0 {
			buf := append(c.part, chunk...)
			whole := len(buf) / 5 * 5
			m, derr := c.dec.decode(c.decBuf, buf[:whole])
			c.part = append(c.part[:0], buf[whole:]...)
			if m > 0 {
				c.extra = append(c.extra[:0], c.decBuf[:m]...)
			}
			if derr != nil {
				c.readErr = derr
			} else if rerr != nil {
				c.readErr = rerr
			}
			continue
		}
		if rerr != nil {
			return 0, rerr
		}
	}
}

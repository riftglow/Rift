package sudoku

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/hmac"
	crand "crypto/rand"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"io"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

func genV2Key(t *testing.T) (priv *ecdh.PrivateKey, privStr, pubStr string) {
	t.Helper()
	priv, err := ecdh.X25519().GenerateKey(crand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return priv,
		base64.RawURLEncoding.EncodeToString(priv.Bytes()),
		base64.RawURLEncoding.EncodeToString(priv.PublicKey().Bytes())
}

func TestTsuStreamDeterminism(t *testing.T) {
	key := []byte("0123456789abcdef0123456789abcdef")
	a := newTsuStream(key, "tsudoku packed up").Perm(288)
	b := newTsuStream(key, "tsudoku packed up").Perm(288)
	seen := make([]bool, 288)
	for i, v := range a {
		if v != b[i] {
			t.Fatalf("Perm not deterministic at %d: %d != %d", i, v, b[i])
		}
		if v < 0 || v >= 288 || seen[v] {
			t.Fatalf("Perm is not a permutation: value %d at %d", v, i)
		}
		seen[v] = true
	}
	c := newTsuStream(key, "tsudoku packed down").Perm(288)
	same := true
	for i := range a {
		if a[i] != c[i] {
			same = false
		}
	}
	if same {
		t.Fatal("different labels produced the same permutation")
	}
	s1, s2 := newTsuStream(key, "x"), newTsuStream(key, "x")
	for i := 0; i < 1000; i++ {
		v1, v2 := s1.Intn(31), s2.Intn(31)
		if v1 != v2 || v1 < 0 || v1 >= 31 {
			t.Fatalf("Intn mismatch/range at %d: %d %d", i, v1, v2)
		}
	}
}

func TestTsuTemplates(t *testing.T) {
	templates := tsuTemplates()
	if len(templates) != 32 {
		t.Fatalf("universal templates = %d, want 32", len(templates))
	}
	if templates[0] != [5]uint8{0, 1, 4, 10, 15} {
		t.Fatalf("first template = %v, want {0 1 4 10 15}", templates[0])
	}
	if templates[31] != [5]uint8{3, 6, 9, 12, 13} {
		t.Fatalf("last template = %v, want {3 6 9 12 13}", templates[31])
	}
	grids := allGrids()
	for _, tmpl := range templates {
		seen := make(map[uint16]bool, 288)
		for i := range grids {
			seen[projectSymbol(&grids[i], &tmpl)] = true
		}
		if len(seen) != 288 {
			t.Fatalf("template %v projection has %d symbols, want 288", tmpl, len(seen))
		}
	}
	if len(tsuAlphabet) != 93 {
		t.Fatalf("alphabet = %d bytes, want 93", len(tsuAlphabet))
	}
	for i := 1; i < len(tsuAlphabet); i++ {
		if tsuAlphabet[i] <= tsuAlphabet[i-1] {
			t.Fatal("alphabet not strictly ascending")
		}
	}
}

func TestTsuASCIIRoundTrip(t *testing.T) {
	key := []byte("server-public-key-material-32byt")
	data := append(allBytes(), allBytes()...)
	for _, layout := range []tsuLayout{layoutDense, layoutLowEntropy} {
		for _, rate := range []float64{0, 0.5} {
			table := newTsuASCII(key, "tsudoku ascii up")
			wire := table.newEncoder(layout, rate).append(nil, data)
			if layout == layoutDense {
				for _, b := range wire {
					if _, _, ok := tsuClassify(layoutDense, b); !ok {
						t.Fatalf("dense wire byte %#x outside alphabet", b)
					}
				}
			} else if tsuLayoutOf(wire[0]) != layoutLowEntropy {
				t.Fatalf("low-entropy stream starts with dense byte %#x", wire[0])
			}
			// Feed one byte at a time.
			dec := table.newDecoder(layout)
			out := make([]byte, len(data))
			got := 0
			for i := 0; i < len(wire) && got < len(data); i++ {
				n, used, err := dec.decode(out[got:], wire[i:i+1])
				if err != nil {
					t.Fatalf("layout %d rate %v: decode: %v", layout, rate, err)
				}
				if used != 1 {
					t.Fatalf("layout %d rate %v: consumed %d of 1 byte", layout, rate, used)
				}
				got += n
			}
			if got != len(data) || !bytes.Equal(out, data) {
				t.Fatalf("layout %d rate %v: round trip mismatch (got %d)", layout, rate, got)
			}
		}
	}
}

func TestTsuPackedRoundTrip(t *testing.T) {
	c2s := []byte("c2s-key-material-32-bytes-long!!")
	s2c := []byte("s2c-key-material-32-bytes-long!!")
	pattern := func(n int) []byte {
		out := make([]byte, n)
		for i := range out {
			out[i] = byte(i*31 + i>>8)
		}
		return out
	}
	for _, layout := range []tsuLayout{layoutDense, layoutLowEntropy} {
		// Cross two epoch boundaries in uneven appends, with
		// padding and blur.
		enc := newTsuPackedEncoder(c2s, "tsudoku packed up", c2s, false, layout, 0.3)
		dec := newTsuPackedDecoder(c2s, "tsudoku packed up", c2s, false, layout)
		var data, wire []byte
		for _, n := range []int{100, 10000, 16384, 7777, 1} {
			chunk := pattern(n)
			data = append(data, chunk...)
			wire = enc.append(wire, chunk, true)
		}
		if len(wire)%5 != 0 {
			t.Fatalf("layout %d: wire length %d not a multiple of 5", layout, len(wire))
		}
		out := make([]byte, len(wire))
		m, err := dec.decode(out, wire)
		if err != nil {
			t.Fatalf("layout %d: decode: %v", layout, err)
		}
		if !bytes.Equal(out[:m], data) {
			t.Fatalf("layout %d: round trip mismatch (%d vs %d bytes)", layout, m, len(data))
		}

		// Exact epoch boundary at rate 0: 16384 symbols, then a
		// fresh template for the next byte.
		enc = newTsuPackedEncoder(s2c, "tsudoku packed down", c2s, true, layout, 0)
		dec = newTsuPackedDecoder(s2c, "tsudoku packed down", c2s, true, layout)
		epoch := pattern(tsuEpochSymbols)
		wire = enc.append(nil, epoch, false)
		if len(wire) != tsuEpochSymbols/4*5 {
			t.Fatalf("layout %d: epoch wire = %d, want %d", layout, len(wire), tsuEpochSymbols/4*5)
		}
		wire = enc.append(wire, []byte{0xAB}, false)
		out = make([]byte, len(wire))
		m, err = dec.decode(out, wire)
		if err != nil || m != tsuEpochSymbols+1 || !bytes.Equal(out[:tsuEpochSymbols], epoch) || out[tsuEpochSymbols] != 0xAB {
			t.Fatalf("layout %d: epoch boundary mismatch m=%d err=%v", layout, m, err)
		}
	}
	// LowEntropy rejects groups off the alphabet and ranks past 288^4.
	dec := newTsuPackedDecoder(c2s, "tsudoku packed up", c2s, false, layoutLowEntropy)
	if _, err := dec.decode(make([]byte, 8), []byte{0xFF, 0xFF, 0xFF, 0xFF, 0xFF}); err == nil {
		t.Fatal("off-alphabet group accepted")
	}
	maxDigit := tsuAlphabet[92]
	if _, err := dec.decode(make([]byte, 8), []byte{maxDigit, maxDigit, maxDigit, maxDigit, maxDigit}); err == nil {
		t.Fatal("rank-overflow group accepted")
	}
}

func TestV2ConfigErrors(t *testing.T) {
	_, userPriv, _ := genV2Key(t)
	_, _, serverPub := genV2Key(t)
	if _, err := newV2Config("abc", serverPub, layoutDense, 0); err == nil {
		t.Fatal("short key accepted")
	}
	if _, err := newV2Config(userPriv+"=", serverPub, layoutDense, 0); err == nil {
		t.Fatal("padded key accepted")
	}
	if _, err := newV2Config(userPriv, "not-base64!!", layoutDense, 0); err == nil {
		t.Fatal("bad server_key accepted")
	}
	// All-zero public key is a low-order point: ECDH must fail.
	zero := base64.RawURLEncoding.EncodeToString(make([]byte, 32))
	if _, err := newV2Config(userPriv, zero, layoutDense, 0); err == nil {
		t.Fatal("low-order server_key accepted")
	}
	cfg, err := newV2Config(userPriv, serverPub, layoutLowEntropy, 0.25)
	if err != nil {
		t.Fatal(err)
	}
	if len(cfg.ss) != 32 || len(cfg.uid) != 8 {
		t.Fatalf("bad derived material: ss %d uid %d", len(cfg.ss), len(cfg.uid))
	}
}

func TestV2OptionsErrors(t *testing.T) {
	rate := 1.5
	conns0, conns65 := 0, 65
	cases := []struct {
		name    string
		options OutboundOptions
		wantErr bool
	}{
		{"defaults", OutboundOptions{}, false},
		{"force", OutboundOptions{UDPMode: "force"}, true},
		{"udp bogus", OutboundOptions{UDPMode: "sometimes"}, true},
		{"udp off", OutboundOptions{UDPMode: "off"}, false},
		{"httpmask on", OutboundOptions{HTTPMask: &HTTPMaskOptions{}}, false},
		{"httpmask tls host", OutboundOptions{HTTPMask: &HTTPMaskOptions{TLS: true, Host: "example.com:443"}}, false},
		{"httpmask disabled", OutboundOptions{HTTPMask: &HTTPMaskOptions{Disable: true}}, false},
		{"httpmask disabled with mode", OutboundOptions{HTTPMask: &HTTPMaskOptions{Disable: true, Mode: "stream"}}, false},
		{"httpmask mode", OutboundOptions{HTTPMask: &HTTPMaskOptions{Mode: "legacy"}}, true},
		{"httpmask path_root", OutboundOptions{HTTPMask: &HTTPMaskOptions{PathRoot: "abc"}}, true},
		{"httpmask multiplex", OutboundOptions{HTTPMask: &HTTPMaskOptions{Multiplex: "on"}}, true},
		{"httpmask host slash", OutboundOptions{HTTPMask: &HTTPMaskOptions{Host: "example.com/x"}}, true},
		{"httpmask host space", OutboundOptions{HTTPMask: &HTTPMaskOptions{Host: "exa mple.com"}}, true},
		{"httpmask enabled false", OutboundOptions{HTTPMask: &HTTPMaskOptions{Enabled: boolPtr(false)}}, false},
		{"httpmask host query", OutboundOptions{HTTPMask: &HTTPMaskOptions{Host: "example.com?x"}}, true},
		{"httpmask host userinfo", OutboundOptions{HTTPMask: &HTTPMaskOptions{Host: "user@example.com"}}, true},
		{"httpmask host bad port", OutboundOptions{HTTPMask: &HTTPMaskOptions{Host: "example.com:99999"}}, true},
		{"httpmask host ipv6", OutboundOptions{HTTPMask: &HTTPMaskOptions{Host: "[::1]:443"}}, false},
		{"http_mask enabled", OutboundOptions{HTTPMaskAlias: &HTTPMaskOptions{Enabled: boolPtr(true)}}, false},
		{"http_mask absent-enabled", OutboundOptions{HTTPMaskAlias: &HTTPMaskOptions{}}, false},
		{"httpmask both same", OutboundOptions{HTTPMask: &HTTPMaskOptions{Host: "example.com"}, HTTPMaskAlias: &HTTPMaskOptions{Enabled: boolPtr(true), Host: "example.com"}}, false},
		{"httpmask both differ", OutboundOptions{HTTPMask: &HTTPMaskOptions{Host: "example.com"}, HTTPMaskAlias: &HTTPMaskOptions{Enabled: boolPtr(true), Host: "other.example.com"}}, true},
		{"httpmask both normalized same", OutboundOptions{HTTPMask: &HTTPMaskOptions{Host: " example.com "}, HTTPMaskAlias: &HTTPMaskOptions{Enabled: boolPtr(true), Mode: "legacy", Host: "example.com", Multiplex: "off"}}, false},
		{"httpmask disabled side stale", OutboundOptions{HTTPMask: &HTTPMaskOptions{Disable: true, Host: "old.example.com"}, HTTPMaskAlias: &HTTPMaskOptions{Host: "new.example.com"}}, false},
		{"httpmask explicit flag conflict", OutboundOptions{HTTPMask: &HTTPMaskOptions{Disable: true, Host: "example.com"}, HTTPMaskAlias: &HTTPMaskOptions{Enabled: boolPtr(true), Host: "example.com"}}, true},
		{"httpmask alias implicit off copy", OutboundOptions{HTTPMask: &HTTPMaskOptions{Host: "example.com"}, HTTPMaskAlias: &HTTPMaskOptions{Host: "other.example.com"}}, false},
		{"directional table", OutboundOptions{TableType: "up_ascii_down_entropy"}, true},
		{"entropy table", OutboundOptions{TableType: "prefer_entropy"}, false},
		{"rate too big", OutboundOptions{PaddingRate: &rate}, true},
		{"conns 0", OutboundOptions{Conns: &conns0}, true},
		{"conns 65", OutboundOptions{Conns: &conns65}, true},
	}
	for _, tc := range cases {
		_, _, _, _, _, err := parseV2Options(tc.options)
		if tc.wantErr && err == nil {
			t.Errorf("%s: accepted, want error", tc.name)
		}
		if !tc.wantErr && err != nil {
			t.Errorf("%s: rejected: %v", tc.name, err)
		}
	}
	layout, _, conns, mask, udpOff, err := parseV2Options(OutboundOptions{TableType: "entropy"})
	if err != nil || layout != layoutLowEntropy || conns != 2 || mask.enabled || udpOff {
		t.Fatalf("entropy defaults: layout %d conns %d mask %+v err %v", layout, conns, mask, err)
	}
	_, _, _, mask, _, err = parseV2Options(OutboundOptions{
		HTTPMask: &HTTPMaskOptions{TLS: true, Host: " example.com:443 "},
	})
	if err != nil || !mask.enabled || !mask.tls || mask.host != "example.com:443" {
		t.Fatalf("httpmask resolve: mask %+v err %v", mask, err)
	}
	_, _, _, mask, _, err = parseV2Options(OutboundOptions{
		HTTPMask: &HTTPMaskOptions{Enabled: boolPtr(false)},
	})
	if err != nil || mask.enabled {
		t.Fatalf("httpmask enabled:false: mask %+v err %v", mask, err)
	}
}

// udp_mode "off" must mean no UDP: TCP-only advertisement and
// fast explicit failure on both UDP entry points, not datagrams
// silently riding the session (378).
func TestV2UDPOff(t *testing.T) {
	_, _, _, _, udpOff, err := parseV2Options(OutboundOptions{UDPMode: " OFF "})
	if err != nil || !udpOff {
		t.Fatalf("off parse: udpOff %v err %v", udpOff, err)
	}
	_, userPriv, _ := genV2Key(t)
	_, _, serverPub := genV2Key(t)
	out, err := newV2Outbound(context.Background(), nil, "test", OutboundOptions{
		ServerOptions: option.ServerOptions{Server: "127.0.0.1", ServerPort: 443},
		Key:           userPriv,
		ServerKey:     serverPub,
		UDPMode:       "off",
	})
	if err != nil {
		t.Fatal(err)
	}
	if got := out.Network(); len(got) != 1 || got[0] != N.NetworkTCP {
		t.Fatalf("off networks = %v, want TCP only", got)
	}
	dest := M.Socksaddr{Addr: netip.MustParseAddr("8.8.8.8"), Port: 53}
	if _, err := out.DialContext(context.Background(), N.NetworkUDP, dest); err == nil {
		t.Fatal("UDP dial accepted with udp_mode off")
	}
	if _, err := out.ListenPacket(context.Background(), dest); err == nil {
		t.Fatal("ListenPacket accepted with udp_mode off")
	}
}

func boolPtr(b bool) *bool { return &b }

// v2TestServer is the server side of the handshake, for tests only:
// it verifies a client hello exactly as a tsudoku server would and
// answers with a server hello, so the client implementation is
// checked against an independent reading of the specification.
type v2TestServer struct {
	priv        *ecdh.PrivateKey
	userPub     *ecdh.PublicKey
	layout      tsuLayout
	expectedUID [8]byte
	replyEph    *ecdh.PrivateKey // optional, for deterministic tests
}

func (s *v2TestServer) acceptHello(r io.Reader) (replyWire, c2s, s2c, rest []byte, err error) {
	pubBytes := s.priv.PublicKey().Bytes()
	up := newTsuASCII(pubBytes, "tsudoku ascii up")
	down := newTsuASCII(pubBytes, "tsudoku ascii down")
	reader := &tsuASCIIReader{r: r, dec: up.newDecoder(s.layout)}
	m := make([]byte, 42)
	if err := reader.full(m); err != nil {
		return nil, nil, nil, nil, err
	}
	clientEph, err := ecdh.X25519().NewPublicKey(m[:32])
	if err != nil {
		return nil, nil, nil, nil, errV2Auth
	}
	es, err := s.priv.ECDH(clientEph)
	if err != nil {
		return nil, nil, nil, nil, errV2Auth
	}
	t := newTsuTranscript(pubBytes)
	t.absorb(m[:32])
	k := t.mix(es)
	t.absorb(m[32:]) // masked head
	head := append([]byte(nil), m[32:]...)
	tsuXor(k, "head", head)
	if !bytes.Equal(head[:8], s.expectedUID[:]) {
		return nil, nil, nil, nil, errors.New("uid mismatch")
	}
	n := int(binary.BigEndian.Uint16(head[8:]))
	if n < 10 || n > tsuMaxBody {
		return nil, nil, nil, nil, errV2Auth
	}
	ss, err := s.priv.ECDH(s.userPub)
	if err != nil {
		return nil, nil, nil, nil, err
	}
	k = t.mix(ss)
	body := make([]byte, n+tsuTagSize)
	if err := reader.full(body); err != nil {
		return nil, nil, nil, nil, err
	}
	if !hmac.Equal(t.tag(k, body[:n]), body[n:]) {
		return nil, nil, nil, nil, errV2Auth
	}
	t.absorb(body)
	plain := append([]byte(nil), body[:n]...)
	tsuXor(k, "body", plain)
	if plain[8] != 0 || int(plain[9]) != n-10 {
		return nil, nil, nil, nil, errors.New("bad client extensions")
	}
	c2s = t.key("c2s")

	f := s.replyEph
	if f == nil {
		f, err = ecdh.X25519().GenerateKey(crand.Reader)
		if err != nil {
			return nil, nil, nil, nil, err
		}
	}
	ee, err := f.ECDH(clientEph)
	if err != nil {
		return nil, nil, nil, nil, err
	}
	se, err := f.ECDH(s.userPub)
	if err != nil {
		return nil, nil, nil, nil, err
	}
	msg := append([]byte(nil), f.PublicKey().Bytes()...)
	t.absorb(msg)
	t.mix(ee)
	k = t.mix(se)
	replyBody := []byte{0, 0}
	rhead := binary.BigEndian.AppendUint16(nil, uint16(len(replyBody)))
	tsuXor(k, "head", rhead)
	t.absorb(rhead)
	tsuXor(k, "body", replyBody)
	tag := t.tag(k, replyBody)
	msg = append(append(append(msg, rhead...), replyBody...), tag...)
	t.absorb(msg[34:]) // masked body || tag
	s2c = t.key("s2c")
	replyWire = down.newEncoder(s.layout, 0).append(nil, msg)
	return replyWire, c2s, s2c, reader.rest(), nil
}

func (s *v2TestServer) accept(raw net.Conn) (*muxSession, error) {
	replyWire, c2s, s2c, rest, err := s.acceptHello(raw)
	if err != nil {
		return nil, err
	}
	sc := &v2SessionConn{
		Conn:    raw,
		enc:     newTsuPackedEncoder(s2c, "tsudoku packed down", c2s, true, s.layout, 0),
		dec:     newTsuPackedDecoder(c2s, "tsudoku packed up", c2s, false, s.layout),
		out:     replyWire,
		in:      rest,
		readBuf: make([]byte, 32<<10),
		decBuf:  make([]byte, 32<<10+64),
	}
	return newMuxSessionMode(sc, false), nil
}

func serveV2Echo(raw net.Conn, server *v2TestServer) {
	sess, err := server.accept(raw)
	if err != nil {
		raw.Close()
		return
	}
	for {
		st, err := sess.Accept()
		if err != nil {
			return
		}
		go func(st *muxStream) {
			if st.kind == kindDatagram {
				for {
					msg, err := st.ReadDatagram()
					if err != nil {
						return
					}
					_ = st.WriteDatagram(msg)
				}
			}
			_, _ = io.Copy(st, st)
			st.Close()
		}(st)
	}
}

func TestV2HandshakeGolden(t *testing.T) {
	for _, layout := range []tsuLayout{layoutDense, layoutLowEntropy} {
		serverPriv, _, serverPub := genV2Key(t)
		userPriv, userPrivStr, _ := genV2Key(t)
		cfg, err := newV2Config(userPrivStr, serverPub, layout, 0)
		if err != nil {
			t.Fatal(err)
		}
		ephC, _, _ := genV2Key(t)
		ephS, _, _ := genV2Key(t)
		hello, err := cfg.helloWith(ephC, time.Now().UnixMilli(), 0)
		if err != nil {
			t.Fatal(err)
		}
		server := &v2TestServer{
			priv:        serverPriv,
			userPub:     userPriv.PublicKey(),
			layout:      layout,
			expectedUID: cfg.uid,
			replyEph:    ephS,
		}
		replyWire, c2s, s2c, rest, err := server.acceptHello(bytes.NewReader(hello.wire))
		if err != nil {
			t.Fatalf("layout %d: server rejected client hello: %v", layout, err)
		}
		if len(rest) != 0 {
			t.Fatalf("layout %d: %d raw bytes past client hello", layout, len(rest))
		}
		if !bytes.Equal(c2s, hello.c2s) {
			t.Fatalf("layout %d: c2s mismatch", layout)
		}
		gotS2C, rest, err := hello.finish(bytes.NewReader(replyWire))
		if err != nil {
			t.Fatalf("layout %d: client rejected server hello: %v", layout, err)
		}
		if len(rest) != 0 || !bytes.Equal(gotS2C, s2c) {
			t.Fatalf("layout %d: s2c mismatch", layout)
		}
		// A tampered server hello must not verify.
		tampered := append([]byte(nil), replyWire...)
		tampered[len(tampered)/2] ^= 0x01
		if _, _, err := hello.finish(bytes.NewReader(tampered)); err == nil {
			t.Fatalf("layout %d: tampered server hello accepted", layout)
		}
	}
}

func newV2EchoPool(t *testing.T, layout tsuLayout, rate float64, conns int) (*v2Pool, *atomic.Int32) {
	t.Helper()
	serverPriv, _, serverPub := genV2Key(t)
	userPriv, userPrivStr, _ := genV2Key(t)
	cfg, err := newV2Config(userPrivStr, serverPub, layout, rate)
	if err != nil {
		t.Fatal(err)
	}
	server := &v2TestServer{
		priv:        serverPriv,
		userPub:     userPriv.PublicKey(),
		layout:      layout,
		expectedUID: cfg.uid,
	}
	var dials atomic.Int32
	pool := newV2Pool(cfg, conns, func(ctx context.Context) (net.Conn, error) {
		dials.Add(1)
		client, srv := net.Pipe()
		go serveV2Echo(srv, server)
		return client, nil
	})
	return pool, &dials
}

func TestV2MuxEcho(t *testing.T) {
	for _, layout := range []tsuLayout{layoutDense, layoutLowEntropy} {
		pool, _ := newV2EchoPool(t, layout, 0.2, 2)
		addrBuf, err := encodeSocksaddr(M.Socksaddr{Addr: netip.MustParseAddr("127.0.0.1"), Port: 80})
		if err != nil {
			t.Fatal(err)
		}
		st, err := pool.open(context.Background(), kindStream, addrBuf)
		if err != nil {
			t.Fatalf("layout %d: open: %v", layout, err)
		}
		_ = st.SetDeadline(time.Now().Add(15 * time.Second))
		if _, err := st.Write([]byte("hello sudoku")); err != nil {
			t.Fatalf("layout %d: write: %v", layout, err)
		}
		buf := make([]byte, 12)
		if _, err := io.ReadFull(st, buf); err != nil || string(buf) != "hello sudoku" {
			t.Fatalf("layout %d: echo = %q, %v", layout, buf, err)
		}
		// 300KiB exceeds the 256KiB window: exercises credit and
		// Window frames in both directions.
		big := make([]byte, 300<<10)
		for i := range big {
			big[i] = byte(i*17 + i>>10)
		}
		writeErr := make(chan error, 1)
		go func() {
			_, err := st.Write(big)
			writeErr <- err
		}()
		echo := make([]byte, len(big))
		if _, err := io.ReadFull(st, echo); err != nil {
			t.Fatalf("layout %d: big read: %v", layout, err)
		}
		if err := <-writeErr; err != nil {
			t.Fatalf("layout %d: big write: %v", layout, err)
		}
		if !bytes.Equal(echo, big) {
			t.Fatalf("layout %d: big echo mismatch", layout)
		}
		if err := st.CloseWrite(); err != nil {
			t.Fatal(err)
		}
		if _, err := st.Read(buf); err != io.EOF {
			t.Fatalf("layout %d: after CloseWrite read err = %v, want EOF", layout, err)
		}
		st.Close()

		// UDP datagram association over the same pool.
		dst, err := pool.open(context.Background(), kindDatagram, nil)
		if err != nil {
			t.Fatalf("layout %d: open datagram: %v", layout, err)
		}
		pc := &v2PacketConn{stream: dst}
		_ = pc.SetReadDeadline(time.Now().Add(10 * time.Second))
		target := &net.UDPAddr{IP: net.ParseIP("8.8.8.8"), Port: 53}
		if _, err := pc.WriteTo([]byte("dns-query"), target); err != nil {
			t.Fatalf("layout %d: udp write: %v", layout, err)
		}
		n, from, err := pc.ReadFrom(buf)
		if err != nil || string(buf[:n]) != "dns-query" || from.String() != "8.8.8.8:53" {
			t.Fatalf("layout %d: udp echo = %q from %v, %v", layout, buf[:n], from, err)
		}
		pc.Close()
		pool.close()
	}
}

func TestV2PoolReplacesDeadSession(t *testing.T) {
	pool, dials := newV2EchoPool(t, layoutDense, 0, 1)
	addrBuf, _ := encodeSocksaddr(M.Socksaddr{Addr: netip.MustParseAddr("127.0.0.1"), Port: 80})
	echo := func() {
		st, err := pool.open(context.Background(), kindStream, addrBuf)
		if err != nil {
			t.Fatal(err)
		}
		_ = st.SetDeadline(time.Now().Add(10 * time.Second))
		if _, err := st.Write([]byte("ping")); err != nil {
			t.Fatal(err)
		}
		buf := make([]byte, 4)
		if _, err := io.ReadFull(st, buf); err != nil || string(buf) != "ping" {
			t.Fatalf("echo = %q, %v", buf, err)
		}
		st.Close()
	}
	echo()
	pool.closeSessions()
	echo()
	if got := dials.Load(); got != 2 {
		t.Fatalf("dials = %d, want 2 (dead session replaced)", got)
	}
	pool.close()
	if _, err := pool.open(context.Background(), kindStream, addrBuf); err == nil {
		t.Fatal("open on closed pool accepted")
	}
}

func TestMuxCreditWindow(t *testing.T) {
	clientEnd, serverEnd := net.Pipe()
	cs := newMuxSession(clientEnd)
	ss := newMuxSessionMode(serverEnd, false)
	defer cs.Close()
	defer ss.Close()
	st, err := cs.Open(kindStream, []byte{0x01, 127, 0, 0, 1, 0, 80})
	if err != nil {
		t.Fatal(err)
	}
	srvSt, err := ss.Accept()
	if err != nil {
		t.Fatal(err)
	}
	_ = st.SetWriteDeadline(time.Now().Add(15 * time.Second))
	_ = srvSt.SetReadDeadline(time.Now().Add(15 * time.Second))
	payload := make([]byte, 300<<10)
	for i := range payload {
		payload[i] = byte(i)
	}
	done := make(chan error, 1)
	go func() {
		_, err := st.Write(payload)
		done <- err
	}()
	// The server does not read: credit (256KiB) must block the
	// 300KiB write.
	select {
	case err := <-done:
		t.Fatalf("write completed without credit: %v", err)
	case <-time.After(300 * time.Millisecond):
	}
	got := make([]byte, len(payload))
	if _, err := io.ReadFull(srvSt, got); err != nil {
		t.Fatal(err)
	}
	if err := <-done; err != nil {
		t.Fatalf("write after Window: %v", err)
	}
	if !bytes.Equal(got, payload) {
		t.Fatal("payload mismatch")
	}
}

func TestMuxFrameTypes(t *testing.T) {
	// Unknown extension types are skipped; Ping is answered.
	clientEnd, serverEnd := net.Pipe()
	cs := newMuxSession(clientEnd)
	pingPayload := []byte{1, 2, 3, 4, 5, 6, 7, 8}
	go func() {
		_, _ = serverEnd.Write(appendMuxFrame(nil, 0x80, 0, []byte("abc")))
		_, _ = serverEnd.Write(appendMuxFrame(nil, framePing, 0, pingPayload))
	}()
	_ = serverEnd.SetReadDeadline(time.Now().Add(10 * time.Second))
	frame := make([]byte, muxHeaderSize+8)
	if _, err := io.ReadFull(serverEnd, frame); err != nil {
		t.Fatal(err)
	}
	if frame[0] != framePong || !bytes.Equal(frame[muxHeaderSize:], pingPayload) {
		t.Fatalf("pong frame = %v", frame)
	}
	// A server Open on a client session is a protocol error.
	go func() {
		_, _ = serverEnd.Write(appendMuxFrame(nil, frameOpen, 2, []byte{kindStream, 0x01, 127, 0, 0, 1, 0, 80}))
	}()
	select {
	case <-cs.done:
	case <-time.After(10 * time.Second):
		t.Fatal("session survived server Open")
	}
	if !errors.Is(cs.Err(), errMuxProtocol) {
		t.Fatalf("session err = %v, want protocol", cs.Err())
	}
	serverEnd.Close()

	// Reserved types 0x08..0x7F kill the session.
	clientEnd, serverEnd = net.Pipe()
	cs = newMuxSession(clientEnd)
	go func() {
		_, _ = serverEnd.Write(appendMuxFrame(nil, 0x08, 0, nil))
	}()
	select {
	case <-cs.done:
	case <-time.After(10 * time.Second):
		t.Fatal("session survived reserved frame type")
	}
	if !errors.Is(cs.Err(), errMuxProtocol) {
		t.Fatalf("session err = %v, want protocol", cs.Err())
	}
	serverEnd.Close()
}

// TestV2HandshakeGoldenVector locks the handshake to fixed keys, a
// fixed timestamp and fixed extension padding. The expected
// plaintext hellos and c2s/s2c values were computed independently
// of this package, with a standalone Python implementation of the
// transcript documented in v2_handshake.go (HKDF/HMAC/SHAKE256 from
// hashlib, X25519 ladder validated against the RFC 7748 Alice
// vector and cross-checked with the Go standard library), so a
// change that alters the wire protocol fails here even if the
// client and the test server drift together.
func TestV2HandshakeGoldenVector(t *testing.T) {
	seq := func(start byte) []byte {
		b := make([]byte, 32)
		for i := range b {
			b[i] = start + byte(i)
		}
		return b
	}
	priv := func(b []byte) *ecdh.PrivateKey {
		k, err := ecdh.X25519().NewPrivateKey(b)
		if err != nil {
			t.Fatal(err)
		}
		return k
	}
	userPriv := priv(seq(0x00))
	serverPriv := priv(seq(0x20))
	ephClient := priv(seq(0x40))
	ephServer := priv(seq(0x60))

	cfg, err := newV2Config(
		base64.RawURLEncoding.EncodeToString(seq(0x00)),
		base64.RawURLEncoding.EncodeToString(serverPriv.PublicKey().Bytes()),
		layoutDense, 0)
	if err != nil {
		t.Fatal(err)
	}
	if got := hex.EncodeToString(cfg.uid[:]); got != "630dcd2966c43366" {
		t.Fatalf("uid = %s, want 630dcd2966c43366", got)
	}
	hello, err := cfg.helloWith(ephClient, 1735689600000, 5)
	if err != nil {
		t.Fatal(err)
	}
	const wantClientHello = "79a631eede1bf9c98f12032cdeadd0e7a079398fc786b88cc846ec89af85a51a" +
		"fbd94fc72a08c5f8dfc7c09300ab80575a69f4b3fc38583ccea98e3018792eb2b9dce3eea9f73ae4c9"
	const wantC2S = "bd7ddfc4e3db4f6a83b044c308de713f80532c515a22204479c12b04ff8525b0"
	const wantServerHello = "675dd574ed7789310b3d2e7681f3790b466c773b1521fecf36577958371ea52f" +
		"e0dd4cad70255f56f6b90d7605084031b770eccb"
	const wantS2C = "71ba995a6db3a19480e8e0cfaf213fe593df0d90dae88febdf8347749ba6900a"

	plain := func(wire []byte, table *tsuASCII, n int) string {
		reader := &tsuASCIIReader{r: bytes.NewReader(wire), dec: table.newDecoder(layoutDense)}
		buf := make([]byte, n)
		if err := reader.full(buf); err != nil {
			t.Fatal(err)
		}
		if rest := reader.rest(); len(rest) != 0 {
			t.Fatalf("%d raw bytes past hello plaintext", len(rest))
		}
		return hex.EncodeToString(buf)
	}
	if got := plain(hello.wire, cfg.upASCII, 73); got != wantClientHello {
		t.Fatalf("client hello plaintext =\n%s\nwant\n%s", got, wantClientHello)
	}
	if got := hex.EncodeToString(hello.c2s); got != wantC2S {
		t.Fatalf("c2s = %s, want %s", got, wantC2S)
	}

	server := &v2TestServer{
		priv:        serverPriv,
		userPub:     userPriv.PublicKey(),
		layout:      layoutDense,
		expectedUID: cfg.uid,
		replyEph:    ephServer,
	}
	replyWire, c2s, s2c, rest, err := server.acceptHello(bytes.NewReader(hello.wire))
	if err != nil {
		t.Fatalf("server rejected golden client hello: %v", err)
	}
	if len(rest) != 0 {
		t.Fatalf("%d raw bytes past client hello", len(rest))
	}
	if got := hex.EncodeToString(c2s); got != wantC2S {
		t.Fatalf("server c2s = %s, want %s", got, wantC2S)
	}
	if got := plain(replyWire, cfg.downASCII, 52); got != wantServerHello {
		t.Fatalf("server hello plaintext =\n%s\nwant\n%s", got, wantServerHello)
	}
	if got := hex.EncodeToString(s2c); got != wantS2C {
		t.Fatalf("s2c = %s, want %s", got, wantS2C)
	}
	gotS2C, rest, err := hello.finish(bytes.NewReader(replyWire))
	if err != nil {
		t.Fatalf("client rejected golden server hello: %v", err)
	}
	if len(rest) != 0 || hex.EncodeToString(gotS2C) != wantS2C {
		t.Fatalf("client s2c = %s, want %s", hex.EncodeToString(gotS2C), wantS2C)
	}
}

func readMuxFrame(t *testing.T, conn net.Conn) (byte, uint32, []byte) {
	t.Helper()
	_ = conn.SetReadDeadline(time.Now().Add(10 * time.Second))
	header := make([]byte, muxHeaderSize)
	if _, err := io.ReadFull(conn, header); err != nil {
		t.Fatalf("read frame header: %v", err)
	}
	payload := make([]byte, binary.BigEndian.Uint16(header[5:]))
	if _, err := io.ReadFull(conn, payload); err != nil {
		t.Fatalf("read frame payload: %v", err)
	}
	return header[0], binary.BigEndian.Uint32(header[1:]), payload
}

// A CloseWrite racing a credit-blocked Write must wake the Write
// with an error, withdraw its unframed remainder, and put Fin
// after the Data already framed, with no Data behind the Fin.
func TestMuxCloseWriteWakesBlockedWrite(t *testing.T) {
	for _, credit := range []int{0, 100} {
		clientEnd, serverEnd := net.Pipe()
		cs := newMuxSession(clientEnd)
		st, err := cs.Open(kindStream, []byte{0x01, 127, 0, 0, 1, 0, 80})
		if err != nil {
			t.Fatal(err)
		}
		st.mu.Lock()
		st.credit = credit
		st.mu.Unlock()

		type result struct {
			n   int
			err error
		}
		done := make(chan result, 1)
		go func() {
			n, err := st.Write(make([]byte, 1000))
			done <- result{n, err}
		}()

		typ, id, _ := readMuxFrame(t, serverEnd)
		if typ != frameOpen || id != st.id {
			t.Fatalf("credit %d: first frame type %d id %d, want Open id %d", credit, typ, id, st.id)
		}
		if credit > 0 {
			typ, id, payload := readMuxFrame(t, serverEnd)
			if typ != frameData || id != st.id || len(payload) != credit {
				t.Fatalf("credit %d: frame type %d id %d len %d, want Data len %d",
					credit, typ, id, len(payload), credit)
			}
		}
		// The remainder has no credit: the Write must be blocked.
		select {
		case r := <-done:
			t.Fatalf("credit %d: write finished without credit: %+v", credit, r)
		case <-time.After(200 * time.Millisecond):
		}

		if err := st.CloseWrite(); err != nil {
			t.Fatal(err)
		}
		select {
		case r := <-done:
			if r.n != credit || !errors.Is(r.err, errWriteClosed) {
				t.Fatalf("credit %d: write = (%d, %v), want (%d, errWriteClosed)", credit, r.n, r.err, credit)
			}
		case <-time.After(10 * time.Second):
			t.Fatalf("credit %d: CloseWrite did not wake the blocked Write", credit)
		}
		typ, id, _ = readMuxFrame(t, serverEnd)
		if typ != frameFin || id != st.id {
			t.Fatalf("credit %d: frame after CloseWrite type %d id %d, want Fin id %d", credit, typ, id, st.id)
		}
		// Nothing, least of all the withdrawn Data, follows the Fin.
		_ = serverEnd.SetReadDeadline(time.Now().Add(200 * time.Millisecond))
		if _, err := serverEnd.Read(make([]byte, 1)); err == nil {
			t.Fatalf("credit %d: bytes arrived after Fin", credit)
		}
		if _, err := st.Write([]byte("late")); !errors.Is(err, errWriteClosed) {
			t.Fatalf("credit %d: write after CloseWrite err = %v", credit, err)
		}
		cs.Close()
		serverEnd.Close()
	}
}

func newV2TestConfig(t *testing.T) (*v2Config, *v2TestServer) {
	t.Helper()
	serverPriv, _, serverPub := genV2Key(t)
	userPriv, userPrivStr, _ := genV2Key(t)
	cfg, err := newV2Config(userPrivStr, serverPub, layoutDense, 0)
	if err != nil {
		t.Fatal(err)
	}
	return cfg, &v2TestServer{
		priv:        serverPriv,
		userPub:     userPriv.PublicKey(),
		layout:      layoutDense,
		expectedUID: cfg.uid,
	}
}

func v2EchoOpen(t *testing.T, pool *v2Pool) *muxStream {
	t.Helper()
	addrBuf, err := encodeSocksaddr(M.Socksaddr{Addr: netip.MustParseAddr("127.0.0.1"), Port: 80})
	if err != nil {
		t.Fatal(err)
	}
	st, err := pool.open(context.Background(), kindStream, addrBuf)
	if err != nil {
		t.Fatal(err)
	}
	_ = st.SetDeadline(time.Now().Add(10 * time.Second))
	return st
}

func v2EchoCheck(t *testing.T, st *muxStream) {
	t.Helper()
	if _, err := st.Write([]byte("ping")); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 4)
	if _, err := io.ReadFull(st, buf); err != nil || string(buf) != "ping" {
		t.Fatalf("echo = %q, %v", buf, err)
	}
}

func poolSlotSession(pool *v2Pool, i int) *muxSession {
	slot := &pool.slots[i]
	slot.mu.Lock()
	defer slot.mu.Unlock()
	return slot.sess
}

func sessionDone(sess *muxSession) bool {
	return muxChanClosed(sess.done)
}

// A retired session replaced in its slot keeps its streams, and a
// pool reset must still reach it.
func TestV2PoolRetiredSessionTracked(t *testing.T) {
	pool, dials := newV2EchoPool(t, layoutDense, 0, 1)
	defer pool.close()

	st1 := v2EchoOpen(t, pool)
	v2EchoCheck(t, st1)
	sess1 := poolSlotSession(pool, 0)

	sess1.mu.Lock()
	sess1.retired = true
	sess1.mu.Unlock()

	st2 := v2EchoOpen(t, pool)
	v2EchoCheck(t, st2)
	sess2 := poolSlotSession(pool, 0)
	if sess2 == sess1 {
		t.Fatal("retired session was not replaced in its slot")
	}
	if got := dials.Load(); got != 2 {
		t.Fatalf("dials = %d, want 2", got)
	}
	v2EchoCheck(t, st1) // the retired session drains its streams

	pool.closeSessions()
	if !sessionDone(sess1) {
		t.Fatal("reset did not reach the retired session")
	}
	if !sessionDone(sess2) {
		t.Fatal("reset did not reach the slot session")
	}
	st3 := v2EchoOpen(t, pool)
	v2EchoCheck(t, st3)
	if got := dials.Load(); got != 3 {
		t.Fatalf("dials = %d, want 3", got)
	}
	st1.Close()
	st2.Close()
	st3.Close()
}

type closeRecorder struct {
	net.Conn
	closed atomic.Bool
}

func (c *closeRecorder) Close() error {
	c.closed.Store(true)
	return c.Conn.Close()
}

// blockingDialPool returns a pool whose first dial blocks until
// release is closed; later dials serve echo at once. The first
// dialed connection is recorded so tests can see it closed.
func blockingDialPool(t *testing.T, conns int) (pool *v2Pool, dials *atomic.Int32, started, release chan struct{}, first *atomic.Pointer[closeRecorder]) {
	t.Helper()
	cfg, server := newV2TestConfig(t)
	dials = &atomic.Int32{}
	started = make(chan struct{})
	release = make(chan struct{})
	first = &atomic.Pointer[closeRecorder]{}
	var once sync.Once
	pool = newV2Pool(cfg, conns, func(ctx context.Context) (net.Conn, error) {
		n := dials.Add(1)
		if n == 1 {
			once.Do(func() { close(started) })
			<-release
		}
		client, srv := net.Pipe()
		go serveV2Echo(srv, server)
		rec := &closeRecorder{Conn: client}
		if n == 1 {
			first.Store(rec)
		}
		return rec, nil
	})
	return pool, dials, started, release, first
}

// pool.close during an in-flight dial: the dialed session must not
// be installed or outlive the pool, and later opens must not dial.
func TestV2PoolCloseDuringDial(t *testing.T) {
	pool, dials, started, release, first := blockingDialPool(t, 1)
	addrBuf, _ := encodeSocksaddr(M.Socksaddr{Addr: netip.MustParseAddr("127.0.0.1"), Port: 80})

	type result struct {
		st  *muxStream
		err error
	}
	done := make(chan result, 1)
	go func() {
		st, err := pool.open(context.Background(), kindStream, addrBuf)
		done <- result{st, err}
	}()
	<-started
	pool.close()
	close(release)

	select {
	case r := <-done:
		if r.err == nil {
			t.Fatal("open racing pool.close succeeded")
		}
	case <-time.After(10 * time.Second):
		t.Fatal("open racing pool.close hung")
	}
	if rec := first.Load(); rec == nil || !rec.closed.Load() {
		t.Fatal("session dialed during pool.close was not closed")
	}
	if _, err := pool.open(context.Background(), kindStream, addrBuf); err == nil {
		t.Fatal("open on closed pool accepted")
	}
	if got := dials.Load(); got != 1 {
		t.Fatalf("dials = %d, want 1 (no dial after close)", got)
	}
}

// closeSessions during an in-flight dial must return at once (a
// network change cannot wait out a dial), close the session that
// dial was building, and let the open retry on a fresh session.
func TestV2PoolResetDuringDial(t *testing.T) {
	pool, dials, started, release, first := blockingDialPool(t, 1)
	defer pool.close()
	addrBuf, _ := encodeSocksaddr(M.Socksaddr{Addr: netip.MustParseAddr("127.0.0.1"), Port: 80})

	type result struct {
		st  *muxStream
		err error
	}
	done := make(chan result, 1)
	go func() {
		st, err := pool.open(context.Background(), kindStream, addrBuf)
		done <- result{st, err}
	}()
	<-started
	resetDone := make(chan struct{})
	go func() {
		pool.closeSessions()
		close(resetDone)
	}()
	select {
	case <-resetDone:
	case <-time.After(10 * time.Second):
		t.Fatal("closeSessions blocked behind an in-flight dial")
	}
	close(release)

	select {
	case r := <-done:
		if r.err != nil {
			t.Fatalf("open after reset during dial: %v", r.err)
		}
		_ = r.st.SetDeadline(time.Now().Add(10 * time.Second))
		v2EchoCheck(t, r.st)
		r.st.Close()
	case <-time.After(10 * time.Second):
		t.Fatal("open after reset during dial hung")
	}
	if rec := first.Load(); rec == nil || !rec.closed.Load() {
		t.Fatal("session dialed across a reset was not closed")
	}
	if got := dials.Load(); got != 2 {
		t.Fatalf("dials = %d, want 2 (reset dial closed, retry dialed)", got)
	}
}

// A dial failure on one slot falls through to the next slot.
func TestV2PoolDialFailureTriesOtherSlot(t *testing.T) {
	cfg, server := newV2TestConfig(t)
	var dials atomic.Int32
	pool := newV2Pool(cfg, 2, func(ctx context.Context) (net.Conn, error) {
		if dials.Add(1) == 1 {
			return nil, errors.New("dial boom")
		}
		client, srv := net.Pipe()
		go serveV2Echo(srv, server)
		return client, nil
	})
	defer pool.close()
	st := v2EchoOpen(t, pool)
	v2EchoCheck(t, st)
	st.Close()
	if got := dials.Load(); got != 2 {
		t.Fatalf("dials = %d, want 2 (first slot failed, second served)", got)
	}

	cfg, _ = newV2TestConfig(t)
	dials.Store(0)
	pool = newV2Pool(cfg, 2, func(ctx context.Context) (net.Conn, error) {
		dials.Add(1)
		return nil, errors.New("dial boom")
	})
	defer pool.close()
	addrBuf, _ := encodeSocksaddr(M.Socksaddr{Addr: netip.MustParseAddr("127.0.0.1"), Port: 80})
	if _, err := pool.open(context.Background(), kindStream, addrBuf); err == nil {
		t.Fatal("open with every dial failing succeeded")
	}
	if got := dials.Load(); got != 2 {
		t.Fatalf("dials = %d, want 2 (both slots tried)", got)
	}
}

// Concurrent opens on an empty slot share the one dial.
func TestV2PoolConcurrentOpenSharesDial(t *testing.T) {
	pool, dials, started, release, _ := blockingDialPool(t, 1)
	defer pool.close()
	addrBuf, _ := encodeSocksaddr(M.Socksaddr{Addr: netip.MustParseAddr("127.0.0.1"), Port: 80})

	type result struct {
		st  *muxStream
		err error
	}
	done := make(chan result, 2)
	for i := 0; i < 2; i++ {
		go func() {
			st, err := pool.open(context.Background(), kindStream, addrBuf)
			done <- result{st, err}
		}()
	}
	<-started
	time.Sleep(100 * time.Millisecond) // let the second open reach the slot
	close(release)
	for i := 0; i < 2; i++ {
		select {
		case r := <-done:
			if r.err != nil {
				t.Fatalf("concurrent open: %v", r.err)
			}
			_ = r.st.SetDeadline(time.Now().Add(10 * time.Second))
			v2EchoCheck(t, r.st)
			r.st.Close()
		case <-time.After(10 * time.Second):
			t.Fatal("concurrent open hung")
		}
	}
	if got := dials.Load(); got != 1 {
		t.Fatalf("dials = %d, want 1 (shared dial)", got)
	}
}

// CloseIdleConnections ends only idle sessions, and
// SetKeepIdleConnections(false) makes a session end when its last
// stream closes instead of pooling; keep=true restores pooling.
func TestV2PoolCloseIdleAndKeepFlag(t *testing.T) {
	pool, dials := newV2EchoPool(t, layoutDense, 0, 1)
	defer pool.close()

	st1 := v2EchoOpen(t, pool)
	v2EchoCheck(t, st1)
	sess1 := poolSlotSession(pool, 0)
	pool.closeIdleConnections()
	if sessionDone(sess1) {
		t.Fatal("CloseIdleConnections killed a session with a live stream")
	}
	v2EchoCheck(t, st1)
	st1.Close()
	pool.closeIdleConnections()
	if !sessionDone(sess1) {
		t.Fatal("CloseIdleConnections left an idle session open")
	}

	st2 := v2EchoOpen(t, pool)
	v2EchoCheck(t, st2)
	sess2 := poolSlotSession(pool, 0)
	pool.setKeepIdleConnections(false)
	if sessionDone(sess2) {
		t.Fatal("SetKeepIdleConnections(false) killed a session with a live stream")
	}
	v2EchoCheck(t, st2)
	st2.Close()
	if !sessionDone(sess2) {
		t.Fatal("session pooled idle despite keep=false")
	}

	st3 := v2EchoOpen(t, pool)
	v2EchoCheck(t, st3)
	sess3 := poolSlotSession(pool, 0)
	pool.setKeepIdleConnections(true)
	st3.Close()
	if sessionDone(sess3) {
		t.Fatal("session ended on stream close despite keep=true")
	}
	st4 := v2EchoOpen(t, pool)
	v2EchoCheck(t, st4)
	if poolSlotSession(pool, 0) != sess3 {
		t.Fatal("idle session was not reused after keep=true")
	}
	if got := dials.Load(); got != 3 {
		t.Fatalf("dials = %d, want 3", got)
	}
	st4.Close()
	pool.setKeepIdleConnections(false)
	if !sessionDone(sess3) {
		t.Fatal("SetKeepIdleConnections(false) left an idle session open")
	}
}

// The v1 outbound has no pool: the idle-keeper and interface
// hooks are no-ops, not panics. (Interface satisfaction itself is
// asserted at compile time in outbound.go.)
func TestOutboundIdleKeeperWithoutPool(t *testing.T) {
	out := &Outbound{}
	out.SetKeepIdleConnections(false)
	out.SetKeepIdleConnections(true)
	out.CloseIdleConnections()
	out.InterfaceUpdated(context.Background())
}

// A failed slot dial is shared: concurrent opens wait on the one
// dial and all get its error, and an open right after gets the same
// error from the negative cache instead of redialing at once. Once
// the cache expires the next open dials again.
func TestV2PoolDialFailureShared(t *testing.T) {
	errDial := errors.New("dial boom")
	release := make(chan struct{})
	var dials atomic.Int32
	pool := newV2Pool(nil, 1, func(ctx context.Context) (net.Conn, error) {
		dials.Add(1)
		<-release
		return nil, errDial
	})
	addrBuf, _ := encodeSocksaddr(M.Socksaddr{Addr: netip.MustParseAddr("127.0.0.1"), Port: 80})
	const opens = 8
	errs := make(chan error, opens)
	var wg sync.WaitGroup
	for i := 0; i < opens; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, err := pool.open(context.Background(), kindStream, addrBuf)
			errs <- err
		}()
	}
	deadline := time.Now().Add(5 * time.Second)
	for dials.Load() == 0 && time.Now().Before(deadline) {
		time.Sleep(time.Millisecond)
	}
	if dials.Load() != 1 {
		t.Fatalf("dials while blocked = %d, want 1", dials.Load())
	}
	time.Sleep(50 * time.Millisecond) // let every open reach the wait
	close(release)
	wg.Wait()
	close(errs)
	for err := range errs {
		if !errors.Is(err, errDial) {
			t.Fatalf("open err = %v, want the shared dial error", err)
		}
	}
	if got := dials.Load(); got != 1 {
		t.Fatalf("dials = %d, want 1 (failure shared, not serial redials)", got)
	}
	if _, err := pool.open(context.Background(), kindStream, addrBuf); !errors.Is(err, errDial) {
		t.Fatalf("cached open err = %v, want the shared dial error", err)
	}
	if got := dials.Load(); got != 1 {
		t.Fatalf("dials after cached failure = %d, want 1", got)
	}
	// Expire the negative cache: the next open dials again.
	slot := &pool.slots[0]
	slot.mu.Lock()
	slot.dialErrAt = time.Now().Add(-muxDialErrTTL - time.Second)
	slot.mu.Unlock()
	if _, err := pool.open(context.Background(), kindStream, addrBuf); !errors.Is(err, errDial) {
		t.Fatalf("open after cache expiry err = %v", err)
	}
	if got := dials.Load(); got != 2 {
		t.Fatalf("dials after cache expiry = %d, want 2", got)
	}
	pool.close()
}

// A network change (closeSessions) clears the negative cache: a
// failure cached on the old network must not fail opens on the
// new one without dialing, and a dial that fails across the
// reset records nothing (its waiter redials on the new network
// instead of sharing the old failure).
func TestV2PoolDialFailureResetClearsCache(t *testing.T) {
	errDial := errors.New("dial boom")
	addrBuf, _ := encodeSocksaddr(M.Socksaddr{Addr: netip.MustParseAddr("127.0.0.1"), Port: 80})

	var dials atomic.Int32
	pool := newV2Pool(nil, 1, func(ctx context.Context) (net.Conn, error) {
		dials.Add(1)
		return nil, errDial
	})
	if _, err := pool.open(context.Background(), kindStream, addrBuf); !errors.Is(err, errDial) {
		t.Fatalf("first open err = %v, want the dial error", err)
	}
	if _, err := pool.open(context.Background(), kindStream, addrBuf); !errors.Is(err, errDial) {
		t.Fatalf("cached open err = %v, want the dial error", err)
	}
	if got := dials.Load(); got != 1 {
		t.Fatalf("dials = %d, want 1 (failure cached)", got)
	}
	pool.closeSessions()
	if _, err := pool.open(context.Background(), kindStream, addrBuf); !errors.Is(err, errDial) {
		t.Fatalf("open after reset err = %v, want the dial error", err)
	}
	if got := dials.Load(); got != 2 {
		t.Fatalf("dials after reset = %d, want 2 (cache cleared, redialed)", got)
	}
	pool.close()

	started := make(chan struct{})
	release := make(chan struct{})
	var dials2 atomic.Int32
	var once sync.Once
	pool2 := newV2Pool(nil, 1, func(ctx context.Context) (net.Conn, error) {
		dials2.Add(1)
		once.Do(func() { close(started) })
		<-release
		return nil, errDial
	})
	defer pool2.close()
	done := make(chan error, 1)
	go func() {
		_, err := pool2.open(context.Background(), kindStream, addrBuf)
		done <- err
	}()
	<-started
	pool2.closeSessions()
	close(release)
	select {
	case err := <-done:
		if !errors.Is(err, errDial) {
			t.Fatalf("open across reset err = %v, want the dial error", err)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("open across reset hung")
	}
	if got := dials2.Load(); got != 2 {
		t.Fatalf("dials across reset = %d, want 2 (old failure not cached, waiter redialed)", got)
	}
}

// The shared dial is detached from the caller that started it:
// cancelling that caller only stops its wait, the dial runs on for
// the next caller, which gets the dial's own outcome.
func TestV2PoolDialDetachedFromCaller(t *testing.T) {
	errDial := errors.New("dial boom")
	started := make(chan struct{})
	release := make(chan struct{})
	var dials atomic.Int32
	var once sync.Once
	pool := newV2Pool(nil, 1, func(ctx context.Context) (net.Conn, error) {
		dials.Add(1)
		once.Do(func() { close(started) })
		select {
		case <-release:
			return nil, errDial
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	})
	addrBuf, _ := encodeSocksaddr(M.Socksaddr{Addr: netip.MustParseAddr("127.0.0.1"), Port: 80})
	ctx, cancel := context.WithCancel(context.Background())
	first := make(chan error, 1)
	go func() {
		_, err := pool.open(ctx, kindStream, addrBuf)
		first <- err
	}()
	<-started
	cancel()
	if err := <-first; !errors.Is(err, context.Canceled) {
		t.Fatalf("cancelled caller err = %v, want context.Canceled", err)
	}
	// Give a wrongly-coupled dial time to abort before the second
	// caller arrives; it would surface as a cached context error.
	time.Sleep(100 * time.Millisecond)
	second := make(chan error, 1)
	go func() {
		_, err := pool.open(context.Background(), kindStream, addrBuf)
		second <- err
	}()
	time.Sleep(50 * time.Millisecond)
	close(release)
	if err := <-second; !errors.Is(err, errDial) {
		t.Fatalf("second caller err = %v, want the dial error", err)
	}
	if got := dials.Load(); got != 1 {
		t.Fatalf("dials = %d, want 1", got)
	}
	pool.close()
}

// An open whose context is already done fails without dialing.
func TestV2PoolOpenCancelledContext(t *testing.T) {
	var dials atomic.Int32
	pool := newV2Pool(nil, 1, func(ctx context.Context) (net.Conn, error) {
		dials.Add(1)
		return nil, errors.New("must not dial")
	})
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := pool.open(ctx, kindStream, nil); !errors.Is(err, context.Canceled) {
		t.Fatalf("open err = %v, want context.Canceled", err)
	}
	if got := dials.Load(); got != 0 {
		t.Fatalf("dials = %d, want 0", got)
	}
	pool.close()
}

// A Window increment beyond window magnitude is a protocol error,
// and credit outstanding is capped at the fixed window.
func TestMuxWindowCreditBounds(t *testing.T) {
	clientEnd, serverEnd := net.Pipe()
	cs := newMuxSession(clientEnd)
	ss := newMuxSessionMode(serverEnd, false)
	defer cs.Close()
	defer ss.Close()
	st, err := cs.Open(kindStream, []byte{0x01, 127, 0, 0, 1, 0, 80})
	if err != nil {
		t.Fatal(err)
	}
	var payload [4]byte
	binary.BigEndian.PutUint32(payload[:], muxMaxWindowInc+1)
	if err := cs.handle(frameWindow, st.id, payload[:]); !errors.Is(err, errMuxProtocol) {
		t.Fatalf("oversize Window err = %v, want errMuxProtocol", err)
	}
	binary.BigEndian.PutUint32(payload[:], muxWindow)
	if err := cs.handle(frameWindow, st.id, payload[:]); err != nil {
		t.Fatalf("window-size Window err = %v", err)
	}
	st.mu.Lock()
	credit := st.credit
	st.mu.Unlock()
	if credit != muxWindow {
		t.Fatalf("credit = %d, want capped at %d", credit, muxWindow)
	}
}

// A v2 UDP datagram too large for one mux frame must fail loudly:
// reporting success for a silently dropped packet makes QUIC
// retransmit the same oversized datagram forever. Exactly at the
// cap (address + payload == muxMaxPayload) still goes through.
func TestV2PacketConnOversizeRejected(t *testing.T) {
	pool, _ := newV2EchoPool(t, layoutDense, 0, 1)
	defer pool.close()
	dst, err := pool.open(context.Background(), kindDatagram, nil)
	if err != nil {
		t.Fatal(err)
	}
	pc := &v2PacketConn{stream: dst}
	defer pc.Close()
	_ = pc.SetReadDeadline(time.Now().Add(10 * time.Second))
	target := &net.UDPAddr{IP: net.ParseIP("8.8.8.8"), Port: 53}
	// IPv4 socksaddr is 7 bytes: one byte over the cap. The error
	// must read as packet-too-big so relays drop just this packet
	// instead of closing the association.
	if n, err := pc.WriteTo(make([]byte, muxMaxPayload-6), target); n != 0 || !N.IsPacketTooBig(err) {
		t.Fatalf("oversize write = %d, %v; want 0 and a packet-too-big error", n, err)
	}
	atCap := make([]byte, muxMaxPayload-7)
	for i := range atCap {
		atCap[i] = byte(i)
	}
	if n, err := pc.WriteTo(atCap, target); err != nil || n != len(atCap) {
		t.Fatalf("at-cap write = %d, %v", n, err)
	}
	buf := make([]byte, muxMaxPayload)
	n, from, err := pc.ReadFrom(buf)
	if err != nil || n != len(atCap) || !bytes.Equal(buf[:n], atCap) || from.String() != "8.8.8.8:53" {
		t.Fatalf("at-cap echo = %d bytes from %v, %v", n, from, err)
	}
}

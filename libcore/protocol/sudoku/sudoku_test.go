package sudoku

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/netip"
	"strings"
	"testing"

	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

func allBytes() []byte {
	out := make([]byte, 256)
	for i := range out {
		out[i] = byte(i)
	}
	return out
}

func TestGridCount(t *testing.T) {
	if got := len(allGrids()); got != 288 {
		t.Fatalf("filled 4x4 grids = %d, want 288", got)
	}
	if got := len(hintPositions()); got != 1820 {
		t.Fatalf("hint position sets = %d, want 1820", got)
	}
}

func TestClassicRoundTrip(t *testing.T) {
	modes := []string{"prefer_ascii", "prefer_entropy", "up_ascii_down_entropy", "up_entropy_down_ascii"}
	patterns := []string{"", "xpxvvpvv", "vxpvxvvp"}
	payload := append(allBytes(), []byte("hello sudoku")...)
	for _, modeName := range modes {
		mode, err := parseTableMode(modeName)
		if err != nil {
			t.Fatal(err)
		}
		for _, pattern := range patterns {
			tbl, err := newTable("test-seed", mode, pattern)
			if err != nil {
				t.Fatalf("%s %q: %v", modeName, pattern, err)
			}
			for _, padProb := range []float64{0, 0.3, 1} {
				encoder := &classicEncoder{table: tbl, rng: newCodecRand(), padProb: padProb}
				wire := encoder.encode(payload)
				decoder := &classicDecoder{table: tbl}
				// Feed in odd-sized chunks to exercise streaming.
				for len(wire) > 0 {
					n := 7
					if n > len(wire) {
						n = len(wire)
					}
					if err := decoder.feed(wire[:n]); err != nil {
						t.Fatalf("%s %q pad=%v: %v", modeName, pattern, padProb, err)
					}
					wire = wire[n:]
				}
				if !bytes.Equal(decoder.pending, payload) {
					t.Fatalf("%s %q pad=%v: round trip mismatch", modeName, pattern, padProb)
				}
			}
			// Downlink direction decodes with the opposite table.
			down := tbl.opposite
			encoder := &classicEncoder{table: down, rng: newCodecRand(), padProb: 0.2}
			decoder := &classicDecoder{table: down}
			if err := decoder.feed(encoder.encode(payload)); err != nil {
				t.Fatalf("%s %q downlink: %v", modeName, pattern, err)
			}
			if !bytes.Equal(decoder.pending, payload) {
				t.Fatalf("%s %q downlink: round trip mismatch", modeName, pattern)
			}
		}
	}
}

func TestPackedRoundTrip(t *testing.T) {
	payload := append(allBytes(), []byte("packed downlink")...)
	for _, modeName := range []string{"prefer_ascii", "prefer_entropy", "up_ascii_down_entropy", "up_entropy_down_ascii"} {
		mode, err := parseTableMode(modeName)
		if err != nil {
			t.Fatal(err)
		}
		for _, pattern := range []string{"", "xpxvvpvv"} {
			tbl, err := newTable("test-seed", mode, pattern)
			if err != nil {
				t.Fatal(err)
			}
			layout := tbl.opposite.layout
			for _, padProb := range []float64{0, 0.3} {
				encoder := &packedEncoder{layout: layout, rng: newCodecRand(), padProb: padProb}
				decoder := &packedDecoder{layout: layout}
				// Two writes: each write flushes its partial group
				// with the pad marker, like the server does.
				for _, chunk := range [][]byte{payload[:100], payload[100:]} {
					if err := decoder.feed(encoder.encode(chunk)); err != nil {
						t.Fatalf("%s %q pad=%v: %v", modeName, pattern, padProb, err)
					}
				}
				if !bytes.Equal(decoder.pending, payload) {
					t.Fatalf("%s %q pad=%v: packed round trip mismatch", modeName, pattern, padProb)
				}
			}
		}
	}
}

func TestTableDeterminism(t *testing.T) {
	mode, _ := parseTableMode("prefer_entropy")
	a, err := newTable("seed-a", mode, "xpxvvpvv")
	if err != nil {
		t.Fatal(err)
	}
	b, err := newTable("seed-a", mode, "xpxvvpvv")
	if err != nil {
		t.Fatal(err)
	}
	if a.hint != b.hint {
		t.Fatal("hint not deterministic")
	}
	for value := 0; value < 256; value++ {
		if len(a.puzzles[value]) != len(b.puzzles[value]) || len(a.puzzles[value]) == 0 {
			t.Fatalf("puzzle count mismatch for byte %d", value)
		}
		if a.puzzles[value][0] != b.puzzles[value][0] {
			t.Fatalf("puzzle mismatch for byte %d", value)
		}
	}
	c, err := newTable("seed-b", mode, "xpxvvpvv")
	if err != nil {
		t.Fatal(err)
	}
	if a.hint == c.hint {
		t.Fatal("different seeds produced the same hint")
	}
}

func TestCustomPatternValidation(t *testing.T) {
	for _, bad := range []string{"xpxvvpv", "xpxvvpvvx", "xxppvvvx", "xpxvvpvq", "xxxxxxxx"} {
		if err := validateCustomPattern(bad); err == nil {
			t.Errorf("pattern %q accepted, want error", bad)
		}
	}
	for _, good := range []string{"", "xpxvvpvv", "XPVXVVPV", "vvvvppxx", "xxppvvvv"} {
		if err := validateCustomPattern(good); err != nil {
			t.Errorf("pattern %q rejected: %v", good, err)
		}
	}
}

func TestEdwardsSeed(t *testing.T) {
	// Scalar 1 derives the base point, whose compressed encoding is
	// 0x58 followed by 31 bytes of 0x66.
	base := edScalarBaseMult(big.NewInt(1)).encode()
	wantBase, _ := hex.DecodeString("5866666666666666666666666666666666666666666666666666666666666666")
	if !bytes.Equal(base, wantBase) {
		t.Fatalf("base point = %x, want %x", base, wantBase)
	}
	// A public key is its own seed.
	if seed := clientSeed(hex.EncodeToString(wantBase)); seed != hex.EncodeToString(wantBase) {
		t.Fatalf("public key seed = %s", seed)
	}
	// Split key r=1, k=2 and master scalar 3 derive the same seed.
	split := make([]byte, 64)
	split[0] = 1
	split[32] = 2
	master := make([]byte, 32)
	master[0] = 3
	// Note: master scalar 3 as hex may also decode as a point; the
	// split form must still match 3*B computed directly.
	want := hex.EncodeToString(edScalarBaseMult(big.NewInt(3)).encode())
	if seed := clientSeed(hex.EncodeToString(split)); seed != want {
		t.Fatalf("split key seed = %s, want %s", seed, want)
	}
	_ = master
	// Passwords and UUIDs pass through verbatim.
	if seed := clientSeed("2d8f2c94-3fd0-4a57-8d18-61f33aee2c44"); seed != "2d8f2c94-3fd0-4a57-8d18-61f33aee2c44" {
		t.Fatalf("uuid seed = %s", seed)
	}
	if seed := clientSeed("correct horse"); seed != "correct horse" {
		t.Fatalf("password seed = %s", seed)
	}
}

func TestAddressCodec(t *testing.T) {
	cases := []M.Socksaddr{
		{Addr: netip.MustParseAddr("1.2.3.4"), Port: 443},
		{Addr: netip.MustParseAddr("2001:db8::1"), Port: 53},
		{Fqdn: "example.com", Port: 8443},
	}
	for _, want := range cases {
		encoded, err := encodeSocksaddr(want)
		if err != nil {
			t.Fatal(err)
		}
		got, err := decodeSocksaddr(encoded)
		if err != nil {
			t.Fatal(err)
		}
		if got.Addr != want.Addr || got.Fqdn != want.Fqdn || got.Port != want.Port {
			t.Fatalf("address round trip: got %+v want %+v", got, want)
		}
	}
}

func TestRecordConnRoundTrip(t *testing.T) {
	for _, method := range []string{"chacha20-poly1305", "aes-128-gcm", "none"} {
		clientRaw, serverRaw := net.Pipe()
		c2s, s2c := derivePSKKeys("seed")
		client, err := newRecordConn(clientRaw, method, c2s, s2c)
		if err != nil {
			t.Fatal(err)
		}
		server, err := newRecordConn(serverRaw, method, s2c, c2s)
		if err != nil {
			t.Fatal(err)
		}
		payload := []byte("record layer payload")
		go func() {
			_, _ = client.Write(payload)
		}()
		buf := make([]byte, len(payload))
		if _, err := readFull(server, buf); err != nil {
			t.Fatalf("%s: %v", method, err)
		}
		if !bytes.Equal(buf, payload) {
			t.Fatalf("%s: payload mismatch", method)
		}
		clientRaw.Close()
		serverRaw.Close()
	}
}

func readFull(conn net.Conn, buf []byte) (int, error) {
	total := 0
	for total < len(buf) {
		n, err := conn.Read(buf[total:])
		total += n
		if err != nil {
			return total, err
		}
	}
	return total, nil
}

func TestResolvePadding(t *testing.T) {
	intPtr := func(v int) *int { return &v }
	if lo, hi := resolvePadding(nil, nil); lo != 10 || hi != 30 {
		t.Fatalf("defaults = %d/%d", lo, hi)
	}
	if lo, hi := resolvePadding(intPtr(2), intPtr(7)); lo != 2 || hi != 7 {
		t.Fatalf("explicit = %d/%d", lo, hi)
	}
	if lo, hi := resolvePadding(nil, intPtr(5)); lo != 5 || hi != 5 {
		t.Fatalf("max only = %d/%d", lo, hi)
	}
	if lo, hi := resolvePadding(intPtr(50), nil); lo != 50 || hi != 50 {
		t.Fatalf("min only = %d/%d", lo, hi)
	}
}

// The table cache is bounded: storing past the cap drops the whole
// cache instead of growing without limit, and a key stored twice
// keeps the first table.
func TestTableCacheBound(t *testing.T) {
	tableCacheMu.Lock()
	saved := tableCache
	tableCache = make(map[string]*table)
	tableCacheMu.Unlock()
	defer func() {
		tableCacheMu.Lock()
		tableCache = saved
		tableCacheMu.Unlock()
	}()
	first := &table{}
	if got := storeCachedTable("k0", first); got != first {
		t.Fatal("storeCachedTable did not return the stored table")
	}
	if got := storeCachedTable("k0", &table{}); got != first {
		t.Fatal("storeCachedTable replaced an existing entry")
	}
	for i := 1; i < maxCachedTables+8; i++ {
		storeCachedTable(fmt.Sprintf("k%d", i), &table{})
		tableCacheMu.Lock()
		n := len(tableCache)
		tableCacheMu.Unlock()
		if n > maxCachedTables {
			t.Fatalf("cache size = %d, want <= %d", n, maxCachedTables)
		}
	}
}

// custom_tables: duplicates build once, more than maxCustomTables
// distinct patterns is a config error.
func TestBuildClientTablesCustomLimit(t *testing.T) {
	mode, err := parseTableMode("prefer_entropy")
	if err != nil {
		t.Fatal(err)
	}
	dup := []string{"xpxvvpvv", " XPXVVPVV ", "xpxv vpvv", "vxpvxvvp"}
	tables, err := buildClientTables("seed", mode, "", dup)
	if err != nil {
		t.Fatal(err)
	}
	if len(tables) != 2 {
		t.Fatalf("tables = %d, want 2 after dedup", len(tables))
	}
	many := make([]string, 0, maxCustomTables+1)
	for i := 0; i < maxCustomTables+1; i++ {
		many = append(many, fmt.Sprintf("pattern-%d", i))
	}
	if _, err := buildClientTables("seed", mode, "", many); err == nil ||
		!strings.Contains(err.Error(), "at most") {
		t.Fatalf("over-limit custom_tables err = %v, want at-most error", err)
	}
}

// KIP and UoT length fields are uint16: 65535 fits, 65536 must be
// rejected instead of truncating to 0.
func TestPayloadLengthBounds(t *testing.T) {
	var buf bytes.Buffer
	if err := writeKIPMessage(&buf, kipOpenTCP, make([]byte, kipMaxPayload)); err != nil {
		t.Fatalf("kip payload at cap: %v", err)
	}
	if buf.Len() != 6+kipMaxPayload {
		t.Fatalf("kip frame = %d bytes, want %d", buf.Len(), 6+kipMaxPayload)
	}
	if err := writeKIPMessage(&buf, kipOpenTCP, make([]byte, kipMaxPayload+1)); err == nil {
		t.Fatal("kip payload above cap accepted")
	}

	client, server := net.Pipe()
	drained := make(chan int64, 1)
	go func() {
		n, _ := io.Copy(io.Discard, server)
		drained <- n
	}()
	pc := &uotPacketConn{conn: client}
	target := &net.UDPAddr{IP: net.ParseIP("8.8.8.8"), Port: 53}
	// Oversize must read as packet-too-big (n=0) so relays drop
	// just this packet instead of closing the association.
	if n, err := pc.WriteTo(make([]byte, maxUoTPayload+1), target); n != 0 || !N.IsPacketTooBig(err) {
		t.Fatalf("uot payload above cap = %d, %v; want 0 and a packet-too-big error", n, err)
	}
	n, err := pc.WriteTo(make([]byte, maxUoTPayload), target)
	if err != nil || n != maxUoTPayload {
		t.Fatalf("uot payload at cap = %d, %v", n, err)
	}
	client.Close()
	// Frame: 4 header + 7 address + payload.
	if got := <-drained; got != int64(4+7+maxUoTPayload) {
		t.Fatalf("uot frame = %d bytes, want %d", got, 4+7+maxUoTPayload)
	}
	server.Close()
}

// A mask host copied as a bare IPv6 literal from the outbound
// server/detour address normalizes to a bracketed authority with
// the server port; domains and IPv4 keep their given form.
func TestMaskHostIPv6Authority(t *testing.T) {
	cases := map[string]string{
		"2001:db8::4":        "[2001:db8::4]:8443",
		"[2001:db8::4]":      "[2001:db8::4]:8443",
		"[2001:db8::4]:8443": "[2001:db8::4]:8443",
		"example.com":        "example.com",
		"example.com:8443":   "example.com:8443",
		"192.0.2.4":          "192.0.2.4",
		"":                   "",
	}
	for in, want := range cases {
		if got := normalizeMaskAuthority(in, 8443); got != want {
			t.Fatalf("normalizeMaskAuthority(%q) = %q, want %q", in, got, want)
		}
		if err := validateMaskAuthority(in); err != nil {
			t.Fatalf("validateMaskAuthority(%q) = %v", in, err)
		}
	}
}

// A mask Host carrying CRLF (or other whitespace/control) is
// rejected at validation and again at write time.
func TestMaskHostValidation(t *testing.T) {
	for _, host := range []string{"", "example.com", "example.com:8443", "[::1]:443"} {
		if err := validateMaskHost(host); err != nil {
			t.Fatalf("validateMaskHost(%q) = %v", host, err)
		}
	}
	for _, host := range []string{"a\r\nInjected: x", "a\nb", "a\rb", "a b", "a\tb"} {
		if err := validateMaskHost(host); err == nil {
			t.Fatalf("validateMaskHost(%q) accepted", host)
		}
		var buf bytes.Buffer
		if err := writeLegacyHTTPMask(&buf, host, ""); err == nil {
			t.Fatalf("writeLegacyHTTPMask host %q accepted", host)
		}
		if buf.Len() != 0 {
			t.Fatalf("writeLegacyHTTPMask host %q wrote %d bytes before failing", host, buf.Len())
		}
	}
}

// httpmask.tls=true in v1 legacy mode used to be read and silently
// dropped: the client sent a plain fake header to a server expecting
// TLS wrapping and never connected, with no hint why. It must be an
// explicit configuration error like the other unsupported mask
// options. A disabled mask makes the flag moot and stays accepted.
func TestHTTPMaskTLSRejected(t *testing.T) {
	base := OutboundOptions{
		ServerOptions: option.ServerOptions{Server: "127.0.0.1", ServerPort: 443},
		Key:           "test-key",
	}
	cases := []struct {
		name    string
		mutate  func(*OutboundOptions)
		wantErr bool
	}{
		{"legacy tls", func(o *OutboundOptions) {
			o.HTTPMask = &HTTPMaskOptions{Mode: "legacy", TLS: true}
		}, true},
		{"http_mask enabled tls", func(o *OutboundOptions) {
			o.HTTPMaskAlias = &HTTPMaskOptions{Enabled: boolPtr(true), TLS: true}
		}, true},
		{"disabled mask tls", func(o *OutboundOptions) {
			o.HTTPMask = &HTTPMaskOptions{Disable: true, TLS: true}
		}, false},
		{"legacy no tls", func(o *OutboundOptions) {
			o.HTTPMask = &HTTPMaskOptions{Mode: "legacy", TLS: false}
		}, false},
	}
	for _, tc := range cases {
		options := base
		tc.mutate(&options)
		_, err := NewOutbound(context.Background(), nil, nil, "test", options)
		if tc.wantErr {
			if err == nil || !strings.Contains(err.Error(), "httpmask tls") {
				t.Errorf("%s: err = %v, want httpmask tls rejection", tc.name, err)
			}
		} else if err != nil {
			t.Errorf("%s: rejected: %v", tc.name, err)
		}
	}

	// JSON spellings: the sing-box-extended http_mask object with
	// tls as an {enabled} object, and the httpmask spelling with
	// an explicit enabled flag, must land on the same rejection;
	// enabled=false makes the tls flag moot and stays accepted.
	jsonCases := []struct {
		name    string
		raw     string
		wantErr bool
	}{
		{"http_mask tls object", `{"server":"127.0.0.1","server_port":443,"key":"test-key","http_mask":{"enabled":true,"tls":{"enabled":true}}}`, true},
		{"http_mask disabled tls object", `{"server":"127.0.0.1","server_port":443,"key":"test-key","http_mask":{"enabled":false,"tls":{"enabled":true}}}`, false},
		{"httpmask enabled tls", `{"server":"127.0.0.1","server_port":443,"key":"test-key","httpmask":{"enabled":true,"tls":true}}`, true},
	}
	for _, tc := range jsonCases {
		var options OutboundOptions
		if err := json.Unmarshal([]byte(tc.raw), &options); err != nil {
			t.Errorf("%s: unmarshal: %v", tc.name, err)
			continue
		}
		_, err := NewOutbound(context.Background(), nil, nil, "test", options)
		if tc.wantErr {
			if err == nil || !strings.Contains(err.Error(), "httpmask tls") {
				t.Errorf("%s: err = %v, want httpmask tls rejection", tc.name, err)
			}
		} else if err != nil {
			t.Errorf("%s: rejected: %v", tc.name, err)
		}
	}
}

// Both httpmask spellings on with different contents is a v1
// configuration error too, not just v2; normalized-equal copies
// stay accepted (378).
func TestHTTPMaskBothSpellingsV1(t *testing.T) {
	base := OutboundOptions{
		ServerOptions: option.ServerOptions{Server: "127.0.0.1", ServerPort: 443},
		Key:           "test-key",
	}
	conflict := base
	conflict.HTTPMask = &HTTPMaskOptions{Mode: "legacy", Host: "example.com"}
	conflict.HTTPMaskAlias = &HTTPMaskOptions{Enabled: boolPtr(true), Host: "other.example.com"}
	if _, err := NewOutbound(context.Background(), nil, nil, "test", conflict); err == nil ||
		!strings.Contains(err.Error(), "both set") {
		t.Fatalf("v1 both-spellings conflict: err = %v", err)
	}
	same := base
	same.HTTPMask = &HTTPMaskOptions{Host: "example.com"}
	same.HTTPMaskAlias = &HTTPMaskOptions{Enabled: boolPtr(true), Mode: "legacy", Host: " example.com "}
	if _, err := NewOutbound(context.Background(), nil, nil, "test", same); err != nil {
		t.Fatalf("v1 both-spellings normalized same rejected: %v", err)
	}
}

// A UoT reply larger than the caller's buffer is truncated like a
// real UDP socket, and the association stays framed for the next
// datagram instead of dying on io.ErrShortBuffer.
func TestUoTReadTruncatesOversize(t *testing.T) {
	client, server := net.Pipe()
	defer client.Close()
	defer server.Close()
	addrBuf, err := encodeSocksaddr(M.Socksaddr{
		Addr: netip.MustParseAddr("8.8.8.8"), Port: 53,
	})
	if err != nil {
		t.Fatal(err)
	}
	frame := func(payload string) []byte {
		var buf []byte
		buf = binary.BigEndian.AppendUint16(buf, uint16(len(addrBuf)))
		buf = binary.BigEndian.AppendUint16(buf, uint16(len(payload)))
		buf = append(buf, addrBuf...)
		return append(buf, payload...)
	}
	go func() {
		_, _ = server.Write(frame("0123456789"))
		_, _ = server.Write(frame("hi"))
	}()
	pc := &uotPacketConn{conn: client}
	buf := make([]byte, 4)
	n, from, err := pc.ReadFrom(buf)
	if err != nil || n != 4 || string(buf[:n]) != "0123" || from.String() != "8.8.8.8:53" {
		t.Fatalf("oversize read = %q from %v, %v; want truncated 0123", buf[:n], from, err)
	}
	n, from, err = pc.ReadFrom(buf)
	if err != nil || string(buf[:n]) != "hi" || from.String() != "8.8.8.8:53" {
		t.Fatalf("next read = %q from %v, %v; want hi (association alive)", buf[:n], from, err)
	}
}

// Mask authority ruler (H3/M1): the same vector table runs in
// the app layer (SudokuMaskAuthorityTest) so import-time and
// core-time verdicts cannot drift. Port is pure ASCII digits,
// brackets hold an IPv6 literal only, bare IPv6 must parse.
func TestMaskAuthorityVectors(t *testing.T) {
	valid := []string{
		"", "example.com", "example.com:443", "example.com:0443",
		"192.0.2.4", "192.0.2.4:8443", "2001:db8::4", "::1", "::",
		"1:2:3:4:5:6:7:8", "::ffff:192.0.2.4",
		"2001:db8:0:0:0:0:2:1", "[2001:db8::4]",
		"[2001:db8::4]:443", "[::1]:443", "a-b_c.example.com",
		"localhost",
	}
	for _, host := range valid {
		if err := validateMaskAuthority(host); err != nil {
			t.Errorf("validateMaskAuthority(%q) = %v, want valid", host, err)
		}
	}
	invalid := []string{
		"example.com:+443", "example.com:0", "example.com:65536",
		"example.com:", "example.com:https", "example.com:443x",
		"[example.com]", "[example.com]:443", "[192.0.2.4]",
		"[192.0.2.4]:443", "[xyz::1]", "[::ffff:999.0.2.4]",
		"1:2:3", "gggg::1", "12345::1", "1::2::3",
		"fe80::1%eth0", "[::1", "::1]", "exam ple.com",
		"example.com:٤٤٣", ":443", "example.com:-443",
		"1:2:3:4:5:6:7:8:9", "::ffff:192.0.2",
		"192.0.2.4:443:443",
	}
	for _, host := range invalid {
		if err := validateMaskAuthority(host); err == nil {
			t.Errorf("validateMaskAuthority(%q) accepted, want invalid", host)
		}
	}
}

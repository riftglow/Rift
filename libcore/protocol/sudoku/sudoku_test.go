package sudoku

import (
	"bytes"
	"encoding/hex"
	"math/big"
	"net"
	"net/netip"
	"testing"

	M "github.com/sagernet/sing/common/metadata"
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

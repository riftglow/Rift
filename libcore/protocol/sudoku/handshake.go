package sudoku

import (
	"crypto/ecdh"
	crand "crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"io"
	"net"
	"strconv"
	"strings"
	"time"
)

// KIP is the in-tunnel control protocol spoken over the record
// layer. A message is "kip" || type || uint16 payload length ||
// payload. The client hello carries a timestamp (the server rejects
// skew beyond 60s and replays of the nonce), a user hash, a random
// nonce, an ephemeral X25519 public key, feature bits and, when
// custom tables rotate, a table hint. The server hello echoes the
// nonce with its own ephemeral key; both sides then rekey the
// record layer to session keys.
const (
	kipMagic       = "kip"
	kipClientHello = 0x01
	kipServerHello = 0x02
	kipOpenTCP     = 0x10
	kipStartMux    = 0x11
	kipStartUoT    = 0x12
	kipKeepAlive   = 0x14
	// The payload length field is uint16, so the cap is 65535:
	// 65536 would truncate to 0.
	kipMaxPayload   = 65535
	kipUserHashSize = 8
	kipNonceSize    = 16
	kipPubSize      = 32
)

const (
	kipFeatOpenTCP   uint32 = 1 << 0
	kipFeatMux       uint32 = 1 << 1
	kipFeatUoT       uint32 = 1 << 2
	kipFeatKeepAlive uint32 = 1 << 4
	kipFeatAll              = kipFeatOpenTCP | kipFeatMux | kipFeatUoT | kipFeatKeepAlive
)

func writeKIPMessage(w io.Writer, typ byte, payload []byte) error {
	if len(payload) > kipMaxPayload {
		return fmt.Errorf("sudoku: kip payload too large: %d", len(payload))
	}
	frame := make([]byte, 0, 6+len(payload))
	frame = append(frame, kipMagic...)
	frame = append(frame, typ)
	frame = binary.BigEndian.AppendUint16(frame, uint16(len(payload)))
	frame = append(frame, payload...)
	return writeAll(w, frame)
}

func readKIPMessage(r io.Reader) (byte, []byte, error) {
	var header [6]byte
	if _, err := io.ReadFull(r, header[:]); err != nil {
		return 0, nil, err
	}
	if string(header[:3]) != kipMagic {
		return 0, nil, fmt.Errorf("sudoku: bad kip magic")
	}
	n := int(binary.BigEndian.Uint16(header[4:]))
	if n > kipMaxPayload {
		return 0, nil, fmt.Errorf("sudoku: kip payload too large: %d", n)
	}
	payload := make([]byte, n)
	if n > 0 {
		if _, err := io.ReadFull(r, payload); err != nil {
			return 0, nil, err
		}
	}
	return header[3], payload, nil
}

// userHash identifies the key material to the server (for multi-user
// whitelists): the first 8 bytes of SHA-256 over the raw hex bytes
// when the key is hex, else over the key string.
func userHash(key string) [kipUserHashSize]byte {
	var out [kipUserHashSize]byte
	key = strings.TrimSpace(key)
	if key == "" {
		return out
	}
	if raw, err := hex.DecodeString(key); err == nil && len(raw) > 0 {
		sum := sha256.Sum256(raw)
		copy(out[:], sum[:kipUserHashSize])
		return out
	}
	sum := sha256.Sum256([]byte(key))
	copy(out[:], sum[:kipUserHashSize])
	return out
}

func clientHelloPayload(key string, nonce, pub []byte, tableHint uint32, hasHint bool) []byte {
	payload := make([]byte, 0, 8+kipUserHashSize+kipNonceSize+kipPubSize+4+4)
	payload = binary.BigEndian.AppendUint64(payload, uint64(time.Now().Unix()))
	hash := userHash(key)
	payload = append(payload, hash[:]...)
	payload = append(payload, nonce...)
	payload = append(payload, pub...)
	payload = binary.BigEndian.AppendUint32(payload, kipFeatAll)
	if hasHint {
		payload = binary.BigEndian.AppendUint32(payload, tableHint)
	}
	return payload
}

// handshakeClient runs the KIP hello exchange over the PSK-keyed
// record connection and rekeys it to session keys.
func handshakeClient(rc *recordConn, key, seed string, tableHint uint32, hasHint bool) error {
	ephemeral, err := ecdh.X25519().GenerateKey(crand.Reader)
	if err != nil {
		return err
	}
	nonce := make([]byte, kipNonceSize)
	if _, err := io.ReadFull(crand.Reader, nonce); err != nil {
		return err
	}
	hello := clientHelloPayload(key, nonce, ephemeral.PublicKey().Bytes(), tableHint, hasHint)
	if err := writeKIPMessage(rc, kipClientHello, hello); err != nil {
		return fmt.Errorf("sudoku: write client hello: %w", err)
	}
	typ, payload, err := readKIPMessage(rc)
	if err != nil {
		return fmt.Errorf("sudoku: read server hello: %w", err)
	}
	if typ != kipServerHello {
		return fmt.Errorf("sudoku: unexpected handshake message: %d", typ)
	}
	if len(payload) != kipNonceSize+kipPubSize+4 {
		return fmt.Errorf("sudoku: bad server hello length: %d", len(payload))
	}
	if string(payload[:kipNonceSize]) != string(nonce) {
		return fmt.Errorf("sudoku: handshake nonce mismatch")
	}
	shared, err := x25519Shared(ephemeral, payload[kipNonceSize:kipNonceSize+kipPubSize])
	if err != nil {
		return fmt.Errorf("sudoku: ecdh: %w", err)
	}
	c2s, s2c, err := deriveSessionKeys(seed, shared, nonce)
	if err != nil {
		return err
	}
	return rc.rekey(c2s, s2c)
}

// validateMaskHost rejects a Host header value that could break out
// of its header line (CRLF injection from node config) or is not a
// plausible authority at all. Empty is allowed here; the caller
// substitutes the server address, which passes through the same
// check in writeLegacyHTTPMask.
func validateMaskHost(host string) error {
	for i := 0; i < len(host); i++ {
		if host[i] <= ' ' || host[i] == 0x7f {
			return fmt.Errorf("invalid httpmask host: contains whitespace or control character")
		}
	}
	return nil
}

// normalizeMaskAuthority turns a mask host into a URL authority:
// a bare IPv6 literal (as copied from a server/detour address)
// gains brackets and the server port, a bracketed literal without
// a port gains the port. Domains and IPv4 keep the form given;
// anything else passes through for validateMaskAuthority to judge.
func normalizeMaskAuthority(host string, serverPort uint16) string {
	host = strings.TrimSpace(host)
	if host == "" {
		return host
	}
	if ip := net.ParseIP(host); ip != nil && strings.Contains(host, ":") {
		return net.JoinHostPort(host, strconv.Itoa(int(serverPort)))
	}
	if strings.HasPrefix(host, "[") && strings.HasSuffix(host, "]") {
		if ip := net.ParseIP(host[1 : len(host)-1]); ip != nil {
			return net.JoinHostPort(host[1:len(host)-1], strconv.Itoa(int(serverPort)))
		}
	}
	return host
}

// validateMaskAuthority is the v2 httpmask host check: the value
// becomes a URL authority and TLS SNI, so it must be a domain,
// IPv4 or IPv6 literal (bare or [bracketed]) with an optional
// :port (1-65535). Empty is allowed; the caller substitutes the
// server address.
func validateMaskAuthority(host string) error {
	if host == "" {
		return nil
	}
	if err := validateMaskHost(host); err != nil {
		return err
	}
	if ip := net.ParseIP(host); ip != nil && strings.Contains(host, ":") {
		return nil
	}
	name := host
	if h, port, err := net.SplitHostPort(host); err == nil {
		// Pure ASCII digits only (H3/M1, same ruler as the
		// app layer): Atoi alone would accept "+443", which
		// is not a URL authority port.
		n, perr := strconv.Atoi(port)
		if perr != nil || n < 1 || n > 65535 ||
			strings.Trim(port, "0123456789") != "" {
			return fmt.Errorf("invalid httpmask host: port must be 1-65535")
		}
		name = h
		if strings.HasPrefix(host, "[") {
			// Brackets are for IP literals only, and in a
			// URL authority that means IPv6: [example.com]
			// and [192.0.2.4] are not authorities (H3).
			if !strings.Contains(name, ":") || net.ParseIP(name) == nil {
				return fmt.Errorf("invalid httpmask host: expected domain or domain:port")
			}
			return nil
		}
	} else if strings.HasPrefix(host, "[") {
		if !strings.HasSuffix(host, "]") {
			return fmt.Errorf("invalid httpmask host: expected domain or domain:port")
		}
		name = host[1 : len(host)-1]
		if !strings.Contains(name, ":") || net.ParseIP(name) == nil {
			return fmt.Errorf("invalid httpmask host: expected domain or domain:port")
		}
		return nil
	} else if strings.Contains(host, ":") {
		return fmt.Errorf("invalid httpmask host: expected domain or domain:port")
	}
	if name == "" {
		return fmt.Errorf("invalid httpmask host: expected domain or domain:port")
	}
	for i := 0; i < len(name); i++ {
		c := name[i]
		if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' ||
			c >= '0' && c <= '9' || c == '-' || c == '.' || c == '_') {
			return fmt.Errorf("invalid httpmask host: expected domain or domain:port")
		}
	}
	return nil
}

// writeLegacyHTTPMask writes a plausible HTTP/1.1 request header in
// front of the sudoku stream. The server consumes the header and
// then speaks sudoku on the same connection; it does not answer the
// request.
func writeLegacyHTTPMask(w io.Writer, host, pathRoot string) error {
	if err := validateMaskHost(host); err != nil {
		return err
	}
	rng := newCodecRand()
	paths := []string{"/api/v1/upload", "/data/sync", "/uploads/raw", "/api/report", "/feed/update", "/v2/events", "/v1/telemetry", "/session", "/stream"}
	agents := []string{
		"Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36",
		"Mozilla/5.0 (Macintosh; Intel Mac OS X 14_2_1) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.2 Safari/605.1.15",
		"Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36",
		"Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36",
	}
	path := paths[rng.Intn(len(paths))]
	if root := strings.Trim(strings.TrimSpace(pathRoot), "/"); root != "" {
		path = "/" + root + path
	}
	contentLength := 4*1024 + rng.Intn(10*1024*1024)
	var b strings.Builder
	b.WriteString("POST " + path + " HTTP/1.1\r\n")
	b.WriteString("Host: " + host + "\r\n")
	b.WriteString("User-Agent: " + agents[rng.Intn(len(agents))] + "\r\n")
	b.WriteString("Accept: application/json, text/plain, */*\r\n")
	b.WriteString("Accept-Language: en-US,en;q=0.9\r\n")
	b.WriteString("Accept-Encoding: gzip, deflate, br\r\n")
	b.WriteString("Connection: keep-alive\r\n")
	b.WriteString("Cache-Control: no-cache\r\n")
	b.WriteString("Content-Type: application/octet-stream\r\n")
	b.WriteString("Content-Length: " + strconv.Itoa(contentLength) + "\r\n")
	b.WriteString("\r\n")
	return writeAll(w, []byte(b.String()))
}

// validatePathRoot checks the single-segment path prefix.
func validatePathRoot(root string) error {
	trimmed := strings.Trim(strings.TrimSpace(root), "/")
	if trimmed == "" {
		if strings.TrimSpace(root) == "" {
			return nil
		}
		return fmt.Errorf("invalid httpmask path_root: must be a single path segment")
	}
	if strings.Contains(trimmed, "/") {
		return fmt.Errorf("invalid httpmask path_root: must be a single path segment")
	}
	for i := 0; i < len(trimmed); i++ {
		c := trimmed[i]
		if c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '-' {
			continue
		}
		return fmt.Errorf("invalid httpmask path_root: contains invalid character %q", c)
	}
	return nil
}

// pickClientTable chooses the table for one connection. With several
// custom tables the choice is random per connection and announced
// through the hello's table hint; a single table sends no hint.
func pickClientTable(tables []*table) (chosen *table, hint uint32, hasHint bool, err error) {
	if len(tables) == 0 {
		return nil, 0, false, fmt.Errorf("sudoku: no table configured")
	}
	if len(tables) == 1 {
		return tables[0], 0, false, nil
	}
	var b [1]byte
	if _, err := crand.Read(b[:]); err != nil {
		return nil, 0, false, err
	}
	chosen = tables[int(b[0])%len(tables)]
	return chosen, chosen.hint, true, nil
}

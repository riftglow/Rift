package sudoku

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/hkdf"
	crand "crypto/rand"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"sync"

	"golang.org/x/crypto/chacha20poly1305"
)

// AEAD record layer. Each record on the wire (inside the sudoku
// encoding) is:
//
//	uint16 bodyLen || header[12] || ciphertext
//	header = epoch(uint32 BE) || seq(uint64 BE)
//
// The header doubles as the AEAD nonce and additional data. The
// per-epoch key is HMAC-SHA256(base, "sudoku-record:"+method+epoch).
// Epoch/seq start at random values per direction and per key phase
// (pre-handshake PSK keys, then session keys after rekey); the
// sender rotates epoch after 32 MiB of plaintext. With method
// "none" there is no framing at all: bytes pass through raw.
const (
	recordHeaderSize   = 12
	recordMaxBody      = 65535
	recordRotateBytes  = 32 << 20
	recordMaxEpochJump = 8
)

func normalizeAEADMethod(method string) (string, error) {
	switch method {
	case "", "chacha20-poly1305":
		return "chacha20-poly1305", nil
	case "aes-128-gcm", "none":
		return method, nil
	default:
		return "", fmt.Errorf("invalid aead_method: %q, must be chacha20-poly1305, aes-128-gcm or none", method)
	}
}

// derivePSKKeys derives the pre-handshake directional base keys from
// the canonical seed.
func derivePSKKeys(seed string) (c2s, s2c []byte) {
	sum := sha256.Sum256([]byte(seed))
	c2s, _ = hkdf.Expand(sha256.New, sum[:], "sudoku-psk-c2s", 32)
	s2c, _ = hkdf.Expand(sha256.New, sum[:], "sudoku-psk-s2c", 32)
	return c2s, s2c
}

// deriveSessionKeys derives post-handshake directional base keys
// from the X25519 shared secret, the client nonce and the seed.
func deriveSessionKeys(seed string, shared, nonce []byte) (c2s, s2c []byte, err error) {
	sum := sha256.Sum256([]byte(seed))
	ikm := make([]byte, 0, len(shared)+len(nonce))
	ikm = append(ikm, shared...)
	ikm = append(ikm, nonce...)
	prk, err := hkdf.Extract(sha256.New, ikm, sum[:])
	if err != nil {
		return nil, nil, err
	}
	c2s, err = hkdf.Expand(sha256.New, prk, "sudoku-session-c2s", 32)
	if err != nil {
		return nil, nil, err
	}
	s2c, err = hkdf.Expand(sha256.New, prk, "sudoku-session-s2c", 32)
	if err != nil {
		return nil, nil, err
	}
	return c2s, s2c, nil
}

func x25519Shared(priv *ecdh.PrivateKey, peerPub []byte) ([]byte, error) {
	pub, err := ecdh.X25519().NewPublicKey(peerPub)
	if err != nil {
		return nil, err
	}
	return priv.ECDH(pub)
}

type recordConn struct {
	net.Conn
	method string

	writeMu sync.Mutex
	readMu  sync.Mutex

	sendBase  []byte
	recvBase  []byte
	sendAEAD  cipher.AEAD
	sendEpoch uint32
	sendSeq   uint64
	sendBytes int64
	rotations uint32

	recvAEAD   cipher.AEAD
	recvEpoch  uint32
	recvSeq    uint64
	recvInited bool
	recvAEADEp uint32

	pending []byte
}

func newRecordConn(conn net.Conn, method string, sendBase, recvBase []byte) (*recordConn, error) {
	rc := &recordConn{Conn: conn, method: method}
	if err := rc.installKeys(sendBase, recvBase); err != nil {
		return nil, err
	}
	return rc, nil
}

// rekey switches both directions to the session base keys and
// restarts epoch/seq from fresh random values.
func (c *recordConn) rekey(sendBase, recvBase []byte) error {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	c.readMu.Lock()
	defer c.readMu.Unlock()
	c.pending = c.pending[:0]
	return c.installKeys(sendBase, recvBase)
}

func (c *recordConn) installKeys(sendBase, recvBase []byte) error {
	c.sendBase = append([]byte(nil), sendBase...)
	c.recvBase = append([]byte(nil), recvBase...)
	c.sendAEAD = nil
	c.recvAEAD = nil
	c.sendBytes = 0
	c.rotations = 0
	c.recvInited = false
	c.recvEpoch = 0
	c.recvSeq = 0
	if c.method == "none" {
		return nil
	}
	epoch, err := randomRecordEpoch()
	if err != nil {
		return err
	}
	seq, err := randomRecordSeq()
	if err != nil {
		return err
	}
	c.sendEpoch = epoch
	c.sendSeq = seq
	return nil
}

func randomRecordEpoch() (uint32, error) {
	var b [4]byte
	for {
		if _, err := io.ReadFull(crand.Reader, b[:]); err != nil {
			return 0, err
		}
		if v := binary.BigEndian.Uint32(b[:]); v != 0 && v != ^uint32(0) {
			return v, nil
		}
	}
}

func randomRecordSeq() (uint64, error) {
	var b [8]byte
	for {
		if _, err := io.ReadFull(crand.Reader, b[:]); err != nil {
			return 0, err
		}
		if v := binary.BigEndian.Uint64(b[:]); v != 0 && v != ^uint64(0) {
			return v, nil
		}
	}
}

func (c *recordConn) aeadFor(base []byte, epoch uint32) (cipher.AEAD, error) {
	var epochBytes [4]byte
	binary.BigEndian.PutUint32(epochBytes[:], epoch)
	mac := hmac.New(sha256.New, base)
	mac.Write([]byte("sudoku-record:"))
	mac.Write([]byte(c.method))
	mac.Write(epochBytes[:])
	key := mac.Sum(nil)
	switch c.method {
	case "aes-128-gcm":
		block, err := aes.NewCipher(key[:16])
		if err != nil {
			return nil, err
		}
		return cipher.NewGCM(block)
	case "chacha20-poly1305":
		return chacha20poly1305.New(key[:32])
	default:
		return nil, fmt.Errorf("unsupported aead method: %s", c.method)
	}
}

func (c *recordConn) Write(p []byte) (int, error) {
	if c.method == "none" {
		if err := writeAll(c.Conn, p); err != nil {
			return 0, err
		}
		return len(p), nil
	}
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	total := 0
	for len(p) > 0 {
		if c.sendAEAD == nil {
			aead, err := c.aeadFor(c.sendBase, c.sendEpoch)
			if err != nil {
				return total, err
			}
			c.sendAEAD = aead
		}
		maxPlain := recordMaxBody - recordHeaderSize - c.sendAEAD.Overhead()
		n := len(p)
		if n > maxPlain {
			n = maxPlain
		}
		chunk := p[:n]
		p = p[n:]

		var header [recordHeaderSize]byte
		binary.BigEndian.PutUint32(header[:4], c.sendEpoch)
		binary.BigEndian.PutUint64(header[4:], c.sendSeq)
		c.sendSeq++

		bodyLen := recordHeaderSize + n + c.sendAEAD.Overhead()
		frame := make([]byte, 2, 2+bodyLen)
		frame = binary.BigEndian.AppendUint16(frame, uint16(bodyLen))
		frame = append(frame, header[:]...)
		frame = c.sendAEAD.Seal(frame, header[:], chunk, header[:])
		if err := writeAll(c.Conn, frame); err != nil {
			return total, err
		}
		total += n

		c.sendBytes += int64(n)
		if c.sendBytes >= recordRotateBytes*int64(c.rotations+1) {
			c.sendEpoch++
			c.rotations++
			c.sendAEAD = nil
			seq, err := randomRecordSeq()
			if err != nil {
				return total, err
			}
			c.sendSeq = seq
		}
	}
	return total, nil
}

func (c *recordConn) Read(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	if c.method == "none" {
		return c.Conn.Read(p)
	}
	c.readMu.Lock()
	defer c.readMu.Unlock()
	for len(c.pending) == 0 {
		if err := c.readRecord(); err != nil {
			return 0, err
		}
	}
	n := copy(p, c.pending)
	c.pending = append(c.pending[:0], c.pending[n:]...)
	return n, nil
}

func (c *recordConn) readRecord() error {
	var lenBuf [2]byte
	if _, err := io.ReadFull(c.Conn, lenBuf[:]); err != nil {
		return err
	}
	bodyLen := int(binary.BigEndian.Uint16(lenBuf[:]))
	if bodyLen < recordHeaderSize {
		return errors.New("sudoku: record frame too short")
	}
	body := make([]byte, bodyLen)
	if _, err := io.ReadFull(c.Conn, body); err != nil {
		return err
	}
	header := body[:recordHeaderSize]
	epoch := binary.BigEndian.Uint32(header[:4])
	seq := binary.BigEndian.Uint64(header[4:])
	if c.recvInited {
		switch {
		case epoch < c.recvEpoch:
			return fmt.Errorf("sudoku: replayed record epoch %d", epoch)
		case epoch == c.recvEpoch && seq != c.recvSeq:
			return fmt.Errorf("sudoku: record out of order: epoch=%d seq=%d want=%d", epoch, seq, c.recvSeq)
		case epoch > c.recvEpoch && epoch-c.recvEpoch > recordMaxEpochJump:
			return fmt.Errorf("sudoku: record epoch jump too large: %d", epoch-c.recvEpoch)
		}
	}
	if c.recvAEAD == nil || c.recvAEADEp != epoch {
		aead, err := c.aeadFor(c.recvBase, epoch)
		if err != nil {
			return err
		}
		c.recvAEAD = aead
		c.recvAEADEp = epoch
	}
	plaintext, err := c.recvAEAD.Open(nil, header, body[recordHeaderSize:], header)
	if err != nil {
		return fmt.Errorf("sudoku: record decryption failed: %w", err)
	}
	c.recvEpoch = epoch
	c.recvSeq = seq + 1
	c.recvInited = true
	c.pending = append(c.pending, plaintext...)
	return nil
}

func (c *recordConn) CloseWrite() error {
	if cw, ok := c.Conn.(interface{ CloseWrite() error }); ok {
		return cw.CloseWrite()
	}
	return nil
}

func (c *recordConn) CloseRead() error {
	if cr, ok := c.Conn.(interface{ CloseRead() error }); ok {
		return cr.CloseRead()
	}
	return nil
}

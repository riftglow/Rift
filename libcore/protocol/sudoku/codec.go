package sudoku

import (
	crand "crypto/rand"
	"encoding/binary"
	"errors"
	"io"
	"math/rand"
	"net"
	"sync"
	"time"
)

var errInvalidPuzzle = errors.New("sudoku: clue set does not identify a byte")

// newCodecRand returns a per-connection random source for puzzle
// choice, clue order and padding placement. None of these choices
// need to match the peer, so a fast PRNG seeded from crypto/rand is
// enough.
func newCodecRand() *rand.Rand {
	var seedBytes [8]byte
	seed := time.Now().UnixNano()
	if _, err := crand.Read(seedBytes[:]); err == nil {
		seed = int64(binary.BigEndian.Uint64(seedBytes[:]))
	}
	return rand.New(rand.NewSource(seed))
}

// pickPaddingProb chooses this connection's padding probability
// uniformly between the configured percentages.
func pickPaddingProb(rng *rand.Rand, minPercent, maxPercent int) float64 {
	if minPercent < 0 {
		minPercent = 0
	}
	if maxPercent < minPercent {
		maxPercent = minPercent
	}
	if maxPercent > 100 {
		maxPercent = 100
	}
	if minPercent > 100 {
		minPercent = 100
	}
	lo := float64(minPercent) / 100
	hi := float64(maxPercent) / 100
	if hi <= lo {
		return lo
	}
	return lo + rng.Float64()*(hi-lo)
}

// classicEncoder encodes plaintext bytes as sudoku clue bytes with
// random padding bytes mixed in. The receiver filters padding by
// layout, so placement is free-form.
type classicEncoder struct {
	table   *table
	rng     *rand.Rand
	padProb float64
}

func (e *classicEncoder) maybePad(out []byte) []byte {
	if e.padProb > 0 && e.rng.Float64() < e.padProb {
		pool := e.table.layout.paddingPool
		out = append(out, pool[e.rng.Intn(len(pool))])
	}
	return out
}

func (e *classicEncoder) encode(p []byte) []byte {
	out := make([]byte, 0, len(p)*5+1)
	for _, b := range p {
		out = e.maybePad(out)
		puzzles := e.table.puzzles[b]
		puzzle := puzzles[e.rng.Intn(len(puzzles))]
		// Random clue order: the receiver sorts by cell implicitly
		// through the clue-set intersection.
		order := e.rng.Perm(4)
		for _, idx := range order {
			out = e.maybePad(out)
			out = append(out, puzzle[idx])
		}
	}
	out = e.maybePad(out)
	return out
}

// classicDecoder filters padding bytes and resolves every four clue
// bytes back to a plaintext byte.
type classicDecoder struct {
	table   *table
	clues   [4]uint8
	count   int
	pending []byte
}

func (d *classicDecoder) feed(chunk []byte) error {
	layout := d.table.layout
	for _, wire := range chunk {
		if !layout.isHint[wire] {
			continue
		}
		group := layout.groupOf[wire]
		value, pos := group>>4, group&0x0F
		d.clues[d.count] = pos<<2 | value
		d.count++
		if d.count < 4 {
			continue
		}
		d.count = 0
		b, ok := d.table.decodeClues(d.clues[0], d.clues[1], d.clues[2], d.clues[3])
		if !ok {
			return errInvalidPuzzle
		}
		d.pending = append(d.pending, b)
	}
	return nil
}

// packedDecoder decodes the bandwidth-optimized downlink: the byte
// stream is split into 6-bit groups, each carried by one clue-layout
// byte. Padding bytes are filtered; the layout's pad marker ends a
// group run and resets the bit accumulator (the sender pads the
// final partial group of each write and appends the marker).
type packedDecoder struct {
	layout  *byteLayout
	bitBuf  uint64
	bits    int
	pending []byte
}

func (d *packedDecoder) feed(chunk []byte) error {
	for _, wire := range chunk {
		if !d.layout.isHint[wire] {
			if wire == d.layout.padMarker {
				d.bitBuf = 0
				d.bits = 0
			}
			continue
		}
		d.bitBuf = d.bitBuf<<6 | uint64(d.layout.groupOf[wire]&0x3F)
		d.bits += 6
		if d.bits >= 8 {
			d.bits -= 8
			d.pending = append(d.pending, byte(d.bitBuf>>uint(d.bits)))
			if d.bits == 0 {
				d.bitBuf = 0
			} else {
				d.bitBuf &= (uint64(1) << uint(d.bits)) - 1
			}
		}
	}
	return nil
}

// packedEncoder is the matching writer. The client never sends
// packed traffic (only the downlink uses it); it exists so the codec
// can be round-trip tested and stays symmetric.
type packedEncoder struct {
	layout  *byteLayout
	rng     *rand.Rand
	padProb float64
	bitBuf  uint64
	bits    int
}

func (e *packedEncoder) groupByte(group byte) byte {
	value, pos := group>>4&3, group&0x0F
	return e.layout.hintByte(value, pos)
}

func (e *packedEncoder) maybePad(out []byte) []byte {
	if e.padProb > 0 && e.rng.Float64() < e.padProb {
		// Packed padding must avoid the marker byte, which would
		// reset the receiver's bit accumulator mid-stream.
		pool := e.layout.paddingPool
		for tries := 0; tries < 8; tries++ {
			b := pool[e.rng.Intn(len(pool))]
			if b != e.layout.padMarker {
				return append(out, b)
			}
		}
	}
	return out
}

func (e *packedEncoder) encode(p []byte) []byte {
	out := make([]byte, 0, len(p)*3/2+8)
	for _, b := range p {
		e.bitBuf = e.bitBuf<<8 | uint64(b)
		e.bits += 8
		for e.bits >= 6 {
			e.bits -= 6
			group := byte(e.bitBuf >> uint(e.bits))
			if e.bits == 0 {
				e.bitBuf = 0
			} else {
				e.bitBuf &= (uint64(1) << uint(e.bits)) - 1
			}
			out = e.maybePad(out)
			out = append(out, e.groupByte(group))
		}
	}
	if e.bits > 0 {
		group := byte(e.bitBuf << uint(6-e.bits))
		e.bitBuf = 0
		e.bits = 0
		out = e.maybePad(out)
		out = append(out, e.groupByte(group), e.layout.padMarker)
	}
	return out
}

// obfsConn is the sudoku obfuscation layer over a raw connection:
// writes are classic-encoded with the uplink table, reads are
// decoded with the downlink table (classic for pure downlink,
// packed otherwise).
type obfsConn struct {
	net.Conn
	encoder *classicEncoder
	// Exactly one decoder is set.
	classic *classicDecoder
	packed  *packedDecoder

	writeMu sync.Mutex
	readMu  sync.Mutex
	rawBuf  []byte
}

func newObfsConn(raw net.Conn, uplink *table, paddingMin, paddingMax int, paddingRate *float64, pureDownlink bool) *obfsConn {
	rng := newCodecRand()
	padProb := pickPaddingProb(rng, paddingMin, paddingMax)
	if paddingRate != nil {
		// padding_rate replaces padding_min/max: this connection's
		// padding probability is drawn uniformly from [0, rate].
		padProb = rng.Float64() * *paddingRate
	}
	conn := &obfsConn{
		Conn: raw,
		encoder: &classicEncoder{
			table:   uplink,
			rng:     rng,
			padProb: padProb,
		},
		rawBuf: make([]byte, 32*1024),
	}
	downlink := uplink.opposite
	if pureDownlink {
		conn.classic = &classicDecoder{table: downlink}
	} else {
		conn.packed = &packedDecoder{layout: downlink.layout}
	}
	return conn
}

func (c *obfsConn) pending() *[]byte {
	if c.classic != nil {
		return &c.classic.pending
	}
	return &c.packed.pending
}

func (c *obfsConn) feed(chunk []byte) error {
	if c.classic != nil {
		return c.classic.feed(chunk)
	}
	return c.packed.feed(chunk)
}

func (c *obfsConn) Write(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	wire := c.encoder.encode(p)
	if err := writeAll(c.Conn, wire); err != nil {
		return 0, err
	}
	return len(p), nil
}

func (c *obfsConn) Read(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	c.readMu.Lock()
	defer c.readMu.Unlock()
	pending := c.pending()
	for len(*pending) == 0 {
		n, err := c.Conn.Read(c.rawBuf)
		if n > 0 {
			if feedErr := c.feed(c.rawBuf[:n]); feedErr != nil {
				return 0, feedErr
			}
		}
		if err != nil {
			if len(*pending) > 0 {
				break
			}
			return 0, err
		}
	}
	n := copy(p, *pending)
	*pending = append((*pending)[:0], (*pending)[n:]...)
	return n, nil
}

func (c *obfsConn) CloseWrite() error {
	if cw, ok := c.Conn.(interface{ CloseWrite() error }); ok {
		return cw.CloseWrite()
	}
	return nil
}

func (c *obfsConn) CloseRead() error {
	if cr, ok := c.Conn.(interface{ CloseRead() error }); ok {
		return cr.CloseRead()
	}
	return nil
}

func writeAll(w io.Writer, p []byte) error {
	for len(p) > 0 {
		n, err := w.Write(p)
		if n > 0 {
			p = p[n:]
		}
		if err != nil {
			return err
		}
		if n == 0 {
			return io.ErrShortWrite
		}
	}
	return nil
}

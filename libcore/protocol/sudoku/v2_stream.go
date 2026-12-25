package sudoku

// Sudoku v2 (tsudoku) codecs, written from the protocol specification
// for wire compatibility with mihomo/tsudoku v2.0.0-rc07.
//
// Two codecs share the 288 filled 4x4 grids (allGrids, values 1..4;
// here value-1 is used, so cells hold 0..3):
//
//   - The ASCII codec carries the handshake. A plaintext byte b maps
//     to grid Grids[perm[b]] and is sent as four clue bytes that only
//     that grid satisfies, in random order, with padding bytes mixed
//     in. perm is a keyed permutation of the 288 grids.
//   - The packed codec carries the data plane. A byte maps to a grid
//     the same way and is sent as a 10-bit symbol: the grid's values
//     at the five cells of a template, two bits each. Four symbols
//     pack into five wire bytes. Symbols no byte maps to (the 32
//     spare grids, plus in the Dense layout every symbol no grid
//     projects to) are padding and are skipped by the receiver. The
//     template rotates every 16384 symbols.
//
// Layouts: Dense sends symbols as-is (wire bytes look random) and
// ASCII clues as printable bytes; LowEntropy sends each symbol's
// rank among the template's 288 symbols in base 93 over a 93-byte
// alphabet, and ASCII clues in the v1 entropy byte layout.

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/binary"
	"errors"
	"hash"
	"math/bits"
	"math/rand"
	"sync"
)

type tsuLayout int

const (
	layoutDense tsuLayout = iota
	layoutLowEntropy
)

// tsuStream is the deterministic stream both sides derive tables
// from; it must match bit for bit:
//
//	k       = HMAC-SHA256(key, label)
//	block_i = HMAC-SHA256(k, uint64be(i)), i = 0, 1, 2, ...
//
// uint32 values are drawn big-endian in order.
type tsuStream struct {
	mac hash.Hash
	ctr uint64
	buf [sha256.Size]byte
	off int
}

func newTsuStream(key []byte, label string) *tsuStream {
	m := hmac.New(sha256.New, key)
	m.Write([]byte(label))
	return &tsuStream{mac: hmac.New(sha256.New, m.Sum(nil)), off: sha256.Size}
}

func (s *tsuStream) next32() uint32 {
	if s.off == sha256.Size {
		var c [8]byte
		binary.BigEndian.PutUint64(c[:], s.ctr)
		s.ctr++
		s.mac.Reset()
		s.mac.Write(c[:])
		s.mac.Sum(s.buf[:0])
		s.off = 0
	}
	v := binary.BigEndian.Uint32(s.buf[s.off:])
	s.off += 4
	return v
}

// Intn returns a uniform value in [0, n): draws at or above
// 2^32-(2^32 mod n) are discarded (rejection sampling).
func (s *tsuStream) Intn(n int) int {
	rem := (uint64(1) << 32) % uint64(n)
	if rem == 0 {
		return int(s.next32() % uint32(n))
	}
	limit := uint32((uint64(1) << 32) - rem)
	for {
		if v := s.next32(); v < limit {
			return int(v % uint32(n))
		}
	}
}

// Perm returns a Fisher-Yates permutation of [0, n): for i from n-1
// down to 1, swap p[i] with p[Intn(i+1)].
func (s *tsuStream) Perm(n int) []int {
	p := make([]int, n)
	for i := range p {
		p[i] = i
	}
	for i := n - 1; i > 0; i-- {
		j := s.Intn(i + 1)
		p[i], p[j] = p[j], p[i]
	}
	return p
}

// projectSymbol packs a grid's values at the template cells into a
// 10-bit symbol: sum((grid[T[i]]-1) << 2i).
func projectSymbol(g *grid, t *[5]uint8) uint16 {
	var sym uint16
	for i, cell := range t {
		sym |= uint16(g[cell]-1) << (2 * uint(i))
	}
	return sym
}

// tsuTemplates derives the universal templates: every 5-cell set, in
// lexicographic order, whose projection tells all 288 grids apart.
// There are 32; the first is {0,1,4,10,15}, the last {3,6,9,12,13}.
var tsuTemplates = sync.OnceValue(func() [][5]uint8 {
	grids := allGrids()
	var out [][5]uint8
	for a := 0; a < 16; a++ {
		for b := a + 1; b < 16; b++ {
			for c := b + 1; c < 16; c++ {
				for d := c + 1; d < 16; d++ {
					for e := d + 1; e < 16; e++ {
						t := [5]uint8{uint8(a), uint8(b), uint8(c), uint8(d), uint8(e)}
						var seen [1024]bool
						n := 0
						for i := range grids {
							w := projectSymbol(&grids[i], &t)
							if !seen[w] {
								seen[w] = true
								n++
							}
						}
						if n == len(grids) {
							out = append(out, t)
						}
					}
				}
			}
		}
	}
	return out
})

// tsuSymbolTables holds the per-template symbol tables shared by all
// packed codecs.
type tsuSymbolTables struct {
	projected [32][288]uint16 // template, grid index -> symbol
	rankOf    [32][288]uint16 // template, grid index -> rank of its symbol
	nonGrid   [32][]uint16    // template -> symbols no grid projects to
}

var tsuTables = sync.OnceValue(func() *tsuSymbolTables {
	tables := &tsuSymbolTables{}
	grids := allGrids()
	for ti, tmpl := range tsuTemplates() {
		if ti >= 32 {
			break
		}
		var gridOf [1024]int16
		for i := range gridOf {
			gridOf[i] = -1
		}
		for gi := range grids {
			w := projectSymbol(&grids[gi], &tmpl)
			tables.projected[ti][gi] = w
			gridOf[w] = int16(gi)
		}
		rank := uint16(0)
		for w := 0; w < 1024; w++ {
			if gridOf[w] < 0 {
				tables.nonGrid[ti] = append(tables.nonGrid[ti], uint16(w))
			} else {
				tables.rankOf[ti][gridOf[w]] = rank
				rank++
			}
		}
	}
	return tables
})

// symbols returns the grid index -> wire symbol table of template t
// in this layout (the symbol itself, or its rank).
func (l tsuLayout) symbols(t int) *[288]uint16 {
	tables := tsuTables()
	if l == layoutDense {
		return &tables.projected[t]
	}
	return &tables.rankOf[t]
}

// The LowEntropy alphabet: the 93 bytes b with b&0x90==0 (entropy
// clue bytes), b&0xF8==0x10 or 0x80 (entropy padding), or
// 0x30<=b<=0x3C, in ascending order. 288^4 < 93^5, so four ranks
// fit in five base-93 digits.
var tsuAlphabet = func() [93]byte {
	var alphabet [93]byte
	n := 0
	for b := 0; b < 256; b++ {
		if b&0x90 == 0 || b&0xF8 == 0x10 || b&0xF8 == 0x80 || 0x30 <= b && b <= 0x3C {
			alphabet[n] = byte(b)
			n++
		}
	}
	return alphabet
}()

var tsuDigitOf = func() [256]int16 {
	var digit [256]int16
	for i := range digit {
		digit[i] = -1
	}
	for i, b := range tsuAlphabet {
		digit[b] = int16(i)
	}
	return digit
}()

// --- ASCII codec (handshake) ---

// tsuHintByte encodes one clue (value 0..3 at cell pos 0..15).
func tsuHintByte(layout tsuLayout, value, pos byte) byte {
	if layout == layoutDense {
		b := 0x40 | value<<4 | pos
		if b == 0x7F {
			return '\n'
		}
		return b
	}
	return value<<5 | pos
}

// tsuPadByte draws a padding byte from the layout's pool by r.
func tsuPadByte(layout tsuLayout, r int) byte {
	if layout == layoutDense {
		return 0x20 + byte(r&31)
	}
	if r&8 == 0 {
		return 0x10 + byte(r&7)
	}
	return 0x80 + byte(r&7)
}

// tsuClassify sorts a wire byte into clue (hint = pos<<2|value),
// padding, or neither.
func tsuClassify(layout tsuLayout, b byte) (hint int, isPad, ok bool) {
	if layout == layoutDense {
		switch {
		case b == '\n' || b == 0x7F:
			return 15<<2 | 3, false, true
		case b >= 0x40 && b <= 0x7E:
			g := b & 0x3F
			return int(g&0x0F)<<2 | int(g>>4), false, true
		case b >= 0x20 && b <= 0x3F:
			return 0, true, true
		}
		return 0, false, false
	}
	switch {
	case b&0x90 == 0:
		return int(b&0x0F)<<2 | int(b>>5&3), false, true
	case b >= 0x10 && b <= 0x17 || b >= 0x80 && b <= 0x87:
		return 0, true, true
	}
	return 0, false, false
}

// tsuLayoutOf reports which layout an ASCII stream's first byte
// belongs to: Dense bytes are printable or '\n'; a LowEntropy
// stream starts with a byte outside that set (the encoder inserts a
// padding byte first when it would not).
func tsuLayoutOf(b byte) tsuLayout {
	if b >= 0x20 && b <= 0x7E || b == '\n' {
		return layoutDense
	}
	return layoutLowEntropy
}

// tsuHintGrids[hint] is the set of grid indexes whose grid has the
// hint's value at the hint's cell, as a 288-bit mask.
var tsuHintGrids = sync.OnceValue(func() [64][5]uint64 {
	var masks [64][5]uint64
	for gi, g := range allGrids() {
		for pos, value := range g {
			masks[pos<<2|int(value-1)][gi>>6] |= 1 << (uint(gi) & 63)
		}
	}
	return masks
})

// tsuPuzzles[g] lists every clue quadruple (hint indexes, ascending
// cell) that identifies grid g uniquely among all 288.
var tsuPuzzles = sync.OnceValue(func() [288][][4]uint8 {
	masks := tsuHintGrids()
	var puzzles [288][][4]uint8
	for gi, g := range allGrids() {
		for _, positions := range hintPositions() {
			var clues [4]uint8
			var set [5]uint64
			for i, pos := range positions {
				clues[i] = pos<<2 | (g[pos] - 1)
				m := &masks[clues[i]]
				if i == 0 {
					set = *m
				} else {
					for w := range set {
						set[w] &= m[w]
					}
				}
			}
			count := 0
			for _, w := range set {
				count += bits.OnesCount64(w)
			}
			if count == 1 {
				puzzles[gi] = append(puzzles[gi], clues)
			}
		}
	}
	return puzzles
})

// tsuASCII is one direction's keyed byte<->grid mapping. Immutable,
// safe to share.
type tsuASCII struct {
	gridOfByte [256]uint16
	byteOfGrid [288]int16
}

func newTsuASCII(key []byte, label string) *tsuASCII {
	a := &tsuASCII{}
	for i := range a.byteOfGrid {
		a.byteOfGrid[i] = -1
	}
	perm := newTsuStream(key, label).Perm(288)
	for b := 0; b < 256; b++ {
		a.gridOfByte[b] = uint16(perm[b])
		a.byteOfGrid[perm[b]] = int16(b)
	}
	return a
}

type tsuASCIIEncoder struct {
	table  *tsuASCII
	layout tsuLayout
	rate   float64 // average padding bytes per clue byte
	rng    *rand.Rand
	lead   bool // LowEntropy stream not yet begun
}

func (a *tsuASCII) newEncoder(layout tsuLayout, rate float64) *tsuASCIIEncoder {
	return &tsuASCIIEncoder{
		table:  a,
		layout: layout,
		rate:   rate,
		rng:    newCodecRand(),
		lead:   layout == layoutLowEntropy,
	}
}

func (e *tsuASCIIEncoder) append(dst, p []byte) []byte {
	start := len(dst)
	puzzles := tsuPuzzles()
	for _, b := range p {
		quads := puzzles[e.table.gridOfByte[b]]
		quad := quads[e.rng.Intn(len(quads))]
		for _, idx := range e.rng.Perm(4) {
			if e.rate > 0 && e.rng.Float64() < e.rate {
				dst = append(dst, tsuPadByte(e.layout, e.rng.Intn(32)))
			}
			clue := quad[idx]
			dst = append(dst, tsuHintByte(e.layout, clue&3, clue>>2))
		}
	}
	if e.lead && len(dst) > start {
		e.lead = false
		if tsuLayoutOf(dst[start]) == layoutDense {
			// The first byte must announce the LowEntropy layout.
			dst = append(dst, 0)
			copy(dst[start+1:], dst[start:])
			dst[start] = tsuPadByte(e.layout, e.rng.Intn(32))
		}
	}
	return dst
}

var errTsuASCII = errors.New("sudoku: malformed v2 ascii stream")

type tsuASCIIDecoder struct {
	table  *tsuASCII
	layout tsuLayout
	set    [5]uint64
	hints  int
}

func (a *tsuASCII) newDecoder(layout tsuLayout) *tsuASCIIDecoder {
	return &tsuASCIIDecoder{table: a, layout: layout}
}

// decode decodes from src into dst until dst is full or src is used
// up, returning bytes written and consumed. Consumed stops right
// after the last clue of the last decoded byte, so bytes past it
// belong to whatever follows the ASCII stream.
func (d *tsuASCIIDecoder) decode(dst, src []byte) (n, used int, err error) {
	masks := tsuHintGrids()
	for used < len(src) && n < len(dst) {
		hint, isPad, ok := tsuClassify(d.layout, src[used])
		used++
		if isPad {
			continue
		}
		if !ok {
			return n, used, errTsuASCII
		}
		m := &masks[hint]
		if d.hints == 0 {
			d.set = *m
		} else {
			for w := range d.set {
				d.set[w] &= m[w]
			}
		}
		d.hints++
		if d.hints < 4 {
			continue
		}
		d.hints = 0
		g := -1
		for i, w := range d.set {
			if w == 0 {
				continue
			}
			if g >= 0 || w&(w-1) != 0 {
				return n, used, errTsuASCII
			}
			g = i<<6 | bits.TrailingZeros64(w)
		}
		if g < 0 || d.table.byteOfGrid[g] < 0 {
			return n, used, errTsuASCII
		}
		dst[n] = byte(d.table.byteOfGrid[g])
		n++
	}
	return n, used, nil
}

// --- Packed codec (data plane) ---

const tsuEpochSymbols = 16384

// tsuTemplateDraw draws template pairs from the stream both
// directions share (keyed by the client-to-server key): per epoch
// up = Intn(32), down = (up+1+Intn(31))%32, so the directions never
// share a template in the same epoch. Each direction counts its own
// symbols and takes its own component of each pair.
type tsuTemplateDraw struct {
	stream *tsuStream
	down   bool
}

func newTsuTemplateDraw(templateKey []byte, down bool) *tsuTemplateDraw {
	return &tsuTemplateDraw{
		stream: newTsuStream(templateKey, "tsudoku packed templates"),
		down:   down,
	}
}

func (d *tsuTemplateDraw) next() int {
	up := d.stream.Intn(32)
	down := (up + 1 + d.stream.Intn(31)) % 32
	if d.down {
		return down
	}
	return up
}

type tsuPackedEncoder struct {
	layout tsuLayout
	rate   float64 // average padding symbols per data symbol
	rng    *rand.Rand
	// gridOfByte is the direction's permutation: indexes 0..255
	// carry bytes, 256..287 are the spare grids used for padding.
	gridOfByte [288]uint16
	draw       *tsuTemplateDraw
	enc        [256]uint16 // byte -> symbol under the current template
	pool       []uint16    // padding symbols under the current template
	left       int         // symbols left in the epoch
}

func newTsuPackedEncoder(key []byte, label string, templateKey []byte, down bool, layout tsuLayout, rate float64) *tsuPackedEncoder {
	e := &tsuPackedEncoder{
		layout: layout,
		rate:   rate,
		rng:    newCodecRand(),
		draw:   newTsuTemplateDraw(templateKey, down),
	}
	for i, g := range newTsuStream(key, label).Perm(288) {
		e.gridOfByte[i] = uint16(g)
	}
	e.rotate()
	return e
}

func (e *tsuPackedEncoder) rotate() {
	t := e.draw.next()
	sym := e.layout.symbols(t)
	for b, g := range e.gridOfByte[:256] {
		e.enc[b] = sym[g]
	}
	e.pool = e.pool[:0]
	if e.layout == layoutDense {
		// Dense padding may use any symbol no grid projects to,
		// not just the spare grids.
		e.pool = append(e.pool, tsuTables().nonGrid[t]...)
	}
	for _, g := range e.gridOfByte[256:] {
		e.pool = append(e.pool, sym[g])
	}
	e.left = tsuEpochSymbols
}

// append encodes p after dst, ending on a whole 5-byte group. With
// blur, a run of 0..255 padding symbols follows the data so the wire
// length of a short write says little about its content.
func (e *tsuPackedEncoder) append(dst, p []byte, blur bool) []byte {
	if len(p) == 0 {
		return dst
	}
	tail := 0
	if blur {
		tail = e.rng.Intn(256)
	}
	syms := make([]uint16, 0, len(p)+tail+4)
	emitPad := func() {
		if e.left == 0 {
			e.rotate()
		}
		syms = append(syms, e.pool[e.rng.Intn(len(e.pool))])
		e.left--
	}
	for _, b := range p {
		if e.rate > 0 && e.rng.Float64() < e.rate {
			emitPad()
		}
		if e.left == 0 {
			e.rotate()
		}
		syms = append(syms, e.enc[b])
		e.left--
	}
	for i := 0; i < tail; i++ {
		emitPad()
	}
	for len(syms)%4 != 0 {
		emitPad()
	}
	for len(syms) >= 4 {
		dst = tsuPackGroup(dst, e.layout, syms[:4])
		syms = syms[4:]
	}
	return dst
}

func tsuPackGroup(dst []byte, layout tsuLayout, syms []uint16) []byte {
	if layout == layoutDense {
		v := uint64(syms[0]) | uint64(syms[1])<<10 | uint64(syms[2])<<20 | uint64(syms[3])<<30
		return append(dst, byte(v), byte(v>>8), byte(v>>16), byte(v>>24), byte(v>>32))
	}
	n := (uint64(syms[0])*288+uint64(syms[1]))*288*288 + uint64(syms[2])*288 + uint64(syms[3])
	var group [5]byte
	for i := 4; i >= 0; i-- {
		group[i] = tsuAlphabet[n%93]
		n /= 93
	}
	return append(dst, group[:]...)
}

var errTsuGroup = errors.New("sudoku: malformed v2 packed group")

type tsuPackedDecoder struct {
	layout     tsuLayout
	byteOfGrid [288]int16
	draw       *tsuTemplateDraw
	dec        [1024]int16 // symbol -> byte, or -1 for padding
	left       int
}

func newTsuPackedDecoder(key []byte, label string, templateKey []byte, down bool, layout tsuLayout) *tsuPackedDecoder {
	d := &tsuPackedDecoder{
		layout: layout,
		draw:   newTsuTemplateDraw(templateKey, down),
	}
	for i := range d.byteOfGrid {
		d.byteOfGrid[i] = -1
	}
	perm := newTsuStream(key, label).Perm(288)
	for b := 0; b < 256; b++ {
		d.byteOfGrid[perm[b]] = int16(b)
	}
	d.rotate()
	return d
}

func (d *tsuPackedDecoder) rotate() {
	t := d.draw.next()
	for i := range d.dec {
		d.dec[i] = -1
	}
	sym := d.layout.symbols(t)
	for g, b := range d.byteOfGrid {
		if b >= 0 {
			d.dec[sym[g]] = b
		}
	}
	d.left = tsuEpochSymbols
}

// decode decodes the whole 5-byte groups of src into dst (which must
// hold at least len(src) bytes) and returns the bytes written.
// Padding symbols are skipped. A LowEntropy group off the alphabet,
// or naming a rank past 288^4, is an error.
func (d *tsuPackedDecoder) decode(dst, src []byte) (int, error) {
	w := 0
	for len(src) >= 5 {
		var syms [4]uint16
		if d.layout == layoutDense {
			v := uint64(binary.LittleEndian.Uint32(src)) | uint64(src[4])<<32
			syms = [4]uint16{uint16(v & 1023), uint16(v >> 10 & 1023), uint16(v >> 20 & 1023), uint16(v >> 30 & 1023)}
		} else {
			var n uint64
			for i := 0; i < 5; i++ {
				digit := tsuDigitOf[src[i]]
				if digit < 0 {
					return w, errTsuGroup
				}
				n = n*93 + uint64(digit)
			}
			if n >= 288*288*288*288 {
				return w, errTsuGroup
			}
			syms[3] = uint16(n % 288)
			n /= 288
			syms[2] = uint16(n % 288)
			n /= 288
			syms[1] = uint16(n % 288)
			syms[0] = uint16(n / 288)
		}
		for _, sym := range syms {
			if b := d.dec[sym]; b >= 0 {
				dst[w] = byte(b)
				w++
			}
		}
		src = src[5:]
		d.left -= 4
		if d.left == 0 {
			d.rotate()
		}
	}
	return w, nil
}

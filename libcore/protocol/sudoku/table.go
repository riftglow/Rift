// Package sudoku implements the client side of the Sudoku v1 proxy
// protocol (4x4 sudoku clue encoding) as a sing-box outbound.
//
// The wire format follows the public Sudoku v1 protocol as implemented
// by sing-box-extended / mihomo: a key-seeded permutation of the 288
// filled 4x4 grids assigns one grid to each plaintext byte value, and
// a byte is sent as four clue bytes (cell position + value) that only
// that grid satisfies. Non-clue bytes are padding and are filtered by
// the receiver, so padding needs no length negotiation.
package sudoku

import (
	"crypto/sha256"
	"encoding/binary"
	"fmt"
	"math/bits"
	"math/rand"
	"sort"
	"strings"
	"sync"
)

// direction is one traffic direction's byte layout preference.
type direction int

const (
	dirEntropy direction = iota
	dirASCII
)

func (d direction) token() string {
	if d == dirASCII {
		return "ascii"
	}
	return "entropy"
}

// tableMode is the parsed table_type: uplink is client->server,
// downlink is server->client.
type tableMode struct {
	up   direction
	down direction
}

func (m tableMode) canonical() string {
	switch {
	case m.up == dirASCII && m.down == dirASCII:
		return "prefer_ascii"
	case m.up == dirEntropy && m.down == dirEntropy:
		return "prefer_entropy"
	default:
		return "up_" + m.up.token() + "_down_" + m.down.token()
	}
}

func parseTableMode(raw string) (tableMode, error) {
	s := strings.ToLower(strings.TrimSpace(raw))
	switch s {
	case "", "entropy", "prefer_entropy":
		return tableMode{dirEntropy, dirEntropy}, nil
	case "ascii", "prefer_ascii":
		return tableMode{dirASCII, dirASCII}, nil
	}
	rest, ok := strings.CutPrefix(s, "up_")
	if !ok {
		return tableMode{}, fmt.Errorf("invalid table_type: %q", raw)
	}
	upPart, downPart, ok := strings.Cut(rest, "_down_")
	if !ok {
		return tableMode{}, fmt.Errorf("invalid table_type: %q", raw)
	}
	up, ok1 := parseDirectionToken(upPart)
	down, ok2 := parseDirectionToken(downPart)
	if !ok1 || !ok2 {
		return tableMode{}, fmt.Errorf("invalid table_type: %q", raw)
	}
	return tableMode{up, down}, nil
}

func parseDirectionToken(s string) (direction, bool) {
	switch strings.TrimSpace(s) {
	case "ascii", "prefer_ascii":
		return dirASCII, true
	case "entropy", "prefer_entropy", "":
		return dirEntropy, true
	}
	return dirEntropy, false
}

// byteLayout maps an abstract clue (value 0..3, position 0..15) or a
// packed 6-bit group (value<<4 | position) to a wire byte, and back.
// Bytes that are not clue bytes are padding.
type byteLayout struct {
	name       string
	encodeHint [4][16]byte
	isHint     [256]bool
	// groupOf decodes a clue byte to value<<4|position (0..63).
	groupOf [256]byte
	// paddingPool holds bytes that are never clue bytes.
	paddingPool []byte
	// padMarker is a padding byte that resets the packed bit stream.
	padMarker byte
}

func (l *byteLayout) hintByte(value, pos byte) byte {
	return l.encodeHint[value&3][pos&15]
}

func asciiLayout() *byteLayout {
	l := &byteLayout{name: "ascii", padMarker: 0x3F}
	for i := 0; i < 32; i++ {
		l.paddingPool = append(l.paddingPool, byte(0x20+i))
	}
	for value := 0; value < 4; value++ {
		for pos := 0; pos < 16; pos++ {
			b := byte(0x40 | value<<4 | pos)
			if b == 0x7F {
				b = '\n'
			}
			l.encodeHint[value][pos] = b
		}
	}
	for b := 0; b < 256; b++ {
		if b&0x40 != 0 {
			l.isHint[b] = true
			l.groupOf[b] = byte(b & 0x3F)
		}
	}
	l.isHint['\n'] = true
	l.groupOf['\n'] = 0x3F
	return l
}

func entropyLayout() *byteLayout {
	l := &byteLayout{name: "entropy", padMarker: 0x80}
	for i := 0; i < 8; i++ {
		l.paddingPool = append(l.paddingPool, byte(0x80+i), byte(0x10+i))
	}
	for value := 0; value < 4; value++ {
		for pos := 0; pos < 16; pos++ {
			l.encodeHint[value][pos] = byte(value<<5 | pos)
		}
	}
	for b := 0; b < 256; b++ {
		if b&0x90 == 0 {
			l.isHint[b] = true
			l.groupOf[b] = byte((b>>1)&0x30 | b&0x0F)
		}
	}
	return l
}

// customLayout builds a layout from an 8-symbol pattern with exactly
// two 'x', two 'p' and four 'v' characters, most significant bit
// first: x bits are always set in a clue byte, p bits carry the clue
// value (first p is the high bit), v bits carry the cell position
// (first v is the high bit). Padding bytes drop one x bit.
func customLayout(pattern string) (*byteLayout, error) {
	cleaned := strings.ToLower(strings.ReplaceAll(strings.TrimSpace(pattern), " ", ""))
	if len(cleaned) != 8 {
		return nil, fmt.Errorf("custom table must have 8 symbols, got %d", len(cleaned))
	}
	var xBits, pBits, vBits []uint
	for i := 0; i < 8; i++ {
		bit := uint(7 - i)
		switch cleaned[i] {
		case 'x':
			xBits = append(xBits, bit)
		case 'p':
			pBits = append(pBits, bit)
		case 'v':
			vBits = append(vBits, bit)
		default:
			return nil, fmt.Errorf("invalid char %q in custom table", cleaned[i])
		}
	}
	if len(xBits) != 2 || len(pBits) != 2 || len(vBits) != 4 {
		return nil, fmt.Errorf("custom table must contain exactly 2 x, 2 p, 4 v")
	}
	var xMask byte
	for _, bit := range xBits {
		xMask |= 1 << bit
	}
	encode := func(value, pos byte, dropX int) byte {
		out := xMask
		if dropX >= 0 {
			out &^= 1 << xBits[dropX]
		}
		if value&2 != 0 {
			out |= 1 << pBits[0]
		}
		if value&1 != 0 {
			out |= 1 << pBits[1]
		}
		for i, bit := range vBits {
			if pos>>(3-uint(i))&1 != 0 {
				out |= 1 << bit
			}
		}
		return out
	}
	paddingSet := make(map[byte]bool)
	var padding []byte
	for drop := range xBits {
		for value := 0; value < 4; value++ {
			for pos := 0; pos < 16; pos++ {
				b := encode(byte(value), byte(pos), drop)
				if bits.OnesCount8(b) >= 5 && !paddingSet[b] {
					paddingSet[b] = true
					padding = append(padding, b)
				}
			}
		}
	}
	sort.Slice(padding, func(i, j int) bool { return padding[i] < padding[j] })
	if len(padding) == 0 {
		return nil, fmt.Errorf("custom table produced empty padding pool")
	}
	l := &byteLayout{
		name:        "custom(" + cleaned + ")",
		paddingPool: padding,
		padMarker:   padding[0],
	}
	for value := 0; value < 4; value++ {
		for pos := 0; pos < 16; pos++ {
			l.encodeHint[value][pos] = encode(byte(value), byte(pos), -1)
		}
	}
	for b := 0; b < 256; b++ {
		wire := byte(b)
		if wire&xMask != xMask {
			continue
		}
		l.isHint[b] = true
		var value, pos byte
		if wire&(1<<pBits[0]) != 0 {
			value |= 2
		}
		if wire&(1<<pBits[1]) != 0 {
			value |= 1
		}
		for i, bit := range vBits {
			if wire&(1<<bit) != 0 {
				pos |= 1 << (3 - uint(i))
			}
		}
		l.groupOf[b] = value<<4 | pos
	}
	return l, nil
}

func resolveLayout(dir direction, customPattern string) (*byteLayout, error) {
	if dir == dirASCII {
		return asciiLayout(), nil
	}
	if strings.TrimSpace(customPattern) != "" {
		return customLayout(customPattern)
	}
	return entropyLayout(), nil
}

// validateCustomPattern checks a pattern even when the ascii direction
// would ignore it, so a typo fails at config load instead of silently
// connecting with a different table than the server expects.
func validateCustomPattern(pattern string) error {
	if strings.TrimSpace(pattern) == "" {
		return nil
	}
	_, err := customLayout(pattern)
	return err
}

// grid is one filled 4x4 sudoku grid, row-major, values 1..4.
type grid [16]uint8

var allGrids = sync.OnceValue(func() []grid {
	var grids []grid
	var g grid
	var fill func(idx int)
	fill = func(idx int) {
		if idx == 16 {
			grids = append(grids, g)
			return
		}
		row, col := idx/4, idx%4
		boxRow, boxCol := row/2*2, col/2*2
		for num := uint8(1); num <= 4; num++ {
			ok := true
			for i := 0; i < 4 && ok; i++ {
				if g[row*4+i] == num || g[i*4+col] == num {
					ok = false
				}
			}
			for r := 0; r < 2 && ok; r++ {
				for c := 0; c < 2 && ok; c++ {
					if g[(boxRow+r)*4+boxCol+c] == num {
						ok = false
					}
				}
			}
			if ok {
				g[idx] = num
				fill(idx + 1)
				g[idx] = 0
			}
		}
	}
	fill(0)
	return grids
})

// shuffledGrids orders the 288 grids by a key-seeded shuffle. The
// grid at index k encodes plaintext byte k; the last 32 grids encode
// nothing. The math/rand v1 stream is part of the wire contract.
func shuffledGrids(key string) []grid {
	sum := sha256.Sum256([]byte(key))
	rng := rand.New(rand.NewSource(int64(binary.BigEndian.Uint64(sum[:8]))))
	grids := make([]grid, len(allGrids()))
	copy(grids, allGrids())
	rng.Shuffle(len(grids), func(i, j int) {
		grids[i], grids[j] = grids[j], grids[i]
	})
	return grids
}

// hintPositions lists every choice of 4 cells out of 16, in
// lexicographic order.
var hintPositions = sync.OnceValue(func() [][4]uint8 {
	var out [][4]uint8
	for a := 0; a < 16; a++ {
		for b := a + 1; b < 16; b++ {
			for c := b + 1; c < 16; c++ {
				for d := c + 1; d < 16; d++ {
					out = append(out, [4]uint8{uint8(a), uint8(b), uint8(c), uint8(d)})
				}
			}
		}
	}
	return out
})

// table is one direction's codec table plus the opposite direction's.
type table struct {
	layout   *byteLayout
	opposite *table
	hint     uint32
	// puzzles[b] holds every clue set (4 wire bytes, cell order) that
	// uniquely identifies plaintext byte b.
	puzzles [256][][4]byte
	// clueGrids[pos<<2|value] is the set of shuffled-grid indexes
	// whose grid has value+1 at pos, as a 288-bit mask. Four clues
	// decode to a byte exactly when their masks share a single grid
	// among the first 256.
	clueGrids [64][5]uint64
}

func (t *table) isASCII() bool { return t.layout.name == "ascii" }

// decodeClues resolves four abstract clues (pos<<2|value) to a byte.
func (t *table) decodeClues(a, b, c, d uint8) (byte, bool) {
	sa, sb, sc, sd := &t.clueGrids[a&63], &t.clueGrids[b&63], &t.clueGrids[c&63], &t.clueGrids[d&63]
	var r [5]uint64
	for i := 0; i < 5; i++ {
		r[i] = sa[i] & sb[i] & sc[i] & sd[i]
	}
	// Exactly one shared grid, and it must carry a byte (< 256).
	if r[4] != 0 {
		return 0, false
	}
	found := -1
	for i := 0; i < 4; i++ {
		if r[i] == 0 {
			continue
		}
		if r[i]&(r[i]-1) != 0 || found >= 0 {
			return 0, false
		}
		found = i*64 + bits.TrailingZeros64(r[i])
	}
	if found < 0 {
		return 0, false
	}
	return byte(found), true
}

func newDirectionTable(key string, dir direction, customPattern string) (*table, error) {
	layout, err := resolveLayout(dir, customPattern)
	if err != nil {
		return nil, err
	}
	t := &table{layout: layout}
	grids := shuffledGrids(key)
	for k, g := range grids {
		for pos, value := range g {
			t.clueGrids[pos<<2|int(value-1)][k>>6] |= 1 << (uint(k) & 63)
		}
	}
	for byteVal := 0; byteVal < 256; byteVal++ {
		g := &grids[byteVal]
		for _, positions := range hintPositions() {
			var clues [4]uint8
			for i, pos := range positions {
				clues[i] = pos<<2 | (g[pos] - 1)
			}
			if got, ok := t.decodeClues(clues[0], clues[1], clues[2], clues[3]); !ok || got != byte(byteVal) {
				continue
			}
			var puzzle [4]byte
			for i, pos := range positions {
				puzzle[i] = layout.hintByte(g[pos]-1, pos)
			}
			t.puzzles[byteVal] = append(t.puzzles[byteVal], puzzle)
		}
		if len(t.puzzles[byteVal]) == 0 {
			return nil, fmt.Errorf("sudoku: no puzzle for byte %d", byteVal)
		}
	}
	return t, nil
}

// tableHintFingerprint identifies a table choice to the server when
// several custom tables rotate per connection. The exact hash input
// is part of the wire contract.
func tableHintFingerprint(key string, mode tableMode, upPattern, downPattern string) uint32 {
	sum := sha256.Sum256([]byte(strings.Join([]string{
		"sudoku-table-hint",
		key,
		mode.canonical(),
		strings.ToLower(strings.TrimSpace(upPattern)),
		strings.ToLower(strings.TrimSpace(downPattern)),
	}, "\x00")))
	return binary.BigEndian.Uint32(sum[:4])
}

func patternForDirection(dir direction, pattern string) string {
	if dir == dirEntropy {
		return pattern
	}
	return ""
}

// newTable builds the uplink table with the downlink table attached
// as its opposite. A custom pattern only applies to entropy
// directions.
func newTable(key string, mode tableMode, customPattern string) (*table, error) {
	upPattern := patternForDirection(mode.up, customPattern)
	downPattern := patternForDirection(mode.down, customPattern)
	hint := tableHintFingerprint(key, mode, upPattern, downPattern)
	up, err := newDirectionTable(key, mode.up, upPattern)
	if err != nil {
		return nil, err
	}
	up.hint = hint
	if mode.up == mode.down {
		up.opposite = up
		return up, nil
	}
	down, err := newDirectionTable(key, mode.down, downPattern)
	if err != nil {
		return nil, err
	}
	down.hint = hint
	up.opposite = down
	down.opposite = up
	return up, nil
}

// Tables are immutable and moderately expensive to build; cache them
// by seed/mode/pattern so several nodes sharing a key build once.
// The cache is bounded: keys come from node configs (subscriptions
// included), so an unbounded cache would pin every table ever built
// for the life of the process. At the bound the whole cache is
// dropped and rebuilt on demand; tables in use stay alive through
// their owners' references.
const maxCachedTables = 32

var (
	tableCacheMu sync.Mutex
	tableCache   = make(map[string]*table)
)

func cachedTable(key string, mode tableMode, customPattern string) (*table, error) {
	cacheKey := key + "\x00" + mode.canonical() + "\x00" + strings.ToLower(strings.TrimSpace(customPattern))
	tableCacheMu.Lock()
	cached := tableCache[cacheKey]
	tableCacheMu.Unlock()
	if cached != nil {
		return cached, nil
	}
	built, err := newTable(key, mode, customPattern)
	if err != nil {
		return nil, err
	}
	return storeCachedTable(cacheKey, built), nil
}

// storeCachedTable inserts built unless another goroutine stored the
// same key first, and returns the table to use.
func storeCachedTable(cacheKey string, built *table) *table {
	tableCacheMu.Lock()
	defer tableCacheMu.Unlock()
	if cached := tableCache[cacheKey]; cached != nil {
		return cached
	}
	if len(tableCache) >= maxCachedTables {
		tableCache = make(map[string]*table)
	}
	tableCache[cacheKey] = built
	return built
}

// maxCustomTables bounds custom_tables rotation: each pattern is a
// full table build, and the list comes from node config.
const maxCustomTables = 16

// buildClientTables returns one table per custom pattern. A non-empty
// customTables list overrides the single customTable. Duplicate
// patterns (after the same normalization customLayout applies) build
// once; more than maxCustomTables distinct patterns is a config
// error rather than a silent truncation the server would not expect.
func buildClientTables(seed string, mode tableMode, customTable string, customTables []string) ([]*table, error) {
	patterns := make([]string, 0, len(customTables))
	seen := make(map[string]bool, len(customTables))
	for _, pattern := range customTables {
		if strings.TrimSpace(pattern) == "" {
			continue
		}
		normalized := strings.ToLower(strings.ReplaceAll(strings.TrimSpace(pattern), " ", ""))
		if seen[normalized] {
			continue
		}
		seen[normalized] = true
		patterns = append(patterns, pattern)
	}
	if len(patterns) > maxCustomTables {
		return nil, fmt.Errorf("sudoku: custom_tables supports at most %d tables, got %d", maxCustomTables, len(patterns))
	}
	if len(patterns) == 0 {
		patterns = []string{customTable}
	}
	tables := make([]*table, 0, len(patterns))
	for _, pattern := range patterns {
		if err := validateCustomPattern(pattern); err != nil {
			return nil, err
		}
		t, err := cachedTable(seed, mode, pattern)
		if err != nil {
			return nil, err
		}
		tables = append(tables, t)
	}
	return tables, nil
}

package sudoku

import (
	"encoding/hex"
	"math/big"
	"strings"
)

// Minimal Edwards25519 arithmetic, just enough to canonicalize key
// material into the seed both sides share:
//
//   - a 32-byte hex public key (compressed point) is its own seed;
//   - a 32-byte hex master scalar or a 64-byte hex split key
//     (r||k, master = r+k mod L) seeds from the derived public key;
//   - anything else (password, UUID, ...) is used verbatim.
//
// This runs once per outbound at config load, so plain math/big
// affine arithmetic is plenty and avoids a new dependency.
var (
	edP, _ = new(big.Int).SetString("57896044618658097711785492504343953926634992332820282019728792003956564819949", 10)
	edL, _ = new(big.Int).SetString("723700557733226221397318656304299424085711635937990760600195093828545425057", 10)
	// d = -121665/121666 mod p
	edD = func() *big.Int {
		inv := new(big.Int).ModInverse(big.NewInt(121666), edP)
		d := new(big.Int).Mul(big.NewInt(-121665), inv)
		return d.Mod(d, edP)
	}()
)

type edPoint struct {
	x, y *big.Int
}

func edMod(v *big.Int) *big.Int {
	return new(big.Int).Mod(v, edP)
}

func edBasePoint() *edPoint {
	// By = 4/5, Bx is the even root of (By^2-1)/(d*By^2+1).
	by := edMod(new(big.Int).Mul(big.NewInt(4), new(big.Int).ModInverse(big.NewInt(5), edP)))
	bx := edRecoverX(by, 0)
	return &edPoint{x: bx, y: by}
}

// edRecoverX returns the x coordinate for a y, with the requested
// sign bit (x mod 2), or nil if y is not on the curve.
func edRecoverX(y *big.Int, sign uint) *big.Int {
	y2 := edMod(new(big.Int).Mul(y, y))
	num := edMod(new(big.Int).Sub(y2, big.NewInt(1)))
	den := edMod(new(big.Int).Add(new(big.Int).Mul(edD, y2), big.NewInt(1)))
	denInv := new(big.Int).ModInverse(den, edP)
	if denInv == nil {
		return nil
	}
	x2 := edMod(new(big.Int).Mul(num, denInv))
	x := new(big.Int).ModSqrt(x2, edP)
	if x == nil {
		return nil
	}
	if x.Sign() == 0 && sign == 1 {
		return nil
	}
	if uint(x.Bit(0)) != sign {
		x = new(big.Int).Sub(edP, x)
	}
	return x
}

func edAdd(a, b *edPoint) *edPoint {
	// Twisted Edwards with a = -1:
	//   x3 = (x1*y2 + x2*y1) / (1 + d*x1*x2*y1*y2)
	//   y3 = (y1*y2 + x1*x2) / (1 - d*x1*x2*y1*y2)
	x1x2 := new(big.Int).Mul(a.x, b.x)
	y1y2 := new(big.Int).Mul(a.y, b.y)
	dTerm := edMod(new(big.Int).Mul(edD, new(big.Int).Mul(x1x2, y1y2)))
	xNum := edMod(new(big.Int).Add(new(big.Int).Mul(a.x, b.y), new(big.Int).Mul(b.x, a.y)))
	yNum := edMod(new(big.Int).Add(y1y2, x1x2))
	xDen := new(big.Int).ModInverse(edMod(new(big.Int).Add(big.NewInt(1), dTerm)), edP)
	yDen := new(big.Int).ModInverse(edMod(new(big.Int).Sub(big.NewInt(1), dTerm)), edP)
	return &edPoint{
		x: edMod(new(big.Int).Mul(xNum, xDen)),
		y: edMod(new(big.Int).Mul(yNum, yDen)),
	}
}

func edScalarBaseMult(scalar *big.Int) *edPoint {
	result := &edPoint{x: big.NewInt(0), y: big.NewInt(1)}
	addend := edBasePoint()
	for i := 0; i < scalar.BitLen(); i++ {
		if scalar.Bit(i) == 1 {
			result = edAdd(result, addend)
		}
		addend = edAdd(addend, addend)
	}
	return result
}

func (p *edPoint) encode() []byte {
	out := make([]byte, 32)
	yBytes := p.y.Bytes()
	for i := 0; i < len(yBytes) && i < 32; i++ {
		out[i] = yBytes[len(yBytes)-1-i]
	}
	if p.x.Bit(0) == 1 {
		out[31] |= 0x80
	}
	return out
}

// decodeEdPoint validates a compressed point encoding.
func decodeEdPoint(b []byte) bool {
	if len(b) != 32 {
		return false
	}
	sign := uint(b[31] >> 7)
	yBytes := make([]byte, 32)
	copy(yBytes, b)
	yBytes[31] &^= 0x80
	// Little-endian to big.Int.
	for i, j := 0, 31; i < j; i, j = i+1, j-1 {
		yBytes[i], yBytes[j] = yBytes[j], yBytes[i]
	}
	y := new(big.Int).SetBytes(yBytes)
	if y.Cmp(edP) >= 0 {
		return false
	}
	return edRecoverX(y, sign) != nil
}

// parseEdScalar parses a canonical scalar (little-endian, < L).
func parseEdScalar(b []byte) (*big.Int, bool) {
	if len(b) != 32 {
		return nil, false
	}
	reversed := make([]byte, 32)
	for i := 0; i < 32; i++ {
		reversed[i] = b[31-i]
	}
	v := new(big.Int).SetBytes(reversed)
	if v.Cmp(edL) >= 0 {
		return nil, false
	}
	return v, true
}

// clientSeed canonicalizes the configured key into the seed used for
// table generation and PSK/session key derivation. The server
// configures the public key (or the same password), so both sides
// land on the same seed.
func clientSeed(key string) string {
	key = strings.TrimSpace(key)
	if key == "" {
		return ""
	}
	raw, err := hex.DecodeString(key)
	if err != nil {
		return key
	}
	switch len(raw) {
	case 32:
		// Ambiguous: a compressed public key wins over a master
		// scalar, matching the reference clients.
		if decodeEdPoint(raw) {
			return hex.EncodeToString(raw)
		}
		if scalar, ok := parseEdScalar(raw); ok {
			return hex.EncodeToString(edScalarBaseMult(scalar).encode())
		}
	case 64:
		r, okR := parseEdScalar(raw[:32])
		k, okK := parseEdScalar(raw[32:])
		if okR && okK {
			master := new(big.Int).Mod(new(big.Int).Add(r, k), edL)
			return hex.EncodeToString(edScalarBaseMult(master).encode())
		}
	}
	return key
}

package libcore

import (
	"fmt"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/sagernet/sing-box/common/srs"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
)

func writeTestSRS(t *testing.T, path string, suffixes int) {
	t.Helper()
	domains := make([]string, suffixes)
	for i := range domains {
		domains[i] = fmt.Sprintf("example-%d.com", i)
	}
	f, err := os.Create(path)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	err = srs.Write(f, option.PlainRuleSet{Rules: []option.HeadlessRule{{
		Type:           C.RuleTypeDefault,
		DefaultOptions: option.DefaultHeadlessRule{DomainSuffix: domains},
	}}}, C.RuleSetVersionCurrent)
	if err != nil {
		t.Fatal(err)
	}
}

// 358: positive validation is cached by (path, format, size, mtime);
// a changed file revalidates, negatives are never cached.
func TestUsableSRSCache(t *testing.T) {
	path := filepath.Join(t.TempDir(), "geosite-test.srs")
	writeTestSRS(t, path, 100)
	if !usableSRS(path, C.RuleSetFormatBinary) {
		t.Fatal("valid srs rejected")
	}
	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	// Corrupt in place preserving size+mtime: cache hit skips the
	// parse (documented hole; the kernel parse at load still fails
	// loudly). This also proves the second call did not re-parse.
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	for i := range data {
		data[i] ^= 0xFF
	}
	if err := os.WriteFile(path, data, 0644); err != nil {
		t.Fatal(err)
	}
	if err := os.Chtimes(path, info.ModTime(), info.ModTime()); err != nil {
		t.Fatal(err)
	}
	if !usableSRS(path, C.RuleSetFormatBinary) {
		t.Fatal("expected cache hit for unchanged size+mtime")
	}
	// mtime moves (download replacement): revalidate and reject.
	later := info.ModTime().Add(time.Second)
	if err := os.Chtimes(path, later, later); err != nil {
		t.Fatal(err)
	}
	if usableSRS(path, C.RuleSetFormatBinary) {
		t.Fatal("corrupt srs accepted after mtime change")
	}
	// Negative not cached: fixing the file is picked up immediately.
	writeTestSRS(t, path, 100)
	if !usableSRS(path, C.RuleSetFormatBinary) {
		t.Fatal("repaired srs still rejected")
	}
	// Missing/empty stay false.
	if usableSRS(path+"-missing", C.RuleSetFormatBinary) {
		t.Fatal("missing file accepted")
	}
}

func BenchmarkUsableSRS(b *testing.B) {
	path := filepath.Join(b.TempDir(), "geosite-big.srs")
	domains := make([]string, 20000)
	for i := range domains {
		domains[i] = fmt.Sprintf("example-%d.com", i)
	}
	f, err := os.Create(path)
	if err != nil {
		b.Fatal(err)
	}
	err = srs.Write(f, option.PlainRuleSet{Rules: []option.HeadlessRule{{
		Type:           C.RuleTypeDefault,
		DefaultOptions: option.DefaultHeadlessRule{DomainSuffix: domains},
	}}}, C.RuleSetVersionCurrent)
	f.Close()
	if err != nil {
		b.Fatal(err)
	}
	b.Run("uncached-parse", func(b *testing.B) {
		for range b.N {
			if !parseRuleSetFile(path, C.RuleSetFormatBinary) {
				b.Fatal("parse failed")
			}
		}
	})
	if !usableSRS(path, C.RuleSetFormatBinary) {
		b.Fatal("valid srs rejected")
	}
	b.Run("cached", func(b *testing.B) {
		for range b.N {
			if !usableSRS(path, C.RuleSetFormatBinary) {
				b.Fatal("cache hit failed")
			}
		}
	})
}

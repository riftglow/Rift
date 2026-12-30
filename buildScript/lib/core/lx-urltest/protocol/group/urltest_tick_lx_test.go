package group

import (
	"testing"
	"time"
)

// 365: the lx handled paths of urlTest return before the upstream
// ticker reset at its tail; resetTickerLx re-arms the ticker for a
// full interval so a long handled run is not followed at once by
// the buffered tick.
func TestResetTickerLx(t *testing.T) {
	t.Run("postpones next tick by interval", func(t *testing.T) {
		g := &URLTestGroup{
			interval: time.Hour,
			ticker:   time.NewTicker(10 * time.Millisecond),
		}
		defer g.ticker.Stop()
		g.resetTickerLx()
		select {
		case <-g.ticker.C:
			t.Fatal("ticker fired on the old schedule after reset")
		case <-time.After(60 * time.Millisecond):
		}
	})

	t.Run("nil ticker is a no-op", func(t *testing.T) {
		g := &URLTestGroup{interval: time.Hour}
		g.resetTickerLx()
	})
}

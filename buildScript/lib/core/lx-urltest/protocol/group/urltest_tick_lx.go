package group

// lx:begin SPEC 125 tick freshness
//
// A non-forced run skips a node whose history is younger than the freshness
// window. Upstream uses interval as the window, but history is stamped when the
// probe ends while the ticker fires exactly every interval, so at the next tick
// a node probed by the previous tick is interval minus the probe time old and is
// skipped: every node was probed once per 2×interval (least_test and failover).
//
// The window is the time since the previous tick run ended, capped at interval:
// history written by the previous tick run is never fresh, history written after
// it (a manual URLTest, a nested group's own ticker) still is. Forced runs keep
// upstream semantics and do not move the mark.
//
// A tick run longer than interval would otherwise be followed at once by the
// tick the ticker buffered during it, and the group would probe without a
// break. A tick that comes less than interval/2 after the previous tick run
// ended is skipped: there is always at least interval/2 of quiet.
//
// The mark is an rrClock reading (monotonic time since the package base): a
// wall clock set back or forward moves neither the window nor the pause.

import (
	"context"
	"time"

	"github.com/sagernet/sing-box/adapter"
)

// testNodesTick is testNodes for a non-forced (ticker) run.
func (g *URLTestGroup) testNodesTick(ctx context.Context, outbounds []adapter.Outbound) map[string]uint16 {
	var lastEnd time.Time
	if mark := g.lastTickRunEnd.Load(); mark != 0 {
		lastEnd = rrTime(mark)
	}
	window := tickFreshWindow(g.interval, lastEnd, time.Now())
	result := URLTestOutbounds(ctx, g.outbound, g.history, g.logger, outbounds, g.link, window, false) // ctx carries the probe hook (testNodes)
	g.lastTickRunEnd.Store(rrClock(time.Now()))
	return result
}

// tickTooSoon reports whether a tick run must be skipped: the previous tick run
// ended less than interval/2 ago.
func (g *URLTestGroup) tickTooSoon() bool {
	mark := g.lastTickRunEnd.Load()
	return mark != 0 && time.Since(rrTime(mark)) < g.interval/2
}

// firstTickRunLx reports whether loopCheck runs a probe at once when the ticker
// starts: always, unless the group is out of the active routing tree (SPEC 020).
// Batch 2 (-141): the first tick used to wait a full interval (time.NewTicker),
// so a dead selected member was not re-probed until interval after the group
// started, and every restart reset that wait. The PostStart one-shot is a single
// attempt; the ticker is the recurring prober, so its first run must not wait.
func (g *URLTestGroup) firstTickRunLx() bool {
	return !g.probeGatedLx()
}

// tickFreshWindow returns the freshness window for a tick run: the time since
// the previous tick run ended, at most interval; interval before the first run.
func tickFreshWindow(interval time.Duration, lastEnd, now time.Time) time.Duration {
	if lastEnd.IsZero() {
		return interval
	}
	since := now.Sub(lastEnd)
	if since < 0 {
		return 0
	}
	if since > interval {
		return interval
	}
	return since
}

// resetTickerLx mirrors the tail of upstream urlTest (beta.7): a finished
// run re-arms the ticker for a full interval, unless paused. The lx handled
// paths (round_robin / failover scheduled and forced runs, the tickTooSoon
// skip) return before that tail, so they call this instead — without it the
// ticker keeps firing on its start-anchored schedule and a long handled run
// is followed at once by the buffered tick.
func (g *URLTestGroup) resetTickerLx() {
	g.access.Lock()
	defer g.access.Unlock()
	if g.ticker != nil && (g.pause == nil || !g.pause.IsPaused()) {
		g.ticker.Reset(g.interval)
	}
}

// lx:end SPEC 125

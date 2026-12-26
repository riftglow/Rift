package sudoku

// tsumux: the stream multiplexer carried by a v2 session.
//
// Frame: type(1) | streamId uint32be | len uint16be | payload
// (<=16384). Types: 0 Data, 1 Open (kind(1) | SOCKS5 address;
// kind 0=TCP stream, 1=UDP datagram association with empty
// address), 2 Fin, 3 Reset, 4 Window (uint32be credit increment,
// payload exactly 4), 5 Dgram (SOCKS5 address | UDP payload),
// 6 Ping (8 bytes, answered with Pong), 7 Pong. Unknown types
// 0x08..0x7F kill the session, >=0x80 are skipped. Frames for
// unknown streams are ignored. The client opens odd ids from 1,
// stepping by 2; a client session never accepts streams, so an
// Open from the server is a protocol error.
//
// Flow control is a fixed window: 262144 bytes of credit each way,
// implicit at open. Data never exceeds credit; the receiver
// returns credit in Window frames once 64KiB has been read.
// Datagram streams have no flow control; queued-out datagrams
// drop, as UDP would, and oversize ones are rejected with an
// EMSGSIZE-wrapping error so relays drop just that packet.

import (
	"bufio"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	M "github.com/sagernet/sing/common/metadata"
)

const (
	frameData   = 0x00
	frameOpen   = 0x01
	frameFin    = 0x02
	frameReset  = 0x03
	frameWindow = 0x04
	frameDgram  = 0x05
	framePing   = 0x06
	framePong   = 0x07
)

const (
	kindStream   = 0x00
	kindDatagram = 0x01
)

const (
	muxHeaderSize    = 7
	muxMaxPayload    = 16 << 10
	muxWindow        = 256 << 10 // initial credit, each direction
	muxWindowUpdate  = 64 << 10  // read bytes before returning credit
	muxBatchSize     = 64 << 10  // data bytes gathered per write
	muxDgramQueue    = 64 << 10  // queued bytes beyond which datagrams drop
	muxMaxUrgent     = 1 << 20   // queued control bytes beyond which the peer is abusive
	muxDgramBacklog  = 128       // received datagrams buffered per stream
	muxAcceptBacklog = 256
)

const (
	muxProbeAfter  = 10 * time.Second // silence after which a write carries a ping
	muxPongTimeout = 30 * time.Second // ping unanswered this long: peer is gone
	muxSilentPing  = 2 * time.Minute  // silence after which a session is pinged anyway
	muxRetireAfter = time.Minute      // idle/empty session takes no new streams
	muxDialTimeout = 15 * time.Second // bound on one shared session dial
	muxDialErrTTL  = 2 * time.Second  // dial failure shared with later opens this long
	// A Window increment returns credit for bytes the peer read; it
	// cannot exceed the window plus one update batch of slop (a
	// receiver may batch the last partial update into the frame).
	muxMaxWindowInc = muxWindow + muxWindowUpdate
)

var (
	errMuxClosed   = errors.New("sudoku: v2 session closed")
	errMuxReset    = errors.New("sudoku: v2 stream reset")
	errMuxProtocol = errors.New("sudoku: v2 protocol violation")
	errMuxSilent   = errors.New("sudoku: v2 peer not responding")
	errWriteClosed = errors.New("sudoku: write after CloseWrite")
)

func appendMuxFrame(b []byte, typ byte, id uint32, payload []byte) []byte {
	b = append(b, typ)
	b = binary.BigEndian.AppendUint32(b, id)
	b = binary.BigEndian.AppendUint16(b, uint16(len(payload)))
	return append(b, payload...)
}

func muxNotify(c chan struct{}) {
	select {
	case c <- struct{}{}:
	default:
	}
}

// muxSession multiplexes streams over one v2 session connection.
// One writer goroutine owns the write side: urgent frames (control
// and datagrams) go first, then data frames from streams that have
// data and credit, one frame per stream in turn.
type muxSession struct {
	conn   io.ReadWriteCloser
	client bool

	mu         sync.Mutex
	streams    map[uint32]*muxStream
	nextID     uint32
	err        error
	done       chan struct{}
	accepts    chan *muxStream // nil on a client session
	retired    bool            // takes no new streams
	emptySince time.Time       // when it last had no streams

	wmu    sync.Mutex
	urgent []byte
	ready  []*muxStream // streams with data and credit, served in turn
	wake   chan struct{}

	lastRecv atomic.Int64 // unixnano of the last frame received
	pingSent atomic.Int64 // unixnano of the last ping sent

	// closeWhenEmpty ends the session as soon as its last stream
	// closes instead of pooling it idle (SetKeepIdleConnections
	// with keep=false).
	closeWhenEmpty atomic.Bool
}

func newMuxSession(conn io.ReadWriteCloser) *muxSession {
	return newMuxSessionMode(conn, true)
}

// newMuxSessionMode with client=false is the accepting side; only
// the tests run it, production is always the client.
func newMuxSessionMode(conn io.ReadWriteCloser, client bool) *muxSession {
	s := &muxSession{
		conn:       conn,
		client:     client,
		streams:    make(map[uint32]*muxStream),
		nextID:     1,
		done:       make(chan struct{}),
		wake:       make(chan struct{}, 1),
		emptySince: time.Now(),
	}
	if !client {
		s.nextID = 2
		s.accepts = make(chan *muxStream, muxAcceptBacklog)
	}
	s.lastRecv.Store(time.Now().UnixNano())
	go s.readLoop()
	go s.writeLoop()
	go s.keepalive()
	return s
}

// Open opens a stream of the given kind to addr (SOCKS5 encoded,
// empty for a datagram association). It never waits for the peer:
// data written right away travels with the open frame.
//
// A client session that has had no stream, or heard nothing, for a
// minute is retired: Open fails so new streams go to a fresh
// session instead of a connection that may have died unnoticed;
// existing streams run on, and the session ends once they have.
func (s *muxSession) Open(kind byte, addr []byte) (*muxStream, error) {
	now := time.Now()
	s.mu.Lock()
	if s.err != nil {
		err := s.err
		s.mu.Unlock()
		return nil, err
	}
	if s.client && !s.retired &&
		(now.UnixNano()-s.lastRecv.Load() > int64(muxRetireAfter) ||
			len(s.streams) == 0 && now.Sub(s.emptySince) > muxRetireAfter) {
		s.retired = true
	}
	if s.retired {
		empty := len(s.streams) == 0
		s.mu.Unlock()
		if empty {
			s.fail(errMuxClosed)
		}
		return nil, errMuxClosed
	}
	id := s.nextID
	s.nextID += 2
	st := newMuxStream(s, id, kind, addr)
	s.streams[id] = st
	s.mu.Unlock()
	payload := make([]byte, 0, 1+len(addr))
	payload = append(payload, kind)
	payload = append(payload, addr...)
	s.control(frameOpen, id, payload)
	return st, nil
}

// Accept returns the next stream the peer opened (server side).
func (s *muxSession) Accept() (*muxStream, error) {
	select {
	case st := <-s.accepts:
		return st, nil
	case <-s.done:
		return nil, s.Err()
	}
}

func (s *muxSession) Close() error {
	s.fail(errMuxClosed)
	return nil
}

func (s *muxSession) Err() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.err
}

func (s *muxSession) fail(err error) {
	s.mu.Lock()
	if s.err != nil {
		s.mu.Unlock()
		return
	}
	s.err = err
	close(s.done)
	s.mu.Unlock()
	s.conn.Close()
}

func (s *muxSession) remove(id uint32) {
	s.mu.Lock()
	delete(s.streams, id)
	end := false
	if len(s.streams) == 0 {
		s.emptySince = time.Now()
		// Retire under the lock so a racing Open either added its
		// stream first (then the session is not empty) or sees the
		// retirement and fails, instead of opening on a session
		// that is about to end.
		if s.retired || s.closeWhenEmpty.Load() {
			s.retired = true
			end = true
		}
	}
	s.mu.Unlock()
	if end {
		s.fail(errMuxClosed)
	}
}

// closeIfIdle ends the session if it has no live streams and
// reports whether it did. Retirement is marked under the lock, so
// a racing Open cannot slip a stream onto a closing session.
func (s *muxSession) closeIfIdle() bool {
	s.mu.Lock()
	if s.err != nil || len(s.streams) > 0 {
		s.mu.Unlock()
		return false
	}
	s.retired = true
	s.mu.Unlock()
	s.fail(errMuxClosed)
	return true
}

// control queues an urgent frame. It never blocks, so the read loop
// may call it.
func (s *muxSession) control(typ byte, id uint32, payload []byte) {
	s.wmu.Lock()
	s.urgent = appendMuxFrame(s.urgent, typ, id, payload)
	abusive := len(s.urgent) > muxMaxUrgent
	s.wmu.Unlock()
	if abusive {
		s.fail(errMuxProtocol)
	}
	muxNotify(s.wake)
}

// datagram queues a datagram frame, or drops it when the urgent
// queue is already long, as UDP would.
func (s *muxSession) datagram(id uint32, p []byte) {
	s.wmu.Lock()
	if len(s.urgent) < muxDgramQueue {
		s.urgent = appendMuxFrame(s.urgent, frameDgram, id, p)
	}
	s.wmu.Unlock()
	muxNotify(s.wake)
}

func (s *muxSession) schedule(st *muxStream) {
	s.wmu.Lock()
	if !st.queued {
		st.queued = true
		s.ready = append(s.ready, st)
	}
	s.wmu.Unlock()
	muxNotify(s.wake)
}

func (s *muxSession) writeLoop() {
	var buf []byte
	for {
		select {
		case <-s.wake:
		case <-s.done:
			return
		}
		s.probe()
		for {
			buf = s.batch(buf[:0])
			if len(buf) == 0 {
				break
			}
			if _, err := s.conn.Write(buf); err != nil {
				s.fail(err)
				return
			}
		}
		if cap(buf) > 4*muxBatchSize {
			buf = nil
		}
	}
}

// batch gathers the next write: all urgent frames, then data frames
// from the ready streams in turn up to the batch size.
func (s *muxSession) batch(b []byte) []byte {
	s.wmu.Lock()
	defer s.wmu.Unlock()
	b = append(b, s.urgent...)
	s.urgent = s.urgent[:0]
	for len(b) < muxBatchSize && len(s.ready) > 0 {
		st := s.ready[0]
		s.ready = s.ready[1:]
		more := st.take(&b)
		st.queued = more
		if more {
			s.ready = append(s.ready, st)
		}
	}
	return b
}

func (s *muxSession) readLoop() {
	r := bufio.NewReaderSize(s.conn, 2*muxMaxPayload)
	for {
		header, err := r.Peek(muxHeaderSize)
		if err != nil {
			s.fail(err)
			return
		}
		typ := header[0]
		id := binary.BigEndian.Uint32(header[1:])
		n := int(binary.BigEndian.Uint16(header[5:]))
		if n > muxMaxPayload {
			s.fail(errMuxProtocol)
			return
		}
		if _, err := r.Discard(muxHeaderSize); err != nil {
			s.fail(err)
			return
		}
		payload, err := r.Peek(n)
		if err != nil {
			s.fail(err)
			return
		}
		s.lastRecv.Store(time.Now().UnixNano())
		if err := s.handle(typ, id, payload); err != nil {
			s.fail(err)
			return
		}
		if _, err := r.Discard(n); err != nil {
			s.fail(err)
			return
		}
	}
}

// handle processes one frame; payload is only valid during the call.
func (s *muxSession) handle(typ byte, id uint32, payload []byte) error {
	switch typ {
	case framePing:
		s.control(framePong, 0, payload)
		return nil
	case framePong:
		return nil
	case frameOpen:
		// The peer's ids have the other parity than ours. A client
		// session accepts nothing: a server Open is a protocol error.
		if s.accepts == nil || id&1 == s.nextID&1 || len(payload) == 0 {
			return errMuxProtocol
		}
		s.mu.Lock()
		if s.streams[id] != nil {
			s.mu.Unlock()
			return errMuxProtocol
		}
		st := newMuxStream(s, id, payload[0], append([]byte(nil), payload[1:]...))
		s.streams[id] = st
		s.mu.Unlock()
		select {
		case s.accepts <- st:
		default:
			st.abort()
			s.control(frameReset, id, nil)
		}
		return nil
	}
	if typ >= 0x80 {
		return nil // unknown extension, skip
	}
	if typ > framePong {
		return errMuxProtocol
	}
	s.mu.Lock()
	st := s.streams[id]
	s.mu.Unlock()
	if st == nil {
		return nil // frame racing a close or reset
	}
	switch typ {
	case frameData:
		if st.kind == kindStream {
			return st.receive(payload)
		}
	case frameFin:
		st.receiveFin()
	case frameReset:
		st.abort()
	case frameWindow:
		if len(payload) != 4 {
			return errMuxProtocol
		}
		inc := binary.BigEndian.Uint32(payload)
		if inc > muxMaxWindowInc {
			return errMuxProtocol
		}
		st.addCredit(int(inc))
	case frameDgram:
		if st.kind == kindDatagram {
			st.receiveDgram(payload)
		}
	}
	return nil
}

// probe pings before a write if the session has been silent, so a
// dead peer is found by the pong timeout instead of blackholing
// the data that follows.
func (s *muxSession) probe() {
	if time.Now().UnixNano()-s.lastRecv.Load() > int64(muxProbeAfter) {
		s.ping()
	}
}

func (s *muxSession) ping() {
	now := time.Now().UnixNano()
	if s.pingSent.Load() > s.lastRecv.Load() {
		return // a ping is already unanswered
	}
	s.pingSent.Store(now)
	var payload [8]byte
	binary.BigEndian.PutUint64(payload[:], uint64(now))
	s.control(framePing, 0, payload[:])
}

func (s *muxSession) keepalive() {
	ticker := time.NewTicker(10 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-ticker.C:
		case <-s.done:
			return
		}
		now := time.Now()
		recv, pinged := s.lastRecv.Load(), s.pingSent.Load()
		if pinged > recv && now.UnixNano()-pinged > int64(muxPongTimeout) {
			s.fail(errMuxSilent)
			return
		}
		if now.UnixNano()-recv > int64(muxSilentPing) {
			s.ping()
		}
		if s.client {
			s.mu.Lock()
			idle := s.err == nil && len(s.streams) == 0 && now.Sub(s.emptySince) > muxRetireAfter
			if idle {
				s.retired = true // block a racing Open, as in remove
			}
			s.mu.Unlock()
			if idle {
				s.fail(errMuxClosed)
				return
			}
		}
	}
}

func (s *muxSession) localAddr() net.Addr {
	if c, ok := s.conn.(net.Conn); ok {
		return c.LocalAddr()
	}
	return &net.TCPAddr{}
}

func (s *muxSession) remoteAddr() net.Addr {
	if c, ok := s.conn.(net.Conn); ok {
		return c.RemoteAddr()
	}
	return &net.TCPAddr{}
}

// muxDeadline is a channel closed once a settable time passes.
type muxDeadline struct {
	mu    sync.Mutex
	timer *time.Timer
	done  chan struct{}
}

func (d *muxDeadline) set(t time.Time) {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.timer != nil && !d.timer.Stop() {
		<-d.done // the timer fired; wait until it has closed done
	}
	d.timer = nil
	if d.done == nil || muxChanClosed(d.done) {
		d.done = make(chan struct{})
	}
	if t.IsZero() {
		return
	}
	if dur := time.Until(t); dur > 0 {
		done := d.done
		d.timer = time.AfterFunc(dur, func() { close(done) })
	} else {
		close(d.done)
	}
}

func (d *muxDeadline) wait() <-chan struct{} {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.done == nil {
		d.done = make(chan struct{})
	}
	return d.done
}

func muxChanClosed(c chan struct{}) bool {
	select {
	case <-c:
		return true
	default:
		return false
	}
}

// muxStream is one multiplexed stream; it implements net.Conn. A
// datagram stream carries whole datagrams via ReadDatagram and
// WriteDatagram instead.
type muxStream struct {
	sess *muxSession
	id   uint32
	kind byte
	addr []byte

	mu       sync.Mutex
	buf      []byte // received bytes; buf[off:] are unread
	off      int
	unacked  int // bytes read since the last Window frame
	credit   int // bytes the peer allows us to send
	out      []byte
	taken    int // bytes of the pending Write framed so far
	rerr     error
	werr     error
	finSent  bool
	finRecv  bool
	closed   bool
	dgrams   [][]byte
	readable chan struct{}
	writable chan struct{}
	rdl, wdl muxDeadline

	wlock  sync.Mutex // one Write at a time
	queued bool       // in the session's ready list; guarded by sess.wmu
}

func newMuxStream(sess *muxSession, id uint32, kind byte, addr []byte) *muxStream {
	return &muxStream{
		sess:     sess,
		id:       id,
		kind:     kind,
		addr:     addr,
		credit:   muxWindow,
		readable: make(chan struct{}, 1),
		writable: make(chan struct{}, 1),
	}
}

func (st *muxStream) wait(c chan struct{}, d *muxDeadline) error {
	select {
	case <-c:
		return nil
	case <-d.wait():
		return os.ErrDeadlineExceeded
	case <-st.sess.done:
		return st.sess.Err()
	}
}

func (st *muxStream) Read(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	for {
		st.mu.Lock()
		if st.off < len(st.buf) {
			n := copy(p, st.buf[st.off:])
			st.off += n
			if st.off == len(st.buf) {
				st.off = 0
				st.buf = st.buf[:0]
				if cap(st.buf) > muxWindow {
					st.buf = nil
				}
			}
			st.unacked += n
			inc := 0
			if st.unacked >= muxWindowUpdate {
				inc = st.unacked
				st.unacked = 0
			}
			st.mu.Unlock()
			if inc > 0 {
				var payload [4]byte
				binary.BigEndian.PutUint32(payload[:], uint32(inc))
				st.sess.control(frameWindow, st.id, payload[:])
			}
			return n, nil
		}
		err := st.rerr
		st.mu.Unlock()
		if err != nil {
			return 0, err
		}
		if err := st.wait(st.readable, &st.rdl); err != nil {
			return 0, err
		}
	}
}

// Write hands p to the session writer and returns once all of it is
// framed, blocking while credit is exhausted. Close, CloseWrite,
// Reset, the session ending, or the write deadline wake it; a
// CloseWrite racing a blocked Write fails the Write with
// errWriteClosed and the byte count framed so far (see CloseWrite).
func (st *muxStream) Write(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	st.wlock.Lock()
	defer st.wlock.Unlock()
	st.mu.Lock()
	if st.werr != nil {
		st.mu.Unlock()
		return 0, st.werr
	}
	st.out, st.taken = p, 0
	ready := st.credit > 0
	st.mu.Unlock()
	if ready {
		st.sess.schedule(st)
	}
	for {
		err := st.wait(st.writable, &st.wdl)
		st.mu.Lock()
		if err == nil {
			err = st.werr
		}
		if len(st.out) == 0 || err != nil {
			n := st.taken
			st.out = nil // withdrawn, if the writer has not taken it all
			st.mu.Unlock()
			if n == len(p) {
				err = nil
			}
			return n, err
		}
		st.mu.Unlock()
	}
}

// take appends the stream's next data frame to b for the session
// writer and reports whether more can go right away.
func (st *muxStream) take(b *[]byte) bool {
	st.mu.Lock()
	defer st.mu.Unlock()
	n := min(len(st.out), st.credit, muxMaxPayload)
	if n == 0 {
		return false
	}
	*b = appendMuxFrame(*b, frameData, st.id, st.out[:n])
	st.out = st.out[n:]
	st.taken += n
	st.credit -= n
	if len(st.out) == 0 {
		muxNotify(st.writable)
		return false
	}
	return st.credit > 0
}

// CloseWrite sends Fin; the stream stays readable.
//
// A Write blocked on credit at the same time is woken and fails
// with errWriteClosed, reporting the bytes framed so far: the
// unframed remainder is withdrawn here and never sent, rather than
// making CloseWrite wait for credit that may never come. Fin still
// follows every Data frame already taken by the session writer:
// withdrawing st.out under st.mu means take frames nothing more for
// this stream, and the single writer goroutine writes any batch
// holding earlier Data before the batch carrying the urgent Fin.
// Data after Fin would be a protocol error at the peer and kill
// the whole session, so this ordering is load-bearing.
func (st *muxStream) CloseWrite() error {
	st.mu.Lock()
	if st.werr != nil {
		st.mu.Unlock()
		return nil
	}
	st.werr = errWriteClosed
	st.finSent = true
	st.out = nil // withdraw the unframed remainder of a blocked Write
	done := st.finRecv
	st.mu.Unlock()
	muxNotify(st.writable) // wake the blocked Write to fail
	st.sess.control(frameFin, st.id, nil)
	if done {
		st.sess.remove(st.id)
	}
	return nil
}

// Close ends the stream: gracefully with Fin if the peer already
// finished writing, otherwise with Reset so the peer stops sending.
func (st *muxStream) Close() error {
	st.mu.Lock()
	if st.closed {
		st.mu.Unlock()
		return nil
	}
	st.closed = true
	graceful, finSent := st.finRecv, st.finSent
	st.endLocked(net.ErrClosed)
	st.buf, st.dgrams = nil, nil
	st.mu.Unlock()
	switch {
	case !graceful:
		st.sess.control(frameReset, st.id, nil)
	case !finSent:
		st.sess.control(frameFin, st.id, nil)
	}
	st.sess.remove(st.id)
	return nil
}

// endLocked records why the stream ended, keeping earlier reasons;
// st.mu is held.
func (st *muxStream) endLocked(err error) {
	if st.rerr == nil {
		st.rerr = err
	}
	if st.werr == nil {
		st.werr = err
	}
	st.out = nil
	muxNotify(st.readable)
	muxNotify(st.writable)
}

// receive appends data from the peer, which must stay within the
// window and precede any Fin.
func (st *muxStream) receive(p []byte) error {
	st.mu.Lock()
	defer st.mu.Unlock()
	if st.closed {
		return nil // racing our Reset
	}
	if st.finRecv || len(st.buf)-st.off+len(p) > muxWindow {
		return errMuxProtocol
	}
	if st.off > 0 && len(st.buf)+len(p) > cap(st.buf) {
		st.buf = st.buf[:copy(st.buf, st.buf[st.off:])]
		st.off = 0
	}
	st.buf = append(st.buf, p...)
	muxNotify(st.readable)
	return nil
}

func (st *muxStream) receiveFin() {
	st.mu.Lock()
	st.finRecv = true
	if st.rerr == nil {
		st.rerr = io.EOF
	}
	done := st.finSent
	st.mu.Unlock()
	muxNotify(st.readable)
	if done {
		st.sess.remove(st.id)
	}
}

func (st *muxStream) addCredit(n int) {
	st.mu.Lock()
	st.credit += n
	// Credit outstanding never exceeds the fixed window: the peer
	// can only return credit for bytes it received.
	if st.credit > muxWindow {
		st.credit = muxWindow
	}
	pending := len(st.out) > 0
	st.mu.Unlock()
	if pending {
		st.sess.schedule(st)
	}
}

// abort ends the stream on a Reset from the peer.
func (st *muxStream) abort() {
	st.mu.Lock()
	st.endLocked(errMuxReset)
	st.mu.Unlock()
	st.sess.remove(st.id)
}

func (st *muxStream) receiveDgram(p []byte) {
	st.mu.Lock()
	if !st.closed && len(st.dgrams) < muxDgramBacklog {
		st.dgrams = append(st.dgrams, append([]byte(nil), p...))
		muxNotify(st.readable)
	}
	st.mu.Unlock()
}

func (st *muxStream) ReadDatagram() ([]byte, error) {
	for {
		st.mu.Lock()
		if len(st.dgrams) > 0 {
			d := st.dgrams[0]
			st.dgrams[0] = nil
			st.dgrams = st.dgrams[1:]
			st.mu.Unlock()
			return d, nil
		}
		err := st.rerr
		st.mu.Unlock()
		if err != nil {
			return nil, err
		}
		if err := st.wait(st.readable, &st.rdl); err != nil {
			return nil, err
		}
	}
}

// WriteDatagram sends p as one datagram; like UDP it may drop p
// when the session is congested rather than delay it. Oversize
// datagrams wrap EMSGSIZE so packet relays (which only tolerate
// packet-too-big write errors) drop this packet and keep the
// association, matching a real UDP socket.
func (st *muxStream) WriteDatagram(p []byte) error {
	if len(p) > muxMaxPayload {
		return fmt.Errorf("sudoku: v2 datagram too large: %w", syscall.EMSGSIZE)
	}
	st.mu.Lock()
	err := st.werr
	st.mu.Unlock()
	if err != nil {
		return err
	}
	st.sess.datagram(st.id, p)
	return nil
}

func (st *muxStream) LocalAddr() net.Addr  { return st.sess.localAddr() }
func (st *muxStream) RemoteAddr() net.Addr { return st.sess.remoteAddr() }

func (st *muxStream) SetDeadline(t time.Time) error {
	st.rdl.set(t)
	st.wdl.set(t)
	return nil
}

func (st *muxStream) SetReadDeadline(t time.Time) error {
	st.rdl.set(t)
	return nil
}

func (st *muxStream) SetWriteDeadline(t time.Time) error {
	st.wdl.set(t)
	return nil
}

var _ net.Conn = (*muxStream)(nil)

// decodeSocksaddrPrefix decodes a SOCKS5 address at the front of
// buf, returning it and its length.
func decodeSocksaddrPrefix(buf []byte) (M.Socksaddr, int, error) {
	if len(buf) < 1 {
		return M.Socksaddr{}, 0, errors.New("sudoku: empty address")
	}
	switch buf[0] {
	case 0x01:
		if len(buf) < 7 {
			return M.Socksaddr{}, 0, errors.New("sudoku: short ipv4 address")
		}
		return M.Socksaddr{
			Addr: netip.AddrFrom4([4]byte(buf[1:5])),
			Port: binary.BigEndian.Uint16(buf[5:]),
		}, 7, nil
	case 0x04:
		if len(buf) < 19 {
			return M.Socksaddr{}, 0, errors.New("sudoku: short ipv6 address")
		}
		return M.Socksaddr{
			Addr: netip.AddrFrom16([16]byte(buf[1:17])),
			Port: binary.BigEndian.Uint16(buf[17:]),
		}, 19, nil
	case 0x03:
		if len(buf) < 2 || len(buf) < 2+int(buf[1])+2 {
			return M.Socksaddr{}, 0, errors.New("sudoku: short domain address")
		}
		n := 2 + int(buf[1])
		return M.Socksaddr{
			Fqdn: string(buf[2:n]),
			Port: binary.BigEndian.Uint16(buf[n:]),
		}, n + 2, nil
	default:
		return M.Socksaddr{}, 0, errors.New("sudoku: unknown address type")
	}
}

// v2PacketConn presents a datagram stream as a net.PacketConn whose
// addresses are the datagrams' targets.
type v2PacketConn struct {
	stream *muxStream
}

func (c *v2PacketConn) ReadFrom(p []byte) (int, net.Addr, error) {
	for {
		msg, err := c.stream.ReadDatagram()
		if err != nil {
			return 0, nil, err
		}
		source, n, err := decodeSocksaddrPrefix(msg)
		if err != nil || source.Fqdn != "" {
			continue // the server answers from IP addresses
		}
		return copy(p, msg[n:]), netAddrFromSocksaddr(source), nil
	}
}

// WriteTo rejects what is too large to carry with an explicit
// EMSGSIZE-wrapping error: reporting success for a dropped
// datagram makes senders retransmit the same oversized packet
// forever, while a bare error would make packet relays tear
// down the whole association over one packet.
func (c *v2PacketConn) WriteTo(p []byte, addr net.Addr) (int, error) {
	if addr == nil {
		return 0, errors.New("sudoku: v2 udp address is nil")
	}
	destination, err := socksaddrFromNetAddr(addr)
	if err != nil {
		return 0, err
	}
	addrBuf, err := encodeSocksaddr(destination)
	if err != nil {
		return 0, err
	}
	if len(addrBuf)+len(p) > muxMaxPayload {
		return 0, fmt.Errorf("sudoku: v2 udp payload too large: %w", syscall.EMSGSIZE)
	}
	msg := append(addrBuf, p...)
	return len(p), c.stream.WriteDatagram(msg)
}

func (c *v2PacketConn) Close() error        { return c.stream.Close() }
func (c *v2PacketConn) LocalAddr() net.Addr { return c.stream.LocalAddr() }
func (c *v2PacketConn) SetDeadline(t time.Time) error {
	return c.stream.SetReadDeadline(t)
}
func (c *v2PacketConn) SetReadDeadline(t time.Time) error {
	return c.stream.SetReadDeadline(t)
}
func (c *v2PacketConn) SetWriteDeadline(time.Time) error { return nil }

var _ net.PacketConn = (*v2PacketConn)(nil)

// errPoolReset reports a dial that finished after closeSessions
// (a network change) had already run: the fresh session is bound
// to the old network, so it is closed and the open retries.
var errPoolReset = errors.New("sudoku: v2 pool reset while dialing")

// v2Pool spreads streams over a small pool of sessions, each dialed
// lazily when first needed and replaced once it ends or retires.
//
// A slot holds the session new streams go to. A retired session
// replaced in its slot keeps its live streams, so the pool also
// tracks every session it dialed in live until it ends; that is
// what closeSessions and close end, retired ones included. Dead
// sessions are pruned from live when a session is installed or the
// pool is reset, so the map stays the size of the pool plus the
// retired sessions still draining.
//
// Dialing never holds a lock: one goroutine per slot dials while
// callers wait on the slot's dialing channel, so a slow dial blocks
// neither opens on other slots nor closeSessions. The dial runs on
// a context detached from every caller (bounded by muxDialTimeout),
// so the first caller going away does not abort a dial the waiters
// still need; each caller only stops waiting. A failed dial is
// shared: waiters and opens arriving within muxDialErrTTL get the
// same error instead of redialing one after another against a dead
// server. A dial that finishes after close or closeSessions ran
// does not resurrect a session: close is checked at install time,
// and closeSessions bumps gen, which the dial captured when it
// started.
type v2Pool struct {
	cfg   *v2Config
	dial  func(ctx context.Context) (net.Conn, error)
	slots []v2Slot
	next  atomic.Uint32

	closed    atomic.Bool
	closeIdle atomic.Bool // end sessions once idle, do not pool them

	mu   sync.Mutex
	live map[*muxSession]struct{}
	gen  uint64
}

type v2Slot struct {
	mu        sync.Mutex
	sess      *muxSession
	dialing   chan struct{} // closed when the in-flight dial finishes
	dialErr   error         // last dial failure, shared for muxDialErrTTL
	dialErrAt time.Time
}

func newV2Pool(cfg *v2Config, conns int, dial func(ctx context.Context) (net.Conn, error)) *v2Pool {
	if conns < 1 {
		conns = 1
	}
	return &v2Pool{
		cfg:   cfg,
		dial:  dial,
		slots: make([]v2Slot, conns),
		live:  make(map[*muxSession]struct{}),
	}
}

// open opens a stream on the next slot in turn. A slot whose dial
// fails or whose session died is skipped for the next slot, so one
// bad session does not fail the open while another slot can serve
// it; the caller's context ending stops the walk at once.
func (p *v2Pool) open(ctx context.Context, kind byte, addr []byte) (*muxStream, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if p.closed.Load() {
		return nil, errMuxClosed
	}
	start := int(p.next.Add(1))
	var lastErr error
	resets := 0
	for attempt := 0; attempt < len(p.slots); {
		slot := &p.slots[(start+attempt)%len(p.slots)]
		st, err := p.openOnSlot(ctx, slot, kind, addr)
		if err == nil {
			return st, nil
		}
		lastErr = err
		if ctx.Err() != nil || p.closed.Load() {
			return nil, err
		}
		if errors.Is(err, errPoolReset) && resets < 4 {
			// The pool was reset under the dial; retry the same
			// slot on the new network instead of burning it.
			resets++
			continue
		}
		attempt++
	}
	return nil, lastErr
}

func (p *v2Pool) openOnSlot(ctx context.Context, slot *v2Slot, kind byte, addr []byte) (*muxStream, error) {
	sess, err := p.slotSession(ctx, slot, nil)
	if err != nil {
		return nil, err
	}
	st, err := sess.Open(kind, addr)
	if err != nil {
		// The session ended or retired since: replace it once. The
		// old one stays tracked in live until it ends, so a later
		// reset still reaches its remaining streams.
		if sess, err = p.slotSession(ctx, slot, sess); err == nil {
			st, err = sess.Open(kind, addr)
		}
	}
	return st, err
}

// slotSession returns the slot's session, dialing one if the slot
// is empty, its session ended, or replace names the session to
// evict. Concurrent callers share one dial and its outcome: a
// failure is handed to every waiter (and, for muxDialErrTTL, to
// later arrivals) instead of each waiter redialing in turn. No lock
// is held while dialing or waiting, and a caller whose context ends
// only stops waiting; the shared dial runs on.
func (p *v2Pool) slotSession(ctx context.Context, slot *v2Slot, replace *muxSession) (*muxSession, error) {
	waited := false // this call already waited on a dial
	resets := 0
	for {
		if p.closed.Load() {
			return nil, errMuxClosed
		}
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		slot.mu.Lock()
		if sess := slot.sess; sess != nil && sess != replace && !muxChanClosed(sess.done) {
			slot.mu.Unlock()
			return sess, nil
		}
		if slot.dialing != nil {
			done := slot.dialing
			slot.mu.Unlock()
			waited = true
			select {
			case <-done:
				continue // installed, failed, or rejected: re-check
			case <-ctx.Done():
				return nil, ctx.Err()
			}
		}
		if slot.sess == nil && slot.dialErr != nil && time.Since(slot.dialErrAt) < muxDialErrTTL {
			err := slot.dialErr
			slot.mu.Unlock()
			return nil, err
		}
		if waited {
			// A dial this call waited on finished without leaving
			// a usable session or recording a failure: the pool
			// was reset (or closed, handled above) under it and
			// the session was discarded, or the new session died
			// before this call could take it. Redial, but not
			// forever.
			resets++
			if resets > 4 {
				err := errPoolReset
				if slot.sess != nil && muxChanClosed(slot.sess.done) {
					err = slot.sess.Err()
				}
				slot.mu.Unlock()
				return nil, err
			}
			waited = false
		}
		// Start this slot's dial. Evict the dead or replaced
		// session from the slot; live still tracks it.
		done := make(chan struct{})
		slot.dialing = done
		slot.sess = nil
		slot.dialErr = nil
		slot.mu.Unlock()

		p.mu.Lock()
		gen := p.gen
		p.mu.Unlock()

		go p.dialSlot(ctx, slot, done, gen)
		waited = true
		select {
		case <-done:
			continue
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
}

// dialSlot runs one shared dial for a slot and publishes its
// outcome under slot.mu before closing done, so every waiter wakes
// to the same result. The dial context is detached from the caller
// that started it (values kept, cancellation dropped) and bounded
// by muxDialTimeout.
func (p *v2Pool) dialSlot(baseCtx context.Context, slot *v2Slot, done chan struct{}, gen uint64) {
	ctx, cancel := context.WithTimeout(context.WithoutCancel(baseCtx), muxDialTimeout)
	defer cancel()
	sess, err := p.dialSession(ctx)

	slot.mu.Lock()
	slot.dialing = nil
	if err != nil {
		// Record the failure only if the pool was neither
		// closed nor reset while dialing: a failure on the
		// old network must not poison opens on the new one
		// for muxDialErrTTL after a network change (the
		// same gen check the install path below makes).
		// Waiters then see an empty slot and redial, bounded
		// by the reset count in slotSession.
		p.mu.Lock()
		current := !p.closed.Load() && p.gen == gen
		p.mu.Unlock()
		if current {
			slot.dialErr = err
			slot.dialErrAt = time.Now()
		}
		close(done)
		slot.mu.Unlock()
		return
	}
	// Install only if the pool was neither closed nor reset while
	// dialing; otherwise the session belongs to a dead pool or the
	// old network and must not come back to life. closeIdle is read
	// under p.mu, pairing with setKeepIdleConnections, so no
	// installed session misses the flag. A rejected install records
	// no dialErr: waiters see the empty slot and redial (bounded by
	// the reset count in slotSession) instead of sharing an error
	// that says nothing about the new network.
	p.mu.Lock()
	installed := false
	switch {
	case p.closed.Load():
	case p.gen != gen:
	default:
		sess.closeWhenEmpty.Store(p.closeIdle.Load())
		p.pruneLiveLocked()
		p.live[sess] = struct{}{}
		slot.sess = sess
		installed = true
	}
	p.mu.Unlock()
	close(done)
	slot.mu.Unlock()
	if !installed {
		sess.Close()
	}
}

func (p *v2Pool) dialSession(ctx context.Context) (*muxSession, error) {
	raw, err := p.dial(ctx)
	if err != nil {
		return nil, err
	}
	sc, err := newV2SessionConn(raw, p.cfg, ctx)
	if err != nil {
		raw.Close()
		return nil, err
	}
	return newMuxSession(sc), nil
}

// pruneLiveLocked drops sessions that have ended; p.mu is held.
func (p *v2Pool) pruneLiveLocked() {
	for sess := range p.live {
		if muxChanClosed(sess.done) {
			delete(p.live, sess)
		}
	}
}

// snapshotLive returns every session the pool still tracks,
// retired ones included, and prunes the dead from live.
func (p *v2Pool) snapshotLive() []*muxSession {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.pruneLiveLocked()
	sessions := make([]*muxSession, 0, len(p.live))
	for sess := range p.live {
		sessions = append(sessions, sess)
	}
	return sessions
}

func (p *v2Pool) clearSlots() {
	for i := range p.slots {
		slot := &p.slots[i]
		slot.mu.Lock()
		slot.sess = nil
		// The cached dial failure belongs to the network
		// the reset is leaving; keeping it would fail
		// opens on the new network for muxDialErrTTL
		// without dialing. A dial still in flight records
		// nothing either (gen check in dialSlot).
		slot.dialErr = nil
		slot.dialErrAt = time.Time{}
		slot.mu.Unlock()
	}
}

// closeSessions ends every tracked session, retired ones included;
// the next open dials fresh ones. Used on network changes, where
// sessions are bound to the old network. It never waits for a dial
// in flight: the generation bump makes that dial close its session
// and retry instead of installing it.
func (p *v2Pool) closeSessions() {
	p.mu.Lock()
	p.gen++
	p.mu.Unlock()
	sessions := p.snapshotLive()
	p.clearSlots()
	for _, sess := range sessions {
		sess.Close()
	}
}

// closeIdleConnections ends tracked sessions with no live streams;
// sessions carrying streams run on.
func (p *v2Pool) closeIdleConnections() {
	for _, sess := range p.snapshotLive() {
		sess.closeIfIdle()
	}
}

// setKeepIdleConnections records whether sessions may pool idle.
// keep=false ends the idle ones now and marks every tracked
// session, and each one dialed later, to end when its last stream
// closes; keep=true clears the mark.
func (p *v2Pool) setKeepIdleConnections(keep bool) {
	p.closeIdle.Store(!keep)
	// Snapshot after storing the flag; slotSession reads the flag
	// under p.mu when installing, so a session installed either
	// side of this snapshot gets the mark.
	for _, sess := range p.snapshotLive() {
		sess.closeWhenEmpty.Store(!keep)
	}
	if !keep {
		p.closeIdleConnections()
	}
}

// close ends the pool: every tracked session ends, and an open
// already dialing closes its session instead of installing it, so
// nothing outlives the pool. Later opens fail without dialing.
func (p *v2Pool) close() error {
	p.closed.Store(true)
	p.closeSessions()
	return nil
}

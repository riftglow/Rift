package sudoku

import (
	"context"
	"encoding/json"
	"net"
	"strings"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/bufio"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

const TypeSudoku = "sudoku"

// HTTPMaskOptions is the httpmask object. The primary spelling
// follows the mihomo-style fields (disable/mode/tls/host/path_root);
// the sing-box-extended spelling (http_mask with enabled, tls as an
// object) is also accepted on read.
type HTTPMaskOptions struct {
	Disable   bool    `json:"disable,omitempty"`
	Enabled   *bool   `json:"enabled,omitempty"`
	Mode      string  `json:"mode,omitempty"`
	TLS       tlsFlag `json:"tls,omitempty"`
	Host      string  `json:"host,omitempty"`
	PathRoot  string  `json:"path_root,omitempty"`
	Multiplex string  `json:"multiplex,omitempty"`
}

// tlsFlag accepts the tls field as a bool (mihomo spelling) or as an
// outbound TLS object with an enabled flag (sing-box-extended
// spelling).
type tlsFlag bool

func (f *tlsFlag) UnmarshalJSON(data []byte) error {
	var flag bool
	if err := json.Unmarshal(data, &flag); err == nil {
		*f = tlsFlag(flag)
		return nil
	}
	var object struct {
		Enabled bool `json:"enabled"`
	}
	if err := json.Unmarshal(data, &object); err != nil {
		return err
	}
	*f = tlsFlag(object.Enabled)
	return nil
}

func (o *HTTPMaskOptions) tlsEnabled() bool {
	return o != nil && bool(o.TLS)
}

// OutboundOptions is the sudoku outbound configuration. Field names
// align with sing-box-extended / mihomo.
type OutboundOptions struct {
	option.DialerOptions
	option.ServerOptions
	Key                string           `json:"key"`
	AEADMethod         string           `json:"aead_method,omitempty"`
	TableType          string           `json:"table_type,omitempty"`
	CustomTable        string           `json:"custom_table,omitempty"`
	CustomTables       []string         `json:"custom_tables,omitempty"`
	PaddingMin         *int             `json:"padding_min,omitempty"`
	PaddingMax         *int             `json:"padding_max,omitempty"`
	EnablePureDownlink *bool            `json:"enable_pure_downlink,omitempty"`
	Multiplex          string           `json:"multiplex,omitempty"`
	HTTPMask           *HTTPMaskOptions `json:"httpmask,omitempty"`
	HTTPMaskAlias      *HTTPMaskOptions `json:"http_mask,omitempty"`
	// Sudoku v2 (tsudoku): server_key present selects v2, where key
	// is the user's X25519 private key and server_key the server's
	// public key. padding_rate is shared by both versions.
	ServerKey   string   `json:"server_key,omitempty"`
	PaddingRate *float64 `json:"padding_rate,omitempty"`
	UDPMode     string   `json:"udp_mode,omitempty"`
	Conns       *int     `json:"conns,omitempty"`
}

func RegisterOutbound(registry *outbound.Registry) {
	outbound.Register[OutboundOptions](registry, TypeSudoku, NewOutbound)
}

type clientConfig struct {
	key          string
	seed         string
	aeadMethod   string
	tables       []*table
	paddingMin   int
	paddingMax   int
	paddingRate  *float64
	pureDownlink bool
	disableMask  bool
	maskHost     string
	maskPathRoot string
	serverAddr   M.Socksaddr
}

type Outbound struct {
	outbound.Adapter
	logger logger.ContextLogger
	dialer N.Dialer
	config clientConfig
	v2     *v2Pool       // non-nil for sudoku v2
	httpht *httphtDialer // non-nil for v2 with httpmask on
	udpOff bool          // v2 udp_mode "off": UDP explicitly refused
}

var (
	_ adapter.Outbound                = (*Outbound)(nil)
	_ adapter.IdleConnectionKeeper    = (*Outbound)(nil)
	_ adapter.InterfaceUpdateListener = (*Outbound)(nil)
)

func resolvePadding(min, max *int) (int, int) {
	paddingMin, paddingMax := 10, 30
	if min != nil {
		paddingMin = *min
	}
	if max != nil {
		paddingMax = *max
	}
	switch {
	case min == nil && max != nil && paddingMax < paddingMin:
		paddingMin = paddingMax
	case max == nil && min != nil && paddingMax < paddingMin:
		paddingMax = paddingMin
	}
	return paddingMin, paddingMax
}

// v2MaskOptions is the resolved v2 httpmask: present and not
// disabled means the session rides the httpht HTTP(S) tunnel.
// v2 knows only disable/tls/host; mode, path_root and multiplex
// are v1 concepts and are rejected when the mask is on.
type v2MaskOptions struct {
	enabled bool
	tls     bool
	host    string
}

// checkHTTPMaskSpellings rejects httpmask and http_mask written
// together when they genuinely conflict: explicit enable flags
// pointing opposite ways, or both masks on with different
// contents (compared after the core's own normalization: trim,
// mode "" = legacy, multiplex "" = off). Anything else keeps the
// historical primary-spelling-wins behaviour, so generators
// emitting both copies and disabled-side stale values that worked
// before keep working (378 audit).
func checkHTTPMaskSpellings(options OutboundOptions) error {
	a, b := options.HTTPMask, options.HTTPMaskAlias
	if a == nil || b == nil {
		return nil
	}
	// A self-contradictory primary (disable+enabled both set)
	// counts as both explicit on and off, so any explicit alias
	// flag conflicts with it instead of silently winning.
	primaryExplicitOn := a.Enabled != nil && *a.Enabled
	primaryExplicitOff := (a.Enabled != nil && !*a.Enabled) || a.Disable
	aliasExplicitOn := b.Enabled != nil && *b.Enabled && !b.Disable
	aliasExplicitOff := (b.Enabled != nil && !*b.Enabled) || b.Disable
	if (primaryExplicitOff && aliasExplicitOn) ||
		(aliasExplicitOff && primaryExplicitOn) {
		return E.New("sudoku: httpmask and http_mask have conflicting enable flags, keep one spelling")
	}
	primaryOn := !a.Disable && (a.Enabled == nil || *a.Enabled)
	aliasOn := aliasExplicitOn
	if !primaryOn || !aliasOn {
		return nil
	}
	normMode := func(mode string) string {
		mode = strings.ToLower(strings.TrimSpace(mode))
		if mode == "" {
			return "legacy"
		}
		return mode
	}
	normMux := func(mux string) string {
		mux = strings.ToLower(strings.TrimSpace(mux))
		if mux == "" {
			return "off"
		}
		return mux
	}
	if normMode(a.Mode) == normMode(b.Mode) && a.TLS == b.TLS &&
		strings.TrimSpace(a.Host) == strings.TrimSpace(b.Host) &&
		strings.TrimSpace(a.PathRoot) == strings.TrimSpace(b.PathRoot) &&
		normMux(a.Multiplex) == normMux(b.Multiplex) {
		return nil
	}
	return E.New("sudoku: httpmask and http_mask are both set with different contents, keep one spelling")
}

// parseV2Options validates the v2-only options and resolves their
// defaults. The v1-only fields (aead_method, custom tables,
// multiplex, pure downlink, padding_min/max) are ignored in v2; the
// app layer already gates them.
func parseV2Options(options OutboundOptions) (layout tsuLayout, rate float64, conns int, mask v2MaskOptions, udpOff bool, err error) {
	if options.PaddingRate != nil {
		rate = *options.PaddingRate
		if rate < 0 || rate > 1 {
			return 0, 0, 0, mask, false, E.New("sudoku: padding_rate must be between 0 and 1")
		}
	}
	switch strings.ToLower(strings.TrimSpace(options.UDPMode)) {
	case "", "on":
		// UDP rides the TCP session as datagram streams for now;
		// native QUIC ("on" upstream) is deferred.
	case "off":
		// Explicitly no UDP: the outbound advertises TCP only
		// and UDP dials fail fast instead of silently riding
		// the session anyway (378).
		udpOff = true
	case "force":
		return 0, 0, 0, mask, false, E.New("sudoku: udp_mode \"force\" (native QUIC) is not supported yet")
	default:
		return 0, 0, 0, mask, false, E.New("sudoku: udp_mode must be on, off or force")
	}
	switch strings.ToLower(strings.TrimSpace(options.TableType)) {
	case "", "ascii", "prefer_ascii":
		layout = layoutDense
	case "entropy", "prefer_entropy":
		layout = layoutLowEntropy
	default:
		return 0, 0, 0, mask, false, E.New("sudoku: table_type for v2 must be prefer_ascii or prefer_entropy")
	}
	conns = 2
	if options.Conns != nil {
		conns = *options.Conns
		if conns < 1 || conns > 64 {
			return 0, 0, 0, mask, false, E.New("sudoku: conns must be between 1 and 64")
		}
	}
	// httpmask in v2: the object written and not disabled turns
	// the httpht tunnel on; absent or disabled is plain TCP. The
	// httpmask spelling enables by presence (disable=false), the
	// http_mask spelling needs enabled=true.
	if err := checkHTTPMaskSpellings(options); err != nil {
		return 0, 0, 0, mask, false, err
	}
	hm := options.HTTPMask
	alias := false
	if hm == nil {
		hm, alias = options.HTTPMaskAlias, true
	}
	enabled := false
	if hm != nil && !hm.Disable {
		switch {
		case hm.Enabled != nil:
			enabled = *hm.Enabled
		case !alias:
			enabled = true
		}
	}
	if enabled {
		if strings.TrimSpace(hm.Mode) != "" || strings.TrimSpace(hm.PathRoot) != "" ||
			strings.TrimSpace(hm.Multiplex) != "" {
			return 0, 0, 0, mask, false, E.New("sudoku: httpmask mode, path_root and multiplex are for sudoku v1; v2 takes disable, tls and host")
		}
		host := normalizeMaskAuthority(hm.Host, options.ServerPort)
		if err := validateMaskAuthority(host); err != nil {
			return 0, 0, 0, mask, false, err
		}
		mask = v2MaskOptions{enabled: true, tls: hm.tlsEnabled(), host: host}
	}
	return layout, rate, conns, mask, udpOff, nil
}

func newV2Outbound(ctx context.Context, logger log.ContextLogger, tag string, options OutboundOptions) (adapter.Outbound, error) {
	key := strings.TrimSpace(options.Key)
	if key == "" {
		return nil, E.New("sudoku: key cannot be empty")
	}
	if options.Server == "" {
		return nil, E.New("sudoku: server cannot be empty")
	}
	layout, rate, conns, mask, udpOff, err := parseV2Options(options)
	if err != nil {
		return nil, err
	}
	cfg, err := newV2Config(key, options.ServerKey, layout, rate)
	if err != nil {
		return nil, err
	}
	outboundDialer, err := dialer.New(ctx, options.DialerOptions, options.ServerIsDomain())
	if err != nil {
		return nil, err
	}
	serverAddr := options.ServerOptions.Build()
	dialTCP := func(ctx context.Context) (net.Conn, error) {
		return outboundDialer.DialContext(ctx, N.NetworkTCP, serverAddr)
	}
	var tunnel *httphtDialer
	dialSession := dialTCP
	if mask.enabled {
		// The session rides HTTP(S); UDP datagrams ride the
		// session too, as they do without the mask.
		tunnel = newHTTPHTDialer(mask, serverAddr.String(), options.ServerKey, dialTCP)
		dialSession = func(ctx context.Context) (net.Conn, error) {
			// ctx bounds the wait for the first pull's 200
			// (H1); the pool's dial timeout and negative
			// cache then apply to the tunnel as they do to
			// a plain TCP dial.
			return tunnel.dial(ctx)
		}
	}
	pool := newV2Pool(cfg, conns, dialSession)
	networks := []string{N.NetworkTCP, N.NetworkUDP}
	if udpOff {
		networks = []string{N.NetworkTCP}
	}
	return &Outbound{
		Adapter: outbound.NewAdapterWithDialerOptions(TypeSudoku, tag, networks, options.DialerOptions),
		logger:  logger,
		dialer:  outboundDialer,
		v2:      pool,
		httpht:  tunnel,
		udpOff:  udpOff,
	}, nil
}

func NewOutbound(ctx context.Context, router adapter.Router, logger log.ContextLogger, tag string, options OutboundOptions) (adapter.Outbound, error) {
	if strings.TrimSpace(options.ServerKey) != "" {
		return newV2Outbound(ctx, logger, tag, options)
	}
	if options.UDPMode != "" || options.Conns != nil {
		return nil, E.New("sudoku: udp_mode and conns require server_key (sudoku v2)")
	}
	if options.PaddingRate != nil && (*options.PaddingRate < 0 || *options.PaddingRate > 1) {
		return nil, E.New("sudoku: padding_rate must be between 0 and 1")
	}
	key := strings.TrimSpace(options.Key)
	if key == "" {
		return nil, E.New("sudoku: key cannot be empty")
	}
	if options.Server == "" {
		return nil, E.New("sudoku: server cannot be empty")
	}
	aeadMethod, err := normalizeAEADMethod(strings.ToLower(strings.TrimSpace(options.AEADMethod)))
	if err != nil {
		return nil, err
	}
	mode, err := parseTableMode(options.TableType)
	if err != nil {
		return nil, E.New("sudoku: table_type must be prefer_ascii, prefer_entropy, up_ascii_down_entropy or up_entropy_down_ascii")
	}
	paddingMin, paddingMax := resolvePadding(options.PaddingMin, options.PaddingMax)
	if options.PaddingRate == nil {
		// padding_rate replaces padding_min/max when present: the
		// per-connection padding probability is drawn from
		// [0, padding_rate] instead.
		if paddingMin < 0 || paddingMin > 100 {
			return nil, E.New("sudoku: padding_min must be between 0 and 100")
		}
		if paddingMax < 0 || paddingMax > 100 {
			return nil, E.New("sudoku: padding_max must be between 0 and 100")
		}
		if paddingMax < paddingMin {
			return nil, E.New("sudoku: padding_max must be >= padding_min")
		}
	}
	pureDownlink := true
	if options.EnablePureDownlink != nil {
		pureDownlink = *options.EnablePureDownlink
	}

	if err := checkHTTPMaskSpellings(options); err != nil {
		return nil, err
	}
	// HTTP mask: absent means legacy on. The httpmask spelling uses
	// disable; the http_mask spelling uses enabled (absent = off).
	disableMask := false
	maskMode := "legacy"
	var maskHost, maskPathRoot, maskMultiplex string
	var maskTLS bool
	if hm := options.HTTPMask; hm != nil {
		disableMask = hm.Disable
		if hm.Enabled != nil {
			disableMask = !*hm.Enabled
		}
		if hm.Mode != "" {
			maskMode = hm.Mode
		}
		maskHost, maskPathRoot, maskMultiplex = hm.Host, hm.PathRoot, hm.Multiplex
		maskTLS = hm.tlsEnabled()
	} else if hm := options.HTTPMaskAlias; hm != nil {
		disableMask = true
		if hm.Enabled != nil {
			disableMask = !*hm.Enabled
		}
		if hm.Disable {
			disableMask = true
		}
		if hm.Mode != "" {
			maskMode = hm.Mode
		}
		maskHost, maskPathRoot, maskMultiplex = hm.Host, hm.PathRoot, hm.Multiplex
		maskTLS = hm.tlsEnabled()
	}
	maskMode = strings.ToLower(strings.TrimSpace(maskMode))
	if !disableMask {
		switch maskMode {
		case "", "legacy":
			maskMode = "legacy"
		case "stream", "poll", "auto", "ws":
			return nil, E.New("sudoku: httpmask mode ", maskMode, " is not supported yet, only legacy or disable")
		default:
			return nil, E.New("sudoku: invalid httpmask mode: ", maskMode)
		}
	}
	// httpmask.tls only takes effect in the HTTP tunnel modes in
	// v1; legacy mode sends a plain fake request header and cannot
	// wrap it in TLS. A server expecting the TLS wrapping would
	// never connect, so reject it explicitly like the other
	// unsupported mask options instead of silently ignoring it.
	// With the mask disabled the flag is moot and stays accepted,
	// matching the v2 disabled-mask handling.
	if !disableMask && maskTLS {
		return nil, E.New("sudoku: httpmask tls is not supported yet, set httpmask tls to false or disable httpmask")
	}
	if err := validatePathRoot(maskPathRoot); err != nil {
		return nil, err
	}
	if !disableMask {
		if err := validateMaskHost(strings.TrimSpace(maskHost)); err != nil {
			return nil, err
		}
	}

	multiplex := strings.ToLower(strings.TrimSpace(options.Multiplex))
	if strings.TrimSpace(maskMultiplex) != "" {
		multiplex = strings.ToLower(strings.TrimSpace(maskMultiplex))
	}
	switch multiplex {
	case "", "off":
	case "auto":
		// auto only reuses HTTP tunnel connections; with raw/legacy
		// transport there is nothing to reuse, so it behaves as off.
	case "on":
		return nil, E.New("sudoku: multiplex \"on\" is not supported yet")
	default:
		return nil, E.New("sudoku: invalid multiplex: ", multiplex, ", must be off, auto or on")
	}

	seed := clientSeed(key)
	tables, err := buildClientTables(seed, mode, options.CustomTable, options.CustomTables)
	if err != nil {
		return nil, E.Cause(err, "sudoku: build table(s)")
	}

	outboundDialer, err := dialer.New(ctx, options.DialerOptions, options.ServerIsDomain())
	if err != nil {
		return nil, err
	}
	return &Outbound{
		Adapter: outbound.NewAdapterWithDialerOptions(TypeSudoku, tag, []string{N.NetworkTCP, N.NetworkUDP}, options.DialerOptions),
		logger:  logger,
		dialer:  outboundDialer,
		config: clientConfig{
			key:          key,
			seed:         seed,
			aeadMethod:   aeadMethod,
			tables:       tables,
			paddingMin:   paddingMin,
			paddingMax:   paddingMax,
			paddingRate:  options.PaddingRate,
			pureDownlink: pureDownlink,
			disableMask:  disableMask,
			maskHost:     normalizeMaskAuthority(maskHost, options.ServerPort),
			maskPathRoot: strings.TrimSpace(maskPathRoot),
			serverAddr:   options.ServerOptions.Build(),
		},
	}, nil
}

// dialSession opens one sudoku session to the server: raw TCP via
// the configured dialer (detour included), optional legacy HTTP
// mask header, obfuscation + record layers, KIP handshake, and the
// first KIP message (OpenTCP/StartUoT). The first message is written
// inside the handshake's deadline and context watcher, so a peer
// that stalls after the hello cannot hang the dial on that write.
func (h *Outbound) dialSession(ctx context.Context, firstType byte, firstPayload []byte, firstCause string) (net.Conn, error) {
	raw, err := h.dialer.DialContext(ctx, N.NetworkTCP, h.config.serverAddr)
	if err != nil {
		return nil, err
	}
	// Bound the handshake so a dead or mismatched server cannot hang
	// the dial forever; respect an earlier context deadline.
	deadline := time.Now().Add(15 * time.Second)
	if ctxDeadline, ok := ctx.Deadline(); ok && ctxDeadline.Before(deadline) {
		deadline = ctxDeadline
	}
	_ = raw.SetDeadline(deadline)
	stopWatch := watchContext(ctx, raw)
	defer stopWatch()

	if !h.config.disableMask {
		host := h.config.maskHost
		if host == "" {
			host = h.config.serverAddr.String()
		}
		if err := writeLegacyHTTPMask(raw, host, h.config.maskPathRoot); err != nil {
			raw.Close()
			return nil, E.Cause(err, "sudoku: write http mask")
		}
	}
	chosen, hint, hasHint, err := pickClientTable(h.config.tables)
	if err != nil {
		raw.Close()
		return nil, err
	}
	obfs := newObfsConn(raw, chosen, h.config.paddingMin, h.config.paddingMax, h.config.paddingRate, h.config.pureDownlink)
	c2s, s2c := derivePSKKeys(h.config.seed)
	rc, err := newRecordConn(obfs, h.config.aeadMethod, c2s, s2c)
	if err != nil {
		raw.Close()
		return nil, err
	}
	if err := handshakeClient(rc, h.config.key, h.config.seed, hint, hasHint); err != nil {
		raw.Close()
		return nil, err
	}
	if err := writeKIPMessage(rc, firstType, firstPayload); err != nil {
		raw.Close()
		return nil, E.Cause(err, firstCause)
	}
	_ = raw.SetDeadline(time.Time{})
	return rc, nil
}

func watchContext(ctx context.Context, conn net.Conn) func() {
	done := make(chan struct{})
	go func() {
		select {
		case <-ctx.Done():
			conn.Close()
		case <-done:
		}
	}()
	return func() { close(done) }
}

func (h *Outbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = h.Tag()
	metadata.Destination = destination
	switch N.NetworkName(network) {
	case N.NetworkTCP:
		h.logger.InfoContext(ctx, "outbound connection to ", destination)
		if h.v2 != nil {
			addrBuf, err := encodeSocksaddr(destination)
			if err != nil {
				return nil, err
			}
			return h.v2.open(ctx, kindStream, addrBuf)
		}
		// Validate the target before dialing, as v2 does: a bad
		// destination must not cost a session handshake.
		addrBuf, err := encodeSocksaddr(destination)
		if err != nil {
			return nil, err
		}
		return h.dialSession(ctx, kipOpenTCP, addrBuf, "sudoku: send target address")
	case N.NetworkUDP:
		if h.udpOff {
			return nil, E.New("sudoku: udp_mode is off, UDP is not supported by this outbound")
		}
		h.logger.InfoContext(ctx, "outbound packet connection to ", destination)
		packetConn, err := h.listenPacket(ctx)
		if err != nil {
			return nil, err
		}
		return &boundPacketConn{
			packet:      packetConn,
			destination: netAddrFromSocksaddr(destination),
		}, nil
	default:
		return nil, E.Extend(N.ErrUnknownNetwork, network)
	}
}

func (h *Outbound) listenPacket(ctx context.Context) (net.PacketConn, error) {
	if h.v2 != nil {
		stream, err := h.v2.open(ctx, kindDatagram, nil)
		if err != nil {
			return nil, err
		}
		return &v2PacketConn{stream: stream}, nil
	}
	conn, err := h.dialSession(ctx, kipStartUoT, nil, "sudoku: start uot")
	if err != nil {
		return nil, err
	}
	return &uotPacketConn{conn: conn}, nil
}

func (h *Outbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	if h.udpOff {
		return nil, E.New("sudoku: udp_mode is off, UDP is not supported by this outbound")
	}
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = h.Tag()
	metadata.Destination = destination
	h.logger.InfoContext(ctx, "outbound packet connection to ", destination)
	packetConn, err := h.listenPacket(ctx)
	if err != nil {
		return nil, err
	}
	return bufio.NewBindPacketConn(packetConn, destination), nil
}

// Start registers the v2 session pool for shutdown with the box.
func (h *Outbound) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage != adapter.StartStateInitialize {
		return nil
	}
	if h.v2 != nil {
		scope.Add(h.v2.close)
	}
	if h.httpht != nil {
		scope.Add(func() error {
			h.httpht.close()
			return nil
		})
	}
	return nil
}

// SetKeepIdleConnections records whether pooled v2 sessions may
// stay open while idle. keep=false also ends the sessions that are
// idle now, and a session dialed afterwards ends as soon as its
// last stream closes; sessions with live streams run on either
// way. v1 keeps no idle connections.
func (h *Outbound) SetKeepIdleConnections(keep bool) {
	if h.v2 != nil {
		h.v2.setKeepIdleConnections(keep)
	}
	if !keep && h.httpht != nil {
		h.httpht.rotate()
	}
}

// CloseIdleConnections ends pooled v2 sessions that have no live
// streams; the next dial rebuilds them. Sessions carrying streams
// are left alone. v1 keeps no idle connections.
func (h *Outbound) CloseIdleConnections() {
	if h.v2 != nil {
		h.v2.closeIdleConnections()
	}
	if h.httpht != nil {
		// Live sessions keep their transport generation;
		// idle HTTP connections are released.
		h.httpht.rotate()
	}
}

// InterfaceUpdated ends pooled v2 sessions bound to the old
// network; the next dial rebuilds them on the new one.
func (h *Outbound) InterfaceUpdated(ctx context.Context) {
	if h.v2 != nil {
		h.v2.closeSessions()
	}
	if h.httpht != nil {
		// HTTP connections are bound to the old network;
		// rotate generations so the next session dials
		// fresh ones instead of reusing half-dead pooled
		// connections.
		h.httpht.rotate()
	}
}

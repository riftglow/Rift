package libcore

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/hmac"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"hash"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"

	utls "github.com/metacubex/utls"
	"golang.org/x/crypto/blake2s"
	"golang.org/x/crypto/chacha20poly1305"
	"golang.org/x/crypto/curve25519"
)

// WARP 账号注册/绑 license 与 WireGuard handshake initiation 构造。
//
// 错误前缀约定（Kotlin 靠前缀 + 操作分开明示）：
//   - warp_rate_limited: 服务端 429（限流，或请求形态不像官方
//     客户端被服务端拒——两种都归此，文案不单断言限流）
//   - warp_network:      DNS/TCP/TLS/超时等网络层失败
//   - warp_tls:          证书校验失败（x509），与普通网络失败分开
//   - warp_license_invalid: 绑 license 时 400（license 无效/已满）
//   - warp_registration_invalid: 绑 license/刷新时 401/404（注册
//     已失效，须重新生成节点）
//   - warp_api_changed:  403（接口/指纹口径变更的典型信号）
//   - warp_api:          其它非 2xx、响应解析失败、关键字段缺失
//
// 错误串不得包含 token、私钥、license 或 device_id（URL 路径里
// 有 device_id，网络错误串必须先脱敏再带出，见 warpNetworkError）。

const (
	warpAPIHost     = "api.cloudflareclient.com"
	warpHTTPTimeout = 20 * time.Second
	// warpMaxResponseBytes 响应体上限；读满即判溢出，不把截断的
	// 半截 JSON 当解析失败含糊带过。
	warpMaxResponseBytes = 1 << 20
)

// warpOp 标识一次 API 操作，状态码分类按操作细分（同一 400 在
// 注册与绑 license 含义不同）。
type warpOp int

const (
	warpOpRegister warpOp = iota
	warpOpBindLicense
	warpOpRefresh
)

// warpStatusError 把非 2xx 状态码按操作分类成带前缀的错误。
// retryAfter 为响应头 Retry-After 原文（可空），只在 429 时带出。
// 纯函数，便于单测。
func warpStatusError(op warpOp, status int, retryAfter string) error {
	switch {
	case status == http.StatusTooManyRequests:
		if retryAfter = strings.TrimSpace(retryAfter); retryAfter != "" {
			return fmt.Errorf("warp_rate_limited: status %d retry_after=%s",
				status, retryAfter)
		}
		return fmt.Errorf("warp_rate_limited: status %d", status)
	case op == warpOpBindLicense && status == http.StatusBadRequest:
		return fmt.Errorf("warp_license_invalid: status %d", status)
	case op != warpOpRegister &&
		(status == http.StatusUnauthorized || status == http.StatusNotFound):
		return fmt.Errorf("warp_registration_invalid: status %d", status)
	case status == http.StatusForbidden:
		return fmt.Errorf("warp_api_changed: status %d", status)
	default:
		return fmt.Errorf("warp_api: status %d", status)
	}
}

// warpNetworkError 把网络层失败分类成带前缀的错误。纯函数，便于单测。
// url.Error 的串里含完整 URL——绑 license/刷新路径带 device_id，
// 必须先剥掉 URL 只留底层原因；证书校验失败单列 warp_tls。
func warpNetworkError(err error) error {
	var certErr *tls.CertificateVerificationError
	var hostErr x509.HostnameError
	var authErr x509.UnknownAuthorityError
	if errors.As(err, &certErr) || errors.As(err, &hostErr) ||
		errors.As(err, &authErr) {
		return fmt.Errorf("warp_tls: certificate verification failed")
	}
	var urlErr *url.Error
	if errors.As(err, &urlErr) && urlErr.Err != nil {
		err = urlErr.Err
	}
	return fmt.Errorf("warp_network: %v", err)
}

// warpSessionCache 跨请求复用 TLS session ticket（wgcf 同口径）。
var warpSessionCache = utls.NewLRUClientSessionCache(64)

// warpClientHelloSpec 是 wgcf v2.3.0 的 ClientHello 元组（TLS 1.2
// only、两条 ECDHE 套件、扩展顺序固定），逐项对齐 wgcf
// cloudflare/api.go 的 warpClientHelloSpec。服务端按整套元组
// （路径版本/UA/CF-Client-Version/ClientHello/请求体）判像不像
// 官方客户端，任一处漂移都可能吃 429——改这里必须与 wgcf 同步。
// 是否真能过服务端只能真机验，单测只锁元组形状防漂移。
func warpClientHelloSpec() *utls.ClientHelloSpec {
	return &utls.ClientHelloSpec{
		TLSVersMin: utls.VersionTLS12,
		TLSVersMax: utls.VersionTLS12,
		CipherSuites: []uint16{
			utls.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384,
			utls.TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384,
		},
		CompressionMethods: []uint8{0},
		Extensions: []utls.TLSExtension{
			&utls.SNIExtension{},
			&utls.ExtendedMasterSecretExtension{},
			&utls.RenegotiationInfoExtension{Renegotiation: utls.RenegotiateNever},
			&utls.SupportedCurvesExtension{Curves: []utls.CurveID{
				utls.X25519,
				utls.CurveP256,
				utls.CurveP384,
			}},
			&utls.SupportedPointsExtension{SupportedPoints: []uint8{0}},
			&utls.SessionTicketExtension{},
			&utls.ALPNExtension{AlpnProtocols: []string{"http/1.1"}},
			&utls.StatusRequestExtension{},
			&utls.SignatureAlgorithmsExtension{SupportedSignatureAlgorithms: []utls.SignatureScheme{
				utls.ECDSAWithP256AndSHA256,
				utls.PSSWithSHA256,
				utls.PKCS1WithSHA256,
				utls.ECDSAWithP384AndSHA384,
				utls.PSSWithSHA384,
				utls.PKCS1WithSHA384,
				utls.PSSWithSHA512,
				utls.PKCS1WithSHA512,
				utls.PKCS1WithSHA1,
			}},
			&utls.UtlsPaddingExtension{GetPaddingLen: utls.BoringPaddingStyle},
		},
	}
}

// warpDialTLS 按 wgcf v2.3.0 元组建连：HelloCustom + 上面的 spec、
// TLS 1.2 only、session cache、ALPN 只 http/1.1。证书校验正常
// 开启（InsecureSkipVerify 保持默认 false）。
func warpDialTLS(ctx context.Context, network, addr string) (net.Conn, error) {
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		host = warpAPIHost
	}
	dialer := &net.Dialer{Timeout: warpHTTPTimeout, KeepAlive: 30 * time.Second}
	rawConn, err := dialer.DialContext(ctx, network, addr)
	if err != nil {
		return nil, err
	}
	uconn := utls.UClient(rawConn, &utls.Config{
		ServerName:         host,
		NextProtos:         []string{"http/1.1"},
		MinVersion:         utls.VersionTLS12,
		MaxVersion:         utls.VersionTLS12,
		ClientSessionCache: warpSessionCache,
	}, utls.HelloCustom)
	if err := uconn.ApplyPreset(warpClientHelloSpec()); err != nil {
		rawConn.Close()
		return nil, err
	}
	// Conscrypt 新鲜 TLS 1.2 连接 session ID 为空；uTLS 默认生成，
	// 先清掉，有缓存 ticket 时再补随机值（wgcf 同处理）。
	uconn.HandshakeState.Hello.SessionId = nil
	if err := uconn.BuildHandshakeState(); err != nil {
		rawConn.Close()
		return nil, err
	}
	if warpSessionTicketPresent(uconn) {
		sessionID := make([]byte, 32)
		if _, err := io.ReadFull(rand.Reader, sessionID); err != nil {
			rawConn.Close()
			return nil, err
		}
		uconn.HandshakeState.Hello.SessionId = sessionID
		if err := uconn.MarshalClientHello(); err != nil {
			rawConn.Close()
			return nil, err
		}
	}
	if err := uconn.HandshakeContext(ctx); err != nil {
		rawConn.Close()
		return nil, err
	}
	return uconn, nil
}

func warpSessionTicketPresent(conn *utls.UConn) bool {
	for _, extension := range conn.Extensions {
		if ticket, ok := extension.(*utls.SessionTicketExtension); ok {
			return len(ticket.Ticket) != 0
		}
	}
	return false
}

// warpHTTPDo 发一个请求并读完响应体。状态码先判（非 2xx 不读
// 体、只带 Retry-After），2xx 才读体并判溢出；不跟随重定向
// （ErrUseLastResponse，3xx 按状态码分类，不把 Authorization
// 带去别处）。网络层失败归 warpNetworkError。
func warpHTTPDo(op warpOp, method, rawURL string, headers http.Header, body []byte) ([]byte, error) {
	transport := &http.Transport{
		DialTLSContext:    warpDialTLS,
		ForceAttemptHTTP2: false,
		TLSNextProto:      map[string]func(string, *tls.Conn) http.RoundTripper{},
		// Keep-Alive 与 Connection 头同口径（wgcf 元组）；单次
		// 请求用完即弃 transport，不留空闲连接。
		DisableKeepAlives: false,
	}
	defer transport.CloseIdleConnections()
	client := &http.Client{
		Transport: transport,
		Timeout:   warpHTTPTimeout,
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	req, err := http.NewRequest(method, rawURL, bytes.NewReader(body))
	if err != nil {
		return nil, fmt.Errorf("warp_api: build request failed")
	}
	for key, values := range headers {
		for _, value := range values {
			req.Header.Add(key, value)
		}
	}
	resp, err := client.Do(req)
	if err != nil {
		return nil, warpNetworkError(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		// 不读不回显响应体，避免把服务端回显的任何敏感内容带进
		// 错误串；Retry-After 只在 429 时由分类函数带出。
		return nil, warpStatusError(op, resp.StatusCode,
			resp.Header.Get("Retry-After"))
	}
	respBody, err := io.ReadAll(io.LimitReader(resp.Body, warpMaxResponseBytes+1))
	if err != nil {
		return nil, warpNetworkError(err)
	}
	if len(respBody) > warpMaxResponseBytes {
		return nil, fmt.Errorf("warp_api: response too large")
	}
	return respBody, nil
}

// warpAPIHeaders 组请求头（wgcf 元组）：UA/CF-Client-Version 由
// 调用方传入的同代常量，Connection: Keep-Alive，不发 Accept
// （Go 默认不发，OkHttp 也不发）。
func warpAPIHeaders(userAgent, clientVersion string) http.Header {
	headers := http.Header{}
	headers.Set("User-Agent", strings.TrimSpace(userAgent))
	headers.Set("CF-Client-Version", strings.TrimSpace(clientVersion))
	headers.Set("Content-Type", "application/json; charset=UTF-8")
	headers.Set("Connection", "Keep-Alive")
	return headers
}

var warpAPIVersionPattern = regexp.MustCompile(`^v0a[0-9]+$`)

func warpAPIBase(apiVersion string) (string, error) {
	version := strings.Trim(strings.TrimSpace(apiVersion), "/")
	if !warpAPIVersionPattern.MatchString(version) {
		return "", fmt.Errorf("warp_api: invalid api version")
	}
	return "https://" + warpAPIHost + "/" + version, nil
}

// warpGenerateKeyPair 生成 X25519 密钥对。私钥 clamp 后 base64 标准编码，
// 与 wgcf 的存储口径一致（32 字节私钥 base64）；公钥由 clamp 后的私钥导出，
// 保证存下来的私钥与注册时上报的公钥配对。
func warpGenerateKeyPair() (privateKey string, publicKey string, err error) {
	priv, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		return "", "", fmt.Errorf("warp_api: generate key: %v", err)
	}
	privBytes := priv.Bytes()
	privBytes[0] &= 248
	privBytes[31] = (privBytes[31] & 127) | 64
	clamped, err := ecdh.X25519().NewPrivateKey(privBytes)
	if err != nil {
		return "", "", fmt.Errorf("warp_api: generate key: %v", err)
	}
	return base64.StdEncoding.EncodeToString(privBytes),
		base64.StdEncoding.EncodeToString(clamped.PublicKey().Bytes()), nil
}

type warpRegisterRequest struct {
	Key          string `json:"key"`
	InstallID    string `json:"install_id"`
	FCMToken     string `json:"fcm_token"`
	TOS          string `json:"tos"`
	Model        string `json:"model"`
	SerialNumber string `json:"serial_number"`
	Locale       string `json:"locale"`
	OSVersion    string `json:"os_version"`
	KeyType      string `json:"key_type"`
	TunnelType   string `json:"tunnel_type"`
}

type warpRegisterResult struct {
	DeviceID      string `json:"device_id"`
	Token         string `json:"token"`
	PrivateKey    string `json:"private_key"`
	ClientID      string `json:"client_id"`
	AddressV4     string `json:"address_v4"`
	AddressV6     string `json:"address_v6"`
	PeerPublicKey string `json:"peer_public_key"`
	EndpointHost  string `json:"endpoint_host"`
	EndpointV4    string `json:"endpoint_v4"`
	EndpointV6    string `json:"endpoint_v6"`
	Ports         []int  `json:"ports"`
}

var warpDefaultPorts = []int{2408, 500, 1701, 4500}

// normalizeWarpEndpoint 把服务端 endpoint（"host:port"、
// "1.2.3.4:2408"、"[v6]:2408"，也可能裸地址）归一成裸地址：
// Kotlin 侧 serverAddress 只存裸地址、端口单独存，带端口的
// 原样存进去会让核心拨号地址非法。family: 0=不限（host 名或
// 任一 IP），4/6=必须该家族 IP。非法返回 ""。纯函数，便于单测。
func normalizeWarpEndpoint(raw string, family int) string {
	value := strings.TrimSpace(raw)
	if value == "" {
		return ""
	}
	if host, _, err := net.SplitHostPort(value); err == nil {
		value = host
	} else if addrPort, err := netip.ParseAddrPort(value); err == nil {
		value = addrPort.Addr().String()
	}
	value = strings.Trim(value, "[]")
	if value == "" || strings.ContainsAny(value, " \t/") {
		return ""
	}
	if addr, err := netip.ParseAddr(value); err == nil {
		if family == 4 && !addr.Is4() && !addr.Is4In6() {
			return ""
		}
		if family == 6 && !addr.Is6() {
			return ""
		}
		return addr.Unmap().String()
	}
	// 非 IP 只允许 host 名形态，且家族限定字段（v4/v6）不收 host 名。
	if family != 0 {
		return ""
	}
	if strings.Contains(value, ":") {
		return ""
	}
	return value
}

// warpDecodeBase64Len 解 base64（标准/无 padding 容忍）并验长度。
func warpDecodeBase64Len(encoded string, want int) bool {
	trimmed := strings.TrimSpace(encoded)
	decoded, err := base64.StdEncoding.DecodeString(trimmed)
	if err != nil {
		decoded, err = base64.RawStdEncoding.DecodeString(trimmed)
		if err != nil {
			return false
		}
	}
	return len(decoded) == want
}

// normalizeWarpPorts 过滤非法端口、去重保序；全非法/空回默认集。
func normalizeWarpPorts(ports []int) []int {
	seen := map[int]bool{}
	out := []int{}
	for _, port := range ports {
		if port < 1 || port > 65535 || seen[port] {
			continue
		}
		seen[port] = true
		out = append(out, port)
	}
	if len(out) == 0 {
		return append([]int{}, warpDefaultPorts...)
	}
	return out
}

// warpValidAddress 验隧道内地址：可带 CIDR 前缀或裸 IP，家族须对。
func warpValidAddress(raw string, family int) bool {
	value := strings.TrimSpace(raw)
	if value == "" {
		return false
	}
	if strings.Contains(value, "/") {
		prefix, err := netip.ParsePrefix(value)
		if err != nil {
			return false
		}
		addr := prefix.Addr()
		if family == 4 {
			return addr.Is4() || addr.Is4In6()
		}
		return addr.Is6() && !addr.Is4In6()
	}
	addr, err := netip.ParseAddr(value)
	if err != nil {
		return false
	}
	if family == 4 {
		return addr.Is4() || addr.Is4In6()
	}
	return addr.Is6() && !addr.Is4In6()
}

// parseWarpRegisterResponse 解析注册响应并拼出结果 JSON。纯函数，便于单测。
// 关键字段缺失/非法时报 warp_api 不返回半成品；错误串只报字段名，
// 不带字段值。endpoint 三字段归一裸地址（见 normalizeWarpEndpoint）；
// address_v6 可空（个别响应只给 v4），给了就必须合法。
func parseWarpRegisterResponse(body []byte, privateKey string) (string, error) {
	var resp struct {
		ID     string `json:"id"`
		Token  string `json:"token"`
		Config struct {
			ClientID  string `json:"client_id"`
			Interface struct {
				Addresses struct {
					V4 string `json:"v4"`
					V6 string `json:"v6"`
				} `json:"addresses"`
			} `json:"interface"`
			Peers []struct {
				PublicKey string `json:"public_key"`
				Endpoint  struct {
					Host  string `json:"host"`
					V4    string `json:"v4"`
					V6    string `json:"v6"`
					Ports []int  `json:"ports"`
				} `json:"endpoint"`
			} `json:"peers"`
		} `json:"config"`
	}
	if err := json.Unmarshal(body, &resp); err != nil {
		return "", fmt.Errorf("warp_api: parse register response failed")
	}
	result := warpRegisterResult{
		DeviceID:   strings.TrimSpace(resp.ID),
		Token:      strings.TrimSpace(resp.Token),
		PrivateKey: privateKey,
		ClientID:   strings.TrimSpace(resp.Config.ClientID),
		AddressV4:  strings.TrimSpace(resp.Config.Interface.Addresses.V4),
		AddressV6:  strings.TrimSpace(resp.Config.Interface.Addresses.V6),
		Ports:      normalizeWarpPorts(nil),
	}
	if len(resp.Config.Peers) > 0 {
		peer := resp.Config.Peers[0]
		result.PeerPublicKey = strings.TrimSpace(peer.PublicKey)
		result.EndpointHost = normalizeWarpEndpoint(peer.Endpoint.Host, 0)
		result.EndpointV4 = normalizeWarpEndpoint(peer.Endpoint.V4, 4)
		result.EndpointV6 = normalizeWarpEndpoint(peer.Endpoint.V6, 6)
		result.Ports = normalizeWarpPorts(peer.Endpoint.Ports)
	}
	var missing []string
	if result.DeviceID == "" {
		missing = append(missing, "id")
	}
	if result.Token == "" {
		missing = append(missing, "token")
	}
	if !warpDecodeBase64Len(result.ClientID, 3) {
		missing = append(missing, "client_id")
	}
	if !warpDecodeBase64Len(result.PeerPublicKey, 32) {
		missing = append(missing, "peer_public_key")
	}
	if !warpValidAddress(result.AddressV4, 4) {
		missing = append(missing, "address_v4")
	}
	if result.AddressV6 != "" && !warpValidAddress(result.AddressV6, 6) {
		missing = append(missing, "address_v6")
	}
	if result.EndpointHost == "" && result.EndpointV4 == "" && result.EndpointV6 == "" {
		missing = append(missing, "endpoint")
	}
	if len(missing) > 0 {
		return "", fmt.Errorf("warp_api: register response missing or invalid %s", strings.Join(missing, ","))
	}
	out, err := json.Marshal(result)
	if err != nil {
		return "", fmt.Errorf("warp_api: encode register result failed")
	}
	return string(out), nil
}

// wgcf v2.3.0 请求体固定元组：model/os_version 与 UA 里的
// Android 版本同代写死，不用真机型号——元组一致性优先于如实
// 上报（服务端按元组判客户端形态，见 warpClientHelloSpec）。
const (
	warpRegisterModel     = "PC"
	warpRegisterOSVersion = "16.0.0"
)

// WarpRegister 注册一个 WARP 设备。成功返回 JSON 字符串：
// {"device_id","token","private_key","client_id","address_v4","address_v6",
// "peer_public_key","endpoint_host","endpoint_v4","endpoint_v6","ports"}，
// endpoint 三字段为裸地址。model 参数保留签名兼容，实际用固定
// 元组值（见上），传入值忽略。
func WarpRegister(apiVersion, userAgent, clientVersion, model string) (string, error) {
	base, err := warpAPIBase(apiVersion)
	if err != nil {
		return "", err
	}
	privateKey, publicKey, err := warpGenerateKeyPair()
	if err != nil {
		return "", err
	}
	reqBody, err := json.Marshal(warpRegisterRequest{
		Key:          publicKey,
		InstallID:    "",
		FCMToken:     "",
		TOS:          time.Now().UTC().Format("2006-01-02T15:04:05.000Z"),
		Model:        warpRegisterModel,
		SerialNumber: "",
		Locale:       "en_US",
		OSVersion:    warpRegisterOSVersion,
		KeyType:      "curve25519",
		TunnelType:   "wireguard",
	})
	if err != nil {
		return "", fmt.Errorf("warp_api: encode register request failed")
	}
	respBody, err := warpHTTPDo(warpOpRegister, http.MethodPost, base+"/reg",
		warpAPIHeaders(userAgent, clientVersion), reqBody)
	if err != nil {
		return "", err
	}
	return parseWarpRegisterResponse(respBody, privateKey)
}

type warpBindResult struct {
	WarpPlus    bool   `json:"warp_plus"`
	AccountType string `json:"account_type"`
	// 绑定后 GET 刷新是否真拿到可回写配置（地址或 peer 公钥）。
	// 刷新失败回绑定响应时为 false，Kotlin 文案区分「已绑定
	// 但配置没刷新」，不假报全好（263 复核 M2）。
	ConfigRefreshed bool `json:"config_refreshed"`
	// 绑定后 GET 刷新回来的配置（可能为空串/空集，Kotlin 侧
	// 有值才回写节点，不拿空值盖现有配置）。
	AddressV4     string `json:"address_v4"`
	AddressV6     string `json:"address_v6"`
	PeerPublicKey string `json:"peer_public_key"`
	EndpointHost  string `json:"endpoint_host"`
	EndpointV4    string `json:"endpoint_v4"`
	EndpointV6    string `json:"endpoint_v6"`
	Ports         []int  `json:"ports"`
}

// parseWarpAccount 解析 account 对象：account/account_type 缺失
// 或为空报 warp_api（绑没绑上判不了，不假报成功）；Plus 判定
// warp_plus 为真或 account_type == "plus"（大小写不敏感）。
// 纯函数，便于单测。
func parseWarpAccount(account *struct {
	WarpPlus    bool   `json:"warp_plus"`
	AccountType string `json:"account_type"`
}) (plus bool, accountType string, err error) {
	if account == nil || strings.TrimSpace(account.AccountType) == "" {
		return false, "", fmt.Errorf("warp_api: bind response missing account")
	}
	accountType = strings.TrimSpace(account.AccountType)
	plus = account.WarpPlus || strings.EqualFold(accountType, "plus")
	return plus, accountType, nil
}

// parseWarpBindResponse 解析绑 license 响应（PUT .../account）。
// 纯函数，便于单测。
func parseWarpBindResponse(body []byte) (string, error) {
	var resp struct {
		Account *struct {
			WarpPlus    bool   `json:"warp_plus"`
			AccountType string `json:"account_type"`
		} `json:"account"`
	}
	if err := json.Unmarshal(body, &resp); err != nil {
		return "", fmt.Errorf("warp_api: parse bind response failed")
	}
	plus, accountType, err := parseWarpAccount(resp.Account)
	if err != nil {
		return "", err
	}
	out, err := json.Marshal(warpBindResult{WarpPlus: plus, AccountType: accountType})
	if err != nil {
		return "", fmt.Errorf("warp_api: encode bind result failed")
	}
	return string(out), nil
}

// parseWarpRefreshResponse 解析 GET /reg/{id} 刷新响应：account
// 判定同绑定，config 里能拿到的地址/peer/endpoint 一并带出供
// Kotlin 回写；config 字段非法只丢该字段不整包失败（刷新是
// 锦上添花，绑定本身已成功）。纯函数，便于单测。
func parseWarpRefreshResponse(body []byte) (string, error) {
	var resp struct {
		Account *struct {
			WarpPlus    bool   `json:"warp_plus"`
			AccountType string `json:"account_type"`
		} `json:"account"`
		Config struct {
			Interface struct {
				Addresses struct {
					V4 string `json:"v4"`
					V6 string `json:"v6"`
				} `json:"addresses"`
			} `json:"interface"`
			Peers []struct {
				PublicKey string `json:"public_key"`
				Endpoint  struct {
					Host  string `json:"host"`
					V4    string `json:"v4"`
					V6    string `json:"v6"`
					Ports []int  `json:"ports"`
				} `json:"endpoint"`
			} `json:"peers"`
		} `json:"config"`
	}
	if err := json.Unmarshal(body, &resp); err != nil {
		return "", fmt.Errorf("warp_api: parse refresh response failed")
	}
	plus, accountType, err := parseWarpAccount(resp.Account)
	if err != nil {
		return "", err
	}
	result := warpBindResult{WarpPlus: plus, AccountType: accountType}
	if v4 := strings.TrimSpace(resp.Config.Interface.Addresses.V4); warpValidAddress(v4, 4) {
		result.AddressV4 = v4
	}
	if v6 := strings.TrimSpace(resp.Config.Interface.Addresses.V6); warpValidAddress(v6, 6) {
		result.AddressV6 = v6
	}
	if len(resp.Config.Peers) > 0 {
		peer := resp.Config.Peers[0]
		if warpDecodeBase64Len(peer.PublicKey, 32) {
			result.PeerPublicKey = strings.TrimSpace(peer.PublicKey)
		}
		result.EndpointHost = normalizeWarpEndpoint(peer.Endpoint.Host, 0)
		result.EndpointV4 = normalizeWarpEndpoint(peer.Endpoint.V4, 4)
		result.EndpointV6 = normalizeWarpEndpoint(peer.Endpoint.V6, 6)
		result.Ports = normalizeWarpPorts(peer.Endpoint.Ports)
	}
	result.ConfigRefreshed = result.AddressV4 != "" ||
		result.PeerPublicKey != ""
	out, err := json.Marshal(result)
	if err != nil {
		return "", fmt.Errorf("warp_api: encode refresh result failed")
	}
	return string(out), nil
}

// WarpBindLicense 把 license 绑到已注册设备，绑定成功后 GET
// 刷新一次配置（绑定可能换 peer/endpoint/地址）。成功返回
// warpBindResult 的 JSON。刷新失败不推翻绑定成功——回绑定
// 响应的判定结果，配置字段为空，Kotlin 不回写。
func WarpBindLicense(apiVersion, userAgent, clientVersion, deviceID, token, license string) (string, error) {
	base, err := warpAPIBase(apiVersion)
	if err != nil {
		return "", err
	}
	deviceID = strings.TrimSpace(deviceID)
	token = strings.TrimSpace(token)
	license = strings.TrimSpace(license)
	if deviceID == "" || token == "" || license == "" {
		return "", fmt.Errorf("warp_api: missing device id, token or license")
	}
	reqBody, err := json.Marshal(struct {
		License string `json:"license"`
	}{License: license})
	if err != nil {
		return "", fmt.Errorf("warp_api: encode bind request failed")
	}
	headers := warpAPIHeaders(userAgent, clientVersion)
	headers.Set("Authorization", "Bearer "+token)
	respBody, err := warpHTTPDo(warpOpBindLicense, http.MethodPut,
		base+"/reg/"+url.PathEscape(deviceID)+"/account", headers, reqBody)
	if err != nil {
		return "", err
	}
	bindResult, err := parseWarpBindResponse(respBody)
	if err != nil {
		return "", err
	}
	refreshBody, err := warpHTTPDo(warpOpRefresh, http.MethodGet,
		base+"/reg/"+url.PathEscape(deviceID), headers, nil)
	if err != nil {
		return bindResult, nil
	}
	refreshResult, err := parseWarpRefreshResponse(refreshBody)
	if err != nil {
		return bindResult, nil
	}
	return refreshResult, nil
}

// ---- WireGuard handshake initiation（Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s）----

const (
	warpNoiseConstruction = "Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s"
	warpWGIdentifier      = "WireGuard v1 zx2c4 Jason@zx2c4.com"
	warpWGLabelMAC1       = "mac1----"
	warpInitiationSize    = 148
)

func warpHMAC(key, data []byte) [blake2s.Size]byte {
	mac := hmac.New(func() hash.Hash {
		h, _ := blake2s.New256(nil)
		return h
	}, key)
	mac.Write(data)
	var sum [blake2s.Size]byte
	mac.Sum(sum[:0])
	return sum
}

// warpKDF1: ck' = HMAC(HMAC(ck, input), 0x01)
func warpKDF1(ck [blake2s.Size]byte, input []byte) [blake2s.Size]byte {
	prk := warpHMAC(ck[:], input)
	return warpHMAC(prk[:], []byte{0x1})
}

// warpKDF2: ck' = HMAC(prk, 0x01)，k = HMAC(prk, ck' || 0x02)
func warpKDF2(ck [blake2s.Size]byte, input []byte) ([blake2s.Size]byte, [blake2s.Size]byte) {
	prk := warpHMAC(ck[:], input)
	t1 := warpHMAC(prk[:], []byte{0x1})
	t2 := warpHMAC(prk[:], append(t1[:], 0x2))
	return t1, t2
}

func warpMixHash(h [blake2s.Size]byte, data []byte) [blake2s.Size]byte {
	hash, _ := blake2s.New256(nil)
	hash.Write(h[:])
	hash.Write(data)
	var sum [blake2s.Size]byte
	hash.Sum(sum[:0])
	return sum
}

// warpTAI64N 生成 12 字节 TAI64N 时间戳（与 wireguard-go tai64n 同口径：
// 秒数加 0x400000000000000a，纳秒低 24 位清零）。
func warpTAI64N(t time.Time) []byte {
	var ts [12]byte
	binary.BigEndian.PutUint64(ts[:8], uint64(0x400000000000000a)+uint64(t.Unix()))
	binary.BigEndian.PutUint32(ts[8:], uint32(t.Nanosecond())&^uint32(0x1000000-1))
	return ts[:]
}

func warpDecodeKey(name, encoded string) ([]byte, error) {
	decoded, err := base64.StdEncoding.DecodeString(strings.TrimSpace(encoded))
	if err != nil {
		decoded, err = base64.RawStdEncoding.DecodeString(strings.TrimSpace(encoded))
		if err != nil {
			return nil, fmt.Errorf("warp: %s is not valid base64", name)
		}
	}
	if len(decoded) != 32 {
		return nil, fmt.Errorf("warp: %s must decode to 32 bytes, got %d", name, len(decoded))
	}
	return decoded, nil
}

// parseWarpReserved 解析 reserved 三字节：空、base64 三字节、或 "a,b,c"
// 逗号整数三种形式。纯函数，便于单测。
func parseWarpReserved(reserved string) ([3]byte, error) {
	var out [3]byte
	trimmed := strings.TrimSpace(reserved)
	if trimmed == "" {
		return out, nil
	}
	if strings.Contains(trimmed, ",") {
		parts := strings.Split(trimmed, ",")
		if len(parts) != 3 {
			return out, fmt.Errorf("warp: reserved must have 3 comma-separated bytes")
		}
		for i, part := range parts {
			value, err := strconv.Atoi(strings.TrimSpace(part))
			if err != nil || value < 0 || value > 255 {
				return out, fmt.Errorf("warp: reserved byte %d out of range", i)
			}
			out[i] = byte(value)
		}
		return out, nil
	}
	decoded, err := base64.StdEncoding.DecodeString(trimmed)
	if err != nil {
		decoded, err = base64.RawStdEncoding.DecodeString(trimmed)
		if err != nil {
			return out, fmt.Errorf("warp: reserved is not valid base64")
		}
	}
	if len(decoded) != 3 {
		return out, fmt.Errorf("warp: reserved must decode to 3 bytes, got %d", len(decoded))
	}
	copy(out[:], decoded)
	return out, nil
}

// WarpBuildInitiation 构造 148 字节 WireGuard handshake initiation 包：
// type(1)+reserved(3)+sender(4)+ephemeral(32)+加密 static(48)+
// 加密 timestamp(28)+mac1(16)+mac2(16，全零)。
// reserved 为 base64 三字节、"a,b,c" 逗号整数或空。
func WarpBuildInitiation(privateKey, peerPublicKey, reserved string) ([]byte, error) {
	staticPrivate, err := warpDecodeKey("private key", privateKey)
	if err != nil {
		return nil, err
	}
	peerPublic, err := warpDecodeKey("peer public key", peerPublicKey)
	if err != nil {
		return nil, err
	}
	reservedBytes, err := parseWarpReserved(reserved)
	if err != nil {
		return nil, err
	}

	// ephemeral 密钥对
	ephemeralPrivate := make([]byte, 32)
	if _, err := rand.Read(ephemeralPrivate); err != nil {
		return nil, fmt.Errorf("warp: generate ephemeral key: %v", err)
	}
	ephemeralPrivate[0] &= 248
	ephemeralPrivate[31] = (ephemeralPrivate[31] & 127) | 64
	ephemeralPublic, err := curve25519.X25519(ephemeralPrivate, curve25519.Basepoint)
	if err != nil {
		return nil, fmt.Errorf("warp: generate ephemeral key: %v", err)
	}
	staticPublic, err := curve25519.X25519(staticPrivate, curve25519.Basepoint)
	if err != nil {
		return nil, fmt.Errorf("warp: derive static public key: %v", err)
	}

	// Noise IKpsk2 第一报文：e, es, s, ss, timestamp（psk 在第二报文混入）。
	chainKey := blake2s.Sum256([]byte(warpNoiseConstruction))
	hashState := warpMixHash(chainKey, []byte(warpWGIdentifier))
	hashState = warpMixHash(hashState, peerPublic)

	// e
	chainKey = warpKDF1(chainKey, ephemeralPublic)
	hashState = warpMixHash(hashState, ephemeralPublic)

	// es：加密 static 公钥
	esShared, err := curve25519.X25519(ephemeralPrivate, peerPublic)
	if err != nil {
		return nil, fmt.Errorf("warp: ephemeral-static DH failed (invalid peer public key)")
	}
	var key [blake2s.Size]byte
	chainKey, key = warpKDF2(chainKey, esShared)
	aead, err := chacha20poly1305.New(key[:])
	if err != nil {
		return nil, fmt.Errorf("warp: init AEAD: %v", err)
	}
	var zeroNonce [chacha20poly1305.NonceSize]byte
	encryptedStatic := aead.Seal(nil, zeroNonce[:], staticPublic, hashState[:])
	hashState = warpMixHash(hashState, encryptedStatic)

	// ss：加密 timestamp
	ssShared, err := curve25519.X25519(staticPrivate, peerPublic)
	if err != nil {
		return nil, fmt.Errorf("warp: static-static DH failed (invalid peer public key)")
	}
	chainKey, key = warpKDF2(chainKey, ssShared)
	aead, err = chacha20poly1305.New(key[:])
	if err != nil {
		return nil, fmt.Errorf("warp: init AEAD: %v", err)
	}
	encryptedTimestamp := aead.Seal(nil, zeroNonce[:], warpTAI64N(time.Now()), hashState[:])

	// sender index 随机且非零
	var senderBytes [4]byte
	for binary.LittleEndian.Uint32(senderBytes[:]) == 0 {
		if _, err := rand.Read(senderBytes[:]); err != nil {
			return nil, fmt.Errorf("warp: generate sender index: %v", err)
		}
	}

	packet := make([]byte, warpInitiationSize)
	packet[0] = 1 // MessageInitiationType
	// reserved（WARP client_id）先留零：mac1 必须按 reserved
	// 为零的包算（Cloudflare 侧验 mac1 时把 reserved 视为零），
	// 算完再盖上 reserved。顺序反了服务端直接丢包、扫描全灭。
	copy(packet[4:8], senderBytes[:])
	copy(packet[8:40], ephemeralPublic)
	copy(packet[40:88], encryptedStatic)
	copy(packet[88:116], encryptedTimestamp)
	// mac1 = keyed BLAKE2s-128(HASH("mac1----" || peerPublic), packet[:116])
	mac1KeyHash, _ := blake2s.New256(nil)
	mac1KeyHash.Write([]byte(warpWGLabelMAC1))
	mac1KeyHash.Write(peerPublic)
	mac1Key := mac1KeyHash.Sum(nil)
	mac1, err := blake2s.New128(mac1Key)
	if err != nil {
		return nil, fmt.Errorf("warp: init mac1: %v", err)
	}
	mac1.Write(packet[:116])
	copy(packet[116:132], mac1.Sum(nil))
	copy(packet[1:4], reservedBytes[:])
	// mac2 保持全零（无 cookie）。
	return packet, nil
}

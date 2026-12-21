package libcore

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/hmac"
	"crypto/rand"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"hash"
	"io"
	"net"
	"net/http"
	"net/url"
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
// 错误前缀约定（Kotlin 靠前缀分开明示）：
//   - warp_rate_limited: 服务端 429
//   - warp_network:      DNS/TCP/TLS/超时等网络层失败
//   - warp_api:          其它非 2xx、响应解析失败、关键字段缺失
//
// 错误串不得包含 token、私钥或 license。

const (
	warpAPIHost    = "api.cloudflareclient.com"
	warpHTTPTimeout = 20 * time.Second
)

// warpStatusError 把非 2xx 状态码分类成带前缀的错误。纯函数，便于单测。
func warpStatusError(status int) error {
	if status == http.StatusTooManyRequests {
		return fmt.Errorf("warp_rate_limited: status %d", status)
	}
	return fmt.Errorf("warp_api: status %d", status)
}

// warpNetworkError 把网络层失败分类成带前缀的错误。纯函数，便于单测。
// 底层错误只含 URL 与网络原因，不含请求头，故不带 token/license。
func warpNetworkError(err error) error {
	return fmt.Errorf("warp_network: %v", err)
}

// warpDialTLS 用官方 Android 客户端的 TLS 指纹（HelloAndroid_11_OkHttp）
// 建连。证书校验正常开启；ALPN 只给 http/1.1——该 hello 本身不带 ALPN
// 扩展，手动补一个只含 http/1.1 的，避免协商出与 hello 不一致的 h2。
func warpDialTLS(ctx context.Context, network, addr string) (net.Conn, error) {
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		host = warpAPIHost
	}
	dialer := &net.Dialer{Timeout: warpHTTPTimeout}
	rawConn, err := dialer.DialContext(ctx, network, addr)
	if err != nil {
		return nil, err
	}
	uconn := utls.UClient(rawConn, &utls.Config{
		ServerName: host,
		NextProtos: []string{"http/1.1"},
		// InsecureSkipVerify 保持默认 false，正常校验证书链与主机名。
	}, utls.HelloAndroid_11_OkHttp)
	if err := uconn.BuildHandshakeState(); err != nil {
		rawConn.Close()
		return nil, err
	}
	alpnFound := false
	for i, ext := range uconn.Extensions {
		if _, ok := ext.(*utls.ALPNExtension); ok {
			uconn.Extensions[i] = &utls.ALPNExtension{AlpnProtocols: []string{"http/1.1"}}
			alpnFound = true
			break
		}
	}
	if !alpnFound {
		uconn.Extensions = append(uconn.Extensions, &utls.ALPNExtension{AlpnProtocols: []string{"http/1.1"}})
	}
	if err := uconn.MarshalClientHello(); err != nil {
		rawConn.Close()
		return nil, err
	}
	if err := uconn.HandshakeContext(ctx); err != nil {
		rawConn.Close()
		return nil, err
	}
	return uconn, nil
}

// warpHTTPDo 发一个请求并读完响应体（限 1MiB）。网络层失败归 warp_network，
// 非 2xx 归 warpStatusError；成功返回响应体。
func warpHTTPDo(method, rawURL string, headers http.Header, body []byte) ([]byte, error) {
	transport := &http.Transport{
		DialTLSContext:     warpDialTLS,
		ForceAttemptHTTP2:  false,
		TLSNextProto:       map[string]func(string, *tls.Conn) http.RoundTripper{},
		DisableKeepAlives:  true,
	}
	client := &http.Client{Transport: transport, Timeout: warpHTTPTimeout}
	req, err := http.NewRequest(method, rawURL, bytes.NewReader(body))
	if err != nil {
		return nil, fmt.Errorf("warp_api: build request: %v", err)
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
	respBody, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return nil, warpNetworkError(err)
	}
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		// 不回显响应体，避免把服务端回显的任何敏感内容带进错误串。
		return nil, warpStatusError(resp.StatusCode)
	}
	return respBody, nil
}

func warpAPIHeaders(userAgent, clientVersion string) http.Header {
	headers := http.Header{}
	headers.Set("User-Agent", userAgent)
	headers.Set("CF-Client-Version", clientVersion)
	headers.Set("Content-Type", "application/json; charset=UTF-8")
	return headers
}

func warpAPIBase(apiVersion string) (string, error) {
	version := strings.Trim(strings.TrimSpace(apiVersion), "/")
	if version == "" {
		return "", fmt.Errorf("warp_api: empty api version")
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

// parseWarpRegisterResponse 解析注册响应并拼出结果 JSON。纯函数，便于单测。
// 关键字段（id/token/client_id/peer key/地址/endpoint）缺失时报 warp_api，
// 不返回半成品；错误串只报字段名，不带字段值。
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
		return "", fmt.Errorf("warp_api: parse register response: %v", err)
	}
	result := warpRegisterResult{
		DeviceID:   resp.ID,
		Token:      resp.Token,
		PrivateKey: privateKey,
		ClientID:   resp.Config.ClientID,
		AddressV4:  resp.Config.Interface.Addresses.V4,
		AddressV6:  resp.Config.Interface.Addresses.V6,
		Ports:      warpDefaultPorts,
	}
	if len(resp.Config.Peers) > 0 {
		peer := resp.Config.Peers[0]
		result.PeerPublicKey = peer.PublicKey
		result.EndpointHost = peer.Endpoint.Host
		result.EndpointV4 = peer.Endpoint.V4
		result.EndpointV6 = peer.Endpoint.V6
		if len(peer.Endpoint.Ports) > 0 {
			result.Ports = peer.Endpoint.Ports
		}
	}
	var missing []string
	if result.DeviceID == "" {
		missing = append(missing, "id")
	}
	if result.Token == "" {
		missing = append(missing, "token")
	}
	if result.ClientID == "" {
		missing = append(missing, "client_id")
	}
	if result.PeerPublicKey == "" {
		missing = append(missing, "peer_public_key")
	}
	if result.AddressV4 == "" {
		missing = append(missing, "address_v4")
	}
	if result.AddressV6 == "" {
		missing = append(missing, "address_v6")
	}
	if result.EndpointHost == "" && result.EndpointV4 == "" && result.EndpointV6 == "" {
		missing = append(missing, "endpoint")
	}
	if len(missing) > 0 {
		return "", fmt.Errorf("warp_api: register response missing %s", strings.Join(missing, ","))
	}
	out, err := json.Marshal(result)
	if err != nil {
		return "", fmt.Errorf("warp_api: encode register result: %v", err)
	}
	return string(out), nil
}

// WarpRegister 注册一个 WARP 设备。成功返回 JSON 字符串：
// {"device_id","token","private_key","client_id","address_v4","address_v6",
// "peer_public_key","endpoint_host","endpoint_v4","endpoint_v6","ports"}。
func WarpRegister(apiVersion, userAgent, clientVersion, model string) (string, error) {
	base, err := warpAPIBase(apiVersion)
	if err != nil {
		return "", err
	}
	privateKey, publicKey, err := warpGenerateKeyPair()
	if err != nil {
		return "", err
	}
	if strings.TrimSpace(model) == "" {
		model = "Android"
	}
	reqBody, err := json.Marshal(warpRegisterRequest{
		Key:          publicKey,
		InstallID:    "",
		FCMToken:     "",
		TOS:          time.Now().UTC().Format("2006-01-02T15:04:05.000Z"),
		Model:        model,
		SerialNumber: "",
		Locale:       "en_US",
		OSVersion:    "",
		KeyType:      "curve25519",
		TunnelType:   "wireguard",
	})
	if err != nil {
		return "", fmt.Errorf("warp_api: encode register request: %v", err)
	}
	respBody, err := warpHTTPDo(http.MethodPost, base+"/reg",
		warpAPIHeaders(userAgent, clientVersion), reqBody)
	if err != nil {
		return "", err
	}
	return parseWarpRegisterResponse(respBody, privateKey)
}

type warpBindResult struct {
	WarpPlus    bool   `json:"warp_plus"`
	AccountType string `json:"account_type"`
}

// parseWarpBindResponse 解析绑 license 响应。纯函数，便于单测。
// account.warp_plus/account.account_type 缺失时容忍，默认 false/""；
// 个别版本把字段平铺在顶层，一并容忍。
func parseWarpBindResponse(body []byte) (string, error) {
	var resp struct {
		Account *struct {
			WarpPlus    bool   `json:"warp_plus"`
			AccountType string `json:"account_type"`
		} `json:"account"`
		WarpPlus    bool   `json:"warp_plus"`
		AccountType string `json:"account_type"`
	}
	if err := json.Unmarshal(body, &resp); err != nil {
		return "", fmt.Errorf("warp_api: parse bind response: %v", err)
	}
	result := warpBindResult{WarpPlus: resp.WarpPlus, AccountType: resp.AccountType}
	if resp.Account != nil {
		result.WarpPlus = resp.Account.WarpPlus
		result.AccountType = resp.Account.AccountType
	}
	out, err := json.Marshal(result)
	if err != nil {
		return "", fmt.Errorf("warp_api: encode bind result: %v", err)
	}
	return string(out), nil
}

// WarpBindLicense 把 license 绑到已注册设备。成功返回 JSON 字符串
// {"warp_plus":bool,"account_type":string}。
func WarpBindLicense(apiVersion, userAgent, clientVersion, deviceID, token, license string) (string, error) {
	base, err := warpAPIBase(apiVersion)
	if err != nil {
		return "", err
	}
	if strings.TrimSpace(deviceID) == "" || token == "" || license == "" {
		return "", fmt.Errorf("warp_api: missing device id, token or license")
	}
	reqBody, err := json.Marshal(struct {
		License string `json:"license"`
	}{License: license})
	if err != nil {
		return "", fmt.Errorf("warp_api: encode bind request: %v", err)
	}
	headers := warpAPIHeaders(userAgent, clientVersion)
	headers.Set("Authorization", "Bearer "+token)
	respBody, err := warpHTTPDo(http.MethodPut,
		base+"/reg/"+url.PathEscape(deviceID)+"/account", headers, reqBody)
	if err != nil {
		return "", err
	}
	return parseWarpBindResponse(respBody)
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
	copy(packet[1:4], reservedBytes[:])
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
	// mac2 保持全零（无 cookie）。
	return packet, nil
}

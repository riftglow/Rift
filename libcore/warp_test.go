package libcore

import (
	"bytes"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"strconv"
	"strings"
	"testing"
	"time"

	"golang.org/x/crypto/blake2s"
	"golang.org/x/crypto/chacha20poly1305"
	"golang.org/x/crypto/curve25519"
)

// 测试用固定密钥（非真实凭据）：32 字节填充值 clamp 后 base64。
func warpTestKey(fill byte) (privateKey string, publicKey string) {
	priv := bytes.Repeat([]byte{fill}, 32)
	priv[0] &= 248
	priv[31] = (priv[31] & 127) | 64
	pub, err := curve25519.X25519(priv, curve25519.Basepoint)
	if err != nil {
		panic(err)
	}
	return base64.StdEncoding.EncodeToString(priv),
		base64.StdEncoding.EncodeToString(pub)
}

func TestWarpBuildInitiationStructureAndMAC1(t *testing.T) {
	privateKey, _ := warpTestKey(0x11)
	_, peerPublicKey := warpTestKey(0x22)
	peerPublic, err := base64.StdEncoding.DecodeString(peerPublicKey)
	if err != nil {
		t.Fatal(err)
	}

	packet, err := WarpBuildInitiation(privateKey, peerPublicKey, "AQID")
	if err != nil {
		t.Fatal(err)
	}
	if len(packet) != 148 {
		t.Fatalf("packet length = %d, want 148", len(packet))
	}
	if packet[0] != 1 {
		t.Fatalf("packet type = %d, want 1", packet[0])
	}
	if !bytes.Equal(packet[1:4], []byte{1, 2, 3}) {
		t.Fatalf("reserved = %v, want [1 2 3]", packet[1:4])
	}
	if binary.LittleEndian.Uint32(packet[4:8]) == 0 {
		t.Fatal("sender index must be non-zero")
	}
	if !bytes.Equal(packet[132:148], make([]byte, 16)) {
		t.Fatal("mac2 must be all zero")
	}

	// mac1 自验：按 WireGuard 规则重算比对。
	mac1KeyHash, _ := blake2s.New256(nil)
	mac1KeyHash.Write([]byte("mac1----"))
	mac1KeyHash.Write(peerPublic)
	mac1, err := blake2s.New128(mac1KeyHash.Sum(nil))
	if err != nil {
		t.Fatal(err)
	}
	mac1.Write(packet[:116])
	if !bytes.Equal(mac1.Sum(nil), packet[116:132]) {
		t.Fatal("mac1 mismatch")
	}
}

// 以 responder 身份走一遍 Noise 解密，验 static 与 timestamp 真能解开，
// 防止 KDF/混哈希顺序写错却只靠 mac1 自洽蒙混。
func TestWarpBuildInitiationResponderDecrypt(t *testing.T) {
	privateKey, staticPublicKey := warpTestKey(0x33)
	peerPrivateKey, peerPublicKey := warpTestKey(0x44)
	staticPublic, _ := base64.StdEncoding.DecodeString(staticPublicKey)
	peerPrivate, _ := base64.StdEncoding.DecodeString(peerPrivateKey)
	peerPublic, _ := base64.StdEncoding.DecodeString(peerPublicKey)

	packet, err := WarpBuildInitiation(privateKey, peerPublicKey, "")
	if err != nil {
		t.Fatal(err)
	}
	ephemeralPublic := packet[8:40]

	chainKey := blake2s.Sum256([]byte("Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s"))
	hashState := warpMixHash(chainKey, []byte("WireGuard v1 zx2c4 Jason@zx2c4.com"))
	hashState = warpMixHash(hashState, peerPublic)
	chainKey = warpKDF1(chainKey, ephemeralPublic)
	hashState = warpMixHash(hashState, ephemeralPublic)

	esShared, err := curve25519.X25519(peerPrivate, ephemeralPublic)
	if err != nil {
		t.Fatal(err)
	}
	var key [blake2s.Size]byte
	chainKey, key = warpKDF2(chainKey, esShared)
	aead, err := chacha20poly1305.New(key[:])
	if err != nil {
		t.Fatal(err)
	}
	var zeroNonce [chacha20poly1305.NonceSize]byte
	decryptedStatic, err := aead.Open(nil, zeroNonce[:], packet[40:88], hashState[:])
	if err != nil {
		t.Fatalf("decrypt static: %v", err)
	}
	if !bytes.Equal(decryptedStatic, staticPublic) {
		t.Fatal("decrypted static public key mismatch")
	}
	hashState = warpMixHash(hashState, packet[40:88])

	ssShared, err := curve25519.X25519(peerPrivate, decryptedStatic)
	if err != nil {
		t.Fatal(err)
	}
	chainKey, key = warpKDF2(chainKey, ssShared)
	aead, err = chacha20poly1305.New(key[:])
	if err != nil {
		t.Fatal(err)
	}
	timestamp, err := aead.Open(nil, zeroNonce[:], packet[88:116], hashState[:])
	if err != nil {
		t.Fatalf("decrypt timestamp: %v", err)
	}
	if len(timestamp) != 12 {
		t.Fatalf("timestamp length = %d, want 12", len(timestamp))
	}
	secs := binary.BigEndian.Uint64(timestamp[:8]) - 0x400000000000000a
	if diff := time.Now().Unix() - int64(secs); diff < -5 || diff > 5 {
		t.Fatalf("timestamp off by %d seconds", diff)
	}
}

func TestWarpReservedFormats(t *testing.T) {
	privateKey, _ := warpTestKey(0x11)
	_, peerPublicKey := warpTestKey(0x22)

	cases := []struct {
		reserved string
		want     []byte
	}{
		{"", []byte{0, 0, 0}},
		{"AQID", []byte{1, 2, 3}},       // base64 三字节
		{"1,2,3", []byte{1, 2, 3}},      // 逗号整数
		{" 255, 0, 128 ", []byte{255, 0, 128}},
	}
	for _, tc := range cases {
		packet, err := WarpBuildInitiation(privateKey, peerPublicKey, tc.reserved)
		if err != nil {
			t.Fatalf("reserved %q: %v", tc.reserved, err)
		}
		if !bytes.Equal(packet[1:4], tc.want) {
			t.Fatalf("reserved %q = %v, want %v", tc.reserved, packet[1:4], tc.want)
		}
	}

	for _, bad := range []string{"1,2", "1,2,3,4", "256,0,0", "-1,0,0", "a,b,c", "!!!", "AQI="} {
		if _, err := WarpBuildInitiation(privateKey, peerPublicKey, bad); err == nil {
			t.Fatalf("reserved %q should fail", bad)
		}
	}
}

func TestWarpBuildInitiationBadKeys(t *testing.T) {
	privateKey, _ := warpTestKey(0x11)
	_, peerPublicKey := warpTestKey(0x22)
	short := base64.StdEncoding.EncodeToString([]byte{1, 2, 3})

	for _, tc := range []struct{ priv, peer string }{
		{"not-base64!!", peerPublicKey},
		{short, peerPublicKey},
		{privateKey, "not-base64!!"},
		{privateKey, short},
		{"", peerPublicKey},
		{privateKey, ""},
	} {
		if _, err := WarpBuildInitiation(tc.priv, tc.peer, ""); err == nil {
			t.Fatalf("keys (%q, %q) should fail", tc.priv, tc.peer)
		}
	}
}

func TestWarpGenerateKeyPairClamp(t *testing.T) {
	privateKey, publicKey := "", ""
	var err error
	privateKey, publicKey, err = warpGenerateKeyPair()
	if err != nil {
		t.Fatal(err)
	}
	priv, err := base64.StdEncoding.DecodeString(privateKey)
	if err != nil || len(priv) != 32 {
		t.Fatalf("private key decode: len=%d err=%v", len(priv), err)
	}
	if priv[0]&7 != 0 || priv[31]&0xc0 != 0x40 {
		t.Fatal("private key not clamped")
	}
	pub, err := base64.StdEncoding.DecodeString(publicKey)
	if err != nil || len(pub) != 32 {
		t.Fatalf("public key decode: len=%d err=%v", len(pub), err)
	}
	derived, err := curve25519.X25519(priv, curve25519.Basepoint)
	if err != nil || !bytes.Equal(derived, pub) {
		t.Fatal("public key does not match private key")
	}
}

const warpRegisterSample = `{
  "id": "device-sample-id",
  "token": "token-sample",
  "config": {
    "client_id": "AQID",
    "interface": {"addresses": {"v4": "172.16.0.2", "v6": "2606:4700:110::2"}},
    "peers": [{
      "public_key": "peer-public-sample",
      "endpoint": {
        "host": "engage.cloudflareclient.com:2408",
        "v4": "162.159.192.1:2408",
        "v6": "[2606:4700:d0::a29f:c001]:2408",
        "ports": [2408, 500, 1701, 4500]
      }
    }]
  }
}`

func TestParseWarpRegisterResponse(t *testing.T) {
	out, err := parseWarpRegisterResponse([]byte(warpRegisterSample), "private-sample")
	if err != nil {
		t.Fatal(err)
	}
	var result warpRegisterResult
	if err := json.Unmarshal([]byte(out), &result); err != nil {
		t.Fatal(err)
	}
	if result.DeviceID != "device-sample-id" || result.Token != "token-sample" ||
		result.PrivateKey != "private-sample" || result.ClientID != "AQID" ||
		result.AddressV4 != "172.16.0.2" || result.AddressV6 != "2606:4700:110::2" ||
		result.PeerPublicKey != "peer-public-sample" ||
		result.EndpointHost != "engage.cloudflareclient.com:2408" ||
		result.EndpointV4 != "162.159.192.1:2408" ||
		result.EndpointV6 != "[2606:4700:d0::a29f:c001]:2408" {
		t.Fatalf("unexpected result: %+v", result)
	}
	if len(result.Ports) != 4 || result.Ports[0] != 2408 || result.Ports[3] != 4500 {
		t.Fatalf("unexpected ports: %v", result.Ports)
	}
}

func TestParseWarpRegisterResponseMissingFields(t *testing.T) {
	// 缺 token 与 peer：报 warp_api 且只报字段名，不带样本值。
	body := `{"id":"device-sample-id","config":{"client_id":"AQID",
		"interface":{"addresses":{"v4":"172.16.0.2","v6":"2606:4700:110::2"}},"peers":[]}}`
	_, err := parseWarpRegisterResponse([]byte(body), "private-sample")
	if err == nil || !strings.HasPrefix(err.Error(), "warp_api:") {
		t.Fatalf("want warp_api error, got %v", err)
	}
	if strings.Contains(err.Error(), "device-sample-id") || strings.Contains(err.Error(), "private-sample") {
		t.Fatalf("error leaks values: %v", err)
	}

	if _, err := parseWarpRegisterResponse([]byte("{not json"), "private-sample"); err == nil ||
		!strings.HasPrefix(err.Error(), "warp_api:") {
		t.Fatalf("want warp_api parse error, got %v", err)
	}
}

func TestParseWarpRegisterResponseDefaultPorts(t *testing.T) {
	body := strings.Replace(warpRegisterSample, `"ports": [2408, 500, 1701, 4500]`, `"ports": []`, 1)
	out, err := parseWarpRegisterResponse([]byte(body), "private-sample")
	if err != nil {
		t.Fatal(err)
	}
	var result warpRegisterResult
	if err := json.Unmarshal([]byte(out), &result); err != nil {
		t.Fatal(err)
	}
	if len(result.Ports) != 4 || result.Ports[0] != 2408 {
		t.Fatalf("want default ports, got %v", result.Ports)
	}
}

func TestParseWarpBindResponse(t *testing.T) {
	out, err := parseWarpBindResponse([]byte(
		`{"account":{"warp_plus":true,"account_type":"unlimited"}}`))
	if err != nil {
		t.Fatal(err)
	}
	var result warpBindResult
	if err := json.Unmarshal([]byte(out), &result); err != nil {
		t.Fatal(err)
	}
	if !result.WarpPlus || result.AccountType != "unlimited" {
		t.Fatalf("unexpected result: %+v", result)
	}

	// 缺 account 容忍默认 false/""。
	out, err = parseWarpBindResponse([]byte(`{}`))
	if err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal([]byte(out), &result); err != nil {
		t.Fatal(err)
	}
	if result.WarpPlus || result.AccountType != "" {
		t.Fatalf("want defaults, got %+v", result)
	}

	if _, err := parseWarpBindResponse([]byte("{not json")); err == nil ||
		!strings.HasPrefix(err.Error(), "warp_api:") {
		t.Fatalf("want warp_api parse error, got %v", err)
	}
}

func TestWarpErrorClassification(t *testing.T) {
	if err := warpStatusError(429); !strings.HasPrefix(err.Error(), "warp_rate_limited:") {
		t.Fatalf("429: %v", err)
	}
	for _, status := range []int{400, 401, 403, 500} {
		err := warpStatusError(status)
		if err.Error() != "warp_api: status "+strconv.Itoa(status) {
			t.Fatalf("%d: %v", status, err)
		}
	}
	if err := warpNetworkError(errors.New("dial tcp: timeout")); !strings.HasPrefix(err.Error(), "warp_network:") {
		t.Fatalf("network: %v", err)
	}
}

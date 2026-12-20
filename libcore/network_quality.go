package libcore

import (
	"context"
	"encoding/json"
	"errors"
	"sync"
	"time"

	"libcore/device"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/common/networkquality"
	sbStun "github.com/sagernet/sing-box/common/stun"
	E "github.com/sagernet/sing/common/exceptions"
)

// 网络质量诊断（A7）：经指定出站跑 Apple mensura 式上下行 + RPM 测试，
// 以及经指定出站向 STUN 服务器做 RFC 5780 NAT 类型检测。
// 与 DownloadTest / RouteMatch 同款：gomobile 只导出基础类型，故返回
// JSON 字符串，Kotlin 侧按字段解析；Options 只能在 Go 内组装。

type networkQualityResult struct {
	DownloadCapacityBps       int64  `json:"download_capacity_bps"`      // 下行容量 bit/s
	UploadCapacityBps         int64  `json:"upload_capacity_bps"`        // 上行容量 bit/s
	DownloadRPM               int32  `json:"download_rpm"`               // 下行每分钟请求数
	UploadRPM                 int32  `json:"upload_rpm"`                 // 上行每分钟请求数
	IdleLatencyMs             int32  `json:"idle_latency_ms"`            // 空闲延迟毫秒
	DownloadCapacityAccuracy  int32  `json:"download_capacity_accuracy"` // 0 低 / 1 中 / 2 高
	UploadCapacityAccuracy    int32  `json:"upload_capacity_accuracy"`   // 同上
	DownloadRPMAccuracy       int32  `json:"download_rpm_accuracy"`      // 同上
	UploadRPMAccuracy         int32  `json:"upload_rpm_accuracy"`        // 同上
	DownloadCapacityAccuracyT string `json:"download_capacity_accuracy_text"`
	UploadCapacityAccuracyT   string `json:"upload_capacity_accuracy_text"`
	DownloadRPMAccuracyT      string `json:"download_rpm_accuracy_text"`
	UploadRPMAccuracyT        string `json:"upload_rpm_accuracy_text"`
	OutboundTag               string `json:"outbound_tag"` // 实际测到的出站 tag
}

type stunNATResult struct {
	ExternalAddr     string `json:"external_addr"`      // 外网地址（IP:端口）
	LatencyMs        int32  `json:"latency_ms"`         // STUN 往返毫秒
	NATMapping       string `json:"nat_mapping"`        // EndpointIndependent / AddressDependent / AddressAndPortDependent / Unknown
	NATFiltering     string `json:"nat_filtering"`      // 同上
	NATType          string `json:"nat_type"`           // 经典名，查表无匹配时为空
	NATTypeSupported bool   `json:"nat_type_supported"` // 服务器是否返回 OTHER-ADDRESS（否则只有地址+延迟）
	OutboundTag      string `json:"outbound_tag"`       // 实际测到的出站 tag
}

// resolveOutboundDialer 复刻 daemon 的 resolveOutbound + NewResolveDialer：
// outboundTag 为空取 Default()，否则按 tag 取；包一层 ResolveDialer 后
// 域名目标走 box DNS 解析、与真实流量语义一致（裸出站的 ListenPacket
// 对域名目标未经验证，且丢了并行拨号）。返回的 tag 是出站的真实 tag。
func resolveOutboundDialer(i *BoxInstance, outboundTag string) (dialer.ResolveDialer, string, error) {
	if i == nil || i.Box == nil {
		return nil, "", errors.New("box not running")
	}
	var outbound adapter.Outbound
	if outboundTag == "" {
		outbound = i.Outbound().Default()
	} else {
		var ok bool
		outbound, ok = i.Outbound().Outbound(outboundTag)
		if !ok {
			return nil, "", E.New("outbound not found: ", outboundTag)
		}
	}
	if outbound == nil {
		return nil, "", E.New("no default outbound")
	}
	if i.ctx == nil {
		return nil, "", errors.New("box context not available")
	}
	return dialer.NewResolveDialer(i.ctx, outbound, true, "", adapter.DNSQueryOptions{}, 0), outbound.Tag(), nil
}

// 243：测速可取消 + 硬超时。原实现 Context=Background 且同步阻塞
// Binder 线程，节点对测速端点不通时一堵 26 秒（超过 20 秒预算），
// 连带连接像掉线。现在 context 挂在 box 生命周期上（核心关停即
// 取消），总时限 = 测速预算 + 10 秒宽限（配置拉取/收尾），且同一
// 时刻只跑一个；CancelNetworkQualityTest 供 UI 退出/超时时主动停。
var (
	networkQualityMu     sync.Mutex
	networkQualityCancel context.CancelFunc
)

// CancelNetworkQualityTest 取消正在跑的网络质量测试；没在跑是 no-op。
func CancelNetworkQualityTest() {
	networkQualityMu.Lock()
	cancel := networkQualityCancel
	networkQualityMu.Unlock()
	if cancel != nil {
		cancel()
	}
}

// NetworkQualityTest 经指定出站跑网络质量测试。
// outboundTag == "" 时测默认出站；configURL == "" 时用 Apple 默认配置
// （https://mensura.cdn-apple.com/api/v1/gm/config）；
// maxRuntimeSeconds <= 0 时用默认 20 秒；useHTTP3 启用 HTTP/3 测速。
// 串行（serial=true）时上下行平分预算，并行时各占满预算。返回 JSON 字符串。
func NetworkQualityTest(i *BoxInstance, outboundTag string, configURL string, serial bool, maxRuntimeSeconds int32, useHTTP3 bool) (result string, err error) {
	defer device.DeferPanicToError("box.NetworkQualityTest", func(err_ error) { err = err_ })
	if i == nil {
		i = mainInstance.Load()
	}
	// 注册表先占位再 resolve：取消赶在 resolve/factory 构建期间
	// 到达时也能生效，不留丢失窗口。
	budget := time.Duration(maxRuntimeSeconds) * time.Second
	if budget <= 0 {
		budget = 20 * time.Second
	}
	parent := context.Background()
	if i != nil && i.ctx != nil {
		parent = i.ctx
	}
	ctx, cancel := context.WithTimeout(parent, budget+10*time.Second)
	networkQualityMu.Lock()
	if networkQualityCancel != nil {
		networkQualityMu.Unlock()
		cancel()
		return "", errors.New("network quality test already running")
	}
	networkQualityCancel = cancel
	networkQualityMu.Unlock()
	defer func() {
		networkQualityMu.Lock()
		networkQualityCancel = nil
		networkQualityMu.Unlock()
		cancel()
	}()
	resolvedDialer, tag, err := resolveOutboundDialer(i, outboundTag)
	if err != nil {
		return "", err
	}
	httpClient := networkquality.NewHTTPClient(resolvedDialer)
	factory, err := networkquality.NewOptionalHTTP3Factory(resolvedDialer, useHTTP3)
	if err != nil {
		return "", err
	}
	res, err := networkquality.Run(networkquality.Options{
		ConfigURL:            configURL,
		HTTPClient:           httpClient,
		NewMeasurementClient: factory,
		Serial:               serial,
		MaxRuntime:           budget,
		Context:              ctx,
	})
	if err != nil {
		return "", err
	}
	out, err := json.Marshal(networkQualityResult{
		DownloadCapacityBps:       res.DownloadCapacity,
		UploadCapacityBps:         res.UploadCapacity,
		DownloadRPM:               res.DownloadRPM,
		UploadRPM:                 res.UploadRPM,
		IdleLatencyMs:             res.IdleLatencyMs,
		DownloadCapacityAccuracy:  int32(res.DownloadCapacityAccuracy),
		UploadCapacityAccuracy:    int32(res.UploadCapacityAccuracy),
		DownloadRPMAccuracy:       int32(res.DownloadRPMAccuracy),
		UploadRPMAccuracy:         int32(res.UploadRPMAccuracy),
		DownloadCapacityAccuracyT: res.DownloadCapacityAccuracy.String(),
		UploadCapacityAccuracyT:   res.UploadCapacityAccuracy.String(),
		DownloadRPMAccuracyT:      res.DownloadRPMAccuracy.String(),
		UploadRPMAccuracyT:        res.UploadRPMAccuracy.String(),
		OutboundTag:               tag,
	})
	if err != nil {
		return "", err
	}
	return string(out), nil
}

// natMappingText / natFilteringText：不用枚举自带的 String()（带空格，
// 如 "Endpoint Independent"），Kotlin 侧直接渲染紧凑名。
func natMappingText(m sbStun.NATMapping) string {
	switch m {
	case sbStun.NATMappingEndpointIndependent:
		return "EndpointIndependent"
	case sbStun.NATMappingAddressDependent:
		return "AddressDependent"
	case sbStun.NATMappingAddressAndPortDependent:
		return "AddressAndPortDependent"
	default:
		return "Unknown"
	}
}

func natFilteringText(f sbStun.NATFiltering) string {
	switch f {
	case sbStun.NATFilteringEndpointIndependent:
		return "EndpointIndependent"
	case sbStun.NATFilteringAddressDependent:
		return "AddressDependent"
	case sbStun.NATFilteringAddressAndPortDependent:
		return "AddressAndPortDependent"
	default:
		return "Unknown"
	}
}

// classicNATType 按映射×过滤查表给经典 NAT 名；表外组合（包括服务器
// 未返回 OTHER-ADDRESS、映射/过滤为 Unknown 时）返回空字符串。
func classicNATType(mapping sbStun.NATMapping, filtering sbStun.NATFiltering) string {
	ei := sbStun.NATMappingEndpointIndependent
	apd := sbStun.NATMappingAddressAndPortDependent
	fei := sbStun.NATFilteringEndpointIndependent
	fad := sbStun.NATFilteringAddressDependent
	fapd := sbStun.NATFilteringAddressAndPortDependent
	switch {
	case mapping == ei && filtering == fei:
		return "Full Cone NAT"
	case mapping == ei && filtering == fad:
		return "Restricted Cone NAT"
	case mapping == ei && filtering == fapd:
		return "Port Restricted Cone NAT"
	case mapping == apd && filtering == fapd:
		return "Symmetric NAT"
	default:
		return ""
	}
}

// StunNATTest 经指定出站向 STUN 服务器做 RFC 5780 NAT 类型检测。
// outboundTag == "" 时测默认出站；server == "" 时用默认
// stun.voipgate.com:3478。返回 JSON 字符串。
// 注：不能叫 StunTest——libcore/stun.go:15 已占用该名。
func StunNATTest(i *BoxInstance, outboundTag string, server string) (result string, err error) {
	defer device.DeferPanicToError("box.StunNATTest", func(err_ error) { err = err_ })
	if i == nil {
		i = mainInstance.Load()
	}
	resolvedDialer, tag, err := resolveOutboundDialer(i, outboundTag)
	if err != nil {
		return "", err
	}
	res, err := sbStun.Run(sbStun.Options{
		Server:  server,
		Dialer:  resolvedDialer,
		Context: context.Background(),
	})
	if err != nil {
		return "", err
	}
	out, err := json.Marshal(stunNATResult{
		ExternalAddr:     res.ExternalAddr,
		LatencyMs:        res.LatencyMs,
		NATMapping:       natMappingText(res.NATMapping),
		NATFiltering:     natFilteringText(res.NATFiltering),
		NATType:          classicNATType(res.NATMapping, res.NATFiltering),
		NATTypeSupported: res.NATTypeSupported,
		OutboundTag:      tag,
	})
	if err != nil {
		return "", err
	}
	return string(out), nil
}

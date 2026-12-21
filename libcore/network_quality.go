package libcore

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"math"
	"net"
	"net/http"
	"net/http/httptrace"
	"slices"
	"strings"
	"sync"
	"time"

	"libcore/device"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/common/networkquality"
	sbStun "github.com/sagernet/sing-box/common/stun"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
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
	IdleLatencyMs             int32  `json:"idle_latency_ms"`            // 空闲延迟毫秒（245 复用连接往返口径）
	JitterMs                  *int32 `json:"jitter_ms,omitempty"`        // 抖动毫秒（同批样本标准差；测不到不带此字段）
	DownloadCapacityAccuracy  int32  `json:"download_capacity_accuracy"` // 0 低 / 1 中 / 2 高
	UploadCapacityAccuracy    int32  `json:"upload_capacity_accuracy"`   // 同上
	DownloadRPMAccuracy       int32  `json:"download_rpm_accuracy"`      // 同上
	UploadRPMAccuracy         int32  `json:"upload_rpm_accuracy"`        // 同上
	DownloadCapacityAccuracyT string `json:"download_capacity_accuracy_text"`
	UploadCapacityAccuracyT   string `json:"upload_capacity_accuracy_text"`
	DownloadRPMAccuracyT      string `json:"download_rpm_accuracy_text"`
	UploadRPMAccuracyT        string `json:"upload_rpm_accuracy_text"`
	OutboundTag               string `json:"outbound_tag"` // 实际测到的出站 tag
	ExitHealthy               bool   `json:"exit_healthy"` // 246 测速后出口健康探针是否通（不通疑似节点被限流）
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

// NetworkQualityProgressCallback 测速进度回调（244）：phase
// 0 空闲探针 / 1 下载 / 2 上传 / 3 完成，capacityBps 为当前
// 方向实时容量。测速流量经出站直拨、不进路由与 Clash 统计，
// UI 只能靠这个回调显示真实速度（原读 Clash 累计差值恒为 0）。
type NetworkQualityProgressCallback interface {
	OnProgress(phase int32, capacityBps int64, rpm int32, elapsedMs int64)
}

// CancelNetworkQualityTest 取消正在跑的网络质量测试；没在跑是 no-op。
func CancelNetworkQualityTest() {
	networkQualityMu.Lock()
	cancel := networkQualityCancel
	networkQualityMu.Unlock()
	if cancel != nil {
		cancel()
	}
}

// cloudflareNQConfig 合成 mensura 格式 config 指向 Cloudflare
// speed 端点（小探针 __down?bytes=10、大流量 __down 10GB、
// 上传 __up，与 cloudflare/networkquality-rs 默认一致）。
func cloudflareNQConfig(host string) []byte {
	config := map[string]any{
		"version":       1,
		"test_endpoint": host + ":443",
		"urls": map[string]string{
			"small_https_download_url": "https://" + host + "/__down?bytes=10",
			"large_https_download_url": "https://" + host + "/__down?bytes=10000000000",
			"https_upload_url":         "https://" + host + "/__up",
		},
	}
	out, _ := json.Marshal(config)
	return out
}

// nqConfigDialer 截获假域名 rift-nq.local 的拨号，在内存管道上
// 应答合成 config；其余拨号原样转交节点出站 dialer。
type nqConfigDialer struct {
	base   N.Dialer
	config []byte
}

func (d *nqConfigDialer) DialContext(
	ctx context.Context, network string, destination M.Socksaddr,
) (net.Conn, error) {
	if destination.Fqdn != "rift-nq.local" {
		return d.base.DialContext(ctx, network, destination)
	}
	client, server := net.Pipe()
	go func() {
		defer server.Close()
		// 客户端放弃（取消/超时）时管道读写会永久阻塞，给服务端
		// 一个硬截止，goroutine 不泄漏。
		_ = server.SetDeadline(time.Now().Add(10 * time.Second))
		reader := bufio.NewReader(server)
		for {
			line, err := reader.ReadString('\n')
			if err != nil {
				return
			}
			if strings.TrimRight(line, "\r\n") == "" {
				break
			}
		}
		fmt.Fprintf(server,
			"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"+
				"Content-Length: %d\r\nConnection: close\r\n\r\n%s",
			len(d.config), d.config)
	}()
	return client, nil
}

func (d *nqConfigDialer) ListenPacket(
	ctx context.Context, destination M.Socksaddr,
) (net.PacketConn, error) {
	return d.base.ListenPacket(ctx, destination)
}

// 测速后出口健康检查（246）：经同一出站探一次 cp.cloudflare
// trace（与空闲探针同主机）。测速把节点服务端打到限流时新
// 连接建不起来/回不了数据，这里探出来让界面明示「节点可能
// 被限流」，不让用户以为软件断线。两次尝试各 3.5 秒封顶，
// 健康节点一发即回、不拖结果；取消/核心关停不算不健康。
func checkExitHealthy(ctx context.Context, client *http.Client, probeURL string) bool {
	defer client.CloseIdleConnections()
	probeClient := *client
	probeClient.CheckRedirect = func(*http.Request, []*http.Request) error {
		return http.ErrUseLastResponse
	}
	for attempt := 0; attempt < 2; attempt++ {
		if ctx.Err() != nil {
			return true
		}
		reqCtx, reqCancel := context.WithTimeout(ctx, 3500*time.Millisecond)
		req, err := http.NewRequestWithContext(
			reqCtx, http.MethodGet, probeURL, nil,
		)
		if err != nil {
			reqCancel()
			return false
		}
		req.Header.Set("Accept-Encoding", "identity")
		resp, err := probeClient.Do(req)
		if err == nil {
			_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 64<<10))
			_ = resp.Body.Close()
			if resp.StatusCode >= 200 && resp.StatusCode < 400 {
				reqCancel()
				return true
			}
		}
		reqCancel()
	}
	return ctx.Err() != nil
}

// 空闲延迟/抖动探针（245）：上游 measureIdleLatency 每探针新建
// 完整 HTTPS 连接（建连+TLS+请求全程），美国节点显 700ms+，与
// 节点列表延时（单次往返）不是一个口径、误导。改在 Rift 侧先
// 预热一条连接、复用它连测往返：中位数为空闲延迟、标准差为
// 抖动（原 Kotlin 抖动探针同病，一并收进来，省一轮 5 次全建连）。
// 探针主机与原抖动同为 cp.cloudflare.com（Anycast，出口附近
// 边缘），恒为 TCP/TLS 复用往返：三个测速点的空闲彼此可比，
// 但与各自上下行不是同一目标/传输（选 HTTP/3 时上下行走
// QUIC、空闲仍走 TCP）。探针失败不拖垮整轮测速：调用方回落
// 上游空闲值、抖动显「—」。
const idleProbeURL = "https://cp.cloudflare.com/cdn-cgi/trace"

func measureIdleJitter(ctx context.Context, client *http.Client, probeURL string) (idleMs int32, jitterMs int32, err error) {
	// 总时限封顶 10 秒：节点慢时预热+5 样本也够，节点不通时
	// 不吃掉测速预算。样本够 3 个后后续失败照样出数。
	probeCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	defer client.CloseIdleConnections()
	// 不跟重定向：跳到别的主机就多一程往返，口径又变了。
	probeClient := *client
	probeClient.CheckRedirect = func(*http.Request, []*http.Request) error {
		return http.ErrUseLastResponse
	}
	roundTrip := func() (time.Duration, bool, error) {
		reqCtx, reqCancel := context.WithTimeout(probeCtx, 4*time.Second)
		defer reqCancel()
		reused := false
		req, err := http.NewRequestWithContext(
			httptrace.WithClientTrace(reqCtx, &httptrace.ClientTrace{
				GotConn: func(info httptrace.GotConnInfo) { reused = info.Reused },
			}),
			http.MethodGet, probeURL, nil,
		)
		if err != nil {
			return 0, false, err
		}
		req.Header.Set("Accept-Encoding", "identity")
		start := time.Now()
		resp, err := probeClient.Do(req)
		if err != nil {
			return 0, false, err
		}
		defer resp.Body.Close()
		if resp.StatusCode < 200 || resp.StatusCode >= 400 {
			return 0, false, E.New("unexpected status: ", resp.Status)
		}
		// body 读完连接才能复用；trace 响应只有几百字节，
		// 超上限说明响应异常，该发不计（未读完的连接会被
		// 丢弃，下一发非复用样本自动不计）。
		n, err := io.Copy(io.Discard, io.LimitReader(resp.Body, 64<<10+1))
		if err != nil {
			return 0, false, err
		}
		if n > 64<<10 {
			return 0, false, E.New("idle probe response too large")
		}
		return time.Since(start), reused, nil
	}
	// 预热：建连+TLS 只付这一次，不计样本。首拨最容易撞上
	// 链路冷启动/DNS 瞬时失败，失败重试一次再放弃。
	warmed := false
	for attempt := 0; attempt < 2 && !warmed; attempt++ {
		if _, _, err := roundTrip(); err == nil {
			warmed = true
		} else if probeCtx.Err() != nil {
			return 0, 0, err
		}
	}
	if !warmed {
		return 0, 0, E.New("idle probe warmup failed")
	}
	var samples []time.Duration
	// 非复用样本（服务端关连接等）不计、相当于重新预热；
	// 单发失败继续尝试（旧抖动探针 5 发容错取 ≥3，同口径）；
	// 尝试次数封顶防服务端每发都关/都失败时空转到总时限。
	for attempts := 0; len(samples) < 5 && attempts < 8; attempts++ {
		elapsed, reused, err := roundTrip()
		if err != nil {
			if probeCtx.Err() != nil {
				break
			}
			continue
		}
		if reused {
			samples = append(samples, elapsed)
		}
	}
	if len(samples) < 3 {
		return 0, 0, E.New("idle probe: only ", len(samples), " reused samples")
	}
	idleMs, jitterMs = idleJitterStats(samples)
	return idleMs, jitterMs, nil
}

// idleJitterStats 中位数为空闲延迟、总体标准差为抖动（与原
// Kotlin 抖动口径一致）。
func idleJitterStats(samples []time.Duration) (idleMs int32, jitterMs int32) {
	sorted := slices.Clone(samples)
	slices.Sort(sorted)
	idleMs = int32(sorted[len(sorted)/2].Milliseconds())
	var mean float64
	for _, sample := range samples {
		mean += float64(sample.Microseconds()) / 1000
	}
	mean /= float64(len(samples))
	var variance float64
	for _, sample := range samples {
		diff := float64(sample.Microseconds())/1000 - mean
		variance += diff * diff
	}
	variance /= float64(len(samples))
	jitterMs = int32(math.Round(math.Sqrt(variance)))
	return idleMs, jitterMs
}

// NetworkQualityTest 经指定出站跑网络质量测试。
// outboundTag == "" 时测默认出站；configURL == "" 时用 Apple 默认配置
// （https://mensura.cdn-apple.com/api/v1/gm/config）；
// maxRuntimeSeconds <= 0 时用默认 20 秒；useHTTP3 启用 HTTP/3 测速。
// 串行（serial=true）时上下行平分预算，并行时各占满预算。返回 JSON 字符串。
func NetworkQualityTest(i *BoxInstance, outboundTag string, configURL string, serial bool, maxRuntimeSeconds int32, useHTTP3 bool, progressCallback NetworkQualityProgressCallback) (result string, err error) {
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
	// 245：空闲/抖动探针（至多 10 秒）也在这个 context 里跑；
	// 246 健康探针（至多 7 秒）同样入预算，不然慢节点吃满时
	// 探针被 ctx 截断反报健康。总时限 = 空闲 10 + 测速预算
	// + 健康 7 + 10 秒宽限（配置拉取/收尾）。
	ctx, cancel := context.WithTimeout(parent, budget+27*time.Second)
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
	// 测速点可选（243）："" = Apple mensura Anycast（默认）；
	// "cloudflare" / "cloudflare-h3" = Cloudflare speed 端点。
	// Cloudflare 没有公开 mensura config，本地合成一份指向
	// speed.cloudflare.com __down/__up（networkquality-rs 同款
	// 端点），经假域名 rift-nq.local 在 dialer 层截获应答，
	// 测量流量仍全走节点出站。
	// 246：并行负载连接上限由上游补丁降到 4（见 patches/
	// networkquality-max-connections.patch），不在 dialer 层限
	// 并发——负载连接占满闸会饿死 RPM 探针的新连接。
	effectiveDialer := N.Dialer(resolvedDialer)
	if configURL == "cloudflare" || configURL == "cloudflare-h3" {
		host := "speed.cloudflare.com"
		if configURL == "cloudflare-h3" {
			host = "h3.speed.cloudflare.com"
		}
		effectiveDialer = &nqConfigDialer{
			base:   resolvedDialer,
			config: cloudflareNQConfig(host),
		}
		configURL = "http://rift-nq.local/config"
	}
	httpClient := networkquality.NewHTTPClient(effectiveDialer)
	factory, err := networkquality.NewOptionalHTTP3Factory(resolvedDialer, useHTTP3)
	if err != nil {
		return "", err
	}
	var onProgress func(networkquality.Progress)
	if progressCallback != nil {
		onProgress = func(progress networkquality.Progress) {
			capacityBps := progress.DownloadCapacity
			rpm := progress.DownloadRPM
			if progress.Phase == networkquality.PhaseUpload {
				capacityBps = progress.UploadCapacity
				rpm = progress.UploadRPM
			}
			progressCallback.OnProgress(
				int32(progress.Phase), capacityBps, rpm, progress.ElapsedMs,
			)
		}
	}
	// 245：先测空闲延迟/抖动（复用连接往返口径，见
	// measureIdleJitter）。探针主机不通只回落上游空闲值，
	// 不拖垮整轮测速；用户取消/核心关停则直接失败。
	// 253 诊断：2026-12-21 真机测速准备阶段报 fetch config:
	// context canceled 连测三次，日志无拨号记录、核心未重启、
	// 无接口变化，根因未坐实。先留痕（端点/出站/探针结果/
	// 失败耗时/ctx 状态），下次复现凭日志定位，不猜改逻辑。
	nqStarted := time.Now()
	log.Printf("NetworkQualityTrace start endpoint=%q outbound=%q serial=%v budget=%s http3=%v",
		configURL, tag, serial, budget, useHTTP3)
	idleMs, jitterMs, probeErr := measureIdleJitter(
		ctx, networkquality.NewHTTPClient(resolvedDialer), idleProbeURL,
	)
	log.Printf("NetworkQualityTrace idle probe elapsed=%s idleMs=%d probeErr=%v ctxErr=%v",
		time.Since(nqStarted), idleMs, probeErr, ctx.Err())
	if ctx.Err() != nil {
		return "", ctx.Err()
	}
	res, err := networkquality.Run(networkquality.Options{
		ConfigURL:            configURL,
		HTTPClient:           httpClient,
		NewMeasurementClient: factory,
		Serial:               serial,
		MaxRuntime:           budget,
		Context:              ctx,
		OnProgress:           onProgress,
	})
	if err != nil {
		log.Printf("NetworkQualityTrace run failed elapsed=%s ctxErr=%v error=%v",
			time.Since(nqStarted), ctx.Err(), err)
		return "", err
	}
	// 246：测速后出口健康检查，失败随结果带回界面明示。测前
	// 空闲探针同主机已不通（probeErr != nil）时不归因限流，
	// 直接报健康不弹窗——那是探针主机本身经此节点不通。
	// 阶段 4 = 检查出口：上游 Run 返回前已发 PhaseDone，不发
	// 这一帧界面会先显「完成」干等探针，像卡死。
	exitHealthy := true
	if probeErr == nil {
		if progressCallback != nil {
			progressCallback.OnProgress(4, 0, 0, 0)
		}
		exitHealthy = checkExitHealthy(
			ctx, networkquality.NewHTTPClient(resolvedDialer), idleProbeURL,
		)
	}
	if ctx.Err() != nil {
		return "", ctx.Err()
	}
	idleLatencyMs := res.IdleLatencyMs
	var jitterPtr *int32
	if probeErr == nil {
		idleLatencyMs = idleMs
		jitterPtr = &jitterMs
	}
	out, err := json.Marshal(networkQualityResult{
		DownloadCapacityBps:       res.DownloadCapacity,
		UploadCapacityBps:         res.UploadCapacity,
		DownloadRPM:               res.DownloadRPM,
		UploadRPM:                 res.UploadRPM,
		IdleLatencyMs:             idleLatencyMs,
		JitterMs:                  jitterPtr,
		DownloadCapacityAccuracy:  int32(res.DownloadCapacityAccuracy),
		UploadCapacityAccuracy:    int32(res.UploadCapacityAccuracy),
		DownloadRPMAccuracy:       int32(res.DownloadRPMAccuracy),
		UploadRPMAccuracy:         int32(res.UploadRPMAccuracy),
		DownloadCapacityAccuracyT: res.DownloadCapacityAccuracy.String(),
		UploadCapacityAccuracyT:   res.UploadCapacityAccuracy.String(),
		DownloadRPMAccuracyT:      res.DownloadRPMAccuracy.String(),
		UploadRPMAccuracyT:        res.UploadRPMAccuracy.String(),
		OutboundTag:               tag,
		ExitHealthy:               exitHealthy,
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

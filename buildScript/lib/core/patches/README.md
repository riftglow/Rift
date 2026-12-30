# Rift 核心补丁（patches/）

官方 sing-box 源码由 `buildScript/lib/core/get_source.sh` 在构建时从上游
克隆（验 tag 与 commit，不改官方源码）。这里的 `.patch` 文件在克隆、
校验通过后依次打到 `../sing-box` 上，再编译。补丁与 libcore 内的 XHTTP graft
一起构成 Rift 的核心改动（共十一个 .patch 文件：一个 REALITY + 四个
lx-urltest + 四个 lx-seam + 一个 clashapi loglevel + 一个
networkquality 并行上限）。

## clashapi-patch-configs-loglevel.patch

- 改动：`experimental/clashapi/configs.go`（sing-box v1.15.0-beta.7 复核仍适用）。
  上游 `patchConfigs` 只处理 Mode，LogLevel 完全没实现（收到就回 204、
  什么都不做），仪表板里改日志级别永远不生效。补丁把 `logFactory` 传进
  `patchConfigs`，解析 `LogLevel` 调 `SetLevel`（silent → LevelPanic，
  sing-box 里没有 silent 级）；`getConfigs` 里 fatal/panic 按 silent 显示，
  两边对上。改完仪表板改级别不用重连、立即生效。176 补：`getConfigs` 里
  `warn` 报成 `warning`（sing-box 内部叫 warn，yacd 的选项值是 warning；
  报 warn 时 yacd 对不上选项、刷新后显示不出已选；设置那路不用动，
  `ParseLevel` 本来就认 warn 与 warning）。
- 验证：175 实机验仪表板配置页改 Log Level（Info 等）后立即生效、刷新
  仍显示新值。176 待验 Warning 选完刷新后仍显示已选。

## networkquality-max-connections.patch

- 改动：`common/networkquality/networkquality.go` 一行，
  `maxConnections: 16` → `4`（246）。
- 原因：上游 mensura 测速最多开 16 条并行负载连接打节点。
  SS 节点服务端常有并发连接上限/流量风控，测速打满后整个
  节点被限流挂起——核心活着、重启软件没用、换节点就好
  （2026-12-20 真机日志，Alphabps SS 节点）。4 条足够测出
  容量；不在 Rift dialer 层限并发，那会饿死 RPM 探针的新
  连接。测速后另有出口健康检查（libcore checkExitHealthy），
  不通时界面明示节点可能被限流。
- 验证：待真机 SS 节点测速后连接不挂、出口自检正常。

## reality-client-version-183.patch

- 改动：`common/tls/reality_client.go`（sing-box v1.15.0-beta.7 复核仍适用），仅一行：
  `hello.SessionId[2] = 2` → `= 3`，即 REALITY 客户端版本号 1.8.2 → 1.8.3。
- 原因：sing-box 的 REALITY 客户端握手里写死的版本号是 1.8.2（实现
  REALITY 时抄自当时 Xray 的版本，之后从未跟进）；设了 minclientver
  1.8.3 的 Xray 服务端会把 1.8.2 客户端静默回落到真网站，客户端拿到
  真站证书对不上公钥，报 reality verification failed。版本号只用于
  服务端的门槛比较，不参与任何加密计算；老节点服务端没设门槛，不受
  影响。
- 验证：待用户实机测 Hinet 家宽节点（VLESS+XHTTP+Reality，服务端
  Xray-core 最新版，minclientver 1.8.3）。

## lx-seam-*.patch（审核 #7 四条缝，2026-12-13 补）

lx urltest 嫁接的消费方在 graft 文件里，生产方原在 lx 的上游
文件里、此前没搬，四条缝静默半失效。现按 lx HEAD `59d3436`
的调用点补齐（新文件在 `../lx-urltest/` 对应目录）：

- `lx-seam-measure.patch`：`common/urltest/urltest.go` 的
  `urlTest` 拨号前 `ctx = WithMeasureLx(ctx)`。测量（外层组
  检查、Clash API 测速）穿过 round_robin 组时不触发自愈
  （不 watch/不 retry/不检查），测到的是节点原样。
- `lx-seam-destination.patch`：`protocol/socks/outbound.go`
  两条拨号路、`protocol/http/outbound.go` 的 TCP CONNECT
  出口包一层目的地拒绝标记（`DestinationRefusedLx`，判罚
  逻辑在新文件 `destination_refused_lx.go`，原样拷自 lx）：
  SOCKS 回复码 2–6（及 SOCKS4 的 91）、HTTP CONNECT 状态
  403/502/503/504 算目的地拒绝，不判罚节点、只怀疑站点。
  MASQUE 的 `DialsDestinationLx` 在新文件
  `protocol/masque/dials_destination_lx.go`（挂 ClientEndpoint；
  siteOnOpenLx 本就把 endpoint 算直拨，此为语义写明）。
- `lx-seam-carrier.patch`：`common/dialer/detour.go` 两条路
  拨号前 `recordCarrierLx` 记录载体（SPEC 060）。Rift 未嫁接
  sniff guard，记录文件 `common/dialer/carrier_lx.go` 省掉
  lx 原版剥 attempt 的一半；目前无 CarrierRecord 消费者，
  行为无变化，先补齐生产方。
- `lx-seam-reachability.patch`：`box.go` 注册
  `ReachabilityReporter`/`ReachabilityInvalidator`，实现是
  `route/reachability_stub_lx.go` 的 stub（恒可达）。lx 的
  真实可达性走查只在其 idle-suspend 构建里编译，Rift 没搬
  idle-suspend，门控按 lx 无 tag 构建的语义恒不生效；为省
  探针搬走查判错会冻结 failover 状态，风险大于收益，不搬。

- 验证：本地以 alpha.17 检出实测十补丁全打上、graft 文件
  拷入后 `go build`/`go test`（见 CI gotest 作业）；真机验
  balancer 组下站点拒绝不误杀节点、测速不触发自愈重试。

## 已删的补丁

- trailing-dot-domain-match.patch：363 随 beta.7 升级删除。上游
  41d2ee50 已含 `DomainForMatch()` 尾随点修复（362 时移植到
  beta.2）；get_source 打后断言保留，防上游回退静默丢修复。

- reality-mlkem-keep-share.patch：2026-11-28 随 alpha.15 升级删除。
  上游 alpha.14 的 39501357a5 修了 sing-box #4520（不再从 ClientHello
  里去掉 X25519MLKEM768）；在 alpha.15 源码里逐行核实：`ClientHandshake`
  只做一次 `BuildHandshakeState()`，没有任何对 group/share 做
  `common.Filter` 的代码，旧补丁在 alpha.15 上也已打不上。

## beta.7 升级记录（363，2026-12-30）

beta.2 → v1.15.0-beta.7。十一补丁：删 trailing-dot（上游已含）；
lx 三件重合——option-group（Tag Options 改 OutboundReference）、
urltest（NewURLTest 改 bindMembers 取 tags、urlTest 尾加 ticker
reset，lx 钩子逐项对位；365 补 lx handled 路径返回前同样
reset ticker，不绕过上游尾部 reset，graft 单测钉住）、
adapter-inbound（上下文漂移）；
其余八件原样打上。REALITY 上游仍 1.8.2、clashapi LogLevel 仍
未实现，两补丁保留。PlatformInterface `TailscaleHostname`
改名 `DeviceHostname`，libcore wrapper 同步。VLESS 上游新增
IPOnlyOutbound，graft 同步实现。WireGuard `allowed_ips` 废弃：
生成配置不再发（单 peer 默认全隧道等价）。MASQUE capsule 改名
Rift 无此字段；Naive 连接轮换不写字段、Android 默认 10 分钟
自动换（真机须泡过轮换点）；NetBird 不加 with_netbird 标签、
不注册。registry 仅多 NetBird 两行（明确不做）。go.mod 对齐
上游（cronet-go/quic-go/sing 系等）。

## beta.2 升级记录（237，2026-12-19）

alpha.17 → v1.15.0-beta.2（当时最新 beta）。十补丁全干净打上、
打后断言全过；REALITY 上游仍 1.8.2、clashapi LogLevel 仍未实现，
两补丁保留。`adapter.PlatformInterface` 新增 `UnderAppStore()`
（alpha.18 起），libcore 补空实现。registry：上游新增 IKEv2/SSTP
endpoint 与 DNS transport、CCM/OCM service 删除改 stub——Rift
service 注册表本就为空，IKEv2/SSTP 无 UI 不注册（与
openvpn/openconnect/tailscale 同口径，明确不做）。option 面：
无 JSON 字段删除；TLS `fragment` bool → 方法字符串、旧布尔与
`record_fragment` 上游 unmarshal 兼容。VLESS outbound/option
与 alpha.17 逐字相同，XHTTP graft 无漂移。go.mod 对齐 81 项。

## 升核心复核清单（alpha.18+，审核 #8/#26/#27/#28）

嫁接风险全在「编得过、悄悄失效」。每次升 SINGBOX_VERSION
逐项过，CI 的 gotest 作业（get_source 打后断言 + go.mod
对齐 + go test）是第一道，清单是它查不到的部分：

1. **十一个补丁**：能打上（get_source 失败即停）+ 打后 grep
   断言全过（`get_source.sh` 尾部）。断言红先查语义再改断言。
   REALITY 版本号查上游是否已 ≥1.8.3（是则删补丁）；
   clashapi 查上游是否已实现 LogLevel（是则删补丁）。
2. **lx 四补丁 + 四 seam 补丁**：hook 点与新版
   `protocol/group/urltest.go` 对得上；`mode`/`balancer`/
   `tolerance: false` 三键当回归项真机验。seam 生产方四处
   （urltest 测量标记、socks/http 目的地拒绝、detour 载体、
   box 探针门控注册）断言已覆盖，语义靠真机：balancer 组
   站点拒绝不误杀、测速不触发自愈。
3. **XHTTP 复制 outbound**（`libcore/protocol/vless/`）：
   与上游 `protocol/vless/outbound.go` 逐段 diff——options
   字段集有断言（`TestVLESSOptionsFieldParity`），但拨号/
   多路复用/TLS 逻辑漂移只有 diff 看得出，上游新 option
   的**行为**（不只是字段）要同步。`isRealityConfig` 已改
   类型断言，上游改名编译期断；若上游给 REALITY 加包装层，
   断言会静默判 false，diff 时留意 `common/tls/client.go`
   的返回形态。
4. **registry 手工枚举**（`libcore/box_include.go`）：与
   上游 `include/registry.go` 及 `include/*_stub.go` 对照——
   上游新协议/新 endpoint 不会自动进 Rift（188 漏 MASQUE
   先例），要么注册、要么明确不做。注册集合有精确断言
   （`TestRegistryTypeSets`），VLESS 覆盖有断言
   （`TestVLESSRegisteredByGraft`）。
5. **build tags**（`libcore/build.sh`）：与上游
   `release/DEFAULT_BUILD_TAGS` 对照；五个上游 tag
   （quic/wireguard/utls/clash_api/naive_outbound）存在性有 get_source
   断言。`with_gvisor`/`with_conntrack` 是 sing-tun 依赖的
   tag，升 sing-tun 时查。仪表板靠 libcore 空导入
   `experimental/clashapi` 注册构造器，不靠 tag，不会因
   tag 改名消失（alpha.17 实查）。
6. **go.mod 对齐**：`check_go_mod_alignment.py` 查共同依赖
   版本一致（CI 已跑）。libcore 独有 pin（x/mobile、
   ulikunitz/xz）与 Go 版本号（go.mod + preview.yml +
   release.yml 三处）手动对。
7. **vendored Xray**（`libcore/protocol/vless/internal/xray/`）：
   来源版本**未知**——2026-11-16 初始公开提交即带入，仓内
   无版本记录、文件无版本头（2026-12-13 实查）。只作 XHTTP
   的 buf/pipe/uuid 等基础设施，不跟上游同步；改它前先想清
   无溯源风险。XHTTP 本体嫁接自 starifly 的分叉（见记忆），
   同样无钉版记录，靠真机回归。
8. **真机回归**：REALITY 节点、XHTTP（链式）、failover/
   balancer 组、MASQUE、仪表板改日志级别、测速——升核心
   后逐个点一次，沉默不算验过。

## 维护规则

- 每次升 SINGBOX_VERSION 都要确认补丁能打上、且上游是否已把版本号
  跟进到 ≥1.8.3（version-183）；并过上面复核清单。
- 上游修了（补丁打不上或已无必要）就删 `.patch` 文件与
  `get_source.sh` 里的打补丁段，不要留死代码。
- 补丁打不上时构建会直接失败（`set -e` + `git apply`），不会静默
  编出未打补丁的包；打上但语义漂移由打后断言与 go test 拦。

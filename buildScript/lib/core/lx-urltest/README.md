# lx urltest-mode graft（第 5 批 D2 / 第 6 批 D1）

来源：`github.com/Leadaxe/sing-box-lx`，分支 `lx`，HEAD `59d3436`
（基线 sing-box v1.14.6-lx.41）。只取 urltest-mode 功能，不取 lx 的
其他分叉（MASQUE、TrustTunnel、chain、lxmtu 等）。

## 内容

- `protocol/group/*_lx.go`（25 个文件，8,118 行）：urltest mode 的
  全部实现（policy/hold/ordered/penalty/complaint/hooks/runs/balancer/
  pool/rr_* 等）。原样拷自 lx，未改一行——除 `urltest_balance_lx.go`
  一处上游漂移适配（见下）。
- `option/urltest_tolerance_lx.go`：`URLTestTolerance`（数字毫秒数或
  `false`）。
- `common/urltest/history_lx.go`、`measure_lx.go`：history 删除时序
  保护与探测上下文标记。
- `adapter/*_lx.go`（6 个文件）：urltest 包依赖的 lx 适配器符号，
  均为自包含小文件：
  - `idle_suspend_lx.go`：`ReachabilityReporter` /
    `ReachabilityInvalidator` 等接口（SPEC 020）。上游 Router 不实现
    它们，取值为 nil 时探针门控与失效通知均为 no-op，行为正确。
  - `actual_outbound_lx.go`、`dials_destination_lx.go`：连接实际
    走的节点记录（SPEC 138）与目的地直拨/拒绝标记（SPEC 054）。
  - `group_lx.go`：`GroupNow`（组当前指向的节点）。
  - `chain_lx.go`、`carrier_lx.go`：`ResolveChainLeaf`（组拨号的
    链叶解析，SPEC 073）与载体记录（SPEC 060）。
- 缝文件（审核 #7，2026-12-13 补）：消费方在上面的 graft
  文件里，生产方在 lx 的上游文件里，此前没搬、静默半失效。
  现补四个 seam 补丁（`../patches/lx-seam-*.patch`）＋五个
  新文件：`protocol/socks/destination_refused_lx.go`、
  `protocol/http/destination_refused_lx.go`（原样拷自 lx）、
  `protocol/masque/dials_destination_lx.go`（改挂
  ClientEndpoint）、`common/dialer/carrier_lx.go`（省掉
  sniff-guard 一半，Rift 未嫁接）、
  `route/reachability_stub_lx.go`（探针门控 stub，恒可达；
  真实走查只在 lx idle-suspend 构建里有，不搬，理由见
  patches/README）。measure 标记无新文件，补丁直接在
  `common/urltest/urltest.go` 调用已有的 `WithMeasureLx`。
- `common/lxtrace/`：只取 `doc.go` 与 `*_stub.go`（`!with_lx_command`
  的 no-op 实现）。Rift 构建不设 `with_lx_command` tag，所以
  `trace_lx.go` / `findings_lx.go` / `endat_lx.go` 不取；group 文件
  只用 `Begin` / `From` / `IsProbe` 三个符号，stub 全有。
  （lxtrace 的 doc.go 原文：“In a build without the with_lx_command
  tag the whole package is a no-op stub, so the insertions compile in
  any build.”）

## 上游漂移适配（改过 lx 文件的清单）

原「唯一一处」已过期（审核 #28，2026-12-13 更正）。现共四处：

1. `urltest_balance_lx.go` 的 sticky-hash `process` 分量：lx
   （基线 1.14.6）用 `ConnectionOwner.AndroidPackageNames` /
   `ProcessPath`，上游 alpha.15 已改名 `PackageNames` /
   `ProcessPaths`（[]string）。已按 alpha.15 字段名改写
   （`PackageNames[0]` 优先，`ProcessPaths[0]` 其次），语义
   不变。只影响 D1 balancer 的 sticky-hash，D2 failover 不走
   这条路。alpha.17 仍是这两个字段名，无需再改。
2. `protocol/masque/dials_destination_lx.go`：lx 挂在
   Outbound 上，上游 MASQUE 已拆 endpoint，改挂
   `ClientEndpoint`（审核 #7）。
3. `common/dialer/carrier_lx.go`：省掉 lx 原版剥 sniff-guard
   attempt 的一半，Rift 未嫁接 sniff guard（审核 #7）。
4. `route/reachability_stub_lx.go`：非 lx 文件，Rift 自写
   stub（恒可达），替代 lx 只在 idle-suspend 构建里有的
   真实可达性走查（审核 #7）。

其余 graft 文件原样拷自 lx，未改一行。

## alpha.17 重合（2026-12-09）

`lx-urltest-urltest.patch` 按 alpha.17 重新生成：上游 alpha.17 自己
把 `protocol/group/urltest.go` 里的 `"slices"` import 删了、把
` slices.Contains` 查重改成了 map 写法——与旧补丁里那两处改动完全
相同，所以新补丁不再含这两段，只剩 23 段 lx hook；打完与 alpha.15
打补丁后的文件逐字节相同。其余三个 lx 补丁与 REALITY 补丁在 alpha.17
上原样打得上；`option/group.go`、`constant/proxy.go`、`adapter/inbound.go`
（lx 补丁所改的字段之外）、`common/urltest`、`adapter/outbound.go`、
`adapter/v2ray.go`、`log`、`schema` 上游均未动，graft 文件无需改动。
XHTTP graft 用的 `tls.NewClient` / `tls.ClientHandshake` 签名未变、
adapter 接口未变，也无需改动。

## 落地形态

构建期 patch + copy（`buildScript/lib/core/get_source.sh`）：
上游源码在 CI 每次重新检出官方 tag，补丁与文件随仓库维护、
构建时打进检出目录。`buildScript/lib/core/patches/` 里的四个
`lx-urltest-*.patch` 只改四个上游文件：

- `option/group.go`：`Tolerance` 由 `uint16` 改 `*URLTestTolerance`，
  加 `Mode` 与 `Balancer` 字段、`URLTestBalancerOptions` 结构。
- `protocol/group/urltest.go`：101 行 hook 调用（lx 状态字段、
  `initLx`、`startLx`、`selectedNowLx`、`pickLx`、`dialStartLx` 等）
  与一处小重构（`performUpdateCheck` 委托
  `performSelectionUpdate`）。打完与 lx 的该文件逐字节相同。
- `constant/proxy.go`：只加 `URLTestMode*`、`URLTestSticky*`、
  `DefaultURLTestPool` 三组常量。**不带** lx 的 `TypeMASQUE` /
  `TypeTrustTunnel` / `TypeChain`（上游 alpha.15 的 MASQUE 已拆
  client/server，lx 的单值是旧版）。
- `adapter/inbound.go`：只加 `InboundContext.ActualOutboundLx`
  一个字段（SPEC 138 连接实际节点记录；上游 Router 不填它，
  `RecordPickLx` 对 nil 字段是 no-op）。**不带** lx 的
  `PreMatchQueueLx`（auto_redirect 用，urltest 不用）。

另四个 `lx-seam-*.patch`（审核 #7）改
`common/urltest/urltest.go`、`protocol/socks/outbound.go`、
`protocol/http/outbound.go`、`common/dialer/detour.go`、
`box.go` 五个上游文件，见上「缝文件」与 patches/README。

## 长期成本

以后每次升 sing-box 都要重新合一遍、重新验：四个 patch 是否仍
打得上、lx 的 hook 点是否仍与新版上游文件对得上（上游 2026-11-24
刚动过 selection/idle 逻辑）。lx 的 `mode` / `balancer` /
`tolerance: false` 键每次升级当回归项验（SPEC 116 删键教训）。

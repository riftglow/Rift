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
- `common/lxtrace/`：只取 `doc.go` 与 `*_stub.go`（`!with_lx_command`
  的 no-op 实现）。Rift 构建不设 `with_lx_command` tag，所以
  `trace_lx.go` / `findings_lx.go` / `endat_lx.go` 不取；group 文件
  只用 `Begin` / `From` / `IsProbe` 三个符号，stub 全有。
  （lxtrace 的 doc.go 原文：“In a build without the with_lx_command
  tag the whole package is a no-op stub, so the insertions compile in
  any build.”）

## 上游漂移适配（唯一一处改 lx 文件）

`urltest_balance_lx.go` 的 sticky-hash `process` 分量：lx（基线
1.14.6）用 `ConnectionOwner.AndroidPackageNames` /
`ProcessPath`，上游 alpha.15 已改名 `PackageNames` /
`ProcessPaths`（[]string）。已按 alpha.15 字段名改写（`PackageNames[0]`
优先，`ProcessPaths[0]` 其次），语义不变。只影响 D1 balancer 的
sticky-hash，D2 failover 不走这条路。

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

## 长期成本

以后每次升 sing-box 都要重新合一遍、重新验：四个 patch 是否仍
打得上、lx 的 hook 点是否仍与新版上游文件对得上（上游 2026-11-24
刚动过 selection/idle 逻辑）。lx 的 `mode` / `balancer` /
`tolerance: false` 键每次升级当回归项验（SPEC 116 删键教训）。

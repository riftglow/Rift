#!/bin/bash
set -e

source "buildScript/init/env.sh"
ENV_NB4A=1

# 仓库根目录（脚本以仓库根为 cwd 运行；补丁文件在仓库内，须用绝对路径定位）。
REPO_ROOT="$(pwd)"

####

# rift.properties 是整个项目唯一的 sing-box 版本源。
SINGBOX_VERSION_LINES=$(grep -c '^SINGBOX_VERSION=' rift.properties || true)
if [ "$SINGBOX_VERSION_LINES" -ne 1 ]; then
  echo ">> ERROR: expected exactly one SINGBOX_VERSION in rift.properties, found $SINGBOX_VERSION_LINES" >&2
  exit 1
fi
SINGBOX_VERSION=$(grep '^SINGBOX_VERSION=' rift.properties | cut -d'=' -f2 | tr -d '\r[:space:]')
if ! printf '%s' "$SINGBOX_VERSION" | grep -qE '^v[0-9]+\.[0-9]+\.[0-9]+([-.][0-9A-Za-z.-]+)?$'; then
  echo ">> ERROR: invalid SINGBOX_VERSION tag: $SINGBOX_VERSION" >&2
  exit 1
fi
echo ">> Using official sing-box $SINGBOX_VERSION"

OFFICIAL_REPO="https://github.com/SagerNet/sing-box.git"

pushd ..

if [ ! -d "sing-box" ]; then
  git clone --depth 1 --branch "$SINGBOX_VERSION" "$OFFICIAL_REPO" sing-box
else
  pushd sing-box
  # 无条件校正 origin，避免名称相似的 fork 或旧 remote 绕过检查。
  git remote set-url origin "$OFFICIAL_REPO"
  # 强制刷新目标 tag；若上游 tag 被移动，本地不能继续使用陈旧 tag。
  git fetch --force --depth 1 origin "+refs/tags/$SINGBOX_VERSION:refs/tags/$SINGBOX_VERSION" || \
    git fetch --force origin "+refs/tags/$SINGBOX_VERSION:refs/tags/$SINGBOX_VERSION"
  git checkout --detach --force "$SINGBOX_VERSION"
  popd
fi

pushd sing-box
EXPECTED_COMMIT=$(git rev-parse "$SINGBOX_VERSION^{commit}")
ACTUAL_COMMIT=$(git rev-parse HEAD)
ACTUAL_ORIGIN=$(git remote get-url origin)
if [ "$ACTUAL_ORIGIN" != "$OFFICIAL_REPO" ]; then
  echo ">> ERROR: sing-box origin mismatch: $ACTUAL_ORIGIN" >&2
  exit 1
fi
if [ "$ACTUAL_COMMIT" != "$EXPECTED_COMMIT" ]; then
  echo ">> ERROR: sing-box HEAD $ACTUAL_COMMIT does not match $SINGBOX_VERSION ($EXPECTED_COMMIT)" >&2
  exit 1
fi
echo ">> Verified official sing-box $SINGBOX_VERSION at $ACTUAL_COMMIT"

# Rift 补丁（官方源码不动，补丁以文件形式随仓库维护；上游修了就删补丁与本段）：
# reality-client-version-183：REALITY 客户端版本号 1.8.2 → 1.8.3（握手 SessionId）。
# 设了 minclientver 1.8.3 的服务端会把 1.8.2 客户端静默回落真站 → reality verification failed。
# （ML-KEM keep-share 补丁已删：上游 alpha.14 的 39501357a5 修了 #4520，
#  alpha.15 的 reality_client.go 里 ClientHandshake 不再过滤 X25519MLKEM768，
#  2026-11-28 在 alpha.15 源码里逐行核实过，旧补丁也已打不上。）
PATCH_DIR="$REPO_ROOT/buildScript/lib/core/patches"
# 补丁文件缺失必须让构建失败：之前是 if [ -f ] 静默跳过，补丁被误删时
# 构建照常成功、发出去的包却没打补丁（REALITY 握手直接失败）。
if [ ! -f "$PATCH_DIR/reality-client-version-183.patch" ]; then
  echo "!! Missing required patch: $PATCH_DIR/reality-client-version-183.patch" >&2
  exit 1
fi
echo ">> Applying Rift patch: reality-client-version-183"
git apply "$PATCH_DIR/reality-client-version-183.patch"
echo ">> Patch applied"

# clashapi-patch-configs-loglevel（175）：上游 PATCH /configs 只处理
# Mode，LogLevel 完全没实现（收到就回 204、什么都不做），仪表板里改
# 日志级别永远不生效。补丁把 logFactory 传进 patchConfigs，解析
# LogLevel 调 SetLevel（silent → LevelPanic），getConfigs 里 fatal/panic
# 按 silent 显示，两边对上；改完仪表板改级别不用重连、立即生效。
if [ ! -f "$PATCH_DIR/clashapi-patch-configs-loglevel.patch" ]; then
  echo "!! Missing required patch: $PATCH_DIR/clashapi-patch-configs-loglevel.patch" >&2
  exit 1
fi
echo ">> Applying Rift patch: clashapi-patch-configs-loglevel"
git apply "$PATCH_DIR/clashapi-patch-configs-loglevel.patch"
echo ">> Patch applied"

# networkquality-max-connections（246）：上游 mensura 测速写死
# 最多 16 条并行负载连接，SS 节点服务端并发/风控限流被触发后
# 测完整个节点挂起（核心活着、重启没用、换节点就好）。降到 4。
if [ ! -f "$PATCH_DIR/networkquality-max-connections.patch" ]; then
  echo "!! Missing required patch: $PATCH_DIR/networkquality-max-connections.patch" >&2
  exit 1
fi
echo ">> Applying Rift patch: networkquality-max-connections"
git apply "$PATCH_DIR/networkquality-max-connections.patch"
echo ">> Patch applied"

# lx urltest-mode graft（第 5 批 D2 failover / 第 6 批 D1 balancer）：
# Leadaxe/sing-box-lx 分支 lx、HEAD 59d3436 的 urltest-mode 包整包移植。
# 形态：四个 patch（只改 option/group.go、protocol/group/urltest.go、
# constant/proxy.go——后者只加 URLTestMode/Sticky/Pool 三组常量，不带
# lx 的 TypeMASQUE/TypeTrustTunnel/TypeChain；adapter/inbound.go 只加
# ActualOutboundLx 一个字段）＋新文件从
# buildScript/lib/core/lx-urltest/ 按上游目录结构拷进检出目录。
# lxtrace 只取 stub（Rift 构建不设 with_lx_command tag）。
# 缺失任何一个 patch 或源文件都必须让构建失败（与 REALITY 补丁同理）。
LX_DIR="$REPO_ROOT/buildScript/lib/core/lx-urltest"
# 审核 #7 四条缝的补丁与原四补丁同批打（顺序无关，文件不重叠）：
# lx-seam-measure（common/urltest/urltest.go 标测量上下文）、
# lx-seam-destination（socks/http 出口包目的地拒绝）、
# lx-seam-carrier（common/dialer/detour.go 记录载体）、
# lx-seam-reachability（box.go 注册探针门控 stub）。
for patch in lx-urltest-option-group lx-urltest-urltest lx-urltest-constant-proxy lx-urltest-adapter-inbound lx-seam-measure lx-seam-destination lx-seam-carrier lx-seam-reachability; do
  if [ ! -f "$PATCH_DIR/$patch.patch" ]; then
    echo "!! Missing required patch: $PATCH_DIR/$patch.patch" >&2
    exit 1
  fi
  echo ">> Applying Rift patch: $patch"
  git apply "$PATCH_DIR/$patch.patch"
done
echo ">> lx urltest patches applied"

# 先清掉上次残留的 graft 文件（checkout --force 不清 untracked 文件，
# lx 文件删减后旧文件会滞留），再按上游目录结构拷入。
rm -f protocol/group/*_lx.go protocol/group/*_lx_test.go option/urltest_tolerance_lx.go \
  common/urltest/history_lx.go common/urltest/measure_lx.go adapter/*_lx.go \
  protocol/socks/destination_refused_lx.go \
  protocol/http/destination_refused_lx.go \
  protocol/masque/dials_destination_lx.go \
  common/dialer/carrier_lx.go route/reachability_stub_lx.go
rm -rf common/lxtrace
for f in protocol/group option common/urltest common/lxtrace adapter \
  protocol/socks protocol/http protocol/masque common/dialer route; do
  if [ ! -d "$LX_DIR/$f" ]; then
    echo "!! Missing lx graft dir: $LX_DIR/$f" >&2
    exit 1
  fi
done
cp "$LX_DIR"/protocol/group/*_lx.go protocol/group/
cp "$LX_DIR"/protocol/group/*_lx_test.go protocol/group/
cp "$LX_DIR"/option/urltest_tolerance_lx.go option/
cp "$LX_DIR"/common/urltest/history_lx.go "$LX_DIR"/common/urltest/measure_lx.go common/urltest/
cp "$LX_DIR"/adapter/*_lx.go adapter/
# 审核 #7 缝文件（逐个点名拷贝，缺失即 cp 失败、构建停）：
cp "$LX_DIR"/protocol/socks/destination_refused_lx.go protocol/socks/
cp "$LX_DIR"/protocol/http/destination_refused_lx.go protocol/http/
cp "$LX_DIR"/protocol/masque/dials_destination_lx.go protocol/masque/
cp "$LX_DIR"/common/dialer/carrier_lx.go common/dialer/
cp "$LX_DIR"/route/reachability_stub_lx.go route/
mkdir -p common/lxtrace
cp "$LX_DIR"/common/lxtrace/doc.go "$LX_DIR"/common/lxtrace/trace_stub.go \
  "$LX_DIR"/common/lxtrace/findings_stub.go "$LX_DIR"/common/lxtrace/endat_stub.go common/lxtrace/
echo ">> lx urltest graft files copied"

# 审核 #26 打后断言：补丁打上（git apply 成功）≠语义对——上游
# 重构后补丁可能打在失效位置、或 hook 点被上游改名后补丁仍
# 能打但不再被调用。逐项 grep 关键符号，缺一即构建失败，
# 不许静默编出半失效核心。升核心时断言红了先查语义、再改断言。
assert_grep() {
  if ! grep -qF "$1" "$2"; then
    echo "!! Patch assertion failed: '$1' not found in $2" >&2
    exit 1
  fi
}
assert_grep 'hello.SessionId[2] = 3' common/tls/reality_client.go
assert_grep 'logFactory.SetLevel(level)' experimental/clashapi/configs.go
assert_grep 'logLevelStr = "warning"' experimental/clashapi/configs.go
assert_grep 'maxConnections:      4,' common/networkquality/networkquality.go
assert_grep 'initLx' protocol/group/urltest.go
assert_grep 'pickLx' protocol/group/urltest.go
# lx handled 路径（round_robin/failover）返回前同样 reset ticker，
# 不绕过上游 urlTest 尾部的 ticker reset（365）。
assert_grep 'g.resetTickerLx()' protocol/group/urltest.go
assert_grep 'json:"balancer,omitempty"' option/group.go
assert_grep 'json:"mode,omitempty"' option/group.go
assert_grep 'json:"tolerance,omitempty"' option/group.go
assert_grep 'URLTestModeBalancer' constant/proxy.go
assert_grep 'ActualOutboundLx' adapter/inbound.go
# 尾随点 DomainForMatch：beta.7 上游已含 41d2ee50，362 的
# trailing-dot 补丁已删；断言保留，防上游回退静默丢修复。
# 六个域名规则文件逐个断言，任一处回退到裸 Domain 匹配都拦下。
assert_grep 'func (c *InboundContext) DomainForMatch() string' adapter/inbound.go
for rule_file in rule_item_domain rule_item_domain_keyword \
  rule_item_domain_regex rule_item_adguard \
  rule_item_preferred_by rule_item_preferred_by_dns; do
  assert_grep 'metadata.DomainForMatch()' "route/rule/$rule_file.go"
done
# #7 四条缝生产方：
assert_grep 'ctx = WithMeasureLx(ctx)' common/urltest/urltest.go
assert_grep 'h.lxDestinationRefused(' protocol/socks/outbound.go
assert_grep 'lxDestinationRefused(h.Tag(), err)' protocol/http/outbound.go
assert_grep 'd.recordCarrierLx(ctx, dialer)' common/dialer/detour.go
assert_grep 'MustRegister[adapter.ReachabilityReporter]' box.go
assert_grep 'MustRegister[adapter.ReachabilityInvalidator]' box.go
# 审核 #27 build tags：libcore/build.sh 的五个上游 tag 若被
# 上游改名，相关功能会静默变 stub。断言 tag 仍出现在上游
# go:build 行里（with_gvisor/with_conntrack 是 sing-tun 依赖
# 的 tag，不在 sing-box 树内，不在此查）。
for tag in with_quic with_wireguard with_utls with_clash_api with_naive_outbound; do
  if ! grep -rq "go:build.*$tag" --include='*.go' include transport common; then
    echo "!! Patch assertion failed: build tag $tag not found upstream" >&2
    exit 1
  fi
done
# graft 文件数：group 的 *_lx.go 少于 25 个说明拷贝不全。
LX_GROUP_FILES=$(ls protocol/group/*_lx.go | wc -l)
if [ "$LX_GROUP_FILES" -lt 25 ]; then
  echo "!! Patch assertion failed: only $LX_GROUP_FILES protocol/group/*_lx.go files" >&2
  exit 1
fi
echo ">> Patch assertions passed"
popd

popd

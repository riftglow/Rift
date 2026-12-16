#!/usr/bin/env bash
# fail-closed（201）：get_source 失败（克隆/打补丁/断言任一步）
# 必须停。此前无 set -e，失败后只要 libcore/go.mod 还在（缓存
# 残留）就继续往下，拿旧源码编核心还报成功。env.sh 里
# env_ndk.sh 的 [ -f ... ] || 赋值在 set -e 下安全（|| 左侧
# 失败不退出，赋值本身成功）；get_source.sh 早已 set -e 且
# 同样 source env.sh，是现成先例。本脚本无容错点，不需要
# || true。
set -e

source "buildScript/init/env.sh"

# fetch source
bash buildScript/lib/core/get_source.sh

[ -f libcore/go.mod ] || exit 1
cd libcore

./init.sh || exit 1

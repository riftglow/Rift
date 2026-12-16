#!/bin/bash
# fail-closed（201）：init 失败必须停在这里。此前无 set -e，
# init 挂了照样跑 build，退出码只看 build——可能拿旧核心/
# 旧 gomobile 编出包还报成功。
set -e

buildScript/lib/core/init.sh
buildScript/lib/core/build.sh
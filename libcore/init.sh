#!/bin/bash
# fail-closed（201）：clone/checkout/go install/mv 任一步失败
# 必须停。此前无 set -e，中途失败后照样跑到最后一行
# gomobile-matsuri init——旧二进制还在时 init 成功、整脚本
# 报成功，编出的核心用的却是旧 gomobile。唯一容错点是下面
# 清 .build：目录不存在时 chmod/rm 失败属正常，显式 || true。
set -e

chmod -R 777 .build 2>/dev/null || true # .build 不存在时无事可做
rm -rf .build 2>/dev/null || true # 同上，清理失败不挡构建

if [ -z "$GOPATH" ]; then
    GOPATH=$(go env GOPATH)
fi

# Install gomobile
# Pinned to a fixed commit (M29): tracking origin/master2 meant every
# build could silently pick up a different gomobile. This sha is the
# master2 HEAD as of 2026-11-07 (commit 2025-08-30, unchanged for over
# a year) — exactly what the recent successful builds used.
GOMOBILE_COMMIT=17d6af34f6bd6d7e1e428e0c652c8b54a46bda4f
if [ ! -f "$GOPATH/bin/gomobile-matsuri" ]; then
    # 上次失败残留的克隆目录会让 git clone 直接失败；set -e 下
    # 那会把一次可重试的失败变成每次都挂。gomobile/ 只是暂存
    # 克隆，先清掉再克隆（成功路径末尾本来就 rm -rf 它）。
    rm -rf gomobile
    git clone https://github.com/MatsuriDayo/gomobile.git
    pushd gomobile
	git checkout "$GOMOBILE_COMMIT"
    pushd cmd
    pushd gomobile
    go install -v
    popd
    pushd gobind
    go install -v
    popd
    popd
    rm -rf gomobile
    mv "$GOPATH/bin/gomobile" "$GOPATH/bin/gomobile-matsuri"
    mv "$GOPATH/bin/gobind" "$GOPATH/bin/gobind-matsuri"
fi

GOBIND=gobind-matsuri gomobile-matsuri init

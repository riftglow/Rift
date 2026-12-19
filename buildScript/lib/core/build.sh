#!/usr/bin/env bash
# fail-closed（237）：env 失败/cd 失败必须停。此前无 set -e，
# source 挂了照样往下，退出码只看最后一行。
set -e

source "buildScript/init/env.sh"
export CGO_ENABLED=1
export GO386=softfloat

cd libcore
rel=1 ./build.sh || exit 1

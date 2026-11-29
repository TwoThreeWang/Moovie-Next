#!/usr/bin/env bash
# 把盒子上记录的指标（CSV）和自检报告拉到电脑上，按设备型号分目录。
# 用法：tv/p0/pull-metrics.sh
set -euo pipefail
cd "$(dirname "$0")"
MODEL="$(adb shell getprop ro.product.model | tr -d '\r' | tr ' /' '__')"
OUT="results/${MODEL:-unknown}"
mkdir -p "$OUT"
adb pull /sdcard/Android/data/com.moovie.tv/files/metrics/. "$OUT/"
echo "已拉取到 tv/p0/$OUT"

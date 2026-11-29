#!/usr/bin/env bash
# 把 P0 的配置推到盒子上。播放源不打进安装包，由测试的人自己提供。
# 用法：tv/p0/push-config.sh [站点地址] [订阅文件]
#   站点地址：可选，用来测站点的 TLS（例如 https://你的域名）
#   订阅文件：默认用 data/example-sources.json，格式和网页端「设置 → 播放源」的订阅一样
set -euo pipefail
cd "$(dirname "$0")"
SITE="${1:-}"
SRC="${2:-../../data/example-sources.json}"
PKG=com.moovie.tv
DEST=/sdcard/Android/data/$PKG/files
TMP="$(mktemp)"
trap 'rm -f "$TMP"' EXIT

python3 - "$SITE" "$SRC" > "$TMP" <<'PY'
import json, sys
site, src = sys.argv[1], sys.argv[2]
with open(src, encoding="utf-8") as f:
    data = json.load(f)
sources = data["sources"] if isinstance(data, dict) else data
out = {"site": site.rstrip("/"), "sources": [
    {"key": s.get("key", ""), "name": s.get("name", ""), "api": s["api"]} for s in sources if s.get("api")
]}
print(json.dumps(out, ensure_ascii=False, indent=1))
PY

adb shell mkdir -p "$DEST"
adb push "$TMP" "$DEST/p0.json"
echo "已推送：$(python3 -c 'import json,sys; print(len(json.load(open(sys.argv[1]))["sources"]))' "$TMP") 个资源站 → $DEST/p0.json"
echo "盒子上打开 Moovie，在「还没有配置」页按「重新读取」，或者重新打开 App。"

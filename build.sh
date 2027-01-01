#!/bin/sh
# 在服务器上更新。恢复环境使用专用发布流程，其余环境沿用 Docker Compose。
set -eu
cd "$(dirname "$0")"

if [ -e /etc/recovery-sites ] || [ -e /usr/local/sbin/recovery-start.py ]; then
    if [ "$(id -u)" != 0 ]; then
        echo "请在恢复服务器以 root 执行。" >&2
        exit 1
    fi
    case "${1:-}" in
        --check) exec python3 -I -B ops/recovery/release.py --check ;;
        "") ;;
        *) echo "用法：./build.sh [--check]" >&2; exit 1 ;;
    esac
    if [ "$(git branch --show-current)" != main ] || [ -n "$(git status --porcelain)" ]; then
        echo "请先使用干净的 main 工作树。" >&2
        exit 1
    fi
    echo "拉取最新代码…"
    git pull --ff-only origin main
    exec python3 -I -B ops/recovery/release.py
fi

if [ "$#" -ne 0 ]; then
    echo "当前不是恢复环境。普通 Compose 更新请运行 ./build.sh。" >&2
    exit 1
fi
if [ ! -f .env ]; then
    echo "没有 .env：先照 .env.example 写好正式环境的配置。" >&2
    exit 1
fi
mkdir -p data/danmu-cache

echo "拉取最新代码…"
git pull --ff-only

echo "重新构建并启动…"
docker compose up -d --build
docker compose ps

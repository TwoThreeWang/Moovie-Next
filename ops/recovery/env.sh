#!/bin/sh
# 仅由管理员在服务器终端操作。明文临时文件放在 /run，持久备份仅保留密文。
set -eu
umask 077
case "${1:-}" in
    web) name=web-a3.env; service=recovery-moovie ;;
    worker) name=worker.env; service=recovery-moovie-worker ;;
    *) echo "用法：sh env.sh web|worker [--check]" >&2; exit 1 ;;
esac
if [ "$#" -gt 2 ] || [ "${2:---check}" != --check ] || [ "$(id -u)" != 0 ]; then
    echo "请以 root 运行，第二个参数只能是 --check。" >&2
    exit 1
fi
live=/run/recovery-live-a2/$name
stored=/etc/credstore.encrypted/recovery-sites/$name
test "$(findmnt -n -o FSTYPE /run)" = tmpfs
test "$(stat -c '%u:%a' "$live")" = 65534:400
test "$(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/.env"}}{{.Source}}{{end}}{{end}}' "$service")" = "$live"
exec 9>/run/recovery-sites.lock
flock -n 9 || { echo "已有发布或配置操作进行中。" >&2; exit 1; }
work=$(mktemp -d /run/moovie-env.XXXXXXXX)
trap 'rm -rf "$work"' EXIT
systemd-creds decrypt --name="$name" "$stored" "$work/original"
cmp -s "$work/original" "$live" || { echo "运行配置与加密配置不一致，已停止。" >&2; exit 1; }
if [ "${2:-}" = --check ]; then
    echo "$service 配置与加密凭证一致。"
    exit 0
fi
test -t 0 && test -t 1 || { echo "请在交互式 SSH 终端运行。" >&2; exit 1; }
cp "$work/original" "$work/edit"
nano --ignorercfiles --restricted "$work/edit"
if cmp -s "$work/original" "$work/edit"; then
    echo "配置未修改。"
    exit 0
fi
python3 -I -B - "$work/original" "$work/edit" <<'PY'
from pathlib import Path
import re, sys

def parse(path):
    data = Path(path).read_bytes()
    if not data or len(data) > 65536 or b"\0" in data:
        raise SystemExit("文件大小或内容无效")
    values = {}
    for no, line in enumerate(data.decode().splitlines(), 1):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        key, sep, val = line.removeprefix("export ").partition("=")
        key = key.strip()
        if not sep or not re.fullmatch(r"[a-zA-Z_][a-zA-Z0-9_]*", key) or key in values:
            raise SystemExit(f"第 {no} 行变量格式错误或重复")
        values[key] = val.strip()
    return values

before, after = map(parse, sys.argv[1:])
if before.keys() - after.keys():
    raise SystemExit("检测到变量被删除。需要停用变量时请保留变量名并清空值。")
changed = [key for key in after if after[key] != before.get(key)]
print("变更项：", ", ".join(changed) or "仅格式或注释")
PY
printf '确认保存并重启 %s？输入 yes 继续：' "$service"
read -r reply
test "$reply" = yes || exit 0
systemd-creds encrypt --with-key=host --name="$name" "$work/edit" "$work/next.enc"
systemd-creds decrypt --name="$name" "$work/next.enc" "$work/verify"
cmp -s "$work/verify" "$work/edit"
backup=$(mktemp "/etc/credstore.encrypted/recovery-sites/$name.backup.XXXXXXXX")
cp "$stored" "$backup"
apply_config() {
    install -m 600 "$1" "$stored.next" && mv -f "$stored.next" "$stored" &&
    install -o 65534 -g 65534 -m 400 "$2" "$live.next" && mv -f "$live.next" "$live" &&
    docker restart "$service" >/dev/null && /usr/local/sbin/netcup-routes.py "$service" &&
    python3 -I -B - "$service" <<'PY'
import runpy, subprocess, sys, time
boot = runpy.run_path("/usr/local/sbin/recovery-start.py")
for attempt in range(20):
    try:
        boot["ready"](sys.argv[1])
        break
    except (OSError, subprocess.SubprocessError, RuntimeError):
        if attempt == 19:
            raise
        time.sleep(1)
PY
}
if ! apply_config "$work/next.enc" "$work/edit"; then
    echo "更新失败，尝试恢复原配置。" >&2
    apply_config "$backup" "$work/original" || { echo "自动恢复失败，备份位于 $backup" >&2; exit 1; }
    echo "原配置已恢复。" >&2
    exit 1
fi
echo "配置已保存，服务检查通过。加密备份：$backup"

#!/bin/sh
# 在 Mac 的 Moovie 项目下执行。仅构建、上传和预检，发布需要在服务器另行确认。
set -eu
cd "$(dirname "$0")/../.."
umask 077
export GOWORK=off GOTOOLCHAIN=local CGO_ENABLED=0
if [ "$(git branch --show-current)" != main ]; then
    echo "请切换至 main" >&2
    exit 1
fi
revision=$(git rev-parse HEAD)
if [ "$revision" != "$(git rev-parse origin/main)" ]; then
    echo "请先同步 origin/main" >&2
    exit 1
fi
remote() {
    ssh -T -a -o BatchMode=yes -o StrictHostKeyChecking=yes Netcup "$@"
}
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
mkdir -p "$stage/src" "$stage/image/data" "$stage/image/tmp" "$stage/image/etc/ssl/certs" "$stage/image/usr/share/zoneinfo/Asia"
git archive "$revision" | tar -xf - -C "$stage/src"
patch="$PWD/ops/recovery/moovie.patch"
(
    cd "$stage/src"
    if git apply --check "$patch" 2>/dev/null; then
        git apply "$patch"
    else
        git apply --check -R "$patch"
    fi
    go test -mod=readonly ./...
    export GOOS=linux GOARCH=amd64
    go build -mod=readonly -trimpath -ldflags='-s -w' -o "$stage/image/app" ./cmd/web
    go build -mod=readonly -trimpath -ldflags='-s -w' -o "$stage/image/worker" ./cmd/worker
)
cp /etc/ssl/cert.pem "$stage/image/etc/ssl/certs/ca-certificates.crt"
cp /usr/share/zoneinfo/Asia/Shanghai "$stage/image/usr/share/zoneinfo/Asia/"
cp ops/recovery/offline.py ops/recovery/release.py ops/recovery/switch.py "$stage/"
python3 -I -B - "$revision" "$stage/image/release.json" <<'PYMANIFEST'
import json
import runpy
import sys
import tarfile
from pathlib import Path

release = runpy.run_path("ops/recovery/release.py")
revision = sys.argv[1]
versions = release["migration_versions"](revision)
manifest = Path(sys.argv[2])
manifest.write_text(json.dumps({"revision": revision, "migrations": versions}) + "\n")
# 归档的访问权限独立于 Mac 上的 umask 和用户 ID。
root = manifest.parent
with tarfile.open(root.parent / "image.tar", "w", format=tarfile.USTAR_FORMAT) as archive:
    for path in sorted(root.rglob("*")):
        name = path.relative_to(root).as_posix()
        info = archive.gettarinfo(str(path), arcname=name)
        info.uid = info.gid = info.mtime = 0
        info.uname = info.gname = "root"
        if info.isdir():
            info.mode = 0o755
            archive.addfile(info)
        elif info.isfile():
            info.mode = 0o755 if name in ("app", "worker") else 0o644
            with path.open("rb") as data:
                archive.addfile(info, data)
        else:
            raise SystemExit("镜像中出现不支持的文件类型：" + name)
PYMANIFEST
(
    cd "$stage"
    shasum -a 256 image.tar offline.py release.py switch.py > SHA256SUMS
    COPYFILE_DISABLE=1 tar --no-xattrs -cf - SHA256SUMS image.tar offline.py release.py switch.py
) | remote 'set -eu
umask 077
mkdir -p /opt/moovie-release
cd /opt/moovie-release
stage=$(mktemp -d /opt/moovie-release/package.XXXXXXXX)
tar -xf - -C "$stage" --no-same-owner
cd "$stage"
sha256sum -c SHA256SUMS
chown root:root SHA256SUMS image.tar offline.py release.py switch.py
chmod 600 SHA256SUMS image.tar offline.py release.py switch.py
python3 -I -B offline.py --verify-image
cd ..
ln -s "$stage" "$stage-link"
mv -Tf "$stage-link" current
printf "%s\n" "#!/bin/sh" "exec python3 -I -B /opt/moovie-release/current/offline.py \"\$@\"" > build.sh
echo "预检通过。服务器发布命令：sh /opt/moovie-release/build.sh"'

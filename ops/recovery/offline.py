"""从 Mac 已构建的发布包更新 Netcup，无需服务器访问 GitHub 或 Docker Hub。"""
import argparse
import json
import os
import re
import tarfile
from pathlib import Path
import subprocess
import sys

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import release


def read_manifest(path):
    with tarfile.open(path, "r:") as archive:
        members = archive.getmembers()
        binaries = set()
        for entry in members:
            executable = entry.name in ("app", "worker")
            expected_mode = 0o755 if entry.isdir() or executable else 0o644
            if entry.uid != 0 or entry.gid != 0 or entry.mode != expected_mode:
                raise SystemExit(f"镜像文件权限异常：{entry.name}，请重新打包")
            if executable:
                if not entry.isfile() or entry.size == 0 or entry.name in binaries:
                    raise SystemExit(f"镜像程序无效：{entry.name}")
                binaries.add(entry.name)
        if binaries != {"app", "worker"}:
            raise SystemExit("镜像缺少 Web 或 Worker 程序")
        entries = [entry for entry in members if entry.name == "release.json"]
        if len(entries) != 1 or not entries[0].isfile() or entries[0].size > 1024 * 1024:
            raise SystemExit("发布清单缺失或无效")
        manifest = json.load(archive.extractfile(entries[0]))
    revision = manifest["revision"]
    versions = manifest["migrations"]
    if not re.fullmatch(r"[0-9a-f]{40}", revision):
        raise SystemExit("提交编号格式错误")
    if not isinstance(versions, list) or not versions or not all(
        isinstance(v, str) and re.fullmatch(r"[0-9]{4,}_[a-zA-Z0-9_-]+", v) for v in versions
    ) or sorted(set(versions)) != versions:
        raise SystemExit("迁移清单无效")
    return revision, versions


def import_image(revision):
    return subprocess.check_output([
        "docker", "import", "--change", "USER 65534:65534", "--change", "WORKDIR /",
        "--change", 'ENTRYPOINT ["/app"]', "--change", "ENV TZ=Asia/Shanghai",
        str(HERE / "image.tar"), "recovery-moovie:" + revision[:12],
    ], text=True).strip()


def check_executables(image):
    # 离线、空配置的容器必须能执行程序并进入配置读取阶段。
    for entry in ("/app", "/worker"):
        result = subprocess.run([
            "docker", "run", "--rm", "--network", "none", "--read-only",
            "--cap-drop", "ALL", "--security-opt", "no-new-privileges",
            "--user", "65534:65534", "--entrypoint", entry, image,
        ], capture_output=True, timeout=30)
        if result.returncode != 1 or b"DATABASE_URL" not in result.stderr:
            raise SystemExit(f"{entry} 隔离启动验证失败，退出码 {result.returncode}："
                             + result.stderr.decode(errors="replace")[:400])
        print(entry, "已通过非 root 启动检查", flush=True)


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description="发布 Moovie Web 和 Worker，默认跳过全量备份。")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true", help="仅预检")
    mode.add_argument("--verify-image", action="store_true", help="导入镜像并隔离验证程序启动，不切换服务")
    mode.add_argument("--backup", action="store_true", help="发布前额外执行一次数据库全量备份")
    args = parser.parse_args()
    if os.geteuid() != 0:
        raise SystemExit("请以 root 运行")
    subprocess.run(["sha256sum", "-c", "SHA256SUMS"], cwd=HERE, check=True)
    revision, versions = read_manifest(HERE / "image.tar")
    print("Moovie", revision[:12], flush=True)
    switch = [sys.executable, "-I", "-B", str(HERE / "switch.py")]
    subprocess.run([*switch, "--check"], check=True)
    release.check_migrations(versions)
    if args.verify_image:
        check_executables(import_image(revision))
        return
    if args.check:
        print("预检通过，生产容器尚未切换")
        return
    action = "先全量备份数据库，再更新" if args.backup else "跳过全量备份，直接更新"
    print(f"确认{action} Web 和 Worker？输入 yes 继续：", end="", flush=True)
    if sys.stdin.readline().strip() != "yes":
        raise SystemExit("已取消发布")
    if args.backup:
        release.backup()
    image = import_image(revision)
    check_executables(image)
    subprocess.run([*switch, image], check=True)
    release.check_migrations(versions, deployed=True)
    print("Web 和 Worker 已切换，内网健康检查通过")


if __name__ == "__main__":
    main()

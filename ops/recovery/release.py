"""在恢复服务器上从已提交的源码构建，备份数据库并更新两个服务。"""
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import urllib.request

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
DB = ["docker", "exec", "postgres-clean"]
MIGRATIONS = "internal/db/migrations"


def output(*args, cwd=None):
    return subprocess.check_output(args, cwd=cwd or ROOT, text=True).strip()


def migration_versions(revision):
    files = output("git", "ls-tree", "-r", "--name-only", revision, MIGRATIONS).splitlines()
    versions = [Path(name).stem for name in files if name.endswith(".sql")]
    changes = output("git", "diff", "--no-renames", "--name-status", "cd9c6ab", revision, "--", MIGRATIONS)
    if any(not line.startswith("A\t") for line in changes.splitlines()):
        raise SystemExit("历史迁移有修改或删除，请先核对。")
    return versions


def check_migrations(versions, *, deployed=False):
    applied = output(*DB, "psql", "-X", "-w", "-U", "postgres", "-d", "moovie",
                     "-v", "ON_ERROR_STOP=1", "-Atc",
                     "SELECT version FROM schema_migrations ORDER BY version").splitlines()
    if not applied or applied != versions[:len(applied)]:
        raise SystemExit("生产迁移记录与当前源码不匹配，停止发布。")
    pending = versions[len(applied):]
    if deployed and pending:
        raise SystemExit("容器已切换，但数据库仍有待执行迁移：" + ", ".join(pending))
    print("待执行迁移：", ", ".join(pending) or "无", flush=True)


def backup():
    directory = Path(tempfile.mkdtemp(prefix="moovie-before-", dir="/root"))
    path = directory / "moovie.dump"
    with path.open("xb") as archive:
        subprocess.run([*DB, "pg_dump", "-w", "-U", "postgres", "-d", "moovie", "-Fc", "-Z", "3",
                        "--lock-wait-timeout=30000"], stdout=archive, check=True)
    with path.open("rb") as archive:
        subprocess.run(["docker", "exec", "-i", "postgres-clean", "pg_restore", "--file=/dev/null"], stdin=archive, check=True)
    print("数据库备份已保存，归档可读：", path, flush=True)


def source_tree(revision, dest):
    archive = dest.parent / "source.tar"
    subprocess.run(["git", "archive", "-o", str(archive), revision], cwd=ROOT, check=True)
    with tarfile.open(archive) as tar:
        tar.extractall(dest, filter="data")
    patch = HERE / "moovie.patch"
    apply = ["git", "apply", "--whitespace=nowarn"]
    if subprocess.run([*apply, "--check", str(patch)], cwd=dest, stderr=subprocess.DEVNULL).returncode == 0:
        subprocess.run([*apply, str(patch)], cwd=dest, check=True)
    else:
        subprocess.run([*apply, "-R", "--check", str(patch)], cwd=dest, check=True)


def build(revision, temp):
    source = temp / "src"
    source_tree(revision, source)
    # 只从构建镜像提取生产所需文件。构建容器不启动，也不挂载生产配置。
    subprocess.run(["docker", "build", "--iidfile", str(temp / "iid"), str(source)], check=True)
    container = output("docker", "create", (temp / "iid").read_text().strip())
    image = temp / "image"
    for folder in ["data", "tmp"]:
        (image / folder).mkdir(parents=True)
    try:
        for name, target in [("/app/web", "app"), ("/app/worker", "worker"),
                             ("/etc/ssl/certs/ca-certificates.crt", "etc/ssl/certs/ca-certificates.crt"),
                             ("/usr/share/zoneinfo/Asia/Shanghai", "usr/share/zoneinfo/Asia/Shanghai")]:
            dest = image / target
            dest.parent.mkdir(parents=True, exist_ok=True)
            subprocess.run(["docker", "cp", "-L", container + ":" + name, str(dest)], check=True)
    finally:
        subprocess.run(["docker", "rm", container], check=True)
    archive = temp / "image.tar"
    with tarfile.open(archive, "w") as tar:
        for path in sorted(image.rglob("*")):
            info = tar.gettarinfo(str(path), arcname=str(path.relative_to(image)))
            info.uid = info.gid = 0
            info.mode = 0o755 if path.is_dir() or path.name in ("app", "worker") else 0o644
            if path.is_file():
                with path.open("rb") as data:
                    tar.addfile(info, data)
            else:
                tar.addfile(info)
    return output("docker", "import", "--change", "USER 65534:65534", "--change", "WORKDIR /",
                  "--change", 'ENTRYPOINT ["/app"]', "--change", "ENV TZ=Asia/Shanghai",
                  str(archive), "recovery-moovie:" + revision[:12])


def main():
    os.umask(0o077)
    if os.geteuid() != 0:
        raise SystemExit("恢复环境需要在服务器以 root 执行。")
    if output("git", "branch", "--show-current") != "main" or output("git", "status", "--porcelain"):
        raise SystemExit("请使用干净的 main 工作树。")
    revision = output("git", "rev-parse", "HEAD")
    print("Moovie", revision[:12], flush=True)
    switch = [sys.executable, "-I", "-B", str(HERE / "switch.py")]
    subprocess.run([*switch, "--check"], check=True)
    versions = migration_versions(revision)
    check_migrations(versions)
    if sys.argv[1:] == ["--check"]:
        with tempfile.TemporaryDirectory(dir="/root") as folder:
            source_tree(revision, Path(folder) / "src")
        print("源码与安全补丁检查通过")
        return
    if sys.argv[1:]:
        raise SystemExit("用法：./build.sh [--check]")
    with tempfile.TemporaryDirectory(dir="/root") as folder:
        image = build(revision, Path(folder))
        if input("确认备份并更新 Web 和 Worker？输入 yes 继续：").strip() != "yes":
            raise SystemExit("已取消发布。")
        backup()
        subprocess.run([*switch, image], check=True)
    check_migrations(versions, deployed=True)
    with urllib.request.urlopen("https://mooviebox.c2v2.com/healthz", timeout=15) as response:
        print("公网健康检查：", response.status)


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""在已连接的 TV 首页做方向键压力测试。只发送方向键，检测到离开首页就停止。"""
import argparse
import csv
import math
from pathlib import Path
import re
import subprocess
import time

PACKAGE = "com.moovie.tv"


def adb(*args):
    return subprocess.check_output(["adb", *args], text=True, timeout=15).replace("\r", "")


def measure(minutes, output):
    if not 0 < minutes <= 240:
        raise SystemExit("时长需要大于 0 且不超过 240 分钟")
    if adb("get-state").strip() != "device":
        raise SystemExit("没有授权的 Android 设备")
    sdk = adb("shell", "getprop", "ro.build.version.sdk").strip()
    print(f"Android API {sdk}，按 Ctrl-C 停止")
    start = time.monotonic()
    keys = [22] * 6 + [20] + [21] * 6 + [20] + [22] * 4 + [19] + [21] * 4 + [19]
    next_sample = next_focus = 0
    count = 0
    with output.open("x", encoding="utf-8") as file:
        writer = csv.writer(file)
        writer.writerow(["seconds", "direction_keys", "pss_kb"])
        while time.monotonic() - start < minutes * 60:
            key_start = time.monotonic()
            elapsed = key_start - start
            # 设备上过滤窗口信息，检查频率独立于按键频率。采集内存前后都要确认焦点。
            if elapsed >= next_focus or elapsed >= next_sample:
                focus = adb("shell", "dumpsys window windows | grep mCurrentFocus || true")
                if not re.search(r"mCurrentFocus=.*com\.moovie\.tv/(?:com\.moovie\.tv)?\.ui\.HomeActivity\b", focus):
                    raise SystemExit("焦点不在 Moovie 首页，已停止")
                next_focus = elapsed + 0.6
            if elapsed >= next_sample:
                info = adb("shell", "dumpsys", "meminfo", PACKAGE)
                pss = re.search(r"^\s*TOTAL(?: PSS:)?\s+(\d+)", info, re.M)
                if not pss:
                    raise SystemExit("设备未返回 TOTAL PSS")
                writer.writerow([round(elapsed, 2), count, int(pss.group(1))])
                file.flush()
                next_sample = elapsed + 10
                next_focus = 0
                continue
            adb("shell", "input", "keyevent", str(keys[count % len(keys)]))
            count += 1
            time.sleep(max(0, key_start + 0.12 - time.monotonic()))
    print(f"完成 {count} 次方向键操作，结果保存在 {output}")


def report(path):
    events = {}
    memory = []
    with path.open(encoding="utf-8") as file:
        for row in csv.DictReader(line for line in file if not line.startswith("#")):
            if row.get("pss_kb"):
                memory.append(float(row["pss_kb"]) / 1024)
            elif row.get("pss_mb"):
                memory.append(float(row["pss_mb"]))
            event = row.get("event", "")
            if event.endswith("_ms") and row.get("value"):
                events.setdefault(event, []).append(float(row["value"].split()[0]))
    if memory:
        print(f"PSS 初始 {memory[0]:.1f} MB，峰值 {max(memory):.1f} MB，结束 {memory[-1]:.1f} MB")
    for event, values in sorted(events.items()):
        values.sort()
        median, p95 = (values[math.ceil(q * len(values)) - 1] for q in (.5, .95))
        print(f"{event}  n={len(values)}  p50={median:g}  p95={p95:g}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--minutes", type=float, default=30)
    parser.add_argument("--output", type=Path, default=Path("soak.csv"))
    parser.add_argument("--report", type=Path, help="仅汇总已有压力测试或开发版 CSV，不连接设备")
    options = parser.parse_args()
    if options.report:
        report(options.report)
    else:
        measure(options.minutes, options.output)
        report(options.output)

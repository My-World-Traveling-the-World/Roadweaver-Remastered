"""在 Windows 上交替启动新旧版离线回放，读取各自进程的工作集峰值及 G1 堆观测值。"""

import argparse
import ctypes
import json
import os
from pathlib import Path
import re
from statistics import median
import subprocess
from urllib.parse import unquote


class ProcessMemory(ctypes.Structure):
    """Windows PROCESS_MEMORY_COUNTERS，进程退出后通过保留的句柄读取高水位。"""

    _fields_ = [
        ("cb", ctypes.c_uint32), ("page_fault_count", ctypes.c_uint32),
        ("peak_working_set", ctypes.c_size_t), ("working_set", ctypes.c_size_t),
        ("peak_paged_pool", ctypes.c_size_t), ("paged_pool", ctypes.c_size_t),
        ("peak_nonpaged_pool", ctypes.c_size_t), ("nonpaged_pool", ctypes.c_size_t),
        ("pagefile", ctypes.c_size_t), ("peak_pagefile", ctypes.c_size_t),
    ]


TERRAINS = {
    "west": "saved-west", "east": "saved-east-recovery-region",
    "lake": "lake-29", "snow": "snow", "extreme": "saved-terrain-wide",
}
ENTRY = {"legacy": "LegacyProfileReplay", "next": "SavedRouteProfileReplay"}
PAIR_KEYS = ("inputSha256", "terrainSha256", "requestedStart", "requestedEnd",
             "replayWidth", "gradeCap", "buildRange")


def replay(java, version, terrain, reference, output):
    cp = Path(f"build/profile-{version}.cp").read_text(encoding="utf-8").strip()
    first = reference[0]
    paths = [item["input"].removeprefix("..\\") for item in reference]
    gc_log = output / "gc.log"
    output.mkdir(parents=True, exist_ok=False)
    command = [
        java, "-Xms256m", "-Xmx2g", "-XX:+UseG1GC", "-Dfile.encoding=UTF-8",
        f"-Xlog:gc+heap=debug,gc+heap+exit=info:file={gc_log.as_posix()}:none:filecount=0",
        "-cp", cp, "net.shiroha233.roadweaver.tuning." + ENTRY[version],
        f"build/j8-{TERRAINS[terrain]}.csv", output, "--strict-endpoints",
        first["requestedStart"].replace(" ", ""), first["requestedEnd"].replace(" ", ""),
        "--width", str(first["replayWidth"]), *paths,
    ]
    counters = ProcessMemory()
    counters.cb = ctypes.sizeof(counters)
    with (output / "replay.log").open("wb") as log:
        with subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT) as process:
            if process.wait():
                raise RuntimeError(f"回放失败，见 {log.name}")
            # 句柄由 Popen 持有，避免退出后按 PID 查到另一个进程。
            handle = ctypes.c_void_p(int(process._handle))
            if not ctypes.windll.psapi.GetProcessMemoryInfo(handle, ctypes.byref(counters), counters.cb):
                raise ctypes.WinError()

    reports = json.loads((output / "summary.json").read_text(encoding="utf-8"))
    repo = "roadweaver" if version == "legacy" else "roadweaver-next"
    for expected, actual in zip(reference, reports, strict=True):
        if any(actual[key] != expected[key] for key in PAIR_KEYS):
            raise ValueError(f"输入不匹配 {output} {actual['input']}")
        if f"/{repo}/common/build/classes/java/main/" not in unquote(actual["postprocessSource"]):
            raise ValueError(f"生产类来源异常 {actual['postprocessSource']}")
        if version == "next" and actual["result"] != expected["result"]:
            raise ValueError(f"候选结果改变 {output} {actual['input']}")
    readings = re.findall(r"garbage-first heap\s+total \d+K, used (\d+)K", gc_log.read_text())
    if not readings or not counters.peak_working_set:
        raise ValueError(f"缺少内存观测值 {output}")
    return {"workingSetPeakBytes": counters.peak_working_set, "heapObservedBytes": max(map(int, readings)) * 1024,
            "heapObservations": len(readings), "results": [item["result"] for item in reports]}


def summarize(root, terrains, repeats):
    """每个地形和路宽独立配对，保留各轮范围和中位数，防止缺轮次时仍然输出完整结论。"""
    measurements = (root / "measurements.jsonl").read_text(encoding="utf-8").splitlines()
    groups = {}
    for line in measurements:
        row = json.loads(line)
        key = row["terrain"], row["width"], row["version"]
        groups.setdefault(key, []).append(row)
    print("地形 路宽 版本 工作集峰值MiB(中位 最小 最大) 堆观测MiB(中位 最小 最大)")
    for terrain in terrains:
        for width in (3, 5):
            for version in ENTRY:
                rows = groups.get((terrain, width, version), [])
                if sorted(row["repeat"] for row in rows) != list(range(repeats)):
                    raise ValueError(f"轮次缺失或重复 {terrain} {width} {version}")
                if any(row["results"] != rows[0]["results"] for row in rows):
                    raise ValueError(f"候选结果不稳定 {terrain} {width} {version}")
                stats = []
                for field in ("workingSetPeakBytes", "heapObservedBytes"):
                    values = [row[field] / (1024 * 1024) for row in rows]
                    stats.extend(f"{fn(values):.1f}" for fn in (median, min, max))
                print(terrain, width, version, *stats)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", default="profile-memory")
    parser.add_argument("--reference", default="j8-final071")
    parser.add_argument("--repeat", type=int, default=3)
    parser.add_argument("--terrains", nargs="+", choices=TERRAINS, default=list(TERRAINS))
    parser.add_argument("--summarize", action="store_true", help="仅复算已完成的测量")
    args = parser.parse_args()
    if args.repeat < 1 or len(set(args.terrains)) != len(args.terrains):
        parser.error("重复次数需为正数，每个地形仅指定一次")
    root = Path("build") / args.output
    if args.summarize:
        summarize(root, args.terrains, args.repeat)
        return
    java = Path(os.environ["JAVA_HOME"]) / "bin/java.exe"
    root.mkdir(parents=True, exist_ok=False)
    with (root / "measurements.jsonl").open("w", encoding="utf-8") as sink:
        for repeat in range(args.repeat):
            for terrain in args.terrains:
                for width in (3, 5):
                    fixture = Path(f"build/{args.reference}-{terrain}-{width}/summary.json")
                    reference = json.loads(fixture.read_text(encoding="utf-8"))
                    if len(reference) != 5 or any(row["replayWidth"] != width for row in reference):
                        raise ValueError(f"回放输入数量或路宽异常 {fixture}")
                    for version in (list(ENTRY) if repeat % 2 == 0 else list(reversed(ENTRY))):
                        folder = root / f"{terrain}-{width}-{repeat}-{version}"
                        result = replay(java, version, terrain, reference, folder)
                        row = dict(terrain=terrain, width=width, repeat=repeat, version=version, **result)
                        print(json.dumps(row), file=sink, flush=True)
                        print(folder, result["workingSetPeakBytes"], result["heapObservedBytes"], flush=True)
    summarize(root, args.terrains, args.repeat)


if __name__ == "__main__":
    main()

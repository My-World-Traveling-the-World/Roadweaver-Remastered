"""按文件统计开局道路累计耗时、生成批次和回填尾延迟。每个文件对应一次场景运行。"""
import argparse
from collections import Counter, defaultdict
import json
from pathlib import Path
import re


# 分开单位相同、语义不同的时长；失败样本不与成功施工混在一个分位数里。
FIELDS = {
    "INITIAL-WARMUP": ("milestone", ("elapsedUs",)),
    "INITIAL-BATCH": ("background", ("prepareUs", "originalUs", "repairUs", "persistUs")),
    "CHUNK-REPLAY-TIMING": ("outcome", ("replayUs",)),
    "CHUNK-PHASE-TIMING": ("outcome", ("planReadUs", "prepareUs", "paintUs", "repairUs", "decorateUs",
                                      "ledgerUs", "finishUs", "releaseUs", "totalUs")),
    "BACKFILL-PASS-TIMING": ("flushRequested", ("selectionUs", "checkAndReplayUs", "settlementUs", "totalUs")),
    "DEFERRED-CHUNK-TIMING": (None, ("selectUs",)),
    "CONSTRUCTION-LEDGER-TIMING": ("written", ("gatherUs", "sortUs", "serializeUs", "writeUs")),
}
OUTCOMES = {
    "INITIAL-WARMUP": {"planned", "spawn_ready", "network_saved", "aborted"},
    "CHUNK-REPLAY-TIMING": {"PLACED", "EMPTY_PLAN", "NO_PLACEMENT", "DEFERRED", "exception"},
    "CHUNK-PHASE-TIMING": {"returned", "exception"},
}
# 选块时已结案的数量也计入同轮 drain 的 settled。两种来源各自合计，避免重复计算。
COUNTS = {
    "INITIAL-BATCH": ("routes",),
    "BACKFILL-PASS-TIMING": ("candidates", "loaded", "processed"),
    "DEFERRED-CHUNK-TIMING": ("buildable", "settled"),
    "DEFERRED-DRAIN": ("sample", "placed", "settled"),
}
MARKER = re.compile(r"(?:\[(" + "|".join(FIELDS) + r")\]|RoadWeaver deferred initial construction drain:)\s*(.*)")


def parse_sample(marker, fields):
    group, metrics = FIELDS.get(marker, (None, ()))
    label = fields[group] if group else "all"
    if group in {"flushRequested", "written", "background"} and label not in {"true", "false"}:
        raise ValueError(label)
    if marker in OUTCOMES and label not in OUTCOMES[marker]:
        raise ValueError(label)
    durations = {key: int(fields[key]) for key in metrics}
    # 旧日志缺少暂停标记和等待时长时沿用原分组，缺失值不补成零。
    if marker == "CHUNK-REPLAY-TIMING" and "paused" in fields:
        paused = fields["paused"]
        if paused not in {"true", "false"}:
            raise ValueError(paused)
        if label == "DEFERRED":
            label += f"/paused={paused}"
    if marker == "CHUNK-PHASE-TIMING" and "waitUs" in fields:
        durations["waitUs"] = int(fields["waitUs"])
        durations["elapsedUs"] = durations["totalUs"] + durations["waitUs"]
    counts = {key: int(fields[key]) for key in COUNTS.get(marker, ())
              if key in fields or marker in {"DEFERRED-DRAIN", "INITIAL-BATCH"}}
    if any(value < 0 for value in (*durations.values(), *counts.values())):
        raise ValueError(fields)
    return label, durations, counts


def summarize(lines):
    samples = defaultdict(list)
    totals = Counter()
    malformed = 0
    for line in lines:
        match = MARKER.search(line)
        if not match:
            continue
        marker, body = match.groups(default="DEFERRED-DRAIN")
        fields = dict(re.findall(r"\b(\w+)=(\S*)", body))
        try:
            label, durations, counts = parse_sample(marker, fields)
        except (KeyError, ValueError):
            # 一行记录要么完整计入，要么标错；避免截断日志只污染部分指标。
            malformed += 1
            continue
        for metric, value in durations.items():
            samples[f"{marker}/{label}/{metric}"].append(value)
        for key, value in counts.items():
            totals[f"{marker}/{key}"] += value

    result = {}
    for key, values in sorted(samples.items()):
        values.sort()
        count = len(values)
        result[key] = {"count": count, "max": values[-1],
                       **{f"p{p}": values[(count * p + 99) // 100 - 1] for p in (50, 95, 99)}}
    return {"malformed": malformed, "metricsInMicroseconds": result, "totals": dict(totals)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("logs", type=Path, nargs="+")
    parser.add_argument("--encoding", default="utf-8", help="日志编码，例如 gbk")
    args = parser.parse_args()
    runs = {}
    for path in args.logs:
        with path.open(encoding=args.encoding, errors="replace") as lines:
            runs[str(path)] = summarize(lines)
    print(json.dumps(runs, indent=2, ensure_ascii=True))
    return 1 if any(not run["metricsInMicroseconds"] or run["malformed"] for run in runs.values()) else 0


if __name__ == "__main__":
    raise SystemExit(main())

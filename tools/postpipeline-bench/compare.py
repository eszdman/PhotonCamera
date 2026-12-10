#!/usr/bin/env python3
"""Summarize PostTextureBenchmark logcat captures (warm-up sample -1 excluded)."""
import argparse
import json
import re
import statistics
from pathlib import Path


def samples(path):
    result = {}
    allocation = {}
    counters = {}
    for line in Path(path).read_text().splitlines():
        if "TexturePool" in line and "allocationTiming " in line:
            allocation = {key: float(value) for key, value in re.findall(r"(\w+)=([0-9.]+)", line)}
        elif "TexturePool" in line and "mode=" in line:
            counters = dict(re.findall(r"(\w+)=([^ ]+)", line))
        match = re.search(r"PostTextureBenchmark.*sample=(\d+) (.*)", line)
        if not match:
            continue
        row = result.setdefault(int(match[1]), {})
        text = match[2]
        if text.startswith("elapsedMs="):
            row.update(dict(re.findall(r"(\w+)=([^ ]+)", text)))
            if allocation:
                row["allocationTiming"] = allocation.copy()
            if counters:
                row["allocationCounters"] = counters.copy()
        elif text.startswith("wall=") or text.startswith("gpu="):
            kind, stages = text.split("=", 1)
            values = {key: float(value) for key, value in re.findall(r"(\w+)=([0-9.]+)", stages)}
            # Wall PostPipeline includes teardown, but excludes RAW decoding/assets and context creation.
            row[kind + "Ms"] = sum(value for key, value in values.items()
                                        if key not in {"metadataAndAssets", "createContext"})
            row[kind + "Stages"] = values
    rows = list(result.values())
    if not rows or any(not {"elapsedMs", "wallMs", "gpuMs", "sha256"} <= row.keys() for row in rows):
        raise ValueError(f"Missing/incomplete measured samples in {path}")
    return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("logs", nargs="+", help="MODE=logcat-file; first mode is baseline")
    args = parser.parse_args()
    report = {}
    hashes = set()
    for entry in args.logs:
        mode, path = entry.split("=", 1)
        rows = samples(path)
        hashes.update(row["sha256"] for row in rows)
        report[mode] = {"runs": len(rows), "samples": rows}
        for field in ("elapsedMs", "wallMs", "gpuMs"):
            values = [float(row[field]) for row in rows]
            report[mode][field] = {"median": statistics.median(values), "min": min(values), "max": max(values)}
        if all("allocationTiming" in row for row in rows):
            report[mode]["allocationTimingMedians"] = {
                key: statistics.median(row["allocationTiming"][key] for row in rows)
                for key in rows[0]["allocationTiming"]
            }
    baseline = next(iter(report.values()))
    for mode in report.values():
        mode["postWallReductionPercent"] = 100 * (1 - mode["wallMs"]["median"] / baseline["wallMs"]["median"])
    print(json.dumps({"pixelIdentical": len(hashes) == 1, "modes": report}, indent=2))


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Analyze a StylusLogger session.jsonl and compare unplugged vs external power.

Only the Python standard library is required.
"""
from __future__ import annotations

import argparse
import bisect
import csv
import json
import math
import statistics
import sys
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path
from typing import Any, Optional


def pct(values: list[float], q: float) -> float:
    if not values:
        return float("nan")
    ordered = sorted(values)
    if len(ordered) == 1:
        return ordered[0]
    pos = (len(ordered) - 1) * q
    lo = int(math.floor(pos))
    hi = int(math.ceil(pos))
    if lo == hi:
        return ordered[lo]
    return ordered[lo] + (ordered[hi] - ordered[lo]) * (pos - lo)


def fmt(value: Any, digits: int = 2) -> str:
    if value is None:
        return "—"
    if isinstance(value, float):
        if math.isnan(value):
            return "—"
        return f"{value:.{digits}f}"
    return str(value)


def local_time(ms: float) -> str:
    return datetime.fromtimestamp(ms / 1000.0).strftime("%H:%M:%S.%f")[:-3]


@dataclass
class Stroke:
    pointer_id: int
    samples: list[dict[str, Any]] = field(default_factory=list)
    state: str = "unknown"
    path_px: float = 0.0
    displacement_px: float = 0.0
    duration_ms: float = 0.0
    gap_before_ms: Optional[float] = None

    @property
    def start(self) -> dict[str, Any]:
        return self.samples[0]

    @property
    def end(self) -> dict[str, Any]:
        return self.samples[-1]

    @property
    def pressures(self) -> list[float]:
        return [float(s.get("p") or 0.0) for s in self.samples]

    @property
    def max_pressure(self) -> float:
        return max(self.pressures)

    @property
    def mean_pressure(self) -> float:
        return statistics.fmean(self.pressures)

    @property
    def zero_pressure_moves(self) -> int:
        # The transmitter's minimum nonzero raw value is 1/16384 ≈ 6.1e-5.
        # Treat that noise floor as near-zero as well as a literal zero.
        return sum(1 for s in self.samples if s.get("action") == "MOVE"
                   and float(s.get("p") or 0.0) <= 0.0002)

    @property
    def mean_age_ms(self) -> float:
        # Version 1.0 accidentally recorded elapsedRealtime - uptimeMillis.
        # Ignore those invalid values instead of showing a deep-sleep offset.
        ages = [float(s.get("age") or 0) for s in self.samples if 0 <= float(s.get("age") or 0) <= 10000]
        return statistics.fmean(ages) if ages else float("nan")

    @property
    def distances(self) -> str:
        vals = sorted({fmt(float(s["dist"]), 2) if s.get("dist") is not None else "null" for s in self.samples})
        return ",".join(vals)


def load_jsonl(path: Path) -> tuple[list[dict[str, Any]], int]:
    records: list[dict[str, Any]] = []
    bad = 0
    with path.open("r", encoding="utf-8-sig", errors="replace", newline="") as handle:
        for line in handle:
            line = line.strip()
            if not line:
                continue
            try:
                obj = json.loads(line)
                if isinstance(obj, dict):
                    records.append(obj)
                else:
                    bad += 1
            except Exception:
                bad += 1
    return records, bad


def state_for(power: list[dict[str, Any]], mono_values: list[float], mono: float) -> str:
    if not power:
        return "unknown"
    index = bisect.bisect_right(mono_values, mono) - 1
    if index < 0:
        index = 0
    return "external" if bool(power[index].get("plugged")) else "battery"


def state_label(state: str) -> str:
    return {
        "external": "外接电源",
        "battery": "电池供电",
        "unknown": "未知",
    }.get(state, state)


def build_strokes(stylus: list[dict[str, Any]], power: list[dict[str, Any]]) -> list[Stroke]:
    mono_values = [float(p.get("mono") or 0) for p in power]
    strokes: list[Stroke] = []
    active: dict[int, Stroke] = {}
    previous_end: Optional[float] = None

    for sample in stylus:
        action = str(sample.get("action", "")).upper()
        pid = int(sample.get("pid", sample.get("ptr", 0)) or 0)
        if action in ("DOWN", "POINTER_DOWN"):
            if pid in active:
                strokes.append(active.pop(pid))
            stroke = Stroke(pointer_id=pid, samples=[sample])
            if previous_end is not None:
                stroke.gap_before_ms = max(0.0, float(sample.get("rx") or 0) - previous_end)
            active[pid] = stroke
        elif action == "MOVE":
            if pid in active:
                active[pid].samples.append(sample)
        elif action in ("UP", "POINTER_UP"):
            if pid in active:
                stroke = active.pop(pid)
                stroke.samples.append(sample)
                strokes.append(stroke)
                previous_end = float(sample.get("rx") or 0)
        elif action == "CANCEL":
            if pid in active:
                stroke = active.pop(pid)
                stroke.samples.append(sample)
                strokes.append(stroke)
                previous_end = float(sample.get("rx") or 0)

    # A missing UP can happen at session stop; retain the partial stroke and tag it.
    for stroke in active.values():
        stroke.samples.append(dict(stroke.samples[-1], action="UP", incomplete=True))
        strokes.append(stroke)
    strokes.sort(key=lambda s: float(s.start.get("rx") or 0))

    for stroke in strokes:
        s = stroke.samples
        path = 0.0
        for a, b in zip(s, s[1:]):
            path += math.hypot(float(b.get("x") or 0) - float(a.get("x") or 0),
                               float(b.get("y") or 0) - float(a.get("y") or 0))
        stroke.path_px = path
        stroke.displacement_px = math.hypot(
            float(s[-1].get("x") or 0) - float(s[0].get("x") or 0),
            float(s[-1].get("y") or 0) - float(s[0].get("y") or 0),
        )
        stroke.duration_ms = max(0.0, float(s[-1].get("rx") or 0) - float(s[0].get("rx") or 0))
        # Majority vote makes a stroke that spans a plug event visible in the report.
        votes = {"external": 0, "battery": 0, "unknown": 0}
        for sample in s:
            votes[state_for(power, mono_values, float(sample.get("rx") or 0))] += 1
        stroke.state = max(votes, key=votes.get)
    return strokes


def power_segments(power: list[dict[str, Any]], stop_mono: Optional[float]) -> list[dict[str, Any]]:
    if not power:
        return []
    segments: list[dict[str, Any]] = []
    for sample in power:
        mono = float(sample.get("mono") or 0)
        state = "external" if bool(sample.get("plugged")) else "battery"
        if not segments or segments[-1]["state"] != state:
            segments.append({
                "state": state, "start_mono": mono, "start_wall": float(sample.get("wall") or 0),
                "end_mono": mono, "end_wall": float(sample.get("wall") or 0),
                "first": sample, "last": sample,
            })
        else:
            segments[-1]["end_mono"] = mono
            segments[-1]["end_wall"] = float(sample.get("wall") or 0)
            segments[-1]["last"] = sample
    if stop_mono is not None:
        old_end = segments[-1]["end_mono"]
        new_end = max(old_end, stop_mono)
        segments[-1]["end_wall"] = float(segments[-1]["end_wall"]) + max(0.0, new_end - old_end)
        segments[-1]["end_mono"] = new_end
    for segment in segments:
        segment["duration_ms"] = max(0.0, segment["end_mono"] - segment["start_mono"])
    return segments


def summarize(strokes: list[Stroke], all_stylus: list[dict[str, Any]], state: str) -> dict[str, Any]:
    selected = [s for s in strokes if s.state == state]
    samples = [s for s in all_stylus if s.get("state") == state]
    lengths = [s.path_px for s in selected]
    durations = [s.duration_ms for s in selected]
    speeds = [s.path_px / s.duration_ms for s in selected if s.duration_ms > 0]
    maxp = [s.max_pressure for s in selected]
    meanp = [s.mean_pressure for s in selected]
    zero_move_samples = [s for s in samples if s.get("action") == "MOVE" and float(s.get("p") or 0.0) <= 0.0002]
    all_move_samples = [s for s in samples if s.get("action") == "MOVE"]
    zero_move_path = 0.0
    for i in range(1, len(samples)):
        a, b = samples[i - 1], samples[i]
        if (a.get("action") == "MOVE" and float(a.get("p") or 0.0) <= 0.0002
                and b.get("action") == "MOVE" and a.get("pid") == b.get("pid")):
            zero_move_path += math.hypot(float(b.get("x") or 0) - float(a.get("x") or 0),
                                         float(b.get("y") or 0) - float(a.get("y") or 0))
    total_path = sum(lengths)
    speeds_all = [s.path_px / s.duration_ms for s in selected if s.duration_ms > 0]
    return {
        "state": state,
        "strokes": len(selected),
        "samples": len(samples),
        "moves": len(all_move_samples),
        "hover": sum(1 for s in samples if str(s.get("action", "")).startswith("HOVER")),
        "zero_p_move": len(zero_move_samples),
        "zero_p_move_ratio": len(zero_move_samples) / len(all_move_samples) if all_move_samples else float("nan"),
        "zero_p_path": zero_move_path,
        "zero_p_path_ratio": zero_move_path / total_path if total_path else float("nan"),
        "path_total": total_path,
        "path_median": statistics.median(lengths) if lengths else float("nan"),
        "path_p95": pct(lengths, 0.95),
        "path_max": max(lengths) if lengths else float("nan"),
        "dur_median": statistics.median(durations) if durations else float("nan"),
        "dur_p95": pct(durations, 0.95),
        "dur_max": max(durations) if durations else float("nan"),
        "speed_median": statistics.median(speeds_all) if speeds_all else float("nan"),
        "maxp_median": statistics.median(maxp) if maxp else float("nan"),
        "meanp_median": statistics.median(meanp) if meanp else float("nan"),
        "age_median": statistics.median([s.mean_age_ms for s in selected]) if selected else float("nan"),
        "dist_values": ",".join(sorted({fmt(s.get("dist")) for s in samples})),
    }


def main() -> int:
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("session", help="session.jsonl 路径")
    parser.add_argument("--out-prefix", help="报告输出前缀，默认与 session 文件同目录同名")
    args = parser.parse_args()

    path = Path(args.session).resolve()
    if not path.is_file():
        print(f"找不到文件: {path}", file=sys.stderr)
        return 2
    records, bad_lines = load_jsonl(path)
    start = next((r for r in records if r.get("type") == "session_start"), {})
    stop = next((r for r in reversed(records) if r.get("type") == "session_stop"), {})
    power = sorted([r for r in records if r.get("type") == "power"], key=lambda r: float(r.get("mono") or 0))
    stylus = [r for r in records if r.get("type") == "st"]
    mono_values = [float(p.get("mono") or 0) for p in power]
    for sample in stylus:
        sample["state"] = state_for(power, mono_values, float(sample.get("rx") or 0))
    strokes = build_strokes(stylus, power)
    stop_mono = float(stop["mono"]) if stop.get("mono") is not None else None
    segments = power_segments(power, stop_mono)
    markers = [r for r in records if r.get("type") == "marker"]
    raw_status = [r for r in records if r.get("type") == "raw_status"]
    prefix = Path(args.out_prefix).resolve() if args.out_prefix else path.with_suffix("")
    report_path = prefix.with_name(prefix.name + ".report.md")
    csv_path = prefix.with_name(prefix.name + ".strokes.csv")

    lines: list[str] = []
    lines.append("# 手写笔充电对照记录报告")
    lines.append("")
    lines.append(f"- 会话：`{start.get('id', '未知')}`")
    lines.append(f"- 设备标识：{start.get('manufacturer', '')} {start.get('model', '')}；Android {start.get('release', '')} (SDK {start.get('sdk', '')})")
    lines.append(f"- 系统版本：`{start.get('displayId', '')}`")
    lines.append(f"- 记录时长：{fmt((stop.get('durationMs') or 0) / 1000.0, 1)} 秒；有效 JSONL 行 {len(records)}；损坏行 {bad_lines}")
    lines.append(f"- 手写笔帧：{len(stylus)}；切分笔画：{len(strokes)}；电源采样：{len(power)}")
    if raw_status:
        last_raw = raw_status[-1]
        lines.append(f"- 内核原始 getevent：{last_raw.get('status', '未知')}；节点 `{last_raw.get('node', '')}`；行数 {last_raw.get('lines', last_raw.get('lines', 0))}")
    else:
        lines.append("- 内核原始 getevent：未记录到状态（可能未授予 root，或会话在初始化前结束）")
    lines.append("")
    lines.append("## 供电时间线")
    lines.append("")
    lines.append("| # | 状态 | 开始 | 结束 | 时长(s) | 起始电量 | 结束电量 | 起始电流原始值 | 结束电流原始值 |")
    lines.append("|---:|---|---|---|---:|---:|---:|---:|---:|")
    for i, seg in enumerate(segments, 1):
        lines.append("| {} | {} | {} | {} | {:.2f} | {}% | {}% | {} | {} |".format(
            i, state_label(seg["state"]), local_time(seg["start_wall"]),
            local_time(seg["end_wall"]), seg["duration_ms"] / 1000.0,
            seg["first"].get("level", "?"), seg["last"].get("level", "?"),
            seg["first"].get("currentNow", "?"), seg["last"].get("currentNow", "?"),
        ))
    lines.append("")
    lines.append("> 电流字段为 Android `BATTERY_PROPERTY_CURRENT_NOW` 的原始整数，通常为 µA；符号和量纲因厂商实现可能不同，只用于同机相对比较。")
    lines.append("")
    if markers:
        lines.append("## 手动标记")
        lines.append("")
        lines.append("| 时间 | 供电 | 标记 |")
        lines.append("|---|---|---|")
        marker_names = {"symptom_observed": "观察到异常（拉丝 / 隔空出墨等）", "clear_canvas": "清空画布"}
        for marker in markers:
            mono = float(marker.get("mono") or 0)
            name = str(marker.get("name", ""))
            lines.append("| {} | {} | {} |".format(
                local_time(float(marker.get("wall") or 0)),
                state_label(state_for(power, mono_values, mono)), marker_names.get(name, name)))
        lines.append("")
    lines.append("## 供电状态对比")
    lines.append("")
    header = ["指标", "电池供电", "外接电源", "外接/电池"]
    lines.append("| " + " | ".join(header) + " |")
    lines.append("|---|---:|---:|---:|")
    summary = {s: summarize(strokes, stylus, s) for s in ("battery", "external")}
    b, e = summary["battery"], summary["external"]

    def ratio(key: str) -> str:
        if b[key] in (None, 0) or (isinstance(b[key], float) and math.isnan(b[key])):
            return "—"
        if isinstance(e[key], float) and math.isnan(e[key]):
            return "—"
        return fmt(e[key] / b[key], 2)

    rows = [
        ("笔画/落笔段数", "strokes", 0), ("触控笔采样帧", "samples", 0), ("MOVE 采样", "moves", 0),
        ("HOVER 采样", "hover", 0), ("近零压力 MOVE 次数(≤0.0002)", "zero_p_move", 0),
        ("近零压力 MOVE 占比", "zero_p_move_ratio", 4), ("近零压力 MOVE 累计路径(px)", "zero_p_path", 2),
        ("近零压力路径/总路径", "zero_p_path_ratio", 4), ("总路径(px)", "path_total", 1),
        ("单笔路径中位数(px)", "path_median", 1), ("单笔路径P95(px)", "path_p95", 1), ("单笔路径最大(px)", "path_max", 1),
        ("单笔时长中位数(ms)", "dur_median", 1), ("单笔时长P95(ms)", "dur_p95", 1), ("单笔时长最大(ms)", "dur_max", 1),
        ("速度中位数(px/ms)", "speed_median", 3), ("单笔最大压力中位数", "maxp_median", 4),
        ("单笔平均压力中位数", "meanp_median", 4), ("事件年龄中位数(ms)", "age_median", 3),
    ]
    for label, key, digits in rows:
        lines.append(f"| {label} | {fmt(b[key], digits)} | {fmt(e[key], digits)} | {ratio(key)} |")
    lines.append(f"| 出现过的 dist 值 | {b['dist_values'] or '—'} | {e['dist_values'] or '—'} | — |")
    lines.append("")
    lines.append("## 解读提示")
    lines.append("")
    lines.append("- **近零压力 MOVE** 指系统已经把笔当作接触中并送来 MOVE，但压力轴值低到噪声底：原始压力为 0，或最低非零值 1/16384≈0.000061。后一种情况在 App 层看似“有压力”，但原始 `ABS_PRESSURE=1` 仍会被驱动当作接触；要以原始 `getevent` 为准。")
    lines.append("- 最长笔画、时长和速度只能提示异常尾迹；不同字本身长度不同，所以描述统计不能单独证明某个尾迹是幽灵笔画。")
    lines.append("- 请优先比较供电切换前后 **相同字形、相近大小** 的笔画，并看报告中近零压力占比、P95/最大时长和最长异常笔迹。")
    lines.append("")
    lines.append("## 值得回看的笔画")
    lines.append("")
    sorted_strokes = sorted(strokes, key=lambda s: s.path_px, reverse=True)[:20]
    lines.append("| 开始时间 | 供电 | 时长ms | 路径px | 直线位移px | 最大压力 | 平均压力 | 近零压力MOVE数 | 采样数 | dist值 |")
    lines.append("|---|---|---:|---:|---:|---:|---:|---:|---:|---|")
    for stroke in sorted_strokes:
        lines.append("| {} | {} | {:.1f} | {:.1f} | {:.1f} | {:.4f} | {:.4f} | {} | {} | {} |".format(
            local_time(float(stroke.start.get("wall") or 0)), state_label(stroke.state),
            stroke.duration_ms, stroke.path_px, stroke.displacement_px,
            stroke.max_pressure, stroke.mean_pressure, stroke.zero_pressure_moves,
            len(stroke.samples), stroke.distances,
        ))
    lines.append("")
    lines.append("## 文件")
    lines.append("")
    lines.append(f"- 原始事件：`{path.name}`")
    lines.append(f"- 笔画明细：`{csv_path.name}`")
    if (path.parent / "raw_getevent.txt").exists():
        lines.append(f"- 内核输入事件：`raw_getevent.txt`")
    lines.append("")
    report_path.write_text("\n".join(lines), encoding="utf-8")

    with csv_path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(["index", "start_wall", "start_local", "power_state", "pointer_id", "samples",
                         "duration_ms", "path_px", "displacement_px", "straightness", "max_pressure",
                         "mean_pressure", "zero_pressure_moves", "gap_before_ms", "mean_age_ms", "dist_values"])
        for i, stroke in enumerate(strokes, 1):
            writer.writerow([
                i, int(stroke.start.get("wall") or 0), local_time(float(stroke.start.get("wall") or 0)),
                stroke.state, stroke.pointer_id, len(stroke.samples), f"{stroke.duration_ms:.3f}",
                f"{stroke.path_px:.3f}", f"{stroke.displacement_px:.3f}",
                f"{(stroke.displacement_px / stroke.path_px if stroke.path_px else 0):.4f}",
                f"{stroke.max_pressure:.5f}", f"{stroke.mean_pressure:.5f}", stroke.zero_pressure_moves,
                "" if stroke.gap_before_ms is None else f"{stroke.gap_before_ms:.2f}",
                f"{stroke.mean_age_ms:.3f}", stroke.distances,
            ])
    print(report_path.read_text(encoding="utf-8"))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

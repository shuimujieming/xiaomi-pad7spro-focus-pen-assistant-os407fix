#!/usr/bin/env python3
"""Parse raw Novatek getevent capture and compare pen-contact state by power.

This is intentionally independent of the app-level MotionEvent statistics:
the kernel evdev stream shows exactly when BTN_TOUCH, ABS_DISTANCE and
ABS_PRESSURE change while the pen is physically above the glass.
"""
from __future__ import annotations

import argparse
import bisect
import json
import math
import re
import statistics
import sys
from collections import Counter, defaultdict
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path
from typing import Any, Optional


LINE = re.compile(r"^\[\s*([0-9.]+)\]\s+(\S+)\s+(\S+)\s+(\S+)")
PERIODIC_TS = re.compile(r"^\s*periodic\s+\S+\s+([0-9.]+)")


def local_time(ms: float) -> str:
    return datetime.fromtimestamp(ms / 1000.0).strftime("%H:%M:%S.%f")[:-3]


def fmt(value: float, digits: int = 1) -> str:
    return f"{value:.{digits}f}" if value is not None and math.isfinite(value) else "—"


def median(values: list[float]) -> float:
    return statistics.median(values) if values else float("nan")


def parse_session(path: Path) -> tuple[dict[str, Any], list[dict[str, Any]], list[dict[str, Any]]]:
    records: list[dict[str, Any]] = []
    with path.open("r", encoding="utf-8-sig", errors="replace") as handle:
        for line in handle:
            line = line.strip()
            if not line:
                continue
            try:
                records.append(json.loads(line))
            except Exception:
                pass
    start = next((r for r in records if r.get("type") == "session_start"), {})
    power = sorted([r for r in records if r.get("type") == "power"], key=lambda r: r["mono"])
    markers = sorted([r for r in records if r.get("type") == "marker"], key=lambda r: r["mono"])
    return start, power, markers


def state_at_mono(power: list[dict[str, Any]], mono_values: list[float], mono: float) -> tuple[str, dict[str, Any]]:
    i = bisect.bisect_right(mono_values, mono) - 1
    if i < 0:
        return "unknown", {}
    row = power[i]
    return ("external" if row.get("plugged") else "battery"), row


def parse_frames(path: Path) -> tuple[list[dict[str, Any]], Counter]:
    state: dict[str, Any] = {
        "BTN_TOUCH": "UP", "BTN_DIGI": "UP", "ABS_PRESSURE": 0,
        "ABS_DISTANCE": None, "ABS_X": 0, "ABS_Y": 0,
        "ABS_TILT_X": 0, "ABS_TILT_Y": 0,
    }
    frames: list[dict[str, Any]] = []
    changes: dict[str, Any] = {}
    counts: Counter = Counter()
    last_ts: Optional[float] = None
    ignored = 0
    with path.open("r", encoding="utf-8", errors="replace") as handle:
        for raw_line in handle:
            m = LINE.match(raw_line.strip())
            if not m:
                if raw_line.strip():
                    ignored += 1
                continue
            ts = float(m.group(1))
            event_type, name, value_text = m.group(2), m.group(3), m.group(4)
            counts[name] += 1
            last_ts = ts
            if name == "SYN_REPORT":
                frame = dict(state)
                frame["_ts"] = ts
                frame["_changes"] = changes
                frames.append(frame)
                changes = {}
                continue
            if name in ("ABS_PRESSURE", "ABS_DISTANCE", "ABS_X", "ABS_Y", "ABS_TILT_X", "ABS_TILT_Y"):
                value: Any = int(value_text, 16)
                if value >= 0x80000000:
                    value -= 0x100000000
            else:
                value = value_text
            state[name] = value
            changes[name] = value
    counts["__ignored_lines__"] = ignored
    counts["__frames__"] = len(frames)
    if last_ts is not None:
        counts["__first_ts_us__"] = int(round(frames[0]["_ts"] * 1_000_000))
        counts["__last_ts_us__"] = int(round(last_ts * 1_000_000))
    return frames, counts


@dataclass
class RawStroke:
    index: int
    start: float
    end: float
    frames: list[dict[str, Any]] = field(default_factory=list)
    state: str = "unknown"
    wall_start: float = 0.0
    wall_end: float = 0.0
    entry_d1_start: Optional[float] = None
    contact_start: Optional[float] = None
    tail_start: Optional[float] = None
    tail_active_frames: list[dict[str, Any]] = field(default_factory=list)
    tail_all_frames: list[dict[str, Any]] = field(default_factory=list)
    leading_d1_frames: list[dict[str, Any]] = field(default_factory=list)
    distance_runs: list[tuple[Any, float, float, int]] = field(default_factory=list)
    pressure_contact: list[int] = field(default_factory=list)
    pressure_tail: list[int] = field(default_factory=list)
    x_delta_tail_raw: float = 0.0
    y_delta_tail_raw: float = 0.0
    tail_path_raw: float = 0.0
    before_up_pressure: Optional[int] = None

    @property
    def duration_ms(self) -> float:
        return (self.end - self.start) * 1000.0

    @property
    def tail_ms(self) -> float:
        if not self.tail_active_frames:
            return 0.0
        return (self.tail_active_frames[-1]["_ts"] - self.tail_active_frames[0]["_ts"]) * 1000.0

    @property
    def entry_ms(self) -> float:
        if self.contact_start is None:
            return 0.0
        return (self.contact_start - self.start) * 1000.0


def build_strokes(frames: list[dict[str, Any]], start: dict[str, Any],
                  power: list[dict[str, Any]]) -> list[RawStroke]:
    mono_values = [r["mono"] for r in power]
    strokes: list[RawStroke] = []
    active: Optional[RawStroke] = None
    for frame in frames:
        change = frame["_changes"]
        if change.get("BTN_TOUCH") == "DOWN":
            if active is not None:
                strokes.append(active)
            active = RawStroke(index=len(strokes) + 1, start=frame["_ts"], end=frame["_ts"])
        if active is not None:
            active.frames.append(frame)
            active.end = frame["_ts"]
            if change.get("BTN_TOUCH") == "UP":
                strokes.append(active)
                active = None
    if active is not None:
        strokes.append(active)

    for stroke in strokes:
        frames_here = stroke.frames
        # Locate first real contact. Some strokes begin with a short ABS_DISTANCE=1
        # entry frame; that is not a trailing hover tail.
        first_zero: Optional[int] = None
        for i, frame in enumerate(frames_here):
            if frame.get("ABS_DISTANCE") == 0:
                first_zero = i
                break
        if first_zero is None:
            first_zero = 0
        else:
            stroke.leading_d1_frames = frames_here[:first_zero]
            if stroke.leading_d1_frames:
                stroke.entry_d1_start = stroke.leading_d1_frames[0]["_ts"]
            stroke.contact_start = frames_here[first_zero]["_ts"]

        # Runs of the ABS_DISTANCE axis inside this BTN_TOUCH interval.
        runs: list[tuple[Any, float, float, int]] = []
        if frames_here:
            run_value = frames_here[0].get("ABS_DISTANCE")
            run_start = frames_here[0]["_ts"]
            run_count = 0
            for frame in frames_here:
                val = frame.get("ABS_DISTANCE")
                if val != run_value:
                    runs.append((run_value, run_start, frame["_ts"], run_count))
                    run_value, run_start, run_count = val, frame["_ts"], 0
                run_count += 1
            runs.append((run_value, run_start, frames_here[-1]["_ts"], run_count))
        stroke.distance_runs = runs

        for i, frame in enumerate(frames_here):
            active_touch = frame.get("BTN_TOUCH") == "DOWN"
            dist = frame.get("ABS_DISTANCE")
            if active_touch and dist == 0:
                stroke.pressure_contact.append(int(frame.get("ABS_PRESSURE", 0)))
            if i > first_zero and active_touch and dist == 1:
                if stroke.tail_start is None or frame["_ts"] < stroke.tail_start:
                    stroke.tail_start = frame["_ts"]
                stroke.tail_active_frames.append(frame)
            if stroke.tail_start is not None and i >= first_zero:
                stroke.tail_all_frames.append(frame)
        if stroke.tail_active_frames:
            stroke.pressure_tail = [int(f.get("ABS_PRESSURE", 0)) for f in stroke.tail_active_frames]
            first = stroke.tail_active_frames[0]
            last = stroke.tail_active_frames[-1]
            stroke.x_delta_tail_raw = float(last.get("ABS_X", 0) - first.get("ABS_X", 0))
            stroke.y_delta_tail_raw = float(last.get("ABS_Y", 0) - first.get("ABS_Y", 0))
            path = 0.0
            for a, b in zip(stroke.tail_active_frames, stroke.tail_active_frames[1:]):
                path += math.hypot(float(b.get("ABS_X", 0) - a.get("ABS_X", 0)),
                                   float(b.get("ABS_Y", 0) - a.get("ABS_Y", 0)))
            stroke.tail_path_raw = path
        if len(frames_here) >= 2:
            stroke.before_up_pressure = int(frames_here[-2].get("ABS_PRESSURE", 0))

        raw_wall_ms = start["wall"] + (stroke.start * 1000.0 - start["up"])
        raw_wall_end = start["wall"] + (stroke.end * 1000.0 - start["up"])
        stroke.wall_start, stroke.wall_end = raw_wall_ms, raw_wall_end
        mono = start["mono"] + (stroke.start * 1000.0 - start["up"])
        stroke.state, _ = state_at_mono(power, mono_values, mono)
    return strokes


def state_summary(strokes: list[RawStroke], state: str) -> dict[str, Any]:
    selected = [s for s in strokes if s.state == state]
    tails = [s for s in selected if s.tail_ms > 0]
    return {
        "strokes": len(selected),
        "d1_tail_strokes": len(tails),
        "d1_tail_rate": len(tails) / len(selected) if selected else float("nan"),
        "tail_ms_median": median([s.tail_ms for s in tails]),
        "tail_ms_max": max([s.tail_ms for s in tails], default=0.0),
        "tail_pressure_median": median([median(s.pressure_tail) for s in tails]),
        "tail_pressure_max": max([max(s.pressure_tail) for s in tails], default=0),
        "contact_pressure_median": median([median(s.pressure_contact) for s in selected if s.pressure_contact]),
        "entry_ms_median": median([s.entry_ms for s in selected]),
        "tail_path_raw_median": median([s.tail_path_raw for s in tails]),
    }


def main() -> int:
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("session", help="session.jsonl")
    parser.add_argument("raw", help="raw_getevent.txt")
    parser.add_argument("--out", help="Markdown 输出路径；默认与 raw 同目录 raw_analysis.md")
    args = parser.parse_args()

    session_path, raw_path = Path(args.session).resolve(), Path(args.raw).resolve()
    start, power, markers = parse_session(session_path)
    if not start or not power:
        print("session 缺少 session_start 或 power 记录", file=sys.stderr)
        return 2
    frames, counts = parse_frames(raw_path)
    strokes = build_strokes(frames, start, power)
    mono_values = [r["mono"] for r in power]
    out_path = Path(args.out).resolve() if args.out else raw_path.with_name("raw_analysis.md")

    lines: list[str] = []
    lines.append("# 内核原始触控笔事件对照分析")
    lines.append("")
    lines.append(f"- 原始文件：`{raw_path.name}`；有效帧 {len(frames)}；未识别行 {counts['__ignored_lines__']}")
    lines.append(f"- 原始时间跨度：{fmt((counts['__last_ts_us__'] - counts['__first_ts_us__']) / 1e6, 3)} s；BTN_TOUCH DOWN/UP：{counts['BTN_TOUCH']} 个事件 / {len(strokes)} 个接触区间")
    lines.append(f"- 设备：{start.get('manufacturer', '')} {start.get('model', '')}；系统 `{start.get('displayId', '')}`；构建 `{start.get('fingerprint', '')}`")
    lines.append(f"- 原始轴计数：{dict((k, v) for k, v in counts.items() if str(k).startswith('ABS_') or str(k).startswith('BTN_'))}")
    lines.append("")

    # Electrical segments and their reported connector types.
    lines.append("## 供电区间（原始时间对齐后）")
    lines.append("")
    lines.append("| # | 状态 | 插头类型 | Android status | 开始 | 结束 | 时长(s) | 电量起→止 | 电流首→末 | 刷新率 |")
    lines.append("|---:|---|---|---|---|---|---:|---|---|---:|")
    segs: list[dict[str, Any]] = []
    for row in power:
        state = "external" if row.get("plugged") else "battery"
        if not segs or segs[-1]["state"] != state or segs[-1]["plugName"] != row.get("plugName"):
            segs.append({"state": state, "plugName": row.get("plugName"), "first": row, "last": row,
                         "start": row["wall"], "end": row["wall"]})
        else:
            segs[-1]["last"] = row
            segs[-1]["end"] = row["wall"]
    stop = next((r for r in [json.loads(x) for x in session_path.read_text(encoding="utf-8", errors="replace").splitlines() if x.strip()] if r.get("type") == "session_stop"), None)
    if stop and segs:
        segs[-1]["end"] = max(segs[-1]["end"], stop["wall"])
    for i, seg in enumerate(segs, 1):
        first, last = seg["first"], seg["last"]
        lines.append("| {} | {} | {} | {} | {} | {} | {:.2f} | {}%→{}% | {}→{} | {} Hz |".format(
            i, "外接电源" if seg["state"] == "external" else "电池供电", seg["plugName"],
            first.get("status"), local_time(seg["start"]), local_time(seg["end"]),
            (seg["end"] - seg["start"]) / 1000.0, first.get("level"), last.get("level"),
            first.get("currentNow"), last.get("currentNow"), fmt(first.get("refreshHz"), 2)))
    lines.append("")

    lines.append("## 原始 BTN_TOUCH 区间统计")
    lines.append("")
    lines.append("定义：`D1-touch`＝该段 `BTN_TOUCH` 仍为 DOWN，但 `ABS_DISTANCE` 已等于 1；出现在首次稳定接触（`ABS_DISTANCE=0`）之后，按尾段统计。")
    lines.append("")
    sb, se = state_summary(strokes, "battery"), state_summary(strokes, "external")
    lines.append("| 指标 | 电池供电 | 外接电源 |")
    lines.append("|---|---:|---:|")
    metric_rows = [
        ("BTN_TOUCH 接触区间数", "strokes", 0), ("出现 D1-touch 尾段的区间数", "d1_tail_strokes", 0),
        ("D1-touch 尾段占比", "d1_tail_rate", 4), ("D1-touch 尾段时长中位数(ms)", "tail_ms_median", 1),
        ("D1-touch 尾段最长(ms)", "tail_ms_max", 1), ("尾段压力中位数（各段中位数的中位数）", "tail_pressure_median", 1),
        ("尾段压力最大值", "tail_pressure_max", 0), ("正常距离0段压力中位数", "contact_pressure_median", 1),
        ("起始 ABS_DISTANCE=1 入口时长中位数(ms)", "entry_ms_median", 2),
        ("尾段路径中位数（原始单位）", "tail_path_raw_median", 1),
    ]
    for label, key, digits in metric_rows:
        lines.append(f"| {label} | {fmt(sb[key], digits)} | {fmt(se[key], digits)} |")
    lines.append("")

    lines.append("## 手动标记对应的原始区间")
    lines.append("")
    lines.append("| 标记时间 | 标记时供电 | 对应 BTN_TOUCH 区间 | 该区间开始 | 时长ms | D1-touch尾段ms | 尾段压力 min/med/max | X位移(原始) | 标记距区间结束ms |")
    lines.append("|---|---|---:|---|---:|---:|---|---:|---:|")
    marked_indexes: set[int] = set()
    for marker in markers:
        if marker.get("name") != "symptom_observed":
            continue
        state, row = state_at_mono(power, mono_values, marker["mono"])
        # Raw CLOCK_MONOTONIC seconds and app elapsedRealtime share zero.
        marker_raw = start["up"] / 1000.0 + (marker["mono"] - start["mono"]) / 1000.0
        chosen = None
        # Prefer the active interval, otherwise the closest interval ending before the tap.
        for stroke in strokes:
            if stroke.start <= marker_raw <= stroke.end + 0.05:
                chosen = stroke
                break
        if chosen is None:
            before = [s for s in strokes if s.end <= marker_raw + 0.05]
            if before:
                chosen = min(before, key=lambda s: abs(marker_raw - s.end))
        if chosen is None:
            continue
        marked_indexes.add(chosen.index)
        p = chosen.pressure_tail
        pmin = min(p) if p else None
        pmax = max(p) if p else None
        lines.append("| {} | {} | #{} | {} | {:.1f} | {:.1f} | {}/{}/{} | {} | {:.1f} |".format(
            local_time(marker["wall"]), "外接电源" if state == "external" else "电池供电",
            chosen.index, local_time(chosen.wall_start), chosen.duration_ms, chosen.tail_ms,
            pmin if pmin is not None else "—", fmt(median(p), 0), pmax if pmax is not None else "—",
            fmt(chosen.x_delta_tail_raw, 0), (marker_raw - chosen.end) * 1000.0))
    lines.append("")

    lines.append("## 所有出现 D1-touch 尾段的区间")
    lines.append("")
    lines.append("| # | 开始 | 供电 | 总时长ms | 入口D1ms | 尾段ms | 尾段帧数 | 尾段压力 min/med/max | 最后压力 | UP前压力 | 尾段X位移(原始) | 尾段路径(原始) | 手动标记 |")
    lines.append("|---:|---|---|---:|---:|---:|---:|---|---:|---:|---:|---:|---|")
    tail_strokes = [s for s in strokes if s.tail_ms > 0]
    for s in tail_strokes:
        p = s.pressure_tail
        lines.append("| {} | {} | {} | {:.1f} | {:.1f} | {:.1f} | {} | {}/{}/{} | {} | {} | {:.0f} | {:.1f} | {} |".format(
            s.index, local_time(s.wall_start), "外接" if s.state == "external" else "电池",
            s.duration_ms, s.entry_ms, s.tail_ms, len(s.tail_active_frames),
            min(p) if p else "—", fmt(median(p), 0), max(p) if p else "—",
            s.frames[-1].get("ABS_PRESSURE") if s.frames else "—", s.before_up_pressure if s.before_up_pressure is not None else "—",
            s.x_delta_tail_raw, s.tail_path_raw, "✓" if s.index in marked_indexes else ""))
    lines.append("")

    lines.append("## 每个 BTN_TOUCH 区间的距离轴阶段")
    lines.append("")
    lines.append("每行格式：`ABS_DISTANCE值(时长ms,帧数)`。阶段由原始帧中该轴值的变化切分。")
    lines.append("")
    lines.append("| # | 开始 | 供电 | 总时长ms | 压力范围(dist=0 / dist=1尾段) | 距离阶段 | 标记 |")
    lines.append("|---:|---|---|---:|---|---|---|")
    for s in strokes:
        runs_text = " → ".join(
            f"{val}({(end - begin) * 1000:.1f}ms,{n})" for val, begin, end, n in s.distance_runs)
        pc = f"{min(s.pressure_contact)}–{max(s.pressure_contact)}" if s.pressure_contact else "—"
        pt = f"{min(s.pressure_tail)}–{max(s.pressure_tail)}" if s.pressure_tail else "—"
        lines.append(f"| {s.index} | {local_time(s.wall_start)} | {'外接' if s.state == 'external' else '电池'} | {s.duration_ms:.1f} | {pc} / {pt} | {runs_text} | {'✓' if s.index in marked_indexes else ''} |")
    lines.append("")

    out_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print("\n".join(lines[:35]))
    print(f"\n完整报告：{out_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

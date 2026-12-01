#!/usr/bin/env python3
"""Summarize per-generation Android process metrics and detect RSS non-plateau."""
import argparse
import csv
import statistics
import sys

REQUIRED = (
    "cycle", "parent_pid", "parent_rss_kb", "parent_threads", "parent_fds",
    "child_pid", "child_rss_kb", "child_threads", "child_fds",
)
PARENT_RSS_SLOPE_LIMIT_KB_PER_CYCLE = 16.0
PARENT_RSS_WINDOW_GROWTH_LIMIT_KB = 512.0
WINDOW_CYCLES = 20


def _slope(rows, key):
    points = [(row["cycle"], row[key]) for row in rows]
    if len(points) < 2:
        return 0.0
    mean_x = sum(x for x, _ in points) / len(points)
    mean_y = sum(y for _, y in points) / len(points)
    denominator = sum((x - mean_x) ** 2 for x, _ in points)
    if denominator == 0:
        return 0.0
    return sum((x - mean_x) * (y - mean_y) for x, y in points) / denominator


def _mean(rows, key):
    return statistics.fmean(row[key] for row in rows)


def analyze_rows(rows, expected_cycles, require_plateau=False):
    parsed = []
    for source in rows:
        row = {}
        for key in REQUIRED:
            if key not in source:
                raise ValueError("missing CSV column: " + key)
            row[key] = int(source[key])
        parsed.append(row)

    cycles = [row["cycle"] for row in parsed]
    expected = list(range(expected_cycles + 1))
    if cycles != expected:
        raise ValueError(
            "expected baseline plus cycles 1..%d; got cycle sequence %s"
            % (expected_cycles, cycles)
        )

    base, end = parsed[0], parsed[-1]
    maxima = {
        key: max(row[key] for row in parsed)
        for key in ("parent_rss_kb", "parent_threads", "parent_fds",
                    "child_rss_kb", "child_threads", "child_fds")
    }
    failures = []
    limits = (
        ("parent_threads", 8),
        ("parent_fds", 24),
        ("child_threads", 8),
        ("child_fds", 24),
    )
    for key, allowance in limits:
        if maxima[key] > base[key] + allowance:
            failures.append(
                "%s high-water %d exceeds baseline %d + %d"
                % (key, maxima[key], base[key], allowance)
            )

    parent_slope_all = _slope(parsed, "parent_rss_kb")
    child_slope_all = _slope(parsed, "child_rss_kb")
    tail_start = expected_cycles // 2 + 1
    tail = [row for row in parsed if row["cycle"] >= tail_start]
    parent_slope_tail = _slope(tail, "parent_rss_kb")
    child_slope_tail = _slope(tail, "child_rss_kb")

    lines = [
        (
            "A1 CHURN SUMMARY cycles=%d "
            "parent_rss_kb=%d->end:%d max:%d slope_all:%.1fKiB/cycle "
            "parent_threads=%d->end:%d max:%d parent_fds=%d->end:%d max:%d"
            % (
                expected_cycles, base["parent_rss_kb"], end["parent_rss_kb"],
                maxima["parent_rss_kb"], parent_slope_all,
                base["parent_threads"], end["parent_threads"],
                maxima["parent_threads"], base["parent_fds"],
                end["parent_fds"], maxima["parent_fds"],
            )
        ),
        (
            "A1 CHILD SUMMARY rss_kb=%d->end:%d max:%d slope_all:%.1fKiB/cycle "
            "threads=%d->end:%d max:%d fds=%d->end:%d max:%d"
            % (
                base["child_rss_kb"], end["child_rss_kb"], maxima["child_rss_kb"],
                child_slope_all, base["child_threads"], end["child_threads"],
                maxima["child_threads"], base["child_fds"], end["child_fds"],
                maxima["child_fds"],
            )
        ),
        (
            "A1 RSS TREND last_half_cycles=%d..%d "
            "parent_slope=%.1fKiB/cycle child_slope=%.1fKiB/cycle"
            % (tail_start, expected_cycles, parent_slope_tail, child_slope_tail)
        ),
    ]

    if require_plateau:
        if expected_cycles < 2 * WINDOW_CYCLES + 1:
            failures.append("plateau analysis requires at least 41 replacement cycles")
            lines.append("A1 RSS PLATEAU=FAIL (insufficient samples)")
        else:
            previous_start = expected_cycles - (2 * WINDOW_CYCLES - 1)
            previous_end = expected_cycles - WINDOW_CYCLES
            last_start = expected_cycles - WINDOW_CYCLES + 1
            previous = [
                row for row in parsed
                if previous_start <= row["cycle"] <= previous_end
            ]
            last = [row for row in parsed if last_start <= row["cycle"] <= expected_cycles]
            window_delta = _mean(last, "parent_rss_kb") - _mean(previous, "parent_rss_kb")
            plateau_ok = (
                parent_slope_tail <= PARENT_RSS_SLOPE_LIMIT_KB_PER_CYCLE
                and window_delta <= PARENT_RSS_WINDOW_GROWTH_LIMIT_KB
            )
            lines.append(
                "A1 RSS PLATEAU=%s previous_window=%d..%d last_window=%d..%d "
                "parent_mean_delta=%.0fKiB slope_limit=%.1fKiB/cycle"
                % (
                    "PASS" if plateau_ok else "FAIL",
                    previous_start, previous_end, last_start, expected_cycles,
                    window_delta, PARENT_RSS_SLOPE_LIMIT_KB_PER_CYCLE,
                )
            )
            if parent_slope_tail > PARENT_RSS_SLOPE_LIMIT_KB_PER_CYCLE:
                failures.append(
                    "parent RSS still trends upward at %.1f KiB/cycle over the last half"
                    % parent_slope_tail
                )
            if window_delta > PARENT_RSS_WINDOW_GROWTH_LIMIT_KB:
                failures.append(
                    "parent RSS last 20-cycle mean grew by %.0f KiB over the previous 20-cycle mean"
                    % window_delta
                )
    else:
        lines.append("A1 RSS PLATEAU=NOT_CHECKED (requires explicit 100-cycle run)")

    return lines, failures


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("csv_path")
    parser.add_argument("--expected-cycles", type=int, required=True)
    parser.add_argument("--require-plateau", action="store_true")
    args = parser.parse_args()
    if args.expected_cycles < 1:
        parser.error("--expected-cycles must be positive")
    try:
        with open(args.csv_path, newline="", encoding="utf-8") as source:
            rows = list(csv.DictReader(source))
        lines, failures = analyze_rows(rows, args.expected_cycles, args.require_plateau)
    except (OSError, ValueError, csv.Error) as exc:
        print("A1 CHURN ANALYSIS ERROR: " + str(exc), file=sys.stderr)
        return 2
    for line in lines:
        print(line)
    for failure in failures:
        print("A1 CHURN FAIL: " + failure, file=sys.stderr)
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())

"""Summarize an exported run and independently interpolate its GPS gate crossings."""
import argparse
import collections
import csv
import json
import math
from pathlib import Path


def rows(path):
    with path.open(encoding="utf-8-sig", newline="") as handle:
        return list(csv.DictReader(handle))


def metadata(path):
    return dict(line.split("=", 1) for line in path.read_text().splitlines() if "=" in line)


def utc_seconds(text):
    return int(text[:2]) * 3600 + int(text[2:4]) * 60 + float(text[4:])


def analyze(folder):
    course = metadata(folder / "course.txt")
    anchor = int(metadata(folder / "run-001.txt")["start_elapsed_ns"])
    gps = rows(folder / "run-001-gps.csv")
    camera = rows(folder / "run-001-camera.csv")
    unified = rows(folder / "run-001.csv")
    events = (folder / "run-001-events.log").read_text().splitlines()[1:]
    lat0 = (float(course["start_lat"]) + float(course["finish_lat"])) / 2
    scale_lon = 111320 * math.cos(math.radians(lat0))
    crossings = []
    for name, offset in (("start", 0), ("finish", 0), ("post_finish", float(course["buffer_m"]))):
        prefix = "finish" if name == "post_finish" else name
        angle = math.radians(float(course[prefix + "_heading_deg"]))
        hx, hy = math.sin(angle), math.cos(angle)
        lat, lon = float(course[prefix + "_lat"]), float(course[prefix + "_lon"])
        def project(row):
            return ((float(row["longitude"]) - lon) * scale_lon - hx * offset,
                    (float(row["latitude"]) - lat) * 111320 - hy * offset)
        for left, right in zip(gps, gps[1:]):
            dt = utc_seconds(right["gps_utc"]) - utc_seconds(left["gps_utc"])
            if not 0 < dt <= 2 or int(right["elapsed_ns"]) - int(left["elapsed_ns"]) > 2_000_000_000:
                continue
            if right["speed_kmh"] and float(right["speed_kmh"]) < .5:
                continue
            x0, y0 = project(left)
            x1, y1 = project(right)
            s0, s1 = x0 * hx + y0 * hy, x1 * hx + y1 * hy
            if s0 >= 0 or s1 < 0:
                continue
            fraction = s0 / (s0 - s1)
            x, y = x0 + (x1 - x0) * fraction, y0 + (y1 - y0) * fraction
            if abs(x * hy - y * hx) > float(course[prefix + "_width_m"]) / 2:
                continue
            ns = int(left["elapsed_ns"]) + (int(right["elapsed_ns"]) - int(left["elapsed_ns"])) * fraction
            crossings.append(dict(gate=name, elapsed_s=round((ns - anchor) / 1e9, 6),
                                  gps_utc_s=round(utc_seconds(left["gps_utc"]) + dt * fraction, 6)))
    return dict(
        folder=str(folder),
        runs=rows(folder / "runs.csv"),
        file_row_counts={p.name: len(rows(p)) for p in sorted(folder.glob("*.csv"))},
        unified_sources=dict(collections.Counter(r["source"] for r in unified)),
        camera_actions=dict(collections.Counter(r["action"] for r in camera)),
        reconnect_attempts=sum("camera reconnect:" in line for line in events),
        stop_requests=sum("reconciler: stop requested" in line for line in events),
        independent_gate_crossings=sorted(crossings, key=lambda c: c["elapsed_s"]),
        key_events=[line for line in events if any(marker in line for marker in (
            "autocross:", "reconciler:", "camera link lost:", "SDK capture", "camera reconnect failed:"))],
        last_event=events[-1],
        gps_last_elapsed_s=round((int(gps[-1]["elapsed_ns"]) - anchor) / 1e9, 6),
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    result = json.dumps(analyze(args.folder), indent=2) + "\n"
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(result, encoding="utf-8")
    else:
        print(result, end="")

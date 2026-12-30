/** Serializable, transport-independent alignment model used by worker and tests. */
export interface Channel {
  id: string;
  unit: string;
  label: string;
  times: number[];
  values: number[];
  maxGap: number;
  breaks: number[];
}
export interface Log {
  laps?: import('../data/laps.ts').LapTiming[];
  name: string;
  format: string;
  startUtcMs: number | null;
  duration: number;
  channels: Channel[];
  samples: number;
  warnings: string[];
  precision: string;
  embeddedOffset: number | null;
  cameraProbes: import("../data/session.ts").CameraProbe[];
  cameraCalibrations?: import("./cameraClock.ts").CameraClockCalibration[];
  /** Seconds east of UTC sent with `setLocalTime`, when logged by Citius. */
  cameraTimeZoneSeconds?: number | null;
  originElapsedNs: number;
  events: import("../data/videoSyncCore.ts").CameraEvent[];
}
export interface VideoClock {
  utcMs: number | null;
  source: string;
  duration: number | null;
  trailer: import("./video.ts").Trailer | null;
  /** GoPro `mvhd.creation_time` when stored as camera local time without timezone. */
  goproLocalMs?: number | null;
  motion?: import("./motion.ts").MotionMatch | null;
}
export interface Alignment {
  offset: number | null;
  source: string;
  confidence: "recorded" | "matched" | "estimate" | "manual";
  detail: string;
  uncertaintyMs: number | null;
}
export interface ExportSettings {
  offset: number;
  referenceUtcMs: number | null;
  source: string;
  videoName: string;
  /** Bound the export to this video's timeline, without creating samples. */
  videoDuration?: number | null;
  speedUnit?: "mph" | "m/s";
  alignmentEvidence?: import("./motion.ts").MotionMatch | null;
  editorCorrection?: { application:string; delaySeconds:number; syncInputSeconds:number; referenceSeconds:number };
  /** User-picked timed lap in telemetry seconds; overrides source-file laps. */
  manualLaps?: import("../data/laps.ts").LapTiming[] | null;
}
export type ExportFormat = "gpx" | "fit" | "csv";
export function channel(
  id: string,
  unit: string,
  points: Array<[number, number]>,
  breaks: number[] = [],
): Channel {
  const sorted = points
    .filter(([t, v]) => Number.isFinite(t) && Number.isFinite(v))
    .sort((a, b) => a[0] - b[0]);
  // Equal timestamps can contain distinct fixes (for example a batched receiver).
  // Retain their source order rather than inventing fractions or dropping records.
  const clean = sorted;
  const delta = clean
    .slice(1)
    .map((p, i) => p[0] - clean[i][0])
    .filter((d) => d > 0)
    .sort((a, b) => a - b);
  return {
    id,
    unit,
    label: id,
    times: clean.map((p) => p[0]),
    values: clean.map((p) => p[1]),
    maxGap: Math.max(0.3, (delta[Math.floor(delta.length / 2)] ?? 0) * 3),
    breaks,
  };
}
export function lowerBound(values: readonly number[], t: number): number {
  let lo = 0,
    hi = values.length;
  while (lo < hi) {
    const mid = (lo + hi) >>> 1;
    if (values[mid] < t) lo = mid + 1;
    else hi = mid;
  }
  return lo;
}
export function connected(c: Channel, a: number, b: number): boolean {
  return b - a <= c.maxGap && !c.breaks.some((t) => t > a && t <= b);
}
export function at(
  c: Channel | undefined,
  t: number,
  exact = false,
): number | null {
  if (!c || !Number.isFinite(t)) return null;
  const i = lowerBound(c.times, t);
  if (c.times[i] === t) return c.values[i];
  if (exact || i === 0 || i === c.times.length) return null;
  const a = c.times[i - 1],
    b = c.times[i];
  if (!connected(c, a, b)) return null;
  const delta =
    c.id === "gps.heading"
      ? ((c.values[i] - c.values[i - 1] + 540) % 360) - 180
      : c.values[i] - c.values[i - 1];
  const value = c.values[i - 1] + (delta * (t - a)) / (b - a);
  return c.id === "gps.heading" ? ((value % 360) + 360) % 360 : value;
}
export function median(values: number[]): number {
  const a = [...values].sort((x, y) => x - y);
  const i = Math.floor(a.length / 2);
  return a.length % 2 ? a[i] : (a[i - 1] + a[i]) / 2;
}
export function finish(
  name: string,
  format: string,
  raw: Map<string, { unit: string; points: Array<[number, number]> }>,
  warnings: string[],
  precision: string,
  videoTimes: Array<[number, number]> = [],
  breaks: number[] = [],
): Log {
  let base = Infinity;
  for (const c of raw.values())
    for (const [t] of c.points) base = Math.min(base, t);
  if (!Number.isFinite(base))
    throw new Error("No supported, timestamped measurements were found.");
  const channels = [...raw].map(([id, c]) =>
    channel(
      id,
      c.unit,
      c.points.map(([t, v]) => [(t - base) / 1000, v]),
      breaks.map((t) => (t - base) / 1000),
    ),
  );
  const offsets = videoTimes.map(([utc, t]) => (utc - base) / 1000 - t);
  const offset = offsets.length ? median(offsets) : null;
  return {
    name,
    format,
    startUtcMs: base,
    duration: channels.reduce((m, c) => Math.max(m, c.times.at(-1) ?? 0), 0),
    channels,
    samples:
      channels.find((c) => c.id === "gps.latitude")?.times.length ??
      Math.max(0, ...channels.map((c) => c.times.length)),
    warnings,
    precision,
    embeddedOffset:
      offset != null && offsets.every((v) => Math.abs(v - offset) <= 0.02)
        ? offset
        : null,
    cameraProbes: [],
    originElapsedNs: NaN,
    events: [],
  };
}
export function add(
  raw: Map<string, { unit: string; points: Array<[number, number]> }>,
  id: string,
  unit: string,
  t: number,
  value: unknown,
): void {
  if (
    typeof value !== "number" ||
    !Number.isFinite(value) ||
    !Number.isFinite(t)
  )
    return;
  const c = raw.get(id) ?? { unit, points: [] };
  c.points.push([t, value]);
  raw.set(id, c);
}
/** All recorded time/ordinal pairs, without filling another channel's gaps. */
export function sampleRows(
  channels: Channel[],
): Array<{ t: number; ordinal: number }> {
  const counts = new Map<number, number>();
  for (const c of channels) {
    let previous = NaN,
      n = 0;
    for (const t of c.times) {
      n = t === previous ? n + 1 : 1;
      previous = t;
      counts.set(t, Math.max(counts.get(t) ?? 0, n));
    }
  }
  return [...counts]
    .sort((a, b) => a[0] - b[0])
    .flatMap(([t, n]) =>
      Array.from({ length: n }, (_, ordinal) => ({ t, ordinal })),
    );
}
export function recorded(
  c: Channel | undefined,
  t: number,
  ordinal = 0,
): number | null {
  if (!c) return null;
  const i = lowerBound(c.times, t) + ordinal;
  return c.times[i] === t ? c.values[i] : null;
}

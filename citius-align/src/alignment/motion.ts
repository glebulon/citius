import { at, channel, lowerBound, type Channel, type Log } from "./model.ts";

/** Downsampled camera IMU readings; each sensor's axes use matching units. */
export interface MotionSample {
  /** Seconds from the video's first frame. */
  t: number;
  ax: number;
  ay: number;
  az: number;
  gx: number;
  gy: number;
  gz: number;
}
export interface MotionWindow {
  offset: number;
  correlation: number;
  samples: number;
}
export interface MotionMatch extends MotionWindow {
  /** Conservative motion estimate, not a calibrated absolute camera/GNSS clock bound. */
  uncertaintyMs: number;
  windows: MotionWindow[];
  detail: string;
}
export interface MotionOptions {
  /** Search boundaries in telemetry time minus video time, in seconds. */
  minOffset?: number;
  maxOffset?: number;
}
type Point = { t: number; v: number };
type Score = MotionWindow & { signed: number };

/**
 * Match recorded camera turns against recorded GPS heading changes. The gravity
 * projection makes this independent of a rigid camera's mounting orientation.
 * These derived traces are used only for alignment, never exported as readings.
 * A missing result means the recording cannot support a reliable motion match.
 */
export function alignMotion(
  log: Log,
  samples: readonly MotionSample[],
  options: MotionOptions = {},
): MotionMatch | null {
  const heading = log.channels.find(c => c.id === "gps.heading"),
    speed = log.channels.find(c => c.id === "gps.speed");
  if (!heading || !speed || heading.times.length < 30) return null;
  const valid = samples.filter(s => Object.values(s).every(Number.isFinite) && s.t >= 0).sort((a, b) => a.t - b.t);
  if (valid.length < 100 || valid.at(-1)!.t - valid[0].t < 30) return null;
  const gravity = valid.reduce((g, s) => [g[0] + s.ax, g[1] + s.ay, g[2] + s.az], [0, 0, 0]);
  const norm = Math.hypot(...gravity);
  if (!(norm > 1e-9)) return null;
  const g = gravity.map(v => v / norm);
  const projected: Point[] = valid.map(s => ({t: s.t, v: s.gx * g[0] + s.gy * g[1] + s.gz * g[2]}));
  // Centered one-second smoothing removes vibration without delaying the trace.
  const smooth: Point[] = [];
  let left = 0, right = 0, sum = 0;
  for (let i = 0; i < projected.length; i++) {
    const t = projected[i].t;
    while (right < projected.length && projected[right].t <= t + 0.5) sum += projected[right++].v;
    while (left < right && projected[left].t < t - 0.5) sum -= projected[left++].v;
    // Do not smooth over missing IMU sections or use partially padded edges.
    if (projected[left].t > t - 0.3 || projected[right - 1].t < t + 0.3) continue;
    if (right - left < 3) continue;
    let gap = false;
    for (let j = left + 1; j < right; j++) if (projected[j].t - projected[j - 1].t > 0.4) gap = true;
    if (gap) continue;
    smooth.push({t, v: sum / (right - left)});
  }
  if (smooth.length < 100) return null;
  const stride = Math.max(1, Math.ceil(smooth.length / 6000));
  const camera = smooth.filter((_, i) => i % stride === 0);
  const yaw = gpsYaw(heading, speed);
  if (!yaw || yaw.times.length < 100) return null;

  const min = Math.max(options.minOffset ?? -120, yaw.times[0] - camera.at(-1)!.t + 30),
    max = Math.min(options.maxOffset ?? 120, yaw.times.at(-1)! - camera[0].t - 30);
  if (!Number.isFinite(min) || !Number.isFinite(max) || min >= max) return null;
  const coarse = search(camera, yaw, min, max, 0.5);
  if (!coarse.length) return null;
  const coarseBest = coarse[0];
  const fine = search(camera, yaw, Math.max(min, coarseBest.offset - 0.6), Math.min(max, coarseBest.offset + 0.6), 0.025);
  const best = fine[0];
  if (!best || best.correlation < 0.65 || best.samples < 100) return null;
  // A peak at a search boundary is not a resolved alignment.
  if (best.offset <= min + 0.1 || best.offset >= max - 0.1) return null;
  const rival = coarse.find(s => Math.abs(s.offset - best.offset) >= 2);
  if (rival && best.correlation - rival.correlation < 0.065) return null;

  const start = Math.max(camera[0].t, yaw.times[0] - best.offset),
    end = Math.min(camera.at(-1)!.t, yaw.times.at(-1)! - best.offset);
  if (end - start < 60) return null;
  const windows: MotionWindow[] = [];
  for (let i = 0; i < 3; i++) {
    const a = start + (end - start) * i / 3, b = start + (end - start) * (i + 1) / 3;
    const points = camera.filter(p => p.t >= a && p.t < b);
    const local = search(points, yaw, best.offset - 1.5, best.offset + 1.5, 0.05)[0];
    if (!local || local.samples < 60 || local.correlation < 0.6 || Math.sign(local.signed) !== Math.sign(best.signed)) continue;
    if (Math.abs(local.offset - best.offset) > 0.5) return null;
    windows.push({offset: local.offset, correlation: local.correlation, samples: local.samples});
  }
  if (windows.length < 2) return null;
  const offsets = windows.map(w => w.offset);
  const spread = Math.max(...offsets) - Math.min(...offsets);
  if (spread > 0.6) return null;
  const peak = fine.filter(s => s.correlation >= best.correlation - 0.005);
  const width = Math.max(...peak.map(s => s.offset)) - Math.min(...peak.map(s => s.offset));
  // The half-width of a correlation peak omits systematic course/velocity filtering
  // and presentation delay. Do not claim sub-frame accuracy from that statistic.
  // With centered one-second smoothing, display at least half a second uncertainty.
  const uncertaintyMs = Math.ceil(Math.max(0.5, spread / 2, width / 2) * 1000);
  if (uncertaintyMs > 750) return null;
  return {
    offset: best.offset,
    correlation: best.correlation,
    uncertaintyMs,
    samples: best.samples,
    windows,
    detail: `Matched camera gyroscope turns to GPS heading changes (${Math.round(best.correlation * 100)}% correlation; ${windows.length} independent time windows agree). Search: ${min.toFixed(1)} to ${max.toFixed(1)} s. Motion matching does not calibrate receiver filtering or editor presentation delay; it is not frame-accurate clock timing.`,
  };
}

function gpsYaw(heading: Channel, speed: Channel): Channel | null {
  const points: Array<[number, number]> = [];
  const begin = heading.times[0] + 0.5, end = heading.times.at(-1)! - 0.5;
  for (let i = Math.ceil(begin * 10); i <= Math.floor(end * 10); i++) {
    const t = i / 10;
    if ((at(speed, t) ?? 0) < 2) continue;
    const a = at(heading, t - 0.5), b = at(heading, t + 0.5);
    if (a == null || b == null) continue;
    // Endpoint availability alone cannot establish continuity across the window.
    let continuous = true;
    const first = Math.max(1, lowerBound(heading.times, t - 0.5)), last = lowerBound(heading.times, t + 0.5);
    for (let j = first; j <= last && j < heading.times.length; j++)
      if (heading.times[j] - heading.times[j - 1] > heading.maxGap) continuous = false;
    if (heading.breaks.some(b => b > t - 0.5 && b <= t + 0.5)) continuous = false;
    if (!continuous) continue;
    points.push([t, ((b - a + 540) % 360) - 180]);
  }
  if (!points.length) return null;
  const result = channel("derived.alignment_yaw", "deg/s", points);
  result.maxGap = 0.100001;
  return result;
}

function score(camera: readonly Point[], yaw: Channel, offset: number): Score | null {
  let n = 0, sx = 0, sy = 0, sxx = 0, syy = 0, sxy = 0, turning = 0;
  for (const {t, v: x} of camera) {
    const y = at(yaw, t + offset);
    if (y == null) continue;
    sx += x; sy += y; sxx += x * x; syy += y * y; sxy += x * y; n++;
    if (Math.abs(y) > 3) turning++;
  }
  if (n < 60 || turning < 20) return null;
  const vx = sxx - sx * sx / n, vy = syy - sy * sy / n;
  if (vx / n < 1e-10 || vy / n < 1) return null;
  const signed = (sxy - sx * sy / n) / Math.sqrt(vx * vy);
  if (!Number.isFinite(signed)) return null;
  return {offset, signed, correlation: Math.abs(signed), samples: n};
}
function search(camera: readonly Point[], yaw: Channel, min: number, max: number, step: number): Score[] {
  const scores: Score[] = [];
  for (let i = 0; min + i * step <= max + 1e-8; i++) {
    const result = score(camera, yaw, Math.round((min + i * step) * 1e6) / 1e6);
    if (result) scores.push(result);
  }
  return scores.sort((a, b) => b.correlation - a.correlation);
}

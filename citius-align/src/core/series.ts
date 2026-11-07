/**
 * Time series with explicit gap semantics.
 *
 * Samples are stored as parallel FLOAT64 arrays sorted by session time (seconds
 * from session start). Queries never extrapolate: outside the recorded range,
 * or across a gap larger than `maxGapSeconds`, the answer is `null`. A gauge
 * bound to missing data must say so rather than showing a stale or invented
 * number.
 */

export interface Sample {
  /** Session time in seconds. */
  t: number;
  /** Value in the channel's canonical unit. */
  v: number;
}

export interface SeriesMeta {
  id: string;
  /** Canonical unit id, e.g. `m/s`. */
  unit: string;
  /** Human label, e.g. `Speed`. */
  label?: string;
  /** Where the numbers came from, e.g. `gps`, `obd:RPM`. */
  source?: string;
  /**
   * Samples farther apart than this are treated as missing. Defaults to
   * `Infinity` for dense channels; ingestion sets it from the observed rate.
   */
  maxGapSeconds?: number;
}

export type Interpolation = 'linear' | 'step';

export class Series {
  readonly id: string;
  readonly unit: string;
  readonly label: string;
  readonly source: string;
  readonly maxGapSeconds: number;

  /** Ascending session times. */
  readonly times: Float64Array;
  /** Values, aligned with `times`. */
  readonly values: Float64Array;

  constructor(meta: SeriesMeta, samples: readonly Sample[]) {
    this.id = meta.id;
    this.unit = meta.unit;
    this.label = meta.label ?? meta.id;
    this.source = meta.source ?? '';
    this.maxGapSeconds = meta.maxGapSeconds ?? Number.POSITIVE_INFINITY;

    const sorted = sortAndDedupe(samples);
    const times = new Float64Array(sorted.length);
    const values = new Float64Array(sorted.length);
    for (let i = 0; i < sorted.length; i += 1) {
      times[i] = sorted[i].t;
      values[i] = sorted[i].v;
    }
    this.times = times;
    this.values = values;
  }

  get length(): number {
    return this.times.length;
  }

  get isEmpty(): boolean {
    return this.times.length === 0;
  }

  get firstTime(): number {
    return this.times.length === 0 ? Number.NaN : this.times[0];
  }

  get lastTime(): number {
    return this.times.length === 0 ? Number.NaN : this.times[this.times.length - 1];
  }

  /** Spacing between consecutive samples (median), or NaN for <2 samples. */
  get nominalInterval(): number {
    if (this.times.length < 2) return Number.NaN;
    const deltas: number[] = [];
    for (let i = 1; i < this.times.length; i += 1) {
      const d = this.times[i] - this.times[i - 1];
      if (d > 0) deltas.push(d);
    }
    if (deltas.length === 0) return Number.NaN;
    deltas.sort((a, b) => a - b);
    return deltas[Math.floor(deltas.length / 2)];
  }

  /**
   * Value at `t`.
   *
   * Returns null when `t` is outside the recorded range or inside a gap.
   * `step` mode holds the previous sample; `linear` mode interpolates.
   */
  at(t: number, mode: Interpolation = 'linear'): number | null {
    const n = this.times.length;
    if (n === 0 || !Number.isFinite(t)) return null;
    if (t < this.times[0] || t > this.times[n - 1]) return null;
    if (n === 1) return t === this.times[0] ? this.values[0] : null;

    const hi = lowerBound(this.times, t);
    if (hi < n && this.times[hi] === t) return this.values[hi];

    const i0 = hi - 1;
    const i1 = hi;
    const t0 = this.times[i0];
    const t1 = this.times[i1];
    const span = t1 - t0;
    if (!(span > 0)) return this.values[i0];
    if (span > this.maxGapSeconds) return null;

    if (mode === 'step') return this.values[i0];
    const w = (t - t0) / span;
    return this.values[i0] + (this.values[i1] - this.values[i0]) * w;
  }

  /** Samples with `t0 <= t <= t1` (inclusive), used for rolling graphs. */
  between(t0: number, t1: number): Sample[] {
    const out: Sample[] = [];
    if (this.times.length === 0) return out;
    const start = lowerBound(this.times, t0);
    for (let i = start; i < this.times.length; i += 1) {
      const t = this.times[i];
      if (t > t1) break;
      out.push({ t, v: this.values[i] });
    }
    return out;
  }

  /** Minimum and maximum over the whole series, or null when empty. */
  extent(): { min: number; max: number } | null {
    if (this.times.length === 0) return null;
    let min = Number.POSITIVE_INFINITY;
    let max = Number.NEGATIVE_INFINITY;
    for (let i = 0; i < this.values.length; i += 1) {
      const v = this.values[i];
      if (v < min) min = v;
      if (v > max) max = v;
    }
    return Number.isFinite(min) ? { min, max } : null;
  }

  /** Robust extent that ignores the extreme `tail` fraction on both ends. */
  robustExtent(tail = 0.02): { min: number; max: number } | null {
    const n = this.values.length;
    if (n === 0) return null;
    const sorted = Array.from(this.values).sort((a, b) => a - b);
    const lo = Math.floor(n * clamp01(tail));
    const hi = Math.min(n - 1, Math.ceil(n * (1 - clamp01(tail))) - 1);
    return { min: sorted[lo], max: sorted[Math.max(lo, hi)] };
  }

  /** Integral of the channel over [t0, t1] using the trapezoid rule. */
  integrate(t0: number, t1: number, mode: Interpolation = 'linear'): number {
    if (!(t1 > t0)) return 0;
    const a = this.at(t0, mode);
    const b = this.at(t1, mode);
    if (a == null || b == null) return Number.NaN;
    let sum = 0;
    let prevT = t0;
    let prevV = a;
    const start = lowerBound(this.times, t0);
    for (let i = start; i < this.times.length; i += 1) {
      const t = this.times[i];
      if (t <= t0) continue;
      if (t >= t1) break;
      const gap = t - prevT;
      if (gap > this.maxGapSeconds) return Number.NaN;
      sum += ((prevV + this.values[i]) / 2) * gap;
      prevT = t;
      prevV = this.values[i];
    }
    const tailSpan = t1 - prevT;
    if (tailSpan > this.maxGapSeconds) return Number.NaN;
    sum += ((prevV + b) / 2) * tailSpan;
    return sum;
  }

  /** Gaps longer than `thresholdSeconds`, reported as [start, end] pairs. */
  gaps(thresholdSeconds: number): Array<[number, number]> {
    const out: Array<[number, number]> = [];
    for (let i = 1; i < this.times.length; i += 1) {
      if (this.times[i] - this.times[i - 1] > thresholdSeconds) {
        out.push([this.times[i - 1], this.times[i]]);
      }
    }
    return out;
  }

  /** Resample to a uniform grid; `null` marks gaps. */
  resample(t0: number, t1: number, stepSeconds: number, mode: Interpolation = 'linear'): Array<Sample | null> {
    if (!(stepSeconds > 0)) throw new Error('stepSeconds must be positive');
    const out: Array<Sample | null> = [];
    for (let t = t0; t <= t1 + 1e-9; t += stepSeconds) {
      const v = this.at(t, mode);
      out.push(v == null ? null : { t, v });
    }
    return out;
  }
}

function clamp01(v: number): number {
  return Math.min(1, Math.max(0, v));
}

/** Sort ascending and keep the last value for duplicated timestamps. */
export function sortAndDedupe(samples: readonly Sample[]): Sample[] {
  const kept: Sample[] = [];
  for (const s of samples) {
    if (!Number.isFinite(s.t) || !Number.isFinite(s.v)) continue;
    kept.push(s);
  }
  kept.sort((a, b) => a.t - b.t);
  const out: Sample[] = [];
  for (const s of kept) {
    const last = out[out.length - 1];
    if (last && last.t === s.t) out[out.length - 1] = s;
    else out.push(s);
  }
  return out;
}

/** Index of the first element >= value. */
export function lowerBound(times: Float64Array, value: number): number {
  let lo = 0;
  let hi = times.length;
  while (lo < hi) {
    const mid = (lo + hi) >>> 1;
    if (times[mid] < value) lo = mid + 1;
    else hi = mid;
  }
  return lo;
}

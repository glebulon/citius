/**
 * Ingestion of citius session logs into the engine's channel model.
 *
 * A citius session folder contains one unified CSV whose rows come from
 * different sources. Rows are sparse: a GPS row carries GPS columns only, an
 * OBD row carries the OBD columns only, a camera row carries an event only.
 * This reader turns that into one `Series` per channel plus an event list, and
 * records what it had to drop instead of hiding it.
 */

import { numeric, parseCsvObjects } from '../core/csv.ts';
import { Series, type Sample } from '../core/series.ts';
import { resolveUnit, toCanonical } from '../core/units.ts';
import { isValidLatitude, isValidLongitude, normalizeDegrees } from '../core/geo.ts';
import { readCameraTimeZoneSeconds } from '../alignment/cameraClock.ts';

export interface SessionEvent {
  /** Session time in seconds. */
  t: number;
  source: string;
  kind: string;
  outcome: string;
  detail: string;
}

export interface ChannelReport {
  id: string;
  unit: string;
  samples: number;
  /** Effective sample rate over the recorded span. */
  rateHz: number;
  gaps: Array<[number, number]>;
}

export interface IngestReport {
  format: 'citius-csv' | 'insgps';
  rows: number;
  accepted: number;
  rejected: number;
  warnings: string[];
  channels: ChannelReport[];
}

export interface SessionOptions {
  /** Explicit gap threshold for all channels, overriding rate inference. */
  maxGapSeconds?: number;
  /** Skip derived channels (distance, acceleration). */
  noDerived?: boolean;
  /**
   * How GPS samples are timed: 'gps-utc' maps each fix's own GNSS UTC
   * timestamp onto the phone clock (exact when `gnss_clock` rows exist);
   * 'arrival' keeps the phone arrival time, which lags and jitters on
   * Bluetooth receivers.
   */
  gpsTimebase?: 'gps-utc' | 'arrival';
}

export interface ClockInfo {
  kind: 'gnss' | 'phone-wall-clock' | 'none';
  /** Reference points used to fit the clock map. */
  points: number;
  /** Worst residual of the kept points, in ms. */
  residualMs?: number;
}

export interface CameraProbe {
  /** Phone monotonic time at probe midpoint. */
  elapsedNs: number;
  /** Raw value returned by the camera's media clock (unit auto-detected). */
  mediaTime: number;
  rttMs: number;
  phase: string;
}

/** Linear map utcMs = a * elapsedMs + b between the phone clock and UTC. */
export interface ClockMap {
  a: number;
  b: number;
}

export interface GnssPoint {
  elapsedMs: number;
  utcMs: number;
}

export class Session {
  readonly channels: Map<string, Series>;
  readonly events: SessionEvent[];
  readonly startUtcMs: number;
  readonly spanSeconds: number;
  readonly report: IngestReport;
  /** Phone monotonic time (ns) that session time 0 refers to. */
  readonly originElapsedNs: number;
  readonly clock: ClockInfo;
  readonly cameraProbes: CameraProbe[];
  /** The fitted phone-clock → UTC map, or null when no clock reference exists. */
  readonly clockMap: ClockMap | null;
  /** Latest `time_zone_seconds` sent to the camera via setLocalTime, or null. */
  readonly cameraTimeZoneSeconds: number | null;

  constructor(init: {
    channels: Series[];
    events?: SessionEvent[];
    startUtcMs?: number;
    spanSeconds: number;
    report: IngestReport;
    originElapsedNs?: number;
    clock?: ClockInfo;
    cameraProbes?: CameraProbe[];
    clockMap?: ClockMap | null;
    cameraTimeZoneSeconds?: number | null;
  }) {
    this.channels = new Map(init.channels.map((c) => [c.id, c]));
    this.events = init.events ?? [];
    this.startUtcMs = init.startUtcMs ?? Number.NaN;
    this.spanSeconds = init.spanSeconds;
    this.report = init.report;
    this.originElapsedNs = init.originElapsedNs ?? Number.NaN;
    this.clock = init.clock ?? { kind: 'none', points: 0 };
    this.cameraProbes = init.cameraProbes ?? [];
    this.clockMap = init.clockMap ?? null;
    this.cameraTimeZoneSeconds = init.cameraTimeZoneSeconds ?? null;
  }

  /**
   * UTC epoch ms of a phone monotonic instant, mapped through the same clock
   * fit that retimes GPS rows. Null when the session has no clock reference.
   */
  elapsedNsToUtcMs(elapsedNs: number): number | null {
    if (this.clockMap == null || !Number.isFinite(elapsedNs)) return null;
    return this.clockMap.a * (elapsedNs / 1e6) + this.clockMap.b;
  }

  channel(id: string): Series | null {
    return this.channels.get(id) ?? null;
  }

  has(id: string): boolean {
    return this.channels.has(id);
  }

  ids(): string[] {
    return [...this.channels.keys()].sort();
  }

  /** Channels that actually contain samples. */
  get presentChannels(): Series[] {
    return [...this.channels.values()].filter((c) => !c.isEmpty);
  }
}

const GPS_COLUMNS = ['latitude', 'longitude'] as const;

/**
 * Read a citius unified session CSV.
 *
 * Time base: `elapsed_ns` (the phone's monotonic clock) relative to the first
 * row, so the result is immune to wall-clock jumps in the log.
 */
export function readSessionCsv(text: string, options: SessionOptions = {}): Session {
  const { header, records, raggedRows } = parseCsvObjects(text);
  const warnings: string[] = [];
  const required = ['elapsed_ns', 'source'];
  for (const column of required) {
    if (!header.includes(column)) {
      throw new Error(
        `not a citius session CSV: missing column "${column}" (found: ${header.join(', ') || 'nothing'})`,
      );
    }
  }
  if (raggedRows > 0) warnings.push(`${raggedRows} row(s) had a field count different from the header`);

  const scan = scanTimingRows(records);
  if (scan.minElapsedNs == null) throw new Error('session CSV has no usable elapsed_ns values');
  const firstElapsed = scan.minElapsedNs;
  const gnssPoints = scan.gnssPoints;
  const wallPoints = scan.wallPoints;
  const cameraProbes = scan.cameraProbes;

  const gpsTimebase = options.gpsTimebase ?? 'gps-utc';
  const { map: clockMap, clock } = buildClockMap(gnssPoints, wallPoints);
  const map = gpsTimebase === 'gps-utc' ? clockMap : null;

  const gpsSamples = new Map<string, Sample[]>();
  const obdSamples = new Map<string, { samples: Sample[]; unit: string; label: string; pid: string }>();
  const events: SessionEvent[] = [];
  const gpsUnitWarnings = new Set<string>();
  let accepted = 0;
  let rejected = 0;
  let startUtcMs = Number.NaN;
  let nonMonotonic = 0;
  let previousNs = Number.POSITIVE_INFINITY;
  // While rows are processed, sample/event times are stored in raw elapsed
  // nanoseconds; they are shifted by the true origin afterwards because a
  // retimed GPS fix can precede the first logged row by several seconds.
  let originNs = firstElapsed;
  const noteTime = (ns: number) => {
    if (ns < originNs) originNs = ns;
  };
  const shiftsMs: number[] = [];

  const timeOf = (row: Record<string, string>, ns: number): number => {
    if (map == null) return ns;
    const source = (row['source'] ?? '').trim().toLowerCase();
    if (source !== 'gps' && source !== 'lap') return ns;
    const gnssMs = gpsUtcEpochMs(row['gps_utc'], row['iso_utc'], numeric(row['phone_utc_ms']));
    if (gnssMs == null) return ns;
    const resolved = ((gnssMs - map.b) / map.a) * 1e6;
    shiftsMs.push((resolved - ns) / 1e6);
    return resolved;
  };

  const push = (map: Map<string, Sample[]>, id: string, sample: Sample) => {
    const list = map.get(id) ?? [];
    list.push(sample);
    map.set(id, list);
  };

  for (const row of records) {
    const ns = numeric(row['elapsed_ns']);
    if (ns == null) {
      rejected += 1;
      continue;
    }
    if (ns < previousNs) nonMonotonic += 1;
    previousNs = ns;
    const t = timeOf(row, ns);
    const source = (row['source'] ?? '').trim().toLowerCase();

    const utc = numeric(row['phone_utc_ms']);
    if (utc != null && (Number.isNaN(startUtcMs) || utc < startUtcMs)) startUtcMs = utc;

    // Clock reference rows are accepted but produce no channel or event.
    if (source === 'gnss_clock' || source === 'camera_clock') {
      accepted += 1;
      noteTime(ns);
      continue;
    }

    if (source === 'gps') {
      const lat = numeric(row['latitude']);
      const lon = numeric(row['longitude']);
      // A GPS row without a valid fix is not a sample of anything.
      if (lat == null || lon == null || !isValidLatitude(lat) || !isValidLongitude(lon)) {
        rejected += 1;
        continue;
      }
      accepted += 1;
      noteTime(t);
      push(gpsSamples, 'gps.latitude', { t, v: lat });
      push(gpsSamples, 'gps.longitude', { t, v: lon });
      const altitude = numeric(row['altitude_m']);
      if (altitude != null) push(gpsSamples, 'gps.altitude', { t, v: altitude });
      const speedKmh = numeric(row['speed_kmh']);
      if (speedKmh != null) push(gpsSamples, 'gps.speed', { t, v: toCanonical(speedKmh, 'km/h') });
      const heading = numeric(row['heading_deg']);
      if (heading != null) push(gpsSamples, 'gps.heading', { t, v: normalizeDegrees(heading) });
      const satellites = numeric(row['satellites']);
      if (satellites != null) push(gpsSamples, 'gps.satellites', { t, v: satellites });
      const hdop = numeric(row['hdop']);
      if (hdop != null) push(gpsSamples, 'gps.hdop', { t, v: hdop });
      continue;
    }

    if (source === 'obd') {
      const value = numeric(row['obd_value']);
      const rawName = (row['obd_channel'] ?? '').trim();
      const rawUnit = (row['obd_unit'] ?? '').trim();
      if (value == null || rawName === '') {
        rejected += 1;
        continue;
      }
      const unit = resolveUnit(rawUnit);
      if (!unit) {
        if (!gpsUnitWarnings.has(rawUnit)) {
          gpsUnitWarnings.add(rawUnit);
          warnings.push(`OBD channel "${rawName}" uses unrecognised unit "${rawUnit}" and was skipped`);
        }
        rejected += 1;
        continue;
      }
      accepted += 1;
      const id = `obd.${slug(rawName)}`;
      const entry = obdSamples.get(id) ?? {
        samples: [],
        unit: unit.quantity,
        label: rawName,
        pid: (row['obd_pid'] ?? '').trim(),
      };
      entry.samples.push({ t, v: toCanonical(value, unit.id) });
      obdSamples.set(id, entry);
      noteTime(t);
      continue;
    }

    if (source === 'lap') {
      accepted += 1;
      noteTime(t);
      events.push({t,source,kind:'lap',outcome:'',detail:row.detail ?? ''});
      continue;
    }

    if (source === 'camera') {
      const action = (row['camera_action'] ?? '').trim();
      if (action === '') {
        rejected += 1;
        continue;
      }
      accepted += 1;
      noteTime(t);
      events.push({
        t,
        source,
        kind: action,
        outcome: (row['camera_outcome'] ?? '').trim(),
        detail: (row['detail'] ?? '').trim(),
      });
      continue;
    }

    // Unknown sources are kept as events so they stay visible in reports.
    const detail = (row['detail'] ?? '').trim();
    if (source !== '' || detail !== '') {
      events.push({ t, source: source || 'unknown', kind: 'other', outcome: '', detail });
      noteTime(t);
    }
    rejected += 1;
  }

  // Shift every stored time (still raw elapsed ns) into session seconds.
  for (const samples of gpsSamples.values()) {
    for (const sample of samples) sample.t = (sample.t - originNs) / 1e9;
  }
  for (const entry of obdSamples.values()) {
    for (const sample of entry.samples) sample.t = (sample.t - originNs) / 1e9;
  }
  for (const event of events) event.t = (event.t - originNs) / 1e9;

  if (shiftsMs.length > 0) {
    const median = medianOf(shiftsMs);
    warnings.push(
      `GPS samples retimed to their GNSS timestamps via the ${clock.kind === 'gnss' ? 'gnss_clock' : 'phone wall clock'} reference ` +
        `(median shift ${(median / 1000).toFixed(3)} s vs arrival time)`,
    );
  } else if (gpsTimebase === 'gps-utc' && clock.kind === 'none') {
    warnings.push('no gnss_clock or phone-clock rows; GPS samples keep arrival timestamps');
  }

  if (nonMonotonic > 0) {
    warnings.push(`${nonMonotonic} row(s) arrived out of time order; samples were sorted before use`);
  }
  if (events.length > 0) {
    const starts = events.filter((e) => e.kind === 'startCapture').length;
    if (starts > 1) warnings.push(`${starts} camera startCapture events; the nearest to the video timestamp is used as the sync hint`);
  }

  const channels: Series[] = [];
  const gapOverride = options.maxGapSeconds;

  for (const [id, samples] of gpsSamples) {
    const unit = GPS_UNITS[id] ?? 'count';
    channels.push(makeSeries(id, unit, GPS_LABELS[id] ?? id, 'gps', samples, gapOverride));
  }
  for (const [id, entry] of obdSamples) {
    channels.push(
      makeSeries(id, canonicalOf(entry.unit), entry.label, `obd${entry.pid ? `:${entry.pid}` : ''}`, entry.samples, gapOverride),
    );
  }

  const spanSeconds = channels.reduce((max, c) => {
    const end = Number.isNaN(c.lastTime) ? 0 : c.lastTime;
    return Math.max(max, end);
  }, 0);

  const report = buildReport('citius-csv', records.length, accepted, rejected, warnings, channels);
  const session = new Session({
    channels,
    events,
    startUtcMs,
    spanSeconds,
    report,
    originElapsedNs: originNs,
    clock,
    cameraProbes,
    clockMap,
    cameraTimeZoneSeconds: readCameraTimeZoneSeconds(records),
  });
  if (options.noDerived) return session;
  return withDerivedChannels(session);
}

/**
 * One pass over the parsed rows collecting clock-reference points and camera
 * clock probes — the shared input to `buildClockMap` for every caller so the
 * fit is never re-derived differently.
 */
function scanTimingRows(records: Array<Record<string, string>>): {
  minElapsedNs: number | null;
  gnssPoints: GnssPoint[];
  wallPoints: GnssPoint[];
  cameraProbes: CameraProbe[];
} {
  let minElapsedNs: number | null = null;
  const gnssPoints: GnssPoint[] = [];
  const wallPoints: GnssPoint[] = [];
  const cameraProbes: CameraProbe[] = [];
  for (const row of records) {
    const ns = numeric(row['elapsed_ns']);
    if (ns == null) continue;
    if (minElapsedNs == null || ns < minElapsedNs) minElapsedNs = ns;
    const utc = numeric(row['phone_utc_ms']);
    if (utc != null) wallPoints.push({ elapsedMs: ns / 1e6, utcMs: utc });
    const source = (row['source'] ?? '').trim().toLowerCase();
    if (source === 'gnss_clock') {
      const utcMs = numeric(row['gnss_utc_ms']);
      if (utcMs != null) gnssPoints.push({ elapsedMs: ns / 1e6, utcMs });
    } else if (source === 'camera_clock') {
      const mediaTime = numeric(row['camera_media_time']);
      if (mediaTime != null) {
        cameraProbes.push({
          elapsedNs: ns,
          mediaTime,
          rttMs: numeric(row['probe_rtt_ms']) ?? Number.NaN,
          phase: (row['detail'] ?? '').trim(),
        });
      }
    }
  }
  return { minElapsedNs, gnssPoints, wallPoints, cameraProbes };
}

/**
 * Fit utcMs = a * elapsedMs + b from gnss_clock reference points. Robust:
 * points whose residual exceeds max(3*MAD, 5 ms) are dropped and the line is
 * refit once. With a single point (or a span under 10 s) a slope-1 line
 * through the median offset is used instead. With no gnss_clock rows, the
 * per-row phone wall clock provides a weaker slope-1 fallback.
 */
export function buildClockMap(
  gnssPoints: GnssPoint[],
  wallPoints: GnssPoint[],
  enabled = true,
): { map: ClockMap | null; clock: ClockInfo } {
  if (!enabled) return { map: null, clock: { kind: 'none', points: 0 } };
  if (gnssPoints.length > 0) {
    const span = Math.max(...gnssPoints.map((p) => p.elapsedMs)) - Math.min(...gnssPoints.map((p) => p.elapsedMs));
    if (gnssPoints.length < 2 || span < 10_000) {
      const offsets = gnssPoints.map((p) => p.utcMs - p.elapsedMs);
      return { map: { a: 1, b: medianOf(offsets) }, clock: { kind: 'gnss', points: gnssPoints.length } };
    }
    let fit = leastSquares(gnssPoints);
    const residuals = gnssPoints.map((p) => p.utcMs - (fit.a * p.elapsedMs + fit.b));
    const mad = medianOf(residuals.map((r) => Math.abs(r - medianOf(residuals))));
    const limit = Math.max(3 * mad, 5);
    const kept = gnssPoints.filter((p, i) => Math.abs(residuals[i] - medianOf(residuals)) <= limit);
    if (kept.length >= 2 && kept.length < gnssPoints.length) fit = leastSquares(kept);
    const residualMs = Math.max(...kept.map((p) => Math.abs(p.utcMs - (fit.a * p.elapsedMs + fit.b))));
    return { map: fit, clock: { kind: 'gnss', points: kept.length, residualMs } };
  }
  if (wallPoints.length > 0) {
    const offsets = wallPoints.map((p) => p.utcMs - p.elapsedMs);
    return {
      map: { a: 1, b: medianOf(offsets) },
      clock: { kind: 'phone-wall-clock', points: wallPoints.length },
    };
  }
  return { map: null, clock: { kind: 'none', points: 0 } };
}

function leastSquares(points: GnssPoint[]): ClockMap {
  const n = points.length;
  let sx = 0;
  let sy = 0;
  for (const p of points) {
    sx += p.elapsedMs;
    sy += p.utcMs;
  }
  const mx = sx / n;
  const my = sy / n;
  let sxx = 0;
  let sxy = 0;
  for (const p of points) {
    const dx = p.elapsedMs - mx;
    sxx += dx * dx;
    sxy += dx * (p.utcMs - my);
  }
  const a = sxx > 0 ? sxy / sxx : 1;
  return { a, b: my - a * mx };
}

function medianOf(values: number[]): number {
  const sorted = [...values].sort((x, y) => x - y);
  const mid = Math.floor(sorted.length / 2);
  return sorted.length % 2 === 0 ? (sorted[mid - 1] + sorted[mid]) / 2 : sorted[mid];
}

/**
 * Epoch ms of a GPS fix from its `gps_utc` time-of-day ("HHMMSS.sss") and the
 * row's `iso_utc` (or `phone_utc_ms`) for the date. A mismatch over 12 h
 * against the phone clock is treated as a midnight rollover and shifted a day.
 */
export function gpsUtcEpochMs(
  gpsUtc: string | undefined,
  isoUtc: string | undefined,
  phoneUtcMs: number | null,
): number | null {
  const match = /^\s*(\d{2})(\d{2})(\d{2}(?:\.\d+)?)\s*$/.exec(gpsUtc ?? '');
  if (!match) return null;
  const msOfDay =
    Number(match[1]) * 3_600_000 + Number(match[2]) * 60_000 + Number(match[3]) * 1000;
  let dateMs: number | null = null;
  const parsed = Date.parse(isoUtc ?? '');
  if (Number.isFinite(parsed)) {
    const d = new Date(parsed);
    dateMs = Date.UTC(d.getUTCFullYear(), d.getUTCMonth(), d.getUTCDate());
  } else if (phoneUtcMs != null) {
    const d = new Date(phoneUtcMs);
    dateMs = Date.UTC(d.getUTCFullYear(), d.getUTCMonth(), d.getUTCDate());
  }
  if (dateMs == null) return null;
  let epoch = dateMs + msOfDay;
  if (phoneUtcMs != null) {
    // Snap to the nearest whole day: covers midnight rollover and any phone
    // clock skew, since gps_utc carries no date of its own.
    epoch += Math.round((phoneUtcMs - epoch) / 86_400_000) * 86_400_000;
  }
  return epoch;
}

/**
 * Per-row resolved session times (seconds), exported so `cli sync` can emit
 * retimed rows without re-deriving the clock model. Entries follow `records`;
 * rows without a usable elapsed_ns map to null. `clockMap` is the same fit the
 * `Session` carries, for callers that also need elapsed_ns → UTC mapping.
 */
export function sessionRowTimes(
  text: string,
  options: SessionOptions = {},
): { times: Array<number | null>; originElapsedNs: number; clockMap: ClockMap | null } {
  const { records } = parseCsvObjects(text);
  const { minElapsedNs, gnssPoints, wallPoints } = scanTimingRows(records);
  if (minElapsedNs == null) throw new Error('session CSV has no usable elapsed_ns values');
  const firstElapsed = minElapsedNs;
  const { map } = buildClockMap(gnssPoints, wallPoints, (options.gpsTimebase ?? 'gps-utc') === 'gps-utc');

  const resolved = records.map((row) => {
    const ns = numeric(row['elapsed_ns']);
    if (ns == null) return null;
    if (map != null && ['gps', 'lap'].includes((row['source'] ?? '').trim().toLowerCase())) {
      const gnssMs = gpsUtcEpochMs(row['gps_utc'], row['iso_utc'], numeric(row['phone_utc_ms']));
      if (gnssMs != null) return ((gnssMs - map.b) / map.a) * 1e6;
    }
    return ns;
  });
  let origin = firstElapsed;
  for (const ns of resolved) {
    if (ns != null && ns < origin) origin = ns;
  }
  return {
    times: resolved.map((ns) => (ns == null ? null : (ns - origin) / 1e9)),
    originElapsedNs: origin,
    clockMap: map,
  };
}

const GPS_UNITS: Record<string, string> = {
  'gps.latitude': 'deg',
  'gps.longitude': 'deg',
  'gps.altitude': 'm',
  'gps.speed': 'm/s',
  'gps.heading': 'deg',
  'gps.satellites': 'count',
  'gps.hdop': 'ratio',
};

const GPS_LABELS: Record<string, string> = {
  'gps.latitude': 'Latitude',
  'gps.longitude': 'Longitude',
  'gps.altitude': 'Altitude',
  'gps.speed': 'Speed',
  'gps.heading': 'Heading',
  'gps.satellites': 'Satellites',
  'gps.hdop': 'HDOP',
};

function canonicalOf(quantity: string): string {
  return ({
    speed: 'm/s',
    distance: 'm',
    temperature: 'degC',
    pressure: 'kPa',
    angle: 'deg',
    duration: 's',
    ratio: 'ratio',
    acceleration: 'm/s2',
    percent: '%',
    rpm: 'rpm',
    count: 'count',
  } as Record<string, string>)[quantity] ?? 'count';
}

function slug(name: string): string {
  return name
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, '_')
    .replace(/^_+|_+$/g, '');
}

function makeSeries(
  id: string,
  unit: string,
  label: string,
  source: string,
  samples: Sample[],
  gapOverride?: number,
): Series {
  const base = new Series({ id, unit, label, source }, samples);
  const nominal = base.nominalInterval;
  const inferred = Number.isFinite(nominal) ? Math.max(nominal * 3, 0.3) : Number.POSITIVE_INFINITY;
  const maxGapSeconds = gapOverride ?? inferred;
  // Rebuild so the gap threshold applies to queries.
  return new Series({ id, unit, label, source, maxGapSeconds }, samples);
}

function buildReport(
  format: IngestReport['format'],
  rows: number,
  accepted: number,
  rejected: number,
  warnings: string[],
  channels: Series[],
): IngestReport {
  const channelReports: ChannelReport[] = channels.map((c) => {
    const span = c.lastTime - c.firstTime;
    return {
      id: c.id,
      unit: c.unit,
      samples: c.length,
      rateHz: span > 0 ? (c.length - 1) / span : Number.NaN,
      gaps: c.gaps(Math.max(c.maxGapSeconds, 0.3)),
    };
  });
  return { format, rows, accepted, rejected, warnings, channels: channelReports };
}

/**
 * Add channels computed from measured ones. Derived channels are always
 * prefixed `derived.` so a layout can never present one as raw sensor data.
 */
export function withDerivedChannels(session: Session): Session {
  const channels = [...session.channels.values()];
  const distance = buildDistanceChannel(session);
  if (distance) channels.push(distance);
  const accel = buildAccelerationChannel(session);
  if (accel) channels.push(accel);
  const topSpeed = buildTopSpeedChannel(session);
  if (topSpeed) channels.push(topSpeed);
  const avgSpeed = buildAvgSpeedChannel(session);
  if (avgSpeed) channels.push(avgSpeed);
  const lateralAccel = buildLateralAccelerationChannel(session);
  if (lateralAccel) channels.push(lateralAccel);

  const report: IngestReport = {
    ...session.report,
    channels: channels.map((c) => {
      const span = c.lastTime - c.firstTime;
      return {
        id: c.id,
        unit: c.unit,
        samples: c.length,
        rateHz: span > 0 ? (c.length - 1) / span : Number.NaN,
        gaps: [],
      };
    }),
  };
  return new Session({
    channels,
    events: session.events,
    startUtcMs: session.startUtcMs,
    spanSeconds: session.spanSeconds,
    report,
    originElapsedNs: session.originElapsedNs,
    clock: session.clock,
    cameraProbes: session.cameraProbes,
    clockMap: session.clockMap,
    cameraTimeZoneSeconds: session.cameraTimeZoneSeconds,
  });
}

/** Cumulative ground distance from consecutive GPS fixes. */
export function buildDistanceChannel(session: Session): Series | null {
  const lat = session.channel('gps.latitude');
  const lon = session.channel('gps.longitude');
  if (!lat || !lon || lat.isEmpty) return null;
  const samples: Sample[] = [];
  let total = 0;
  let prev: { lat: number; lon: number; t: number } | null = null;
  for (let i = 0; i < lat.length; i += 1) {
    const t = lat.times[i];
    const lonValue = lon.at(t);
    if (lonValue == null) continue;
    const here = { lat: lat.values[i], lon: lonValue, t };
    if (prev) {
      const dt = here.t - prev.t;
      if (dt > 0 && dt <= Math.max(lat.maxGapSeconds, 1)) {
        total += haversineMeters(prev, here);
      }
      // A gap does not invent distance.
    }
    samples.push({ t, v: total });
    prev = here;
  }
  if (samples.length < 2) return null;
  return new Series(
    { id: 'derived.distance', unit: 'm', label: 'Distance', source: 'derived from gps', maxGapSeconds: lat.maxGapSeconds },
    samples,
  );
}

function haversineMeters(a: { lat: number; lon: number }, b: { lat: number; lon: number }): number {
  const R = 6371008.8;
  const dLat = ((b.lat - a.lat) * Math.PI) / 180;
  const dLon = ((b.lon - a.lon) * Math.PI) / 180;
  const lat1 = (a.lat * Math.PI) / 180;
  const lat2 = (b.lat * Math.PI) / 180;
  const h = Math.sin(dLat / 2) ** 2 + Math.cos(lat1) * Math.cos(lat2) * Math.sin(dLon / 2) ** 2;
  return 2 * R * Math.asin(Math.min(1, Math.sqrt(h)));
}

/**
 * Longitudinal acceleration from GPS speed, smoothed over `windowSeconds`.
 * GPS speed noise makes a raw derivative unusable; the smoothing window is
 * recorded in the channel label so the value is never mistaken for raw data.
 */
export function buildAccelerationChannel(session: Session, windowSeconds = 0.8): Series | null {
  const speed = session.channel('gps.speed');
  if (!speed || speed.length < 4) return null;
  const samples: Sample[] = [];
  for (let i = 1; i < speed.length; i += 1) {
    const t = speed.times[i];
    const a = speed.at(t - windowSeconds);
    const b = speed.values[i];
    if (a == null) continue;
    const dt = windowSeconds;
    samples.push({ t, v: (b - a) / dt });
  }
  if (samples.length < 2) return null;
  return new Series(
    {
      id: 'derived.accel',
      unit: 'm/s2',
      label: `Longitudinal accel (${windowSeconds.toFixed(1)} s window)`,
      source: 'derived from gps.speed',
      maxGapSeconds: speed.maxGapSeconds,
    },
    samples,
  );
}

/** Running maximum of GPS speed, in canonical m/s. */
export function buildTopSpeedChannel(session: Session): Series | null {
  const speed = session.channel('gps.speed');
  if (!speed || speed.isEmpty) return null;
  const samples: Sample[] = [];
  let top = Number.NEGATIVE_INFINITY;
  for (let i = 0; i < speed.length; i += 1) {
    if (speed.values[i] > top) top = speed.values[i];
    samples.push({ t: speed.times[i], v: top });
  }
  return new Series(
    {
      id: 'derived.speed_top',
      unit: 'm/s',
      label: 'Top speed',
      source: 'derived from gps.speed',
      maxGapSeconds: speed.maxGapSeconds,
    },
    samples,
  );
}

/** Time-weighted running average of GPS speed, in canonical m/s. */
export function buildAvgSpeedChannel(session: Session): Series | null {
  const speed = session.channel('gps.speed');
  if (!speed || speed.length < 2) return null;
  const samples: Sample[] = [];
  let weighted = 0;
  let totalTime = 0;
  let prevT = speed.times[0];
  let prevV = speed.values[0];
  samples.push({ t: prevT, v: prevV });
  for (let i = 1; i < speed.length; i += 1) {
    const t = speed.times[i];
    const v = speed.values[i];
    const dt = t - prevT;
    if (dt > 0 && dt <= speed.maxGapSeconds) {
      weighted += ((prevV + v) / 2) * dt;
      totalTime += dt;
    }
    if (totalTime > 0) samples.push({ t, v: weighted / totalTime });
    prevT = t;
    prevV = v;
  }
  return new Series(
    {
      id: 'derived.speed_avg',
      unit: 'm/s',
      label: 'Average speed',
      source: 'derived from gps.speed',
      maxGapSeconds: speed.maxGapSeconds,
    },
    samples,
  );
}

/**
 * Lateral acceleration from speed and heading rate, in canonical m/s^2.
 * GPS heading is noisy, so the heading rate is measured over a smoothing
 * window; the window length is recorded in the channel label.
 */
export function buildLateralAccelerationChannel(session: Session, windowSeconds = 0.8): Series | null {
  const heading = session.channel('gps.heading');
  const speed = session.channel('gps.speed');
  if (!heading || !speed || heading.length < 4) return null;
  const samples: Sample[] = [];
  for (let i = 1; i < heading.length; i += 1) {
    const t = heading.times[i];
    const h0 = heading.at(t - windowSeconds);
    if (h0 == null) continue;
    const v = speed.at(t);
    if (v == null) continue;
    const deltaDeg = normalizeDegreesDelta(heading.values[i] - h0);
    const omega = (deltaDeg * Math.PI) / 180 / windowSeconds;
    samples.push({ t, v: v * omega });
  }
  if (samples.length < 2) return null;
  return new Series(
    {
      id: 'derived.lateral_accel',
      unit: 'm/s2',
      label: `Lateral accel (${windowSeconds.toFixed(1)} s window)`,
      source: 'derived from gps.heading',
      maxGapSeconds: speed.maxGapSeconds,
    },
    samples,
  );
}

function normalizeDegreesDelta(delta: number): number {
  let d = delta;
  while (d > 180) d -= 360;
  while (d < -180) d += 360;
  return d;
}

export const SESSION_GPS_COLUMNS = GPS_COLUMNS;

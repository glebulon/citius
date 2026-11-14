/**
 * Ready-to-use exports for third-party tools.
 *
 * Pure string builders fed by already-parsed session rows and resolved times,
 * so they stay unit-testable and free of filesystem (and canvas) imports.
 *
 * - `raceRenderCsv` ports the app's RaceRenderCsv.kt converter to the unified
 *   session CSV, with Time rebased so 0 is video frame 0.
 * - `sessionGpxPoints` + `gpxTrackXml` emit a GPX 1.1 track whose <time> values
 *   can be shifted onto the camera's wall clock so Insta360 Studio and VIRB
 *   Edit align the track against the video's creation timestamp with no
 *   manual offset.
 */

import { csvField, csvRow, numeric } from '../core/csv.ts';
import { isValidLatitude, isValidLongitude } from '../core/geo.ts';
import { gpsUtcEpochMs, type ClockMap } from './session.ts';
import { sessionObdSamples, type ObdSample } from './obd.ts';
import { readLapTimings, lapEpochTimings, lapAt, lapDuration, lapDurationTag, type LapTiming } from './laps.ts';

const MPH_PER_KMH = 1 / 1.609344;
const STANDARD_GRAVITY = 9.80665;

/** Recorded acceleration only. Convert units when one representation is missing. */
function acceleration(row: Record<string, string>, axis: 'lateral' | 'longitudinal') {
  const mps2 = numeric(row[`accel_${axis}_mps2`]);
  const g = numeric(row[`accel_${axis}_g`]);
  return {
    mps2: mps2 ?? (g == null ? null : g * STANDARD_GRAVITY),
    g: g ?? (mps2 == null ? null : mps2 / STANDARD_GRAVITY),
  };
}

/**
 * Original rows plus `session_time_s`/`video_time_s` appended, sorted by
 * resolved session time. `times[i]` is row i's session time (seconds).
 */
export function annotatedCsv(
  header: string[],
  rows: string[][],
  times: Array<number | null>,
  offsetSeconds: number,
): string {
  const body = rows.map((row, i) => ({ row, t: times[i] ?? null }));
  body.sort((a, b) => (a.t ?? Number.POSITIVE_INFINITY) - (b.t ?? Number.POSITIVE_INFINITY));
  const lines = [[...header, 'session_time_s', 'video_time_s'].map(csvField).join(',')];
  for (const { row, t } of body) {
    const sessionTime = t == null ? '' : t.toFixed(6);
    const videoTime = t == null ? '' : (t - offsetSeconds).toFixed(6);
    lines.push([...row, sessionTime, videoTime].map(csvField).join(','));
  }
  return `${lines.join('\n')}\n`;
}

/**
 * A drop-in session CSV whose `elapsed_ns` is rebased so video frame 0 is
 * time zero — anything reading it needs offset 0. Rows without a resolvable
 * time keep their original elapsed_ns.
 */
export function syncedCsv(
  header: string[],
  rows: string[][],
  times: Array<number | null>,
  offsetSeconds: number,
): string {
  const elapsedCol = header.indexOf('elapsed_ns');
  if (elapsedCol < 0) throw new Error('session CSV has no elapsed_ns column');
  const offsetNs = Math.round(offsetSeconds * 1e9);
  const body = rows.map((row, i) => {
    const t = times[i];
    if (t == null) return { row, ns: Number(row[elapsedCol]) };
    const ns = Math.round(t * 1e9 - offsetNs);
    return { row: [...row.slice(0, elapsedCol), String(ns), ...row.slice(elapsedCol + 1)], ns };
  });
  body.sort(
    (a, b) =>
      (Number.isFinite(a.ns) ? a.ns : Number.POSITIVE_INFINITY) -
      (Number.isFinite(b.ns) ? b.ns : Number.POSITIVE_INFINITY),
  );
  const lines = [header.map(csvField).join(',')];
  for (const { row } of body) lines.push(row.map(csvField).join(','));
  return `${lines.join('\n')}\n`;
}

/** Export kinds shared by the CLI flags and the `/api/export` endpoint. */
export type ExportType = 'table' | 'synced' | 'racerender' | 'gpx' | 'gpx-utc';

export interface ExportContext {
  header: string[];
  rows: string[][];
  records: Array<Record<string, string>>;
  /** Per-row session seconds, aligned with `rows`/`records`. */
  times: Array<number | null>;
  clockMap: ClockMap | null;
  offsetSeconds: number;
  syncMethod: string;
  /** Camera wall-clock UTC at video frame 0 (trailer), or null. */
  cameraUtcMs: number | null;
  /** UTC ms of video frame 0 on the phone/session clock map, or null. */
  frame0UtcMs: number | null;
  videoName: string;
}

/**
 * Produce an export payload. `gpx` is written on the camera's wall clock when
 * both the trailer's camera UTC and the session's UTC mapping are known
 * (cameraUtcMs − frame0UtcMs per point); the note says what happened.
 */
export function buildExport(
  type: ExportType,
  ctx: ExportContext,
): { content: string; note: string } {
  switch (type) {
    case 'table':
      return {
        content: annotatedCsv(ctx.header, ctx.rows, ctx.times, ctx.offsetSeconds),
        note: `${ctx.rows.length} rows`,
      };
    case 'synced':
      return {
        content: syncedCsv(ctx.header, ctx.rows, ctx.times, ctx.offsetSeconds),
        note: `${ctx.rows.length} rows, video-time elapsed_ns, use offset 0`,
      };
    case 'racerender':
      return {
        content: raceRenderCsv(ctx.records, ctx.times, {
          offsetSeconds: ctx.offsetSeconds,
          method: ctx.syncMethod,
        }),
        note: 'RaceRender data, Time 0 = video frame 0',
      };
    case 'gpx':
    case 'gpx-utc': {
      const points = sessionGpxPoints(ctx.records, ctx.clockMap);
      let shiftMs = 0;
      let note = `${points.length} track points, true UTC`;
      if (type === 'gpx') {
        if (ctx.cameraUtcMs != null && ctx.frame0UtcMs != null) {
          shiftMs = ctx.cameraUtcMs - ctx.frame0UtcMs;
          note = `${points.length} track points, camera-clock shift ${(shiftMs / 1000).toFixed(3)} s`;
        } else {
          note = `${points.length} track points, true UTC (${ctx.cameraUtcMs == null ? 'camera clock unknown' : 'no UTC mapping for frame 0'})`;
        }
      }
      return { content: gpxTrackXml(points, ctx.videoName, shiftMs, sessionObdSamples(ctx.records, ctx.clockMap), lapEpochTimings(ctx.records)), note };
    }
  }
}

/** US-locale fixed decimals — deterministic, matching String.format %.*f. */
function fmt(value: number, decimals: number): string {
  return value.toFixed(decimals);
}

interface GpsState {
  latitude: string;
  longitude: string;
  altitude: string;
  speedMph: string;
  heading: string;
  xG: string;
  yG: string;
}

interface Entry {
  /** Session time in seconds. */
  t: number;
  gps?: GpsState;
  obdColumn?: string;
  obdValue?: string;
}

export interface RaceRenderSync {
  /** Session time (seconds) shown at video frame 0. */
  offsetSeconds: number;
  /** Sync method label recorded in the header comment. */
  method: string;
}

/** Use RaceRender's recognized names without losing units on custom OBD fields. */
function raceRenderObdColumn(channel: string, unit: string): string {
  const name = channel.trim().toLowerCase();
  let recognized: string | null = null;
  if (['rpm', 'engine rpm', 'engine speed'].includes(name) && unit.toLowerCase() === 'rpm') recognized = 'RPM';
  if (['throttle', 'throttle position'].includes(name) && unit === '%') recognized = 'Throttle';
  if (['gear', 'current gear'].includes(name) && unit === '') recognized = 'Gear';
  if (['speed', 'vehicle speed'].includes(name)) {
    if (unit === 'km/h') recognized = 'KPH';
    if (unit.toLowerCase() === 'mph') recognized = 'MPH';
    if (unit === 'm/s') recognized = 'Speed (m/s)';
  }
  return `${recognized ?? (unit === '' ? channel : `${channel} (${unit})`)} *OBD`;
}

/**
 * Convert parsed unified-CSV rows to RaceRender's data file format
 * (https://racerender.com/Developer/DataFormat.html).
 *
 * `records`/`times` come from `parseCsvObjects` and `sessionRowTimes` on the
 * same text, so row i's session time is `times[i]` (retimed GPS included).
 * `Time = session time − sync.offsetSeconds`, so Time 0 is video frame 0 and
 * pre-roll rows go negative.
 *
 * Rows sharing one time are merged; GPS and OBD values carry forward
 * independently so each stream interpolates on its own. Acceleration is emitted
 * only on GPS updates, never held onto intervening OBD-only rows. Rows before the first
 * GPS fix are dropped so no position ever reads as 0,0. `gnss_clock` and
 * `camera_clock` rows are ignored entirely, and with no OBD rows the
 * `OBD_Update`/`*OBD` columns are omitted.
 */
export function raceRenderCsv(
  records: Array<Record<string, string>>,
  times: Array<number | null>,
  sync: RaceRenderSync,
): string {
  const entries: Entry[] = [];
  const laps=readLapTimings(records,times);
  const cameraEvents: Array<{ t: number; label: string }> = [];
  const obdColumns = new Set<string>();

  for (let i = 0; i < records.length; i += 1) {
    const t = times[i];
    if (t == null) continue;
    const row = records[i];
    const source = (row['source'] ?? '').trim().toLowerCase();
    if (source === 'gps') {
      const latitude = row['latitude'] ?? '';
      const longitude = row['longitude'] ?? '';
      if (latitude === '' || longitude === '') continue;
      const kmh = numeric(row['speed_kmh']);
      entries.push({
        t,
        gps: {
          latitude,
          longitude,
          altitude: row['altitude_m'] ?? '',
          speedMph: kmh == null ? '' : fmt(kmh * MPH_PER_KMH, 2),
          heading: row['heading_deg'] ?? '',
          xG: acceleration(row, 'longitudinal').g?.toString() ?? '',
          yG: acceleration(row, 'lateral').g?.toString() ?? '',
        },
      });
    } else if (source === 'obd') {
      const rawChannel = row['obd_channel'] ?? '';
      const channel = rawChannel === '' ? `PID ${row['obd_pid'] ?? ''}` : rawChannel;
      const unit = row['obd_unit'] ?? '';
      const column = raceRenderObdColumn(channel, unit);
      obdColumns.add(column);
      entries.push({ t, obdColumn: column, obdValue: row['obd_value'] ?? '' });
    } else if (source === 'camera') {
      cameraEvents.push({ t, label: `${row['camera_action'] ?? ''} ${row['camera_outcome'] ?? ''}`.trim() });
    }
    // gnss_clock / camera_clock and unknown sources produce no rows.
  }

  for(const lap of laps) for(const t of [lap.start,lap.end])
    if(t!=null && !entries.some(entry=>entry.t===t)) entries.push({t});
  entries.sort((a, b) => a.t - b.t);
  cameraEvents.sort((a, b) => a.t - b.t);
  const seconds = (t: number) => fmt(t - sync.offsetSeconds, 3);

  const lines: string[] = [];
  lines.push('# RaceRender Data');
  lines.push('# Generated by citius overlay; Time = seconds since video frame 0');
  for (const event of cameraEvents) {
    lines.push(`# Camera ${event.label} at Time ${seconds(event.t)}`);
  }
  lines.push(`# Video frame 0 at Time 0 (offset ${sync.offsetSeconds.toFixed(3)} s, method ${sync.method})`);
  if(laps[0]?.index===1 && entries[0] && laps[0].start>entries[0].t)
    lines.push(lapDurationTag(0,laps[0].start-entries[0].t));
  for(const lap of laps) if(lap.end!=null) lines.push(lapDurationTag(lap.index,lapDuration(lap)));

  const obdList = [...obdColumns];
  const heading: Array<string | number> = [
    'Time',
    'GPS_Update',
    'Latitude',
    'Longitude',
    'Altitude',
    'MPH',
    'Heading',
    'X',
    'Y',
  ];
  if (obdList.length > 0) heading.push('OBD_Update', ...obdList);
  if(laps.length) heading.push('Lap','Lap Time');
  lines.push(csvRow(heading));

  let gps: GpsState | null = null;
  const obd = new Map<string, string>();
  let i = 0;
  while (i < entries.length) {
    const t = entries[i].t;
    let gpsUpdate = false;
    let obdUpdate = false;
    while (i < entries.length && entries[i].t === t) {
      const entry = entries[i];
      i += 1;
      if (entry.gps != null) {
        gps = entry.gps;
        gpsUpdate = true;
      }
      if (entry.obdColumn != null) {
        obd.set(entry.obdColumn, entry.obdValue ?? '');
        obdUpdate = true;
      }
    }
    if (gps == null) continue; // no fix yet — drop the row entirely
    const row: Array<string | number> = [
      seconds(t),
      gpsUpdate ? 1 : 0,
      gps.latitude,
      gps.longitude,
      gps.altitude,
      gps.speedMph,
      gps.heading,
      gpsUpdate ? gps.xG : '',
      gpsUpdate ? gps.yG : '',
    ];
    if (obdList.length > 0) {
      row.push(obdUpdate ? 1 : 0);
      for (const column of obdList) row.push(obd.get(column) ?? '');
    }
    if(laps.length) {
      const timing=lapAt(laps,t), last=laps.findLast(lap=>lap.start<=t+1e-8);
      row.push(last?.end!=null && t>=last.end-1e-8 ? last.index+1:timing.index,
        timing.elapsed==null ? '':timing.elapsed.toFixed(6));
    }
    lines.push(csvRow(row));
  }
  return `${lines.join('\n')}\n`;
}

/** One GPX trackpoint; `timeMs` is true UTC unless shifted at write time. */
export interface GpxPoint {
  timeMs: number;
  lat: number;
  lon: number;
  /** Metres, from altitude_m. */
  ele?: number;
  /** m/s, converted from speed_kmh. */
  speedMs?: number;
  /** Degrees, from heading_deg. */
  courseDeg?: number;
  /** Recorded lateral/longitudinal acceleration, in m/s² and standard g. */
  accelLateralMps2?: number;
  accelLateralG?: number;
  accelLongitudinalMps2?: number;
  accelLongitudinalG?: number;
}

/**
 * One point per GPS row that carries a fix. The fix's true UTC is its own
 * GNSS timestamp (`gps_utc` resolved against `iso_utc`, same as retiming);
 * without it the elapsed time is mapped through the session clock fit, and
 * finally `phone_utc_ms` is used. Rows with no time base at all are skipped.
 */
export function sessionGpxPoints(
  records: Array<Record<string, string>>,
  clockMap: ClockMap | null,
): GpxPoint[] {
  const points: GpxPoint[] = [];
  for (const row of records) {
    if ((row['source'] ?? '').trim().toLowerCase() !== 'gps') continue;
    const lat = numeric(row['latitude']);
    const lon = numeric(row['longitude']);
    if (lat == null || lon == null || !isValidLatitude(lat) || !isValidLongitude(lon)) continue;
    const phoneUtcMs = numeric(row['phone_utc_ms']);
    let timeMs = gpsUtcEpochMs(row['gps_utc'], row['iso_utc'], phoneUtcMs);
    if (timeMs == null && clockMap != null) {
      const ns = numeric(row['elapsed_ns']);
      if (ns != null) timeMs = clockMap.a * (ns / 1e6) + clockMap.b;
    }
    if (timeMs == null) timeMs = phoneUtcMs;
    if (timeMs == null) continue;
    const point: GpxPoint = { timeMs, lat, lon };
    const ele = numeric(row['altitude_m']);
    if (ele != null) point.ele = ele;
    const speedKmh = numeric(row['speed_kmh']);
    if (speedKmh != null) point.speedMs = speedKmh / 3.6;
    const course = numeric(row['heading_deg']);
    if (course != null) point.courseDeg = course;
    const lateral = acceleration(row, 'lateral');
    const longitudinal = acceleration(row, 'longitudinal');
    if (lateral.mps2 != null) point.accelLateralMps2 = lateral.mps2;
    if (lateral.g != null) point.accelLateralG = lateral.g;
    if (longitudinal.mps2 != null) point.accelLongitudinalMps2 = longitudinal.mps2;
    if (longitudinal.g != null) point.accelLongitudinalG = longitudinal.g;
    points.push(point);
  }
  points.sort((a, b) => a.timeMs - b.timeMs);
  return points;
}

function esc(text: string): string {
  return text
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&apos;');
}

/** Trim trailing zeros from a fixed-decimal rendering ("10.500" → "10.5"). */
function trimmed(value: number, decimals: number): string {
  const s = value.toFixed(decimals);
  if (!s.includes('.')) return s;
  const t = s.replace(/0+$/, '').replace(/\.$/, '');
  return t === '-0' ? '0' : t;
}

/**
 * Serialise points as a GPX 1.1 track. `offsetMs` shifts every <time> — pass
 * `cameraUtcMs − frame0UtcMs` to write the track on the camera's wall clock
 * (what Insta360 Studio / VIRB Edit align against the video's creation
 * timestamp), or 0 for true UTC.
 */
export function gpxTrackXml(points: GpxPoint[], name: string, offsetMs = 0, obd: ObdSample[] = [], laps: LapTiming[] = []): string {
  const lines: string[] = [
    '<?xml version="1.0" encoding="UTF-8"?>',
    '<gpx version="1.1" creator="citius-overlay"' +
      ' xmlns="http://www.topografix.com/GPX/1/1"' +
      ' xmlns:citius="urn:citius:telemetry:1"' +
      ' xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"' +
      ' xsi:schemaLocation="http://www.topografix.com/GPX/1/1 http://www.topografix.com/GPX/1/1/gpx.xsd">',
    `  <metadata><name>${esc(name)}</name></metadata>`,
    `  <trk><name>${esc(name)}</name>`,
    '    <trkseg>',
  ];
  for (const point of points) {
    lines.push(`      <trkpt lat="${point.lat}" lon="${point.lon}">`);
    if (point.ele != null) lines.push(`        <ele>${trimmed(point.ele, 3)}</ele>`);
    const when = new Date(Math.round(point.timeMs + offsetMs));
    lines.push(`        <time>${when.toISOString()}</time>`);
    const extensions: string[] = [];
    if (point.speedMs != null) extensions.push(`<citius:speed>${trimmed(point.speedMs, 3)}</citius:speed>`);
    if (point.courseDeg != null) extensions.push(`<citius:course>${trimmed(point.courseDeg, 3)}</citius:course>`);
    for (const [name, value] of [
      ['accel_lateral_mps2', point.accelLateralMps2],
      ['accel_lateral_g', point.accelLateralG],
      ['accel_longitudinal_mps2', point.accelLongitudinalMps2],
      ['accel_longitudinal_g', point.accelLongitudinalG],
    ] as const) {
      if (value != null && Number.isFinite(value)) {
        extensions.push(`<citius:${name}>${trimmed(value, 9)}</citius:${name}>`);
      }
    }
    if (extensions.length > 0) lines.push(`        <extensions>${extensions.join('')}</extensions>`);
    lines.push('      </trkpt>');
  }
  lines.push('    </trkseg>', '  </trk>');
  if (obd.length || laps.length) {
    lines.push('  <extensions><citius:obd>');
    for (const sample of obd) {
      const time = new Date(Math.round(sample.timeMs + offsetMs)).toISOString();
      lines.push(`    <citius:sample time="${time}" pid="${esc(sample.pid)}" channel="${esc(sample.channel)}" unit="${esc(sample.unit)}" value="${sample.value}"${sample.latencyMs == null ? '' : ` latency_ms="${sample.latencyMs}"`}/>`);
    }
    lines.push('  </citius:obd>');
    if(laps.length) lines.push(`<citius:laps>${laps.map(lap=>`<citius:lap index="${lap.index}" start_ms="${lap.start+offsetMs}"${lap.duration==null?'':` duration_s="${lap.duration}"`}${lap.end==null?'':` end_ms="${lap.end+offsetMs}"`}/>`).join('')}</citius:laps>`);
    lines.push('</extensions>');
  }
  lines.push('</gpx>');
  return `${lines.join('\n')}\n`;
}

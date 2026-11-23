import { Decoder, Stream } from "@garmin/fitsdk";
import { XMLParser, XMLValidator } from "fast-xml-parser";
import { readSessionCsv, sessionRowTimes } from "../data/session.ts";
import { parseCsvObjects, numeric } from "../core/csv.ts";
import { add, channel, finish, type Log } from "./model.ts";
import { readCameraCalibrations, readCameraTimeZoneSeconds } from './cameraClock.ts';
import { readLapTimings } from '../data/laps.ts';

type Obj = Record<string, unknown>;
const obj = (v: unknown): Obj => (v && typeof v === "object" ? (v as Obj) : {});
const array = (v: unknown): unknown[] =>
  v == null ? [] : Array.isArray(v) ? v : [v];
const number = (v: unknown): number | null => {
  if (v == null || v === "" || typeof v === "boolean") return null;
  const n = Number(v);
  return Number.isFinite(n) ? n : null;
};
const date = (v: unknown): number | null => {
  const ms =
    v instanceof Date
      ? v.getTime()
      : typeof v === "string" && /(?:Z|[+-]\d\d:\d\d)$/i.test(v)
        ? Date.parse(v)
        : NaN;
  return Number.isFinite(ms) ? ms : null;
};
export function parseLog(name: string, bytes: Uint8Array): Log {
  if (bytes.byteLength > 64 * 1024 * 1024)
    throw new Error("This version supports telemetry logs up to 64 MB.");
  const ext = name.toLowerCase().split(".").at(-1);
  const text = () =>
    new TextDecoder("utf-8", { fatal: true })
      .decode(bytes)
      .replace(/^\uFEFF/, "");
  if (ext === "csv") return csv(name, text());
  if (ext === "gpx") return gpx(name, text());
  if (ext === "fit") return fit(name, bytes);
  if (ext === "insgps") return insgps(name, bytes);
  throw new Error("Choose a Citius CSV, FIT, GPX or .insgps log.");
}
function csv(name: string, text: string): Log {
  const session = readSessionCsv(text, { noDerived: true });
  const rowTimes = sessionRowTimes(text);
  const channels = [...session.channels.values()].map((c) => ({
    ...channel(
      c.id,
      c.unit,
      Array.from(c.times, (t, i) => [t, c.values[i]]),
    ),
    label: c.label,
    maxGap: c.maxGapSeconds,
  }));
  const records = parseCsvObjects(text).records;
  for (const axis of ["lateral", "longitudinal"]) {
    const points: Array<[number, number]> = [];
    records.forEach((r, i) => {
      const t = rowTimes.times[i],
        lat = numeric(r.latitude),
        lon = numeric(r.longitude);
      if (
        t == null ||
        r.source?.trim().toLowerCase() !== "gps" ||
        lat == null ||
        lon == null ||
        Math.abs(lat) > 90 ||
        Math.abs(lon) > 180
      )
        return;
      const v =
        numeric(r[`accel_${axis}_mps2`]) ??
        (numeric(r[`accel_${axis}_g`]) ?? NaN) * 9.80665;
      if (Number.isFinite(v)) points.push([t, v]);
    });
    if (points.length) channels.push(channel(`accel.${axis}`, "m/s2", points));
  }
  return {
    name,
    format: "Citius CSV",
    startUtcMs: session.elapsedNsToUtcMs(session.originElapsedNs),
    duration: session.spanSeconds,
    channels,
    samples: session.channel("gps.latitude")?.length ?? session.report.accepted,
    warnings: [...session.report.warnings, ...(records.some(row=>numeric(row.lap)!=null) && !readLapTimings(records,rowTimes.times).length ?
      ["Run labels exist but timing boundaries are absent. Staging is not the timing start; no lap start is inferred."]:[])],
    precision:
      "Monotonic phone time; GNSS fix timestamps retimed when available.",
    embeddedOffset: null,
    cameraProbes: session.cameraProbes,
    cameraCalibrations: readCameraCalibrations(records),
    cameraTimeZoneSeconds: readCameraTimeZoneSeconds(records),
    originElapsedNs: session.originElapsedNs,
    events: session.events,
    laps: readLapTimings(records, rowTimes.times),
  };
}
function gpx(name: string, text: string): Log {
  if (/<!DOCTYPE|<!ENTITY/i.test(text))
    throw new Error(
      "GPX document types and entity declarations are not supported.",
    );
  const valid = XMLValidator.validate(text);
  if (valid !== true) throw new Error(`Invalid GPX XML: ${valid.err.msg}`);
  const root = obj(
    new XMLParser({
      ignoreAttributes: false,
      removeNSPrefix: true,
      parseTagValue: false,
      trimValues: true,
    }).parse(text),
  );
  const g = obj(root.gpx);
  if (!root.gpx) throw new Error("This XML file is not a GPX document.");
  const raw = new Map<
    string,
    { unit: string; points: Array<[number, number]> }
  >();
  const breaks: number[] = [];
  let segment = 0,
    rejected = 0;
  for (const track of array(g.trk))
    for (const seg of array(obj(track).trkseg)) {
      let first = true;
      for (const value of array(obj(seg).trkpt)) {
        const p = obj(value),
          t = date(p.time),
          lat = number(p["@_lat"]),
          lon = number(p["@_lon"]);
        if (
          t == null ||
          lat == null ||
          lon == null ||
          Math.abs(lat) > 90 ||
          Math.abs(lon) > 180
        ) {
          rejected++;
          continue;
        }
        if (first && segment > 0) breaks.push(t);
        first = false;
        add(raw, "gps.latitude", "deg", t, lat);
        add(raw, "gps.longitude", "deg", t, lon);
        add(raw, "gps.altitude", "m", t, number(p.ele));
        const ext = obj(p.extensions),
          fitness = obj(ext.TrackPointExtension);
        for (const [key, id, unit] of [
          ["speed", "gps.speed", "m/s"],
          ["course", "gps.heading", "deg"],
          ["accel_lateral_mps2", "accel.lateral", "m/s2"],
          ["accel_longitudinal_mps2", "accel.longitudinal", "m/s2"],
          ["power", "fitness.power", "W"],
        ] as const)
          add(raw, id, unit, t, number(ext[key] ?? fitness[key] ?? p[key]));
        for (const [key, id, unit] of [
          ["hr", "fitness.heart_rate", "bpm"],
          ["cad", "fitness.cadence", "rpm"],
        ] as const)
          add(raw, id, unit, t, number(fitness[key] ?? ext[key]));
      }
      segment++;
    }
  // Preserve our exported off-GPS sensor samples. Replace duplicate point fields.
  for (const value of array(obj(obj(g.extensions).channels).channel)) {
    const c = obj(value),
      id = String(c["@_id"] ?? ""),
      unit = String(c["@_unit"] ?? "");
    if (!/^(gps|obd|fitness|accel)\.[a-zA-Z0-9_.-]+$/.test(id)) continue;
    const points: Array<[number, number]> = [];
    for (const value of array(c.sample)) {
      const p = obj(value),
        t = date(p["@_time"]),
        v = number(p["@_value"]);
      if (t != null && v != null) points.push([t, v]);
    }
    if (points.length) raw.set(id, { unit, points });
  }
  const warnings = ["Editor support for GPX sensor extensions varies."];
  if (rejected)
    warnings.push(`${rejected} invalid or untimed track points were skipped.`);
  const result = finish(
    name,
    "GPX",
    raw,
    warnings,
    "UTC track-point timestamps, including fractional seconds and segment breaks.",
    [],
    breaks,
  );
  result.laps=array(obj(obj(g.extensions).laps).lap).flatMap(value=>{
    const lap=obj(value), start=number(lap['@_start_ms']), end=number(lap['@_end_ms']), index=number(lap['@_index']);
    return start==null || index==null || index<1 || !Number.isInteger(index) || end!=null && end<=start ? []:
      [{index,start:(start-result.startUtcMs!)/1000,end:end==null?null:(end-result.startUtcMs!)/1000, ...(number(lap['@_duration_s'])==null?{}:{duration:number(lap['@_duration_s'])!})}];
  });
  return result;
}
function fit(name: string, bytes: Uint8Array): Log {
  const decoder = new Decoder(Stream.fromByteArray(bytes));
  if (!decoder.checkIntegrity())
    throw new Error(
      "FIT integrity check failed. The file may be corrupt or incomplete.",
    );
  const result = decoder.read();
  if (result.errors.length)
    throw new Error(`FIT decode failed: ${result.errors[0].message}`);
  const messages = result.messages as unknown as Obj;
  const raw = new Map<
    string,
    { unit: string; points: Array<[number, number]> }
  >();
  const descriptions = new Map<string, { name: string; unit: string }>();
  for (const value of array(messages.fieldDescriptionMesgs)) {
    const f = obj(value);
    descriptions.set(String(f.key), {
      name: String(f.fieldName ?? ""),
      unit: String(f.units ?? ""),
    });
  }
  const metadata = new Map<string, number[]>();
  const key = (r: Obj) =>
    `${date(r.timestamp)}|${r.positionLat}|${r.positionLong}`;
  for (const value of array(messages.gpsMetadataMesgs)) {
    const r = obj(value),
      t = date(r.timestamp),
      ms = number(r.timestampMs);
    if (t == null || ms == null || ms < 0 || ms >= 1000) continue;
    const k = key(r),
      queue = metadata.get(k) ?? [];
    queue.push(t + ms);
    metadata.set(k, queue);
  }
  const videoTimes: Array<[number, number]> = [],
    breaks: number[] = [];
  let fine = 0,
    fractional = 0,
    whole = 0;
  for (const value of array(messages.recordMesgs)) {
    const r = obj(value),
      stamp = date(r.timestamp);
    if (stamp == null) continue;
    const fields = new Map<string, { v: number; unit: string }>();
    for (const [id, v] of Object.entries(obj(r.developerFields))) {
      const d = descriptions.get(id),
        n = number(v);
      if (d && n != null) fields.set(d.name, { v: n, unit: d.unit });
    }
    const exact = fields.get("citius_time_ms")?.v;
    const gps = metadata.get(key(r))?.shift();
    const ms = number(r.timestampMs),
      fraction = number(r.time128);
    let t: number;
    if (exact != null && Math.abs(exact - stamp) < 2000) {
      t = exact;
      fine++;
    } else if (gps != null) {
      t = gps;
      fine++;
    } else if (ms != null && ms >= 0 && ms < 1000) {
      t = stamp + ms;
      fine++;
    } else if (fraction != null && fraction >= 0 && fraction < 1) {
      t = stamp + fraction * 1000;
      fractional++;
    } else {
      t = stamp;
      whole++;
    }
    const video = fields.get("video_time_s")?.v;
    if (video != null) videoTimes.push([t, video]);
    if (fields.get("citius_segment_start")?.v === 1) breaks.push(t);
    const lat = number(r.positionLat),
      lon = number(r.positionLong);
    if (
      !fields.has("gps.latitude") &&
      lat != null &&
      Math.abs((lat * 180) / 2 ** 31) <= 90
    )
      add(raw, "gps.latitude", "deg", t, (lat * 180) / 2 ** 31);
    if (
      !fields.has("gps.longitude") &&
      lon != null &&
      Math.abs((lon * 180) / 2 ** 31) <= 180
    )
      add(raw, "gps.longitude", "deg", t, (lon * 180) / 2 ** 31);
    for (const [names, id, unit] of [
      [["enhancedSpeed", "speed"], "gps.speed", "m/s"],
      [["enhancedAltitude", "altitude"], "gps.altitude", "m"],
      [["heartRate"], "fitness.heart_rate", "bpm"],
      [["cadence"], "fitness.cadence", "rpm"],
      [["power"], "fitness.power", "W"],
    ] as const) {
      if (fields.has(id)) continue;
      const v = names.map((n) => number(r[n])).find((n) => n != null);
      add(raw, id, unit, t, v);
    }
    for (const [name, { v, unit }] of fields) {
      if (/^(gps|obd|fitness|accel)\.[a-zA-Z0-9_.-]+$/.test(name))
        add(raw, name, unit, t, v);
      const alias: Record<string, [string, string]> = {
        accel_lateral_mps2: ["accel.lateral", "m/s2"],
        accel_longitudinal_mps2: ["accel.longitudinal", "m/s2"],
        heading_deg: ["gps.heading", "deg"],
      };
      if (alias[name] && !fields.has(alias[name][0]))
        add(raw, alias[name][0], alias[name][1], t, v);
    }
  }
  const warnings = [
    "Unsupported original FIT messages are not copied into converted exports.",
  ];
  if (whole)
    warnings.push(
      `${whole} records have only whole-second precision; missing fractions are not reconstructed.`,
    );
  const fixes = raw.get("gps.latitude")?.points ?? [];
  const repeated = fixes.length - new Set(fixes.map((p) => p[0])).size;
  if (repeated)
    warnings.push(
      `${repeated} GPS readings share a timestamp with another reading. Both are preserved; missing fractions are not invented.`,
    );
  const imported = finish(
    name,
    "FIT",
    raw,
    warnings,
    `${fine} records use milliseconds, ${fractional} use time128 (1/128 s), ${whole} use whole seconds.`,
    videoTimes,
    breaks,
  );
  imported.laps=array(messages.lapMesgs).flatMap(value=>{
    const lap=obj(value), fields=new Map<string,number>();
    for(const [key,value] of Object.entries(obj(lap.developerFields))) {
      const desc=descriptions.get(key), n=number(value);
      if(desc && n!=null) fields.set(desc.name,n);
    }
    const start=fields.get('citius_lap_start_ms') ?? date(lap.startTime);
    const duration=number(lap.totalElapsedTime);
    const end=fields.get('citius_lap_end_ms') ?? (start!=null && duration!=null ? start+duration*1000:null);
    return start==null || end==null || end<=start ? []:[{index:(number(lap.messageIndex)??0)+1,
      start:(start-imported.startUtcMs!)/1000,end:(end-imported.startUtcMs!)/1000, ...(duration==null?{}:{duration})}];
  });
  return imported;
}
function insgps(name: string, bytes: Uint8Array): Log {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const raw = new Map<
    string,
    { unit: string; points: Array<[number, number]> }
  >();
  let rejected = 0;
  for (let i = 0; i + 53 <= bytes.length; i += 53) {
    const ms = view.getUint16(i + 8, true);
    if (
      bytes[i + 10] !== 65 ||
      ms >= 1000 ||
      ![78, 83].includes(bytes[i + 19]) ||
      ![69, 87].includes(bytes[i + 28])
    ) {
      rejected++;
      continue;
    }
    const lat = view.getFloat64(i + 11, true) * (bytes[i + 19] === 78 ? 1 : -1),
      lon = view.getFloat64(i + 20, true) * (bytes[i + 28] === 69 ? 1 : -1);
    if (
      !Number.isFinite(lat) ||
      !Number.isFinite(lon) ||
      Math.abs(lat) > 90 ||
      Math.abs(lon) > 180
    ) {
      rejected++;
      continue;
    }
    const t = Number(view.getBigUint64(i, true)) * 1000 + ms;
    add(raw, "gps.latitude", "deg", t, lat);
    add(raw, "gps.longitude", "deg", t, lon);
    add(raw, "gps.speed", "m/s", t, view.getFloat64(i + 29, true));
    add(raw, "gps.heading", "deg", t, view.getFloat64(i + 37, true));
  }
  return finish(
    name,
    "Insta360 GPS",
    raw,
    [
      `${rejected} invalid fixes; ${bytes.length % 53} trailing bytes. Speed assumes m/s; geoid undulation is not altitude.`,
    ],
    "UTC milliseconds.",
  );
}

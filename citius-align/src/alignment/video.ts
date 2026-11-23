/** Read only MP4 metadata and a bounded trailer. Never load or upload the full video. */
import type { VideoClock } from "./model.ts";
import {
  parseGoProMoov,
  readGoProGpsFrameZeroUtcMs,
  readGoProMotion,
  type GpmfSampleSpan,
} from "./gopro.ts";
export interface Trailer {
  firstFrameUs: number;
  /** A GPS timestamp, not a documented UTC anchor for frame zero. */
  firstGpsUtcMs?: number;
  rawGyro?: boolean;
  gyroTimestamp?: number;
  hasGyroTimestamp?: boolean;
  goproSamples?: GpmfSampleSpan[];
}
const MAGIC = "8db42d694ccc418790edff439fe026bf";
export function parseTrailer(
  bytes: Uint8Array,
  fileSize: number,
): Trailer | null {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength),
    n = bytes.length;
  if (
    n < 72 ||
    new TextDecoder().decode(bytes.subarray(n - MAGIC.length)) !== MAGIC
  )
    return null;
  const total = view.getUint32(n - 40, true),
    version = view.getUint32(n - 36, true);
  if (version !== 3 || total < 72 || total > fileSize) return null;
  const floor = Math.max(0, n - total);
  let pos = n - 72;
  for (let i = 0; i < 10; i++) {
    const header = pos - 6;
    if (header < floor) return null;
    const id = view.getUint16(header, true),
      size = view.getUint32(header + 2, true),
      start = header - size;
    if (size <= 0 || start < floor) return null;
    if (id === 0x101) {
      const data = bytes.subarray(start, header);
      let cursor = 0;
      let first: number | undefined, firstGps: number | undefined, rawGyro = false;
      let gyroTimestamp: number | undefined, hasGyroTimestamp: boolean | undefined;
      const varint = (): number | null => {
        let value = 0;
        for (let shift = 0; shift < 70 && cursor < data.length; shift += 7) {
          const b = data[cursor++];
          value += (b & 127) * 2 ** shift;
          if (!(b & 128)) return Number.isSafeInteger(value) ? value : null;
        }
        return null;
      };
      while (cursor < data.length) {
        const key = varint();
        if (key == null) break;
        const wire = key & 7,
          field = Math.floor(key / 8);
        if (wire === 0) {
          const value = varint();
          if (value == null) break;
          if (field === 24) first = value;
          if (field === 36) firstGps = value;
          if (field === 62) rawGyro = value !== 0;
          if (field === 29) hasGyroTimestamp = value !== 0;
        } else if (wire === 1) {
          if (cursor + 8 > data.length) return null;
          if (field === 28) gyroTimestamp = new DataView(data.buffer,data.byteOffset+cursor,8).getFloat64(0,true);
          cursor += 8;
        }
        else if (wire === 5) cursor += 4;
        else if (wire === 2) {
          const len = varint();
          if (len == null) break;
          cursor += len;
        } else break;
        if (cursor > data.length) return null;
      }
      return first != null
        ? {
            firstFrameUs: first,
            rawGyro,
            ...(gyroTimestamp == null ? {} : {gyroTimestamp}),
            ...(hasGyroTimestamp == null ? {} : {hasGyroTimestamp}),
            ...(firstGps != null && firstGps > 946684800000 && firstGps < 4102444800000
              ? { firstGpsUtcMs: firstGps }
              : {}),
          }
        : null;
    }
    pos = start;
  }
  return null;
}

/** Read the indexed IMU trailer in bounded chunks; the MP4 media payload is never read.
 * Layout corroborated by telemetry-parser/src/insta360/record.rs (MIT/Apache-2.0).
 * Samples are averaged into 200 ms bins for alignment, never exported as measurements.
 */
export async function readVideoMotion(file: Blob, trailer: Trailer): Promise<import("./motion.ts").MotionSample[]> {
  if (trailer.goproSamples?.length) return readGoProMotion(file, trailer.goproSamples);
  if (file.size < 78 || trailer.rawGyro == null) return [];
  const tail = new Uint8Array(await file.slice(Math.max(0, file.size - 1024 * 1024)).arrayBuffer());
  const v = new DataView(tail.buffer, tail.byteOffset, tail.byteLength), n = tail.length;
  if (new TextDecoder().decode(tail.subarray(n - MAGIC.length)) !== MAGIC || v.getUint32(n - 36, true) !== 3) return [];
  const total = v.getUint32(n - 40, true), tableSize = v.getUint32(n - 76, true), header = n - 78;
  if (total < 78 || total > file.size || tail[header] !== 0 || tail[header + 1] !== 0 || tableSize % 10 || tableSize > header || tableSize > total - 78) return [];
  let size = 0, offset = 0;
  for (let i = header - tableSize; i < header; i += 10) {
    if (tail[i] === 3 && tail[i + 1] === 0) {
      size = v.getUint32(i + 2, true); offset = v.getUint32(i + 6, true); break;
    }
  }
  const width = trailer.rawGyro ? 20 : 56;
  // Limit work for unsupported or malicious metadata. At 1 kHz this covers >3 hours.
  if (!size || size % width || size > 256 * 1024 * 1024 || offset + size > total - 78 - tableSize) return [];
  type Bin = { t:number; ax:number; ay:number; az:number; gx:number; gy:number; gz:number; count:number };
  const bins = new Map<number, Bin>();
  const begin = file.size - total + offset, end = begin + size, chunkSize = width * 32768;
  let previous = -Infinity;
  for (let pos = begin; pos < end; pos += chunkSize) {
    const chunk = await file.slice(pos, Math.min(end, pos + chunkSize)).arrayBuffer(), d = new DataView(chunk);
    for (let i = 0; i + width <= d.byteLength; i += width) {
      const stamp = Number(d.getBigUint64(i, true)), t = (stamp - trailer.firstFrameUs) / 1e6;
      if (!Number.isSafeInteger(stamp) || t < previous || Math.abs(t) > 86400) return [];
      previous = t;
      const axes = Array.from({length:6}, (_, j) => trailer.rawGyro ? d.getUint16(i + 8 + j * 2, true) - 32768 : d.getFloat64(i + 8 + j * 8, true));
      if (!axes.every(Number.isFinite)) return [];
      const key = Math.floor(t / .2), b = bins.get(key) ?? {t:0,ax:0,ay:0,az:0,gx:0,gy:0,gz:0,count:0};
      b.t += t; b.ax += axes[0]; b.ay += axes[1]; b.az += axes[2]; b.gx += axes[3]; b.gy += axes[4]; b.gz += axes[5]; b.count++;
      bins.set(key, b);
    }
  }
  return [...bins.values()].map(b => ({t:b.t/b.count, ax:b.ax/b.count, ay:b.ay/b.count, az:b.az/b.count, gx:b.gx/b.count, gy:b.gy/b.count, gz:b.gz/b.count}));
}
function type(bytes: Uint8Array, offset: number): string {
  return String.fromCharCode(...bytes.subarray(offset, offset + 4));
}
export function parseMovie(bytes: Uint8Array): {
  utcMs: number | null;
  duration: number | null;
} {
  const v = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  let pos = 0;
  while (pos + 8 <= bytes.length) {
    let size = v.getUint32(pos),
      head = 8;
    const kind = type(bytes, pos + 4);
    if (size === 1) {
      if (pos + 16 > bytes.length) break;
      size = Number(v.getBigUint64(pos + 8));
      head = 16;
    }
    if (size === 0) size = bytes.length - pos;
    if (size < head || pos + size > bytes.length) break;
    if (kind === "moov")
      return parseMovie(bytes.subarray(pos + head, pos + size));
    if (kind === "mvhd") {
      const start = pos + head,
        version = bytes[start];
      if (version !== 0 && version !== 1) break;
      const required = version === 1 ? 32 : 20;
      if (start + required > pos + size) break;
      const creation =
        version === 1
          ? Number(v.getBigUint64(start + 4))
          : v.getUint32(start + 4);
      const scale = v.getUint32(start + (version === 1 ? 20 : 12));
      const duration =
        version === 1
          ? Number(v.getBigUint64(start + 24))
          : v.getUint32(start + 16);
      const utc = (creation - 2082844800) * 1000;
      return {
        utcMs: creation > 0 && utc >= 0 && utc < 4102444800000 ? utc : null,
        duration: scale > 0 && duration > 0 ? duration / scale : null,
      };
    }
    pos += size;
  }
  return { utcMs: null, duration: null };
}
export async function readVideoClock(file: Blob): Promise<VideoClock> {
  const tail = new Uint8Array(
    await file.slice(Math.max(0, file.size - 4 * 1024 * 1024)).arrayBuffer(),
  );
  let trailer = parseTrailer(tail, file.size);
  let movie = { utcMs: null as number | null, duration: null as number | null },
    gopro: ReturnType<typeof parseGoProMoov> = { isGoPro: false, samples: [] },
    pos = 0;
  for (let count = 0; count < 256 && pos + 8 <= file.size; count++) {
    const head = new Uint8Array(await file.slice(pos, pos + 16).arrayBuffer()),
      v = new DataView(head.buffer);
    let size = v.getUint32(0);
    let boxHead = 8;
    const kind = type(head, 4);
    if (size === 1) {
      if (head.length < 16) break;
      size = Number(v.getBigUint64(8));
      boxHead = 16;
    }
    if (size === 0) size = file.size - pos;
    if (!Number.isSafeInteger(size) || size < boxHead || pos + size > file.size)
      break;
    if (kind === "moov") {
      if (size <= 32 * 1024 * 1024) {
        const moovBytes = new Uint8Array(
          await file.slice(pos, pos + size).arrayBuffer(),
        );
        movie = parseMovie(moovBytes);
        gopro = parseGoProMoov(moovBytes.subarray(boxHead), file.size);
      }
      break;
    }
    pos += size;
  }
  if (gopro.isGoPro && !trailer) {
    if (gopro.samples.length) {
      trailer = { firstFrameUs: 0, goproSamples: gopro.samples };
    }
    const gpsUtcMs = gopro.samples.length
      ? await readGoProGpsFrameZeroUtcMs(file, gopro.samples)
      : null;
    if (gpsUtcMs != null) {
      return {
        utcMs: gpsUtcMs,
        source: "GoPro GPMF GPS UTC estimate",
        duration: movie.duration,
        trailer,
      };
    }
    return {
      // GoPro HERO7 mvhd.creation_time stores local camera time without timezone.
      utcMs: null,
      goproLocalMs: movie.utcMs,
      source:
        movie.utcMs != null
          ? "GoPro local camera clock (pair log or enter UTC)"
          : "No readable video timestamp",
      duration: movie.duration,
      trailer,
    };
  }
  return {
    // Metadata field 36 is first_gps_timestamp. It cannot establish first-frame
    // UTC without a known GPS/frame relationship, even when it resembles epoch ms.
    utcMs: movie.utcMs,
    source:
      movie.utcMs != null
          ? "MP4 creation-time estimate"
          : "No readable video timestamp",
    duration: movie.duration,
    trailer,
  };
}

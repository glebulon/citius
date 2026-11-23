/**
 * Bounded GoPro MP4 (`gpmd` / `GoPro MET`) metadata reader.
 *
 * Reads only the MP4 sample table inside `moov` and the small `gpmd` metadata
 * samples (~4–5 KB/s), never reading or decoding the video bitstream.
 *
 * GoPro HERO7 Black quirks verified on hardware (`HD7.01.01.90.00`):
 * - `moov/mvhd.creation_time` stores camera local `date_time` without timezone.
 * - `moov/trak` (`GoPro MET`, sample entry `gpmd`) stores ~200 Hz `ACCL` + `GYRO`
 *   with `SCAL` and `ORIN` (`"YxZ"`), plus 18 Hz `GPS5` + `GPSU` + `GPSF` when
 *   outdoor GNSS lock is acquired.
 */
import type { MotionSample } from "./motion.ts";

export interface GpmfSampleSpan {
  offset: number;
  size: number;
  startSec: number;
  durationSec: number;
}

export interface GoProMovieInfo {
  isGoPro: boolean;
  samples: GpmfSampleSpan[];
}

const MAX_GPMD_SAMPLES = 100_000;
const MAX_GPMD_TOTAL_BYTES = 32 * 1024 * 1024;
const MAX_GPS_PROBE_SAMPLES = 60;
const MAX_GPS_PROBE_BYTES = 1024 * 1024;

function fourcc(bytes: Uint8Array, offset: number): string {
  return String.fromCharCode(
    bytes[offset],
    bytes[offset + 1],
    bytes[offset + 2],
    bytes[offset + 3],
  );
}

function* iterBoxes(
  bytes: Uint8Array,
): Generator<{ kind: string; body: Uint8Array }> {
  const v = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  let pos = 0;
  while (pos + 8 <= bytes.length) {
    let size = v.getUint32(pos);
    let head = 8;
    const kind = fourcc(bytes, pos + 4);
    if (size === 1) {
      if (pos + 16 > bytes.length) break;
      size = Number(v.getBigUint64(pos + 8));
      head = 16;
    } else if (size === 0) {
      size = bytes.length - pos;
    }
    if (!Number.isSafeInteger(size) || size < head || pos + size > bytes.length)
      break;
    yield { kind, body: bytes.subarray(pos + head, pos + size) };
    pos += size;
  }
}

function findChild(bytes: Uint8Array, kind: string): Uint8Array | null {
  for (const box of iterBoxes(bytes)) if (box.kind === kind) return box.body;
  return null;
}

function asciiContains(bytes: Uint8Array, needle: string): boolean {
  if (bytes.length < needle.length) return false;
  outer: for (let i = 0; i <= bytes.length - needle.length; i++) {
    for (let j = 0; j < needle.length; j++) {
      if (bytes[i + j] !== needle.charCodeAt(j)) continue outer;
    }
    return true;
  }
  return false;
}

export function parseGoProMoov(
  moovBody: Uint8Array,
  fileSize: number,
): GoProMovieInfo {
  let isGoPro = false;
  const udta = findChild(moovBody, "udta");
  if (udta) {
    for (const box of iterBoxes(udta)) {
      if (box.kind === "GPMF" || box.kind === "GUMI" || box.kind === "HMMT") {
        isGoPro = true;
      }
    }
  }
  for (const box of iterBoxes(moovBody)) {
    if (box.kind !== "trak") continue;
    const mdia = findChild(box.body, "mdia");
    if (!mdia) continue;
    const hdlr = findChild(mdia, "hdlr");
    if (!hdlr || hdlr.length < 24) continue;
    const subType = fourcc(hdlr, 8);
    if (subType !== "meta" || !asciiContains(hdlr.subarray(12), "GoPro MET"))
      continue;
    isGoPro = true;
    const mdhd = findChild(mdia, "mdhd");
    const minf = findChild(mdia, "minf");
    const stbl = minf ? findChild(minf, "stbl") : null;
    if (!mdhd || !stbl) continue;
    const stsd = findChild(stbl, "stsd");
    if (!stsd || !asciiContains(stsd, "gpmd")) continue;
    const samples = parseGpmdSampleTable(mdhd, stbl, fileSize);
    if (samples.length) return { isGoPro: true, samples };
  }
  return { isGoPro, samples: [] };
}

function parseGpmdSampleTable(
  mdhd: Uint8Array,
  stbl: Uint8Array,
  fileSize: number,
): GpmfSampleSpan[] {
  const mdhdView = new DataView(mdhd.buffer, mdhd.byteOffset, mdhd.byteLength);
  const version = mdhd[0];
  if (version !== 0 && version !== 1) return [];
  const scaleOffset = version === 1 ? 20 : 12;
  if (mdhd.length < scaleOffset + 4) return [];
  const timescale = mdhdView.getUint32(scaleOffset);
  if (!(timescale > 0)) return [];

  const stsz = findChild(stbl, "stsz");
  const stco = findChild(stbl, "stco");
  const co64 = findChild(stbl, "co64");
  const stts = findChild(stbl, "stts");
  const stsc = findChild(stbl, "stsc");
  if (!stsz || (!stco && !co64) || !stts || stsz.length < 12 || stts.length < 8)
    return [];

  const szView = new DataView(stsz.buffer, stsz.byteOffset, stsz.byteLength);
  const fixedSize = szView.getUint32(4);
  const sampleCount = szView.getUint32(8);
  if (sampleCount === 0 || sampleCount > MAX_GPMD_SAMPLES) return [];
  if (fixedSize === 0 && stsz.length < 12 + sampleCount * 4) return [];
  const sizes = new Uint32Array(sampleCount);
  let totalBytes = 0;
  for (let i = 0; i < sampleCount; i++) {
    const s = fixedSize > 0 ? fixedSize : szView.getUint32(12 + i * 4);
    if (s === 0) return [];
    sizes[i] = s;
    totalBytes += s;
    if (totalBytes > MAX_GPMD_TOTAL_BYTES) return [];
  }

  const chunkOffsets: number[] = [];
  if (co64) {
    if (co64.length < 8) return [];
    const v = new DataView(co64.buffer, co64.byteOffset, co64.byteLength);
    const count = v.getUint32(4);
    if (count === 0 || count > MAX_GPMD_SAMPLES || co64.length < 8 + count * 8)
      return [];
    for (let i = 0; i < count; i++) {
      const off = Number(v.getBigUint64(8 + i * 8));
      if (!Number.isSafeInteger(off)) return [];
      chunkOffsets.push(off);
    }
  } else if (stco) {
    if (stco.length < 8) return [];
    const v = new DataView(stco.buffer, stco.byteOffset, stco.byteLength);
    const count = v.getUint32(4);
    if (count === 0 || count > MAX_GPMD_SAMPLES || stco.length < 8 + count * 4)
      return [];
    for (let i = 0; i < count; i++) chunkOffsets.push(v.getUint32(8 + i * 4));
  }

  const stscEntries: Array<{ firstChunk: number; samplesPerChunk: number }> = [];
  if (stsc && stsc.length >= 8) {
    const v = new DataView(stsc.buffer, stsc.byteOffset, stsc.byteLength);
    const count = v.getUint32(4);
    if (stsc.length < 8 + count * 12) return [];
    for (let i = 0; i < count; i++) {
      const firstChunk = v.getUint32(8 + i * 12);
      const samplesPerChunk = v.getUint32(12 + i * 12);
      if (firstChunk < 1 || samplesPerChunk < 1) return [];
      stscEntries.push({ firstChunk, samplesPerChunk });
    }
  }
  if (!stscEntries.length)
    stscEntries.push({ firstChunk: 1, samplesPerChunk: 1 });

  const offsets = new Float64Array(sampleCount);
  let sampleIdx = 0;
  let stscIdx = 0;
  for (
    let chunkIdx = 0;
    chunkIdx < chunkOffsets.length && sampleIdx < sampleCount;
    chunkIdx++
  ) {
    const chunk1 = chunkIdx + 1;
    while (
      stscIdx + 1 < stscEntries.length &&
      stscEntries[stscIdx + 1].firstChunk <= chunk1
    ) {
      stscIdx++;
    }
    const perChunk = stscEntries[stscIdx].samplesPerChunk;
    let bytePos = chunkOffsets[chunkIdx];
    for (let k = 0; k < perChunk && sampleIdx < sampleCount; k++) {
      const sz = sizes[sampleIdx];
      if (bytePos < 0 || bytePos + sz > fileSize) return [];
      offsets[sampleIdx++] = bytePos;
      bytePos += sz;
    }
  }
  if (sampleIdx === 0) return [];

  const tsView = new DataView(stts.buffer, stts.byteOffset, stts.byteLength);
  const tsCount = tsView.getUint32(4);
  if (stts.length < 8 + tsCount * 8) return [];
  const spans: GpmfSampleSpan[] = [];
  let ticks = 0;
  let idx = 0;
  for (let i = 0; i < tsCount && idx < sampleIdx; i++) {
    const count = tsView.getUint32(8 + i * 8);
    const delta = tsView.getUint32(12 + i * 8);
    if (delta === 0) return [];
    for (let k = 0; k < count && idx < sampleIdx; k++, idx++) {
      spans.push({
        offset: offsets[idx],
        size: sizes[idx],
        startSec: ticks / timescale,
        durationSec: delta / timescale,
      });
      ticks += delta;
    }
  }
  return spans;
}

interface GpmfNode {
  key: string;
  type: number;
  structSize: number;
  repeat: number;
  data: Uint8Array;
  children?: GpmfNode[];
}

function parseGpmfKlv(bytes: Uint8Array): GpmfNode[] {
  const v = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const nodes: GpmfNode[] = [];
  let pos = 0;
  while (pos + 8 <= bytes.length) {
    if (
      bytes[pos] === 0 &&
      bytes[pos + 1] === 0 &&
      bytes[pos + 2] === 0 &&
      bytes[pos + 3] === 0
    )
      break;
    const key = fourcc(bytes, pos);
    const type = bytes[pos + 4];
    const structSize = bytes[pos + 5];
    const repeat = v.getUint16(pos + 6);
    const byteLength = structSize * repeat;
    const start = pos + 8;
    if (start + byteLength > bytes.length) break;
    const data = bytes.subarray(start, start + byteLength);
    const node: GpmfNode = { key, type, structSize, repeat, data };
    if (type === 0) node.children = parseGpmfKlv(data);
    nodes.push(node);
    pos = start + ((byteLength + 3) & ~3);
  }
  return nodes;
}

function typeWidth(t: number): number {
  switch (t) {
    case 66: // 'B'
    case 98: // 'b'
    case 99: // 'c'
    case 85: // 'U'
      return 1;
    case 83: // 'S'
    case 115: // 's'
      return 2;
    case 76: // 'L'
    case 108: // 'l'
    case 102: // 'f'
      return 4;
    case 74: // 'J'
    case 106: // 'j'
    case 100: // 'd'
      return 8;
    default:
      return 0;
  }
}

function readNumericElement(
  v: DataView,
  type: number,
  byteOffset: number,
): number {
  switch (type) {
    case 66:
      return v.getUint8(byteOffset);
    case 98:
      return v.getInt8(byteOffset);
    case 83:
      return v.getUint16(byteOffset);
    case 115:
      return v.getInt16(byteOffset);
    case 76:
      return v.getUint32(byteOffset);
    case 108:
      return v.getInt32(byteOffset);
    case 102:
      return v.getFloat32(byteOffset);
    case 74:
      return Number(v.getBigUint64(byteOffset));
    case 106:
      return Number(v.getBigInt64(byteOffset));
    case 100:
      return v.getFloat64(byteOffset);
    default:
      return NaN;
  }
}

function readScalars(node: GpmfNode): number[] {
  const w = typeWidth(node.type);
  if (!w || node.data.length < w) return [];
  const v = new DataView(
    node.data.buffer,
    node.data.byteOffset,
    node.data.byteLength,
  );
  const count = Math.floor(node.data.length / w);
  const out: number[] = [];
  for (let i = 0; i < count; i++) {
    out.push(readNumericElement(v, node.type, i * w));
  }
  return out;
}

function readAscii(node: GpmfNode): string {
  let end = node.data.length;
  while (end > 0 && node.data[end - 1] === 0) end--;
  return new TextDecoder("latin1").decode(node.data.subarray(0, end)).trim();
}

/** Parse GoPro `GPSU` (`yyMMddHHmmss.SSS` UTC). */
export function parseGpsuUtcMs(text: string): number | null {
  const m = /^(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})(?:\.(\d{1,3}))?$/.exec(
    text.trim(),
  );
  if (!m) return null;
  const year = 2000 + Number(m[1]);
  const month = Number(m[2]);
  const day = Number(m[3]);
  const hour = Number(m[4]);
  const minute = Number(m[5]);
  const second = Number(m[6]);
  const ms = m[7] ? Number(m[7].padEnd(3, "0")) : 0;
  if (
    month < 1 ||
    month > 12 ||
    day < 1 ||
    day > 31 ||
    hour > 23 ||
    minute > 59 ||
    second > 60
  )
    return null;
  const utc = Date.UTC(year, month - 1, day, hour, minute, second, ms);
  return utc >= 946684800000 && utc < 4102444800000 ? utc : null;
}

function mapOrinAxes(
  c0: number,
  c1: number,
  c2: number,
  orin: string,
): [number, number, number] {
  const spec = orin.length === 3 ? orin : "ZXY";
  const raw = [c0, c1, c2];
  let x = 0,
    y = 0,
    z = 0;
  for (let i = 0; i < 3; i++) {
    const v = raw[i];
    switch (spec[i]) {
      case "X":
        x = v;
        break;
      case "x":
        x = -v;
        break;
      case "Y":
        y = v;
        break;
      case "y":
        y = -v;
        break;
      case "Z":
        z = v;
        break;
      case "z":
        z = -v;
        break;
    }
  }
  return [x, y, z];
}

async function readSampleSlices(
  file: Blob,
  samples: readonly GpmfSampleSpan[],
  maxBatchBytes = 512 * 1024,
  onSample: (span: GpmfSampleSpan, payload: Uint8Array) => boolean | void,
): Promise<void> {
  let i = 0;
  while (i < samples.length) {
    const batchStart = samples[i].offset;
    let batchEnd = batchStart + samples[i].size;
    let endIdx = i + 1;
    while (endIdx < samples.length) {
      const next = samples[endIdx];
      const nextEnd = next.offset + next.size;
      if (
        next.offset < batchEnd ||
        next.offset - batchEnd > 4096 ||
        nextEnd - batchStart > maxBatchBytes
      )
        break;
      batchEnd = nextEnd;
      endIdx++;
    }
    const buf = new Uint8Array(
      await file.slice(batchStart, batchEnd).arrayBuffer(),
    );
    for (let j = i; j < endIdx; j++) {
      const s = samples[j];
      const rel = s.offset - batchStart;
      if (rel < 0 || rel + s.size > buf.length) return;
      if (onSample(s, buf.subarray(rel, rel + s.size)) === false) return;
    }
    i = endIdx;
  }
}

/**
 * Derive video frame-zero UTC (ms) when GoPro recorded an outdoor GNSS fix
 * (`GPSF >= 2` + `GPSU`, or `GPS9`). Returns null indoors / without a fix.
 */
export async function readGoProGpsFrameZeroUtcMs(
  file: Blob,
  samples: readonly GpmfSampleSpan[],
): Promise<number | null> {
  const probe: GpmfSampleSpan[] = [];
  let bytes = 0;
  for (const s of samples.slice(0, MAX_GPS_PROBE_SAMPLES)) {
    if (bytes + s.size > MAX_GPS_PROBE_BYTES) break;
    probe.push(s);
    bytes += s.size;
  }
  if (!probe.length) return null;

  let firstTickMs: number | null = null;
  let useSampleStart = false;
  let bestFrameZeroMs: number | null = null;
  let accepted = 0;

  await readSampleSlices(file, probe, 256 * 1024, (span, payload) => {
    const devcs = parseGpmfKlv(payload);
    for (const devc of devcs) {
      if (devc.key !== "DEVC" || !devc.children) continue;
      if (firstTickMs == null && !useSampleStart) {
        const tickNode = devc.children.find((c) => c.key === "TICK");
        const tick = tickNode ? readScalars(tickNode)[0] : undefined;
        if (tick != null && Number.isFinite(tick)) firstTickMs = tick;
        else useSampleStart = true;
      }
      for (const strm of devc.children) {
        if (strm.key !== "STRM" || !strm.children) continue;
        const sampleTimeMs = (() => {
          if (!useSampleStart && firstTickMs != null) {
            const strmTick = strm.children.find((c) => c.key === "TICK");
            const devcTick = devc.children!.find((c) => c.key === "TICK");
            const t =
              (strmTick ? readScalars(strmTick)[0] : undefined) ??
              (devcTick ? readScalars(devcTick)[0] : undefined);
            if (t != null && Number.isFinite(t)) return t - firstTickMs;
          }
          return span.startSec * 1000;
        })();

        const gps5 = strm.children.find((c) => c.key === "GPS5");
        if (gps5) {
          const gpsfNode = strm.children.find((c) => c.key === "GPSF");
          const fix = gpsfNode ? readScalars(gpsfNode)[0] ?? 0 : 0;
          const gpsuNode = strm.children.find((c) => c.key === "GPSU");
          const gpsUtcMs = gpsuNode ? parseGpsuUtcMs(readAscii(gpsuNode)) : null;
          if (fix >= 2 && gpsUtcMs != null) {
            const candidate = gpsUtcMs - sampleTimeMs;
            if (bestFrameZeroMs == null || candidate < bestFrameZeroMs) {
              bestFrameZeroMs = candidate;
            }
            if (++accepted >= 50) return false;
          }
        }
      }
    }
  });
  return bestFrameZeroMs != null ? Math.round(bestFrameZeroMs) : null;
}

/**
 * Read ~200 Hz GoPro `ACCL` + `GYRO` GPMF streams and average into 200 ms bins
 * for `alignMotion`, matching Insta360's bounded motion reader.
 */
export async function readGoProMotion(
  file: Blob,
  samples: readonly GpmfSampleSpan[],
): Promise<MotionSample[]> {
  if (!samples.length) return [];
  interface Bin {
    at: number;
    ax: number;
    ay: number;
    az: number;
    ac: number;
    gt: number;
    gx: number;
    gy: number;
    gz: number;
    gc: number;
  }
  const bins = new Map<number, Bin>();
  const getBin = (key: number): Bin => {
    let b = bins.get(key);
    if (!b) {
      b = { at: 0, ax: 0, ay: 0, az: 0, ac: 0, gt: 0, gx: 0, gy: 0, gz: 0, gc: 0 };
      bins.set(key, b);
    }
    return b;
  };

  await readSampleSlices(file, samples, 512 * 1024, (span, payload) => {
    const devcs = parseGpmfKlv(payload);
    for (const devc of devcs) {
      if (devc.key !== "DEVC" || !devc.children) continue;
      for (const strm of devc.children) {
        if (strm.key !== "STRM" || !strm.children) continue;
        const sensor = strm.children.find(
          (c) => c.key === "ACCL" || c.key === "GYRO",
        );
        if (!sensor || sensor.repeat <= 0) continue;
        const w = typeWidth(sensor.type);
        if (!w || sensor.structSize !== w * 3) continue;
        const scalNode = strm.children.find((c) => c.key === "SCAL");
        const scales = scalNode ? readScalars(scalNode) : [1];
        if (!scales.length || scales.some((s) => !Number.isFinite(s) || s === 0))
          continue;
        const orinNode = strm.children.find((c) => c.key === "ORIN");
        const orin = orinNode ? readAscii(orinNode) : "ZXY";
        const dv = new DataView(
          sensor.data.buffer,
          sensor.data.byteOffset,
          sensor.data.byteLength,
        );
        const dt = span.durationSec / sensor.repeat;
        const s0 = scales[0];
        const s1 = scales[1] ?? s0;
        const s2 = scales[2] ?? s0;
        const isAccel = sensor.key === "ACCL";
        for (let i = 0; i < sensor.repeat; i++) {
          const base = i * sensor.structSize;
          if (base + sensor.structSize > dv.byteLength) break;
          const r0 = readNumericElement(dv, sensor.type, base) / s0;
          const r1 = readNumericElement(dv, sensor.type, base + w) / s1;
          const r2 = readNumericElement(dv, sensor.type, base + w * 2) / s2;
          if (!Number.isFinite(r0) || !Number.isFinite(r1) || !Number.isFinite(r2))
            continue;
          const [x, y, z] = mapOrinAxes(r0, r1, r2, orin);
          const t = span.startSec + (i + 0.5) * dt;
          if (t < 0 || t > 86400) continue;
          const b = getBin(Math.floor(t / 0.2));
          if (isAccel) {
            b.at += t;
            b.ax += x;
            b.ay += y;
            b.az += z;
            b.ac++;
          } else {
            b.gt += t;
            b.gx += x;
            b.gy += y;
            b.gz += z;
            b.gc++;
          }
        }
      }
    }
  });

  const out: MotionSample[] = [];
  for (const [key, b] of [...bins.entries()].sort((a, z) => a[0] - z[0])) {
    if (b.ac <= 0 || b.gc <= 0) continue;
    void key;
    out.push({
      t: (b.at / b.ac + b.gt / b.gc) / 2,
      ax: b.ax / b.ac,
      ay: b.ay / b.ac,
      az: b.az / b.ac,
      gx: b.gx / b.gc,
      gy: b.gy / b.gc,
      gz: b.gz / b.gc,
    });
  }
  return out;
}

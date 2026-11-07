/**
 * Decoder for Insta360 `.insgps` GPS records.
 *
 * Layout (little endian, 53 bytes, no file header), as recorded in
 * `citius/AGENTS.md`:
 *
 *   0  uint64  UTC seconds
 *   8  uint16  milliseconds within the second
 *  10  uint8   validity flag ('A' when valid)
 *  11  double  absolute latitude
 *  19  uint8   hemisphere 'N' / 'S'
 *  20  double  absolute longitude
 *  28  uint8   hemisphere 'E' / 'W'
 *  29  double  ground speed
 *  37  double  ground course
 *  45  double  geoid undulation
 *
 * The last field is not an altitude: the SDK names it geoid undulation and it
 * has not been validated against a surveyed reference, so this decoder does
 * not expose an altitude channel.
 */

import { Series } from '../core/series.ts';

export const INSGPS_RECORD_SIZE = 53;

export interface InsGpsRecord {
  /** Epoch milliseconds (UTC seconds * 1000 + ms). */
  utcMs: number;
  valid: boolean;
  latitude: number;
  longitude: number;
  /** Ground speed in m/s when the SDK reports it as such; see `speedIsMetresPerSecond`. */
  speed: number;
  courseDeg: number;
  geoidUndulation: number;
}

export interface InsGpsDecodeResult {
  records: InsGpsRecord[];
  /** Bytes that did not form a whole record. */
  trailingBytes: number;
  rejected: number;
}

export function decodeInsGps(buffer: Buffer): InsGpsDecodeResult {
  const count = Math.floor(buffer.length / INSGPS_RECORD_SIZE);
  const records: InsGpsRecord[] = [];
  let rejected = 0;
  for (let i = 0; i < count; i += 1) {
    const base = i * INSGPS_RECORD_SIZE;
    const utcSeconds = Number(buffer.readBigUInt64LE(base));
    const ms = buffer.readUInt16LE(base + 8);
    const flag = buffer.readUInt8(base + 10);
    const latAbs = buffer.readDoubleLE(base + 11);
    const ns = buffer.readUInt8(base + 19);
    const lonAbs = buffer.readDoubleLE(base + 20);
    const ew = buffer.readUInt8(base + 28);
    const speed = buffer.readDoubleLE(base + 29);
    const course = buffer.readDoubleLE(base + 37);
    const geoid = buffer.readDoubleLE(base + 45);

    const latitude = ns === 0x4e ? latAbs : -latAbs; // 'N' else south
    const longitude = ew === 0x45 ? lonAbs : -lonAbs; // 'E' else west
    const valid = flag === 0x41; // 'A'

    if (!Number.isFinite(latitude) || !Number.isFinite(longitude) || Math.abs(latitude) > 90 || Math.abs(longitude) > 180) {
      rejected += 1;
      continue;
    }

    records.push({
      utcMs: utcSeconds * 1000 + ms,
      valid,
      latitude,
      longitude,
      speed,
      courseDeg: course,
      geoidUndulation: geoid,
    });
  }
  return { records, trailingBytes: buffer.length - count * INSGPS_RECORD_SIZE, rejected };
}

export interface InsGpsChannels {
  startUtcMs: number;
  spanSeconds: number;
  channels: Series[];
  warnings: string[];
}

/**
 * Convert decoded records into session channels.
 *
 * Times are seconds from the first record. Speed is assumed to be m/s, which is
 * what the SDK's `GpsData` reports for the observed files; a caller that knows
 * better should post-process rather than guess here.
 */
export function insGpsToChannels(result: InsGpsDecodeResult, options: { maxGapSeconds?: number } = {}): InsGpsChannels {
  const warnings: string[] = [];
  const records = result.records.filter((r) => r.valid);
  if (records.length !== result.records.length) {
    warnings.push(`${result.records.length - records.length} record(s) had an invalid fix flag and were dropped`);
  }
  if (result.trailingBytes > 0) {
    warnings.push(`${result.trailingBytes} trailing byte(s) do not form a complete record`);
  }
  if (result.rejected > 0) {
    warnings.push(`${result.rejected} record(s) had impossible coordinates and were dropped`);
  }
  if (records.length === 0) {
    return { startUtcMs: Number.NaN, spanSeconds: 0, channels: [], warnings };
  }

  const startUtcMs = Math.min(...records.map((r) => r.utcMs));
  const samples = (pick: (r: InsGpsRecord) => number) =>
    records.map((r) => ({ t: (r.utcMs - startUtcMs) / 1000, v: pick(r) }));

  const meta = { source: 'insgps', maxGapSeconds: options.maxGapSeconds ?? 2 } as const;
  const channels = [
    new Series({ ...meta, id: 'gps.latitude', unit: 'deg', label: 'Latitude' }, samples((r) => r.latitude)),
    new Series({ ...meta, id: 'gps.longitude', unit: 'deg', label: 'Longitude' }, samples((r) => r.longitude)),
    new Series({ ...meta, id: 'gps.speed', unit: 'm/s', label: 'Speed' }, samples((r) => r.speed)),
    new Series({ ...meta, id: 'gps.heading', unit: 'deg', label: 'Heading' }, samples((r) => r.courseDeg)),
  ];
  const last = channels[0].lastTime;
  return { startUtcMs, spanSeconds: last, channels, warnings };
}

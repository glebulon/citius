import { numeric } from '../core/csv.ts';
import type { ClockMap } from './session.ts';

export interface ObdSample {
  timeMs: number;
  pid: string;
  channel: string;
  unit: string;
  value: number;
  latencyMs: number | null;
}

/** OBD uses its phone receive timestamp, never a GPS fix timestamp or nearest fix. */
export function sessionObdSamples(
  records: Array<Record<string, string>>,
  clock: ClockMap | null
): ObdSample[] {
  const samples: ObdSample[] = [];
  for (const row of records) {
    if (row.source?.trim().toLowerCase() !== 'obd') continue;
    const ns = numeric(row.elapsed_ns),
      value = numeric(row.obd_value);
    const timeMs = clock != null && ns != null ? clock.a * (ns / 1e6) + clock.b : numeric(row.phone_utc_ms);
    if (timeMs == null || !Number.isFinite(timeMs) || value == null) continue;
    samples.push({
      timeMs,
      pid: row.obd_pid ?? '',
      channel: row.obd_channel ?? '',
      unit: row.obd_unit ?? '',
      value,
      latencyMs: numeric(row.obd_latency_ms),
    });
  }
  return samples.sort((a, b) => a.timeMs - b.timeMs);
}

export const obdKey = (sample: ObdSample): string =>
  JSON.stringify([sample.pid, sample.channel, sample.unit]);

/** Reconstruct only unambiguous, single-value Mode 01 PIDs. Exact decoded values remain in developer fields. */
export function nativeObdPayload(sample: ObdSample): { pid: number; rawData: number[] } | null {
  if (!/^(?:0x)?[0-9a-f]{2}$/i.test(sample.pid)) return null;
  const pid = parseInt(sample.pid.replace(/^0x/i, ''), 16),
    v = sample.value;
  let raw: number | undefined,
    bytes = 1;
  if (
    [0x04, 0x11, 0x2c, 0x2e, 0x2f, 0x45, 0x47, 0x48, 0x49, 0x4a, 0x4b, 0x4c, 0x52, 0x5a, 0x5b, 0x8d].includes(
      pid
    ) &&
    sample.unit === '%'
  )
    raw = (v * 255) / 100;
  if ([0x05, 0x0f, 0x46, 0x5c].includes(pid) && ['°C', 'C'].includes(sample.unit)) raw = v + 40;
  if ([0x06, 0x07, 0x08, 0x09, 0x2d].includes(pid) && sample.unit === '%') raw = ((v + 100) * 128) / 100;
  if (pid === 0x0c && sample.unit === 'rpm') {
    raw = v * 4;
    bytes = 2;
  }
  if (pid === 0x0d && sample.unit === 'km/h') raw = v;
  if ([0x0b, 0x33].includes(pid) && sample.unit === 'kPa') raw = v;
  if (pid === 0x0a && sample.unit === 'kPa') raw = v / 3;
  if (pid === 0x10 && sample.unit === 'g/s') {
    raw = v * 100;
    bytes = 2;
  }
  if (pid === 0x42 && sample.unit === 'V') {
    raw = v * 1000;
    bytes = 2;
  }
  if (pid === 0x5e && sample.unit === 'L/h') {
    raw = v * 20;
    bytes = 2;
  }
  if ([0x61, 0x62, 0x8e].includes(pid) && sample.unit === '%') raw = v + 125;
  if (raw == null || raw < 0 || raw > (bytes === 1 ? 255 : 65535)) return null;
  const n = Math.round(raw);
  return { pid, rawData: bytes === 1 ? [n] : [n >> 8, n & 255] };
}

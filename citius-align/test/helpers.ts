/**
 * Test helpers: synthetic telemetry so behaviour can be asserted without
 * depending on a recorded session.
 */

export const CITIUS_HEADER =
  'elapsed_ns,phone_utc_ms,iso_utc,source,gps_utc,latitude,longitude,altitude_m,speed_kmh,heading_deg,satellites,hdop,obd_pid,obd_channel,obd_value,obd_unit,obd_latency_ms,camera_action,camera_outcome,detail,' +
  'accel_lateral_mps2,accel_lateral_g,accel_longitudinal_mps2,accel_longitudinal_g,' +
  'camera_media_time,probe_rtt_ms,gnss_utc_ms,clock_uncertainty_ms';

export interface GpsRow {
  t: number;
  lat: number;
  lon: number;
  speedKmh?: number;
  heading?: number;
}

export function buildCitiusCsv(rows: string[]): string {
  return [CITIUS_HEADER, ...rows].join('\r\n');
}

/** A GPS row with sparse empty columns, mirroring the real log layout. */
export function gpsCsvRow(row: GpsRow): string {
  return [
    String(Math.round(row.t * 1e9)),
    String(1793137731473 + Math.round(row.t * 1000)),
    '',
    'gps',
    '',
    row.lat.toFixed(7),
    row.lon.toFixed(7),
    '65.4',
    (row.speedKmh ?? 0).toFixed(1),
    (row.heading ?? 0).toFixed(1),
    '14',
    '1.0',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
  ].join(',');
}

export function obdCsvRow(t: number, channel: string, value: number, unit: string, pid = '0C'): string {
  return [
    String(Math.round(t * 1e9)),
    String(1793137731473 + Math.round(t * 1000)),
    '',
    'obd',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    pid,
    channel,
    String(value),
    unit,
    '12',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
  ].join(',');
}

export function cameraCsvRow(t: number, action: string): string {
  return [
    String(Math.round(t * 1e9)),
    String(1793137731473 + Math.round(t * 1000)),
    '',
    'camera',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    action,
    'ok',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
    '',
  ].join(',');
}

/** A gnss_clock reference row: phone elapsed time ↔ GNSS UTC epoch ms. */
export function gnssClockCsvRow(elapsedNs: number, gnssUtcMs: number, uncMs = 15): string {
  const row = new Array(28).fill('');
  row[0] = String(elapsedNs);
  row[1] = String(1793137731473 + Math.round(elapsedNs / 1e6));
  row[3] = 'gnss_clock';
  row[26] = String(gnssUtcMs);
  row[27] = String(uncMs);
  return row.join(',');
}

/** A camera_clock probe row: elapsed midpoint, camera media clock, RTT, phase. */
export function cameraClockCsvRow(
  elapsedNs: number,
  mediaTime: number,
  rttMs = 20,
  phase = 'recording',
): string {
  const row = new Array(28).fill('');
  row[0] = String(elapsedNs);
  row[1] = String(1793137731473 + Math.round(elapsedNs / 1e6));
  row[3] = 'camera_clock';
  row[19] = phase;
  row[24] = String(mediaTime);
  row[25] = String(rttMs);
  return row.join(',');
}

/** A GPS row carrying its own GNSS UTC timestamp and an ISO date. */
export function gpsUtcCsvRow(row: GpsRow & { gpsUtc: string; isoUtc: string }): string {
  const cells = gpsCsvRow(row).split(',');
  cells[2] = row.isoUtc;
  cells[4] = row.gpsUtc;
  return cells.join(',');
}



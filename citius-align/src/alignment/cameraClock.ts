import { numeric } from '../core/csv.ts';

export interface CameraClockCalibration {
  /** Camera media milliseconds minus phone UTC milliseconds (different clock origins). */
  cameraMinusPhoneMs: number;
  phoneUtcMs: number;
  elapsedNs: number;
  uncertaintyMs: number;
  unit: 'ms' | 'us';
}

/** Read explicit diagnostic metadata, discarding measurements after clock writes/failures. */
export function readCameraCalibrations(rows: Array<Record<string, string>>): CameraClockCalibration[] {
  let measurements: CameraClockCalibration[] = [];
  for (const row of rows) {
    if (row.source === 'camera' && row.camera_action === 'setLocalTime') measurements = [];
    if (row.source !== 'camera_sync') continue;
    const detail = Object.fromEntries((row.detail ?? '').split(';').map(part => {
      const at = part.indexOf('=');
      return at < 0 ? [part.trim(), ''] : [part.slice(0, at).trim(), part.slice(at + 1).trim()];
    }));
    const offset = numeric(detail.camera_minus_phone_ms);
    const phone = numeric(detail.phone_probe_utc_ms);
    const before = numeric(detail.before_elapsed_ns), after = numeric(detail.after_elapsed_ns);
    const uncertainty = numeric(row.clock_uncertainty_ms);
    const raw = numeric(row.camera_media_time);
    const unit = detail.camera_clock_unit;
    if (detail.sync_status !== 'measured' || detail.clock_kind !== 'media' ||
        (unit !== 'ms' && unit !== 'us') || offset == null || phone == null ||
        before == null || after == null || after < before || uncertainty == null || uncertainty < 0 ||
        raw == null || raw <= 0) {
      measurements = [];
      continue;
    }
    const cameraMs = unit === 'us' ? raw / 1000 : raw;
    if (Math.abs(cameraMs - (phone + offset)) > 1) continue;
    // Cached pre-session checks are retained only when still fresh at logging time.
    const logged = numeric(row.elapsed_ns);
    const elapsedNs = before + (after - before) / 2;
    if (logged == null || logged + 1 < elapsedNs || logged - elapsedNs > 30e9) continue;
    measurements.push({ cameraMinusPhoneMs: offset, phoneUtcMs: phone, elapsedNs, uncertaintyMs: uncertainty, unit });
  }
  return measurements;
}

/** Extract the latest `time_zone_seconds` sent by Citius in a `setLocalTime` row. */
export function readCameraTimeZoneSeconds(
  rows: Array<Record<string, string>>,
): number | null {
  let tz: number | null = null;
  for (const row of rows) {
    if (
      row.source?.trim().toLowerCase() !== "camera" ||
      row.camera_action?.trim() !== "setLocalTime" ||
      row.camera_outcome?.trim() !== "ok"
    )
      continue;
    for (const part of (row.detail ?? "").split(";")) {
      const at = part.indexOf("=");
      if (at < 0) continue;
      if (part.slice(0, at).trim() === "time_zone_seconds") {
        const v = numeric(part.slice(at + 1).trim());
        if (v != null && Math.abs(v) <= 18 * 3600) tz = v;
      }
    }
  }
  return tz;
}

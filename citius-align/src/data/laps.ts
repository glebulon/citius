import { numeric } from '../core/csv.ts';
import { gpsUtcEpochMs } from './session.ts';

export interface LapTiming { index: number; start: number; end: number | null; duration?: number }

/** Only explicit timing boundaries establish a lap; staging's lap label does not. */
export function readLapTimings(records: Record<string, string>[], times: Array<number | null>): LapTiming[] {
  const laps = new Map<number, LapTiming>();
  records.forEach((row, i) => {
    if (row.source?.trim().toLowerCase() !== 'lap' || times[i] == null) return;
    let detail: {event?: string; lap?: number; duration_s?: number};
    try { detail = JSON.parse(row.detail); } catch { return; }
    if (!detail || typeof detail !== 'object') return;
    const index = detail?.lap ?? numeric(row.lap);
    if (index == null || !Number.isInteger(index) || index < 1) return;
    if (detail.event === 'start') laps.set(index, {index, start: times[i]!, end: null});
    const lap = laps.get(index);
    if (detail.event === 'finish' && lap && times[i]! > lap.start) {
      lap.end = times[i]!;
      if(typeof detail.duration_s==='number' && Number.isFinite(detail.duration_s) && detail.duration_s>0)
        lap.duration=detail.duration_s;
    }
  });
  return [...laps.values()].sort((a,b) => a.start-b.start);
}

/** Legacy adapters use absolute UTC milliseconds; the browser model uses seconds. */
export function lapEpochTimings(records: Record<string,string>[]): LapTiming[] {
  return readLapTimings(records, records.map(row => gpsUtcEpochMs(row.gps_utc, row.iso_utc, numeric(row.phone_utc_ms)) ?? numeric(row.phone_utc_ms)));
}

export function lapAt(laps: LapTiming[], t: number): { index: number; elapsed: number | null } {
  const lap = laps.findLast(lap => lap.start <= t + 1e-8);
  if (!lap) return {index: 0, elapsed: null};
  const elapsed=Math.max(0, Math.min(t, lap.end ?? t)-lap.start);
  return {index: lap.index, elapsed: lap.duration != null && lap.end != null ? elapsed*lap.duration/(lap.end-lap.start):elapsed};
}

export function lapDuration(lap: LapTiming, unitsPerSecond=1): number {
  return lap.duration ?? ((lap.end ?? lap.start)-lap.start)/unitsPerSecond;
}

export function lapDurationTag(index: number, duration: number): string {
  const ms = Math.round(Math.max(0,duration)*1000);
  return `# Lap ${index}: ${String(Math.floor(ms/3600000)).padStart(2,'0')}:${String(Math.floor(ms/60000)%60).padStart(2,'0')}:${((ms%60000)/1000).toFixed(3).padStart(6,'0')}`;
}

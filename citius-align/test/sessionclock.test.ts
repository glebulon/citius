import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { gpsUtcEpochMs, readSessionCsv } from '../src/data/session.ts';
import { buildCitiusCsv, gnssClockCsvRow, cameraClockCsvRow, gpsUtcCsvRow } from './helpers.ts';

/** Format an epoch-ms instant as the log's gps_utc column ("HHMMSS.sss"). */
function tod(utcMs: number): string {
  const d = new Date(utcMs);
  const p = (n: number, w = 2) => String(n).padStart(w, '0');
  return `${p(d.getUTCHours())}${p(d.getUTCMinutes())}${p(d.getUTCSeconds())}.${p(d.getUTCMilliseconds(), 3)}`;
}

const EN = 10_000_000_000; // first logged elapsed_ns
const GNSS_OFFSET = 1_793_137_700_000; // gnssUtcMs = GNSS_OFFSET + elapsedMs

function gnssRow(i: number): string {
  const elapsed = EN + i * 20e9;
  return gnssClockCsvRow(elapsed, GNSS_OFFSET + elapsed / 1e6);
}

describe('GNSS-UTC GPS retiming', () => {
  const trueFixMs = GNSS_OFFSET + (EN + 5e9) / 1e6; // fix valid at elapsed EN+5e9
  const jitteredArrival = EN + 5e9 + 2.5e9; // Bluetooth delivered it 2.5 s late
  const rows = [
    gnssRow(0),
    gnssRow(1),
    gnssRow(2),
    gnssRow(3),
    gnssRow(4),
    gpsUtcCsvRow({
      t: jitteredArrival / 1e9,
      lat: 42.5795325,
      lon: -71.0844131,
      speedKmh: 36,
      gpsUtc: tod(trueFixMs),
      isoUtc: new Date(trueFixMs).toISOString(),
    }),
    cameraClockCsvRow(EN + 1e9, 1000, 20, 'start'),
  ];
  const session = readSessionCsv(buildCitiusCsv(rows));

  it('times the fix at its GNSS timestamp, not arrival', () => {
    const lat = session.channel('gps.latitude');
    assert.ok(lat);
    assert.equal(lat.length, 1);
    assert.ok(Math.abs(lat.times[0] - (EN + 5e9 - session.originElapsedNs) / 1e9) < 1e-6);
    // The fix maps back to elapsed EN+5e9 even though it arrived at EN+7.5e9.
    assert.ok(Math.abs(lat.times[0] - 5) < 1e-6, `t=${lat.times[0]}`);
  });

  it('exposes the gnss clock and camera probes, and accepts clock rows', () => {
    assert.equal(session.clock.kind, 'gnss');
    assert.equal(session.clock.points, 5);
    assert.equal(session.originElapsedNs, EN);
    assert.equal(session.cameraProbes.length, 1);
    assert.equal(session.cameraProbes[0].phase, 'start');
    assert.equal(session.report.accepted, 7); // 5 gnss + 1 gps + 1 camera_clock
    assert.ok(session.report.warnings.some((w) => w.includes('retimed')));
  });

  it('keeps arrival timestamps under the arrival option', () => {
    const arrival = readSessionCsv(buildCitiusCsv(rows), { gpsTimebase: 'arrival' });
    const lat = arrival.channel('gps.latitude');
    assert.ok(lat);
    assert.ok(Math.abs(lat.times[0] - 7.5) < 1e-6, `t=${lat.times[0]}`);
  });

  it('lets retimed GPS shift the session origin earlier than the first row', () => {
    // Fix valid 2 s before the log's first row but arriving 1 s into it.
    const early = GNSS_OFFSET + (EN - 2e9) / 1e6;
    const s = readSessionCsv(
      buildCitiusCsv([
        gnssRow(0),
        gnssRow(4),
        gpsUtcCsvRow({ t: (EN + 1e9) / 1e9, lat: 42.5, lon: -71, gpsUtc: tod(early), isoUtc: new Date(early).toISOString() }),
      ]),
    );
    assert.ok(s.originElapsedNs < EN, `origin ${s.originElapsedNs}`);
    const lat = s.channel('gps.latitude');
    assert.ok(lat && lat.times[0] >= 0);
  });
});

describe('phone wall-clock fallback', () => {
  it('retimes via per-row phone_utc_ms when no gnss_clock rows exist', () => {
    // phone_utc_ms (helper base 1793137731473 + arrival) shares the arrival
    // jitter, so the median offset still recovers the fix's true time.
    const trueFixMs = 1_793_137_731_473 + 5_000; // t=5 s on the wall clock
    const rows = [
      gpsUtcCsvRow({
        t: 7.5, // arrival, 2.5 s late
        lat: 42.5,
        lon: -71,
        gpsUtc: tod(trueFixMs),
        isoUtc: new Date(trueFixMs).toISOString(),
      }),
    ];
    const s = readSessionCsv(buildCitiusCsv(rows));
    assert.equal(s.clock.kind, 'phone-wall-clock');
    const lat = s.channel('gps.latitude');
    assert.ok(lat);
    // Resolved to its true time (wall 5 s), which becomes the session origin.
    assert.ok(Math.abs(lat.times[0]) < 0.01, `t=${lat.times[0]}`);
  });
});

describe('gpsUtcEpochMs', () => {
  it('parses HHMMSS.sss against the iso date', () => {
    const ms = gpsUtcEpochMs('123519.100', '2026-11-05T12:35:20.000Z', null);
    assert.equal(ms, Date.UTC(2026, 10, 5, 12, 35, 19, 100));
  });

  it('rolls across midnight when the phone clock disagrees by half a day', () => {
    const phone = Date.UTC(2026, 10, 5, 23, 59, 59, 900);
    const ms = gpsUtcEpochMs('000000.100', '2026-11-05T23:59:59.900Z', phone);
    assert.equal(ms, Date.UTC(2026, 10, 6, 0, 0, 0, 100));
  });

  it('returns null for unparseable gps_utc', () => {
    assert.equal(gpsUtcEpochMs('', '2026-11-05T00:00:00Z', null), null);
    assert.equal(gpsUtcEpochMs('abc', '2026-11-05T00:00:00Z', null), null);
  });
});

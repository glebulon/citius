import assert from 'node:assert/strict';
import { it } from 'node:test';
import { parseLog } from '../src/alignment/import.ts';
import { suggest } from '../src/alignment/sync.ts';
import { readCameraCalibrations } from '../src/alignment/cameraClock.ts';
import { report } from '../src/alignment/export.ts';

const phone = Date.parse('2026-11-06T12:00:01.010Z');
const measurement = {
  elapsed_ns: '2010000000', source: 'camera_sync', camera_media_time: '9010',
  clock_uncertainty_ms: '10.5',
  detail: `phase=diagnostic; clock_kind=media; camera_clock_unit=ms; camera_minus_phone_ms=${9010-phone}; phone_probe_utc_ms=${phone}; before_elapsed_ns=2000000000; after_elapsed_ns=2020000000; sync_status=measured; wall_clock_verified=false`
};
const csv = (rows: Record<string, string>[]) => {
  const keys = ['elapsed_ns', 'phone_utc_ms', 'source', 'gps_utc', 'latitude', 'longitude', 'speed_kmh',
    'camera_media_time', 'clock_uncertainty_ms', 'detail'];
  return new TextEncoder().encode([keys.join(','), ...rows.map(r => keys.map(k => r[k] ?? '').join(','))].join('\n'));
};

it('imports Android diagnostic CSV and applies signed camera offset to video media time', () => {
  const log = parseLog('run.csv', csv([
    { elapsed_ns: '1000000000', phone_utc_ms: String(phone-1010), source:'gps', gps_utc:'120000.00', latitude:'42', longitude:'-71', speed_kmh:'36' },
    measurement,
    { elapsed_ns: '11000000000', phone_utc_ms: String(phone+8990), source:'gps', gps_utc:'120010.00', latitude:'42.001', longitude:'-71', speed_kmh:'36' }
  ]));
  assert.equal(log.cameraCalibrations?.length, 1);
  const alignment = suggest(log, { utcMs:null, source:'test', duration:5, trailer:{ firstFrameUs: 10000000 } });
  // At camera 9010 ms the phone is at elapsed 2010 ms. Camera frame 10000 ms is elapsed 3000 ms.
  assert.equal(alignment.offset, 2);
  assert.equal(alignment.source, 'Recorded camera clock offset');
  assert.equal(alignment.uncertaintyMs, 10.5);
  const exported = report(log, { offset:2, referenceUtcMs:phone, source:alignment.source, videoName:'run.mp4' }, 'csv');
  assert.equal(exported.cameraClockCalibrations.length, 1);
  // A media-to-phone offset must never be applied to an MP4 wall-clock timestamp.
  const withoutMediaClock = suggest(log, { utcMs:null, source:'test', duration:5, trailer:null });
  assert.equal(withoutMediaClock.offset, null);
});

it('rejects failed/unknown clock readings and invalidates calibration after setting camera time', () => {
  assert.equal(readCameraCalibrations([measurement]).length, 1);
  assert.equal(readCameraCalibrations([measurement, { source:'camera', camera_action:'setLocalTime' }]).length, 0);
  assert.equal(readCameraCalibrations([measurement, {...measurement, detail:'sync_status=unavailable'}]).length, 0);
  assert.equal(readCameraCalibrations([{...measurement, elapsed_ns:'40000000000'}]).length, 0);
  assert.equal(readCameraCalibrations([{...measurement, camera_media_time:'0'}]).length, 0);
});

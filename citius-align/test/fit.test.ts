import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { Decoder, Stream } from '@garmin/fitsdk';
import { buildFitExport } from '../src/data/fit.ts';
import type { ExportContext } from '../src/data/exports.ts';
import { buildExport } from '../src/data/exports.ts';

const utc = Date.UTC(2026, 10, 5, 15, 0, 0);
function context(): ExportContext {
  return {
    header: [],
    rows: [],
    times: [0, 0.1, 0.2],
    clockMap: null,
    offsetSeconds: 0.05,
    syncMethod: 'manual',
    cameraUtcMs: utc + 6050,
    frame0UtcMs: utc + 50,
    videoName: 'test.mp4',
    records: [
      {
        source: 'gps',
        phone_utc_ms: String(utc),
        latitude: '42.5',
        longitude: '-71',
        speed_kmh: '36',
        altitude_m: '65.4',
        heading_deg: '90',
        accel_lateral_g: '0.5',
        accel_longitudinal_g: '-1',
      },
      { source: 'gps', phone_utc_ms: String(utc + 100), latitude: '42.5', longitude: '-71', speed_kmh: '36' },
      {
        source: 'gps',
        phone_utc_ms: String(utc + 200),
        latitude: '42.5',
        longitude: '-71',
        accel_lateral_g: '0',
        accel_longitudinal_g: '0',
      },
    ],
  };
}

describe('FIT export', () => {
  it('aligns every OBD channel with GPS and acceleration using one clock and camera shift', () => {
    const ctx = context();
    ctx.clockMap = { a: 1, b: utc };
    ctx.records.push(
      {
        source: 'obd',
        elapsed_ns: '50000000',
        phone_utc_ms: String(utc + 4050),
        obd_pid: '0C',
        obd_channel: 'Engine speed',
        obd_value: '3500',
        obd_unit: 'rpm',
        obd_latency_ms: '21.5',
      },
      {
        source: 'obd',
        elapsed_ns: '70000000',
        phone_utc_ms: String(utc + 4070),
        obd_pid: '11',
        obd_channel: 'Throttle position',
        obd_value: '20',
        obd_unit: '%',
      },
      {
        source: 'obd',
        elapsed_ns: '150000000',
        phone_utc_ms: String(utc + 4150),
        obd_pid: 'AB',
        obd_channel: 'Custom & channel',
        obd_value: '-2.125',
        obd_unit: 'custom',
      }
    );
    const decoder = new Decoder(Stream.fromByteArray(buildFitExport(ctx).content));
    assert.equal(decoder.checkIntegrity(), true);
    const { messages, errors } = decoder.read();
    assert.deepEqual(errors, []);
    const records = messages.recordMesgs!;
    assert.equal(records.length, 6);
    const fields = messages.fieldDescriptionMesgs!;
    const rpmKey = fields.find((f) => f.fieldName === 'obd_0C_Engine speed')!.key!;
    const throttleKey = fields.find((f) => f.fieldName === 'obd_11_Throttle position')!.key!;
    const customKey = fields.find((f) => f.fieldName === 'obd_AB_Custom & channel')!.key!;
    assert.equal(records[1].developerFields![rpmKey], 3500);
    assert.equal(records[1].developerFields![4], 0); // OBD at UTC+50 ms = video frame 0
    assert.equal(records[1].developerFields![6], utc + 50); // no 4-second phone wall-clock error
    assert.equal(records[1].developerFields![7], 21.5);
    assert.equal(records[1].positionLat, undefined); // no invented GPS fix
    assert.equal(records[1].developerFields![0], undefined); // no stale acceleration
    assert.equal(records[2].developerFields![throttleKey], 20);
    assert.equal(records[4].developerFields![customKey], -2.125);
    assert.equal(messages.obdiiDataMesgs!.length, 2);
    assert.deepEqual(messages.obdiiDataMesgs![0].rawData, [0x36, 0xb0]);
    assert.equal(messages.obdiiDataMesgs![0].timestampMs, 50);
    assert.equal((messages.obdiiDataMesgs![0].timestamp as Date).getTime(), utc + 6000);
    assert.equal(messages.gpsMetadataMesgs!.length, 3);
    assert.equal(messages.accelerometerDataMesgs!.length, 2);
    assert.equal(messages.accelerometerDataMesgs![0].calibratedAccelX![0], -1);
    assert.equal(messages.accelerometerDataMesgs![0].calibratedAccelY![0], 0.5);
    for (const type of ['gpx', 'gpx-utc'] as const) {
      const { content } = buildExport(type, ctx);
      assert.equal(content.split('<citius:sample ').length - 1, 3);
      const shifted = new Date(utc + 50 + (type === 'gpx' ? 6000 : 0)).toISOString();
      assert.ok(
        content.includes(
          `time="${shifted}" pid="0C" channel="Engine speed" unit="rpm" value="3500" latency_ms="21.5"`
        )
      );
      assert.ok(content.includes('channel="Custom &amp; channel" unit="custom" value="-2.125"'));
    }
  });
  it('round-trips GPS, fractional timestamps, signed acceleration and zero through Garmin SDK', () => {
    const { content } = buildFitExport(context());
    assert.equal(Buffer.from(content).subarray(8, 12).toString(), '.FIT');
    const decoder = new Decoder(Stream.fromByteArray(content));
    assert.equal(decoder.checkIntegrity(), true);
    const { messages, errors } = decoder.read();
    assert.deepEqual(errors, []);
    const records = messages.recordMesgs!;
    assert.equal(records.length, 3);
    assert.equal(records[0].enhancedSpeed, 10);
    assert.ok(Math.abs(Number(records[0].enhancedAltitude) - 65.4) < 1e-9);
    assert.equal((records[0].timestamp as Date).getTime(), utc + 6000);
    assert.ok(Math.abs(Number(records[1].time128) - 0.1) <= 1 / 128);
    assert.equal(records[0].developerFields![0], 4.903325);
    assert.equal(records[0].developerFields![1], 0.5);
    assert.equal(records[0].developerFields![2], -9.80665);
    assert.equal(records[0].developerFields![3], -1);
    assert.equal(records[0].developerFields![4], -0.05);
    assert.equal(records[1].developerFields![0], undefined);
    assert.equal(records[1].developerFields![3], undefined);
    assert.equal(records[2].developerFields![1], 0);
    assert.equal(records[2].developerFields![3], 0);
    assert.equal(messages.sessionMesgs!.length, 1);
    assert.equal(messages.activityMesgs!.length, 1);
    assert.equal(messages.fieldDescriptionMesgs![0].fieldName, 'accel_lateral_mps2');
  });

  it('is deterministic and rejects sessions without timestamped GPS data', () => {
    assert.deepEqual(buildFitExport(context()).content, buildFitExport(context()).content);
    assert.throws(() => buildFitExport({ ...context(), records: [] }), /No GPS samples/);
  });
});

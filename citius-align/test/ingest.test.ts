import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { decodeInsGps, insGpsToChannels } from '../src/data/insgps.ts';
import { readSessionCsv } from '../src/data/session.ts';
import { buildCitiusCsv, cameraCsvRow, gpsCsvRow, obdCsvRow } from './helpers.ts';

describe('citius session CSV ingestion', () => {
  const rows = [
    gpsCsvRow({ t: 0, lat: 42.5795325, lon: -71.0844131, speedKmh: 0, heading: 292.9 }),
    gpsCsvRow({ t: 0.1, lat: 42.5795326, lon: -71.0844132, speedKmh: 36, heading: 293.1 }),
    gpsCsvRow({ t: 0.2, lat: 42.5795327, lon: -71.0844133, speedKmh: 100, heading: 293.3 }),
    // A GPS row without a fix is rejected, not interpolated.
    '500000000,1793137731973,,gps,,,,-71.0,10,5,,,,,,,,,',
    obdCsvRow(0.15, 'Engine RPM', 2500, 'rpm'),
    obdCsvRow(0.25, 'Vehicle speed', 40, 'km/h'),
    obdCsvRow(0.3, 'Wheel slip', 3, 'furlongs'),
    cameraCsvRow(0.05, 'startCapture'),
    cameraCsvRow(0.4, 'stopCapture'),
  ];
  const session = readSessionCsv(buildCitiusCsv(rows));

  it('reads GPS channels in canonical units', () => {
    const speed = session.channel('gps.speed');
    assert.ok(speed);
    assert.equal(speed.unit, 'm/s');
    assert.ok(Math.abs((speed.at(0.2) as number) - 27.7777777) < 1e-5);
    assert.ok(Math.abs((session.channel('gps.latitude')?.at(0) as number) - 42.5795325) < 1e-9);
    assert.equal(session.channel('gps.heading')?.at(0), 292.9);
  });

  it('converts OBD channels to canonical units and keeps the label', () => {
    const rpm = session.channel('obd.engine_rpm');
    assert.ok(rpm);
    assert.equal(rpm.unit, 'rpm');
    assert.equal(rpm.label, 'Engine RPM');
    assert.equal(rpm.at(0.15), 2500);
    const speed = session.channel('obd.vehicle_speed');
    assert.ok(Math.abs((speed?.at(0.25) as number) - 11.111111) < 1e-5);
  });

  it('skips channels whose unit it cannot interpret, and says so', () => {
    assert.equal(session.channel('obd.wheel_slip'), null);
    assert.ok(session.report.warnings.some((w) => w.includes('furlongs')));
  });

  it('keeps camera rows as events and counts the rejected rows', () => {
    assert.deepEqual(
      session.events.map((e) => e.kind),
      ['startCapture', 'stopCapture'],
    );
    // Rejected: the GPS row without a fix and the channel with an unknown unit.
    assert.equal(session.report.rejected, 2);
    assert.equal(session.report.accepted, 7);
  });

  it('derives distance from measured positions only', () => {
    const distance = session.channel('derived.distance');
    assert.ok(distance);
    assert.equal(distance.unit, 'm');
    assert.equal(distance.at(0), 0);
    assert.ok((distance.at(0.2) as number) > 0);
  });
});

describe('session CSV rejection of foreign files', () => {
  it('explains which column is missing', () => {
    assert.throws(() => readSessionCsv('a,b,c\r\n1,2,3'), /missing column "elapsed_ns"/);
  });
});

describe('InsGps decoding', () => {
  function record(options: {
    utcSeconds: number;
    ms: number;
    lat: number;
    lon: number;
    speed: number;
    course: number;
  }): Buffer {
    const buffer = Buffer.alloc(53);
    buffer.writeBigUInt64LE(BigInt(options.utcSeconds), 0);
    buffer.writeUInt16LE(options.ms, 8);
    buffer.writeUInt8(0x41, 10);
    buffer.writeDoubleLE(Math.abs(options.lat), 11);
    buffer.writeUInt8(options.lat < 0 ? 0x53 : 0x4e, 19);
    buffer.writeDoubleLE(Math.abs(options.lon), 20);
    buffer.writeUInt8(options.lon < 0 ? 0x57 : 0x45, 28);
    buffer.writeDoubleLE(options.speed, 29);
    buffer.writeDoubleLE(options.course, 37);
    buffer.writeDoubleLE(0, 45);
    return buffer;
  }

  it('decodes fixed 53-byte records with hemispheres', () => {
    const buffer = Buffer.concat([
      record({ utcSeconds: 1792967004, ms: 141, lat: 42.5, lon: -71.0, speed: 12.5, course: 91 }),
      record({ utcSeconds: 1792967004, ms: 643, lat: -33.5, lon: 151.2, speed: 0, course: 0 }),
    ]);
    const decoded = decodeInsGps(buffer);
    assert.equal(decoded.records.length, 2);
    assert.equal(decoded.trailingBytes, 0);
    assert.ok(Math.abs(decoded.records[0].latitude - 42.5) < 1e-9);
    assert.ok(Math.abs(decoded.records[0].longitude + 71) < 1e-9);
    assert.ok(decoded.records[1].latitude < 0);
    assert.ok(decoded.records[1].longitude > 0);
    assert.equal(decoded.records[0].utcMs, 1792967004141);

    const channels = insGpsToChannels(decoded);
    assert.deepEqual(channels.channels.map((c) => c.id).sort(), [
      'gps.heading',
      'gps.latitude',
      'gps.longitude',
      'gps.speed',
    ]);
    // The SDK's last field is geoid undulation, so no altitude channel exists.
    assert.equal(channels.channels.some((c) => c.id === 'gps.altitude'), false);
    const speed = channels.channels.find((c) => c.id === 'gps.speed');
    assert.equal(speed?.at(0.502), 0);
  });

  it('reports trailing bytes instead of inventing a record', () => {
    const buffer = Buffer.concat([record({ utcSeconds: 100, ms: 0, lat: 1, lon: 1, speed: 1, course: 0 }), Buffer.alloc(7)]);
    const decoded = decodeInsGps(buffer);
    assert.equal(decoded.records.length, 1);
    assert.equal(decoded.trailingBytes, 7);
    assert.ok(insGpsToChannels(decoded).warnings.some((w) => w.includes('trailing')));
  });
});

import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { channel, type Log } from '../src/alignment/model.ts';
import { gpsPath } from '../src/alignment/path.ts';

function log(fixes: Array<[t: number, lat: number, lon: number]>, heading: Array<[number, number]> = []): Log {
  return {
    name: 'test', format: 'test', startUtcMs: null, duration: 10, samples: fixes.length,
    warnings: [], precision: '', embeddedOffset: null, cameraProbes: [], originElapsedNs: NaN, events: [],
    channels: [
      channel('gps.latitude', 'deg', fixes.map(([t, lat]) => [t, lat])),
      channel('gps.longitude', 'deg', fixes.map(([t, , lon]) => [t, lon])),
      ...(heading.length ? [channel('gps.heading', 'deg', heading)] : []),
    ],
  };
}

describe('gpsPath', () => {
  it('draws north up, inside the view, and locates positions between fixes', () => {
    const path = gpsPath(log([[0, 43, -71], [1, 43.001, -71], [2, 43.001, -70.999]], [[0, 0], [2, 90]]), 320, 200)!;
    const start = path.locate(0)!, north = path.locate(1)!, east = path.locate(2)!, middle = path.locate(0.5)!;
    assert.ok(north.y < start.y);
    assert.ok(Math.abs(north.x - start.x) < 1e-6);
    assert.ok(east.x > north.x);
    assert.ok(Math.abs(middle.y - (start.y + north.y) / 2) < 1e-6);
    assert.equal(north.heading, 45);
    for (const p of [start, north, east]) assert.ok(p.x >= 0 && p.x <= 320 && p.y >= 0 && p.y <= 200);
    assert.equal(path.d.match(/M/g)!.length, 1);
  });

  it('leaves recording gaps open and shows no position inside or outside them', () => {
    const path = gpsPath(log([[0, 43, -71], [1, 43.0001, -71], [2, 43.0002, -71], [9, 43.001, -71], [10, 43.0011, -71]]), 320, 200)!;
    assert.equal(path.d.match(/M/g)!.length, 2);
    for (const t of [-1, 5, 11, NaN]) assert.equal(path.locate(t), null);
    assert.equal(path.locate(1)!.heading, null);
  });

  it('does not magnify a stationary receiver, and needs positions', () => {
    const path = gpsPath(log([[0, 43, -71], [1, 43, -71]]), 320, 200)!;
    assert.ok(path.pixelsPerMetre < 10);
    assert.ok(!/NaN|Infinity/.test(path.d));
    assert.equal(gpsPath(log([]), 320, 200), null);
  });
});

import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { computeVideoSync } from '../src/data/videoSync.ts';
import type { CameraProbe } from '../src/data/session.ts';

const TRAILER = { firstFrameUs: 1_000_000 }; // 1 s into the camera media clock
const DURATION = 60;

function probe(elapsedNs: number, mediaTime: number, rttMs = 20, phase = 'recording'): CameraProbe {
  return { elapsedNs, mediaTime, rttMs, phase };
}

describe('computeVideoSync', () => {
  it('rejects zero and frozen clocks even when they fit a short video span', () => {
    for (const value of [0, 1000]) {
      const sync = computeVideoSync({ trailer: TRAILER, probes: [probe(5e9, value, 10, 'start'), probe(15e9, value, 10, 'recording')], originElapsedNs: 1e9, durationSeconds: DURATION, events: [{t: 3, kind:'startCapture'}] });
      assert.equal(sync.method, 'start-event');
      assert.equal(sync.offsetSeconds, 3);
      assert.match(sync.warnings.join(' '), /zero or a non-advancing clock/);
    }
  });
  it('maps the first frame through a single ms-unit probe', () => {
    const sync = computeVideoSync({
      trailer: TRAILER,
      // Media time 1000 ms = 1 s = firstFrameUs → phone 5 s mark is frame 0.
      probes: [probe(5e9, 1000)],
      originElapsedNs: 1e9,
      durationSeconds: DURATION,
      events: [],
    });
    assert.equal(sync.method, 'camera-clock');
    assert.equal(sync.mediaTimeUnit, 'ms');
    assert.ok(Math.abs(sync.offsetSeconds - 4) < 1e-6);
    assert.equal(sync.probesUsed, 1);
    assert.equal(sync.uncertaintyMs, 10.5); // rtt/2 + 0.5 ms unit rounding
  });

  it('detects µs-unit probes', () => {
    const sync = computeVideoSync({
      trailer: TRAILER,
      probes: [probe(5e9, 1_000_000)], // 1 s expressed in µs
      originElapsedNs: 1e9,
      durationSeconds: DURATION,
      events: [],
    });
    assert.equal(sync.method, 'camera-clock');
    assert.equal(sync.mediaTimeUnit, 'us');
    assert.ok(Math.abs(sync.offsetSeconds - 4) < 1e-6);
    assert.equal(sync.uncertaintyMs, 10); // rtt/2, no unit rounding
  });

  it('fits camera drift when phase-best probes span ≥30 s', () => {
    // Camera media clock runs 0.5% fast: elapsed_ns = 1005 * cam_us + 3.995e9.
    const sync = computeVideoSync({
      trailer: TRAILER,
      probes: [
        probe(5e9, 1000, 30, 'start'), // 1e6 µs
        probe(19_999_625_000, 15925, 40, 'recording'), // 15.925e6 µs
        probe(64_995_485_000, 60697, 25, 'stop'), // 60.697e6 µs
      ],
      originElapsedNs: 0,
      durationSeconds: DURATION,
      events: [],
    });
    assert.equal(sync.method, 'camera-clock');
    assert.ok(Math.abs(sync.offsetSeconds - 5) < 1e-4, `offset ${sync.offsetSeconds}`);
  });

  it('falls back to the startCapture event when probes do not fit', () => {
    const sync = computeVideoSync({
      trailer: TRAILER,
      probes: [probe(5e9, 999_999_999_999)], // media clock unrelated to this video
      originElapsedNs: 0,
      durationSeconds: DURATION,
      events: [{ t: 3.25, kind: 'startCapture' }],
    });
    assert.equal(sync.method, 'start-event');
    assert.equal(sync.offsetSeconds, 3.25);
    assert.equal(sync.uncertaintyMs, null);
    assert.ok(sync.warnings.some((w) => w.includes('first-frame')));
  });

  it('uses the startCapture event when no probes exist', () => {
    const sync = computeVideoSync({
      trailer: TRAILER,
      probes: [],
      originElapsedNs: 0,
      durationSeconds: DURATION,
      events: [{ t: 2.5, kind: 'startCapture' }],
    });
    assert.equal(sync.method, 'start-event');
    assert.equal(sync.offsetSeconds, 2.5);
  });

  it('picks the startCapture nearest the video timestamp when several exist', () => {
    // One log, two clips (e.g. a camera-test or a chaptered GoPro recording):
    // frame 0 of the second clip sits ~60 s into the session, not at the first
    // start event.
    const sync = computeVideoSync({
      trailer: TRAILER,
      probes: [],
      originElapsedNs: 0,
      durationSeconds: DURATION,
      events: [
        { t: 3.25, kind: 'startCapture' },
        { t: 62.9, kind: 'startCapture' },
      ],
      frame0HintSessionSeconds: 62.4,
    });
    assert.equal(sync.method, 'start-event');
    assert.equal(sync.offsetSeconds, 62.9);
  });

  it('keeps the first startCapture when no video timestamp hint exists', () => {
    const sync = computeVideoSync({
      trailer: TRAILER,
      probes: [],
      originElapsedNs: 0,
      durationSeconds: DURATION,
      events: [
        { t: 3.25, kind: 'startCapture' },
        { t: 62.9, kind: 'startCapture' },
      ],
    });
    assert.equal(sync.method, 'start-event');
    assert.equal(sync.offsetSeconds, 3.25);
  });

  // Event times from the 2026-12-27 (Bluetooth) and 2026-11-14 (Wi-Fi) Ace Pro sessions.
  const SKI = [
    { t: 0.204964, kind: 'startCapture', outcome: 'ok' },
    { t: 2.219331, kind: 'start_isWorking', outcome: 'ok', detail: 'recording=false' },
    { t: 2.470233, kind: 'start_isWorking', outcome: 'ok', detail: 'recording=true' },
    { t: 110.087727, kind: 'stopCapture', outcome: 'ok' },
  ];
  const stopSync = (over: Partial<Parameters<typeof computeVideoSync>[0]> = {}) =>
    computeVideoSync({ trailer: TRAILER, probes: [], originElapsedNs: 0, durationSeconds: 108.091317, events: SKI, ...over });

  it('works back from the stop command when no camera clock exists', () => {
    const sync = stopSync();
    assert.equal(sync.method, 'stop-event');
    assert.ok(Math.abs(sync.offsetSeconds - 2.146) < 0.001, `offset ${sync.offsetSeconds}`);
    assert.equal(sync.uncertaintyMs, 250);
  });

  it('agrees with the recorded camera clock on the November 14 session', () => {
    const sync = stopSync({
      durationSeconds: 41.207833,
      events: [
        { t: 0.156475, kind: 'startCapture', outcome: 'ok' },
        { t: 1.166, kind: 'start_isWorking', outcome: 'ok', detail: 'recording=true' },
        { t: 42.19, kind: 'stopCapture', outcome: 'ok' },
      ],
    });
    assert.equal(sync.method, 'stop-event');
    assert.ok(Math.abs(sync.offsetSeconds - 1.1861) < 0.25, `offset ${sync.offsetSeconds}`);
  });

  it('keeps the start command when the stop time cannot describe this video', () => {
    const cases: Array<[string, Parameters<typeof stopSync>[0]]> = [
      ['trimmed, split, or stopped early', { durationSeconds: 60 }],
      ['longer than the recording', { durationSeconds: 112 }],
      ['unknown length', { durationKnown: false }],
      ['no Insta360 trailer', { trailer: null }],
      ['failed stop', { events: SKI.map(e => e.kind === 'stopCapture' ? { ...e, outcome: 'error' } : e) }],
      ['no stop', { events: SKI.slice(0, 3) }],
    ];
    for (const [name, over] of cases) {
      const sync = stopSync(over);
      assert.equal(sync.method, 'start-event', name);
      assert.equal(sync.offsetSeconds, 0.204964, name);
    }
  });

  it('pairs each clip with its own stop command', () => {
    const later = SKI.map(e => ({ ...e, t: e.t + 200 }));
    const sync = stopSync({ events: [...SKI, ...later], frame0HintSessionSeconds: 202 });
    assert.equal(sync.method, 'stop-event');
    assert.ok(Math.abs(sync.offsetSeconds - 202.146) < 0.001);
    const missing = stopSync({ events: [...SKI.slice(0, 3), ...later], frame0HintSessionSeconds: 2 });
    assert.equal(missing.method, 'start-event');
  });

  it('reports method none without trailer, probes, or events', () => {
    const sync = computeVideoSync({
      trailer: null,
      probes: [],
      originElapsedNs: 0,
      durationSeconds: DURATION,
      events: [],
    });
    assert.equal(sync.method, 'none');
    assert.equal(sync.offsetSeconds, 0);
  });

  it('prefers the minimum-RTT probe within each phase', () => {
    const sync = computeVideoSync({
      trailer: TRAILER,
      probes: [
        probe(5e9, 1000, 80, 'start'), // high RTT: biased midpoint
        probe(5.4e9, 1000, 5, 'start'), // low RTT: media time read 0.4 s "late" is impossible,
        // so the mapping treats mediaTime as the value at midpoint 5.4e9
      ],
      originElapsedNs: 1e9,
      durationSeconds: DURATION,
      events: [],
    });
    assert.equal(sync.method, 'camera-clock');
    assert.ok(Math.abs(sync.offsetSeconds - 4.4) < 1e-6);
  });
});

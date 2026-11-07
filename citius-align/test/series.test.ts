import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { Series } from '../src/core/series.ts';

function series(samples: Array<[number, number]>, options: { maxGapSeconds?: number } = {}): Series {
  return new Series(
    { id: 'test', unit: 'm/s', maxGapSeconds: options.maxGapSeconds },
    samples.map(([t, v]) => ({ t, v })),
  );
}

describe('Series sampling', () => {
  it('interpolates linearly between samples', () => {
    const s = series([[0, 0], [1, 10], [2, 20]]);
    assert.equal(s.at(0.5), 5);
    assert.equal(s.at(1.25), 12.5);
  });

  it('never extrapolates outside the recorded range', () => {
    const s = series([[1, 10], [2, 20]]);
    assert.equal(s.at(0.9), null);
    assert.equal(s.at(2.1), null);
  });

  it('holds the previous value in step mode', () => {
    const s = series([[0, 3], [1, 9]]);
    assert.equal(s.at(0.99, 'step'), 3);
  });

  it('returns null inside a gap wider than maxGapSeconds', () => {
    const s = series([[0, 0], [1, 10], [10, 100]], { maxGapSeconds: 2 });
    assert.equal(s.at(5), null);
    assert.equal(s.at(0.5), 5);
    // 9.5 s still sits in the 1 -> 10 s hole, so it is missing, not interpolated.
    assert.equal(s.at(9.5), null);
    // Exact samples are always returned.
    assert.equal(s.at(10), 100);
    assert.equal(s.at(1), 10);
  });

  it('sorts and keeps the last value for duplicate timestamps', () => {
    const s = series([[1, 5], [0, 1], [1, 7]]);
    assert.deepEqual(Array.from(s.times), [0, 1]);
    assert.deepEqual(Array.from(s.values), [1, 7]);
  });

  it('reports the median interval', () => {
    const s = series([[0, 0], [0.1, 0], [0.2, 0], [0.9, 0]]);
    assert.ok(Math.abs(s.nominalInterval - 0.1) < 1e-9);
  });
});

describe('Series aggregates', () => {
  it('integrates with the trapezoid rule', () => {
    const s = series([[0, 10], [1, 10], [2, 10]]);
    assert.equal(s.integrate(0, 2), 20);
    const ramp = series([[0, 0], [2, 4]]);
    assert.equal(ramp.integrate(0, 2), 4);
  });

  it('refuses to integrate across a gap', () => {
    const s = series([[0, 10], [1, 10], [10, 10]], { maxGapSeconds: 0.5 });
    assert.ok(Number.isNaN(s.integrate(0, 10)));
  });

  it('returns samples inside a window only', () => {
    const s = series([[0, 0], [1, 1], [2, 2], [3, 3]]);
    assert.deepEqual(s.between(1, 2).map((x) => x.t), [1, 2]);
  });

  it('reports robust extents and gaps', () => {
    const s = series([[0, 0], [1, 1], [2, 100], [5, 2]]);
    assert.deepEqual(s.extent(), { min: 0, max: 100 });
    // A 30% tail trims both extremes, so the outlier stops dominating the scale.
    assert.deepEqual(s.robustExtent(0.3), { min: 1, max: 2 });
    assert.deepEqual(s.gaps(1.5), [[2, 5]]);
  });

  it('resamples onto a fixed grid with nulls in gaps', () => {
    const s = series([[0, 0], [1, 10], [5, 50]], { maxGapSeconds: 1.5 });
    const grid = s.resample(0, 5, 1);
    assert.equal(grid.length, 6);
    assert.equal(grid[0]?.v, 0);
    assert.equal(grid[3], null);
  });
});

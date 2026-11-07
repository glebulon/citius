import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import {
  convert,
  formatDuration,
  formatValue,
  fromCanonical,
  preferredUnit,
  requireUnit,
  resolveUnit,
  roundHalfAwayFromZero,
  toCanonical,
  UnitError,
} from '../src/core/units.ts';

describe('unit conversion', () => {
  it('converts speeds through the canonical m/s', () => {
    assert.ok(Math.abs(convert(100, 'km/h', 'm/s') - 27.777777) < 1e-5);
    assert.ok(Math.abs(convert(100, 'km/h', 'mph') - 62.137119) < 1e-5);
    assert.ok(Math.abs(convert(10, 'mph', 'km/h') - 16.09344) < 1e-9);
  });

  it('handles offset conversions for temperature', () => {
    assert.equal(convert(0, 'degC', 'degF'), 32);
    assert.ok(Math.abs(convert(100, 'degC', 'degF') - 212) < 1e-9);
    assert.ok(Math.abs(convert(32, 'degF', 'degC')) < 1e-9);
  });

  it('round-trips canonical values', () => {
    const canonical = toCanonical(88, 'mph');
    assert.ok(Math.abs(fromCanonical(canonical, 'mph') - 88) < 1e-9);
  });

  it('rejects conversions across quantities', () => {
    assert.throws(() => convert(1, 'km/h', 'm'), UnitError);
  });

  it('resolves log-file spellings and rejects nonsense', () => {
    assert.equal(resolveUnit('KM/H')?.id, 'km/h');
    assert.equal(resolveUnit('kmh')?.id, 'km/h');
    assert.equal(resolveUnit('°C')?.id, 'degC');
    assert.equal(resolveUnit('furlongs'), null);
    assert.throws(() => requireUnit('furlongs'), UnitError);
  });

  it('picks display units per system', () => {
    assert.equal(preferredUnit('speed', 'metric'), 'km/h');
    assert.equal(preferredUnit('speed', 'imperial'), 'mph');
    assert.equal(preferredUnit('pressure', 'imperial'), 'psi');
  });
});

describe('formatting', () => {
  it('rounds half away from zero, deterministically', () => {
    assert.equal(roundHalfAwayFromZero(1.005, 2), 1.01);
    assert.equal(roundHalfAwayFromZero(-1.005, 2), -1.01);
    assert.equal(roundHalfAwayFromZero(2.5, 0), 3);
  });

  it('formats values with explicit signs and units', () => {
    assert.equal(formatValue(12.345, 'km/h', { decimals: 1 }), '12.3');
    assert.equal(formatValue(-0.5, 's', { decimals: 2 }), '-0.50');
    assert.equal(formatValue(0.42, 's', { decimals: 2, sign: true }), '+0.42');
    assert.equal(formatValue(Number.NaN, 's'), 'n/a');
  });

  it('formats durations as lap times', () => {
    assert.equal(formatDuration(62.3456, { milliseconds: true }), '1:02.346');
    assert.equal(formatDuration(3725.5, { milliseconds: true }), '1:02:05.500');
    assert.equal(formatDuration(9.2), '0:09');
  });
});

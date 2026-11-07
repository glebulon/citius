/**
 * Unit model for the citius overlay engine.
 *
 * Every channel is stored in a single canonical unit per quantity, so that
 * interpolation, lap maths, and derived signals never mix units. Display
 * conversion happens once, at render time, through `convert`.
 *
 * No locale-dependent formatting is used: two runs on two machines must
 * produce byte-identical frames.
 */

export type Quantity =
  | 'speed'
  | 'distance'
  | 'temperature'
  | 'pressure'
  | 'angle'
  | 'duration'
  | 'ratio'
  | 'acceleration'
  | 'percent'
  | 'rpm'
  | 'count';

export type UnitSystem = 'metric' | 'imperial' | 'nautical';

export interface UnitDef {
  /** Stable identifier used in layouts and channel metadata. */
  id: string;
  quantity: Quantity;
  symbol: string;
  /** canonical = value * factor + offset */
  factor: number;
  offset: number;
  /** Default number of decimals when rendering. */
  decimals: number;
}

const DEFS: UnitDef[] = [
  // speed (canonical m/s)
  { id: 'm/s', quantity: 'speed', symbol: 'm/s', factor: 1, offset: 0, decimals: 1 },
  { id: 'km/h', quantity: 'speed', symbol: 'km/h', factor: 1 / 3.6, offset: 0, decimals: 0 },
  { id: 'mph', quantity: 'speed', symbol: 'mph', factor: 0.44704, offset: 0, decimals: 0 },
  { id: 'kn', quantity: 'speed', symbol: 'kn', factor: 1852 / 3600, offset: 0, decimals: 1 },

  // distance (canonical m)
  { id: 'm', quantity: 'distance', symbol: 'm', factor: 1, offset: 0, decimals: 0 },
  { id: 'km', quantity: 'distance', symbol: 'km', factor: 1000, offset: 0, decimals: 2 },
  { id: 'mi', quantity: 'distance', symbol: 'mi', factor: 1609.344, offset: 0, decimals: 2 },
  { id: 'ft', quantity: 'distance', symbol: 'ft', factor: 0.3048, offset: 0, decimals: 0 },

  // temperature (canonical degC)
  { id: 'degC', quantity: 'temperature', symbol: '\u00b0C', factor: 1, offset: 0, decimals: 1 },
  { id: 'degF', quantity: 'temperature', symbol: '\u00b0F', factor: 5 / 9, offset: -32 * (5 / 9), decimals: 1 },
  { id: 'K', quantity: 'temperature', symbol: 'K', factor: 1, offset: -273.15, decimals: 1 },

  // pressure (canonical kPa)
  { id: 'kPa', quantity: 'pressure', symbol: 'kPa', factor: 1, offset: 0, decimals: 1 },
  { id: 'mbar', quantity: 'pressure', symbol: 'mbar', factor: 0.1, offset: 0, decimals: 0 },
  { id: 'bar', quantity: 'pressure', symbol: 'bar', factor: 100, offset: 0, decimals: 2 },
  { id: 'psi', quantity: 'pressure', symbol: 'psi', factor: 6.894757, offset: 0, decimals: 1 },

  // angle (canonical deg)
  { id: 'deg', quantity: 'angle', symbol: '\u00b0', factor: 1, offset: 0, decimals: 0 },

  // duration (canonical s)
  { id: 's', quantity: 'duration', symbol: 's', factor: 1, offset: 0, decimals: 3 },
  { id: 'ms', quantity: 'duration', symbol: 'ms', factor: 0.001, offset: 0, decimals: 0 },
  { id: 'min', quantity: 'duration', symbol: 'min', factor: 60, offset: 0, decimals: 2 },

  // acceleration (canonical m/s^2)
  { id: 'm/s2', quantity: 'acceleration', symbol: 'm/s\u00b2', factor: 1, offset: 0, decimals: 2 },
  { id: 'g', quantity: 'acceleration', symbol: 'g', factor: 9.80665, offset: 0, decimals: 2 },

  { id: 'ratio', quantity: 'ratio', symbol: '', factor: 1, offset: 0, decimals: 2 },
  { id: '%', quantity: 'percent', symbol: '%', factor: 1, offset: 0, decimals: 0 },
  { id: 'rpm', quantity: 'rpm', symbol: 'rpm', factor: 1, offset: 0, decimals: 0 },
  { id: 'count', quantity: 'count', symbol: '', factor: 1, offset: 0, decimals: 0 },
];

const BY_ID = new Map(DEFS.map((u) => [u.id, u]));

/** Spellings that show up in log files, OBD adapters, and hand-written layouts. */
const ALIASES: Record<string, string> = {
  'mps': 'm/s',
  'm/s': 'm/s',
  'kmh': 'km/h',
  'kph': 'km/h',
  'kmph': 'km/h',
  'km/h': 'km/h',
  'mph': 'mph',
  'mi/h': 'mph',
  'knots': 'kn',
  'kts': 'kn',
  'kn': 'kn',
  'm': 'm',
  'meter': 'm',
  'meters': 'm',
  'metre': 'm',
  'metres': 'm',
  'km': 'km',
  'mi': 'mi',
  'mile': 'mi',
  'miles': 'mi',
  'ft': 'ft',
  'feet': 'ft',
  'degc': 'degC',
  'c': 'degC',
  '\u00b0c': 'degC',
  'celsius': 'degC',
  'degf': 'degF',
  'f': 'degF',
  '\u00b0f': 'degF',
  'fahrenheit': 'degF',
  'k': 'K',
  'kelvin': 'K',
  'kpa': 'kPa',
  'mbar': 'mbar',
  'hpa': 'mbar',
  'bar': 'bar',
  'psi': 'psi',
  'deg': 'deg',
  'degree': 'deg',
  'degrees': 'deg',
  '\u00b0': 'deg',
  's': 's',
  'sec': 's',
  'secs': 's',
  'second': 's',
  'seconds': 's',
  'ms': 'ms',
  'millisecond': 'ms',
  'milliseconds': 'ms',
  'min': 'min',
  'minute': 'min',
  'minutes': 'min',
  'm/s2': 'm/s2',
  'm/s^2': 'm/s2',
  'm/s\u00b2': 'm/s2',
  'g': 'g',
  '%': '%',
  'percent': '%',
  'rpm': 'rpm',
  'count': 'count',
  'afr': 'ratio',
  'air_fuel_ratio': 'ratio',
  'lambda': 'ratio',
  '': 'count',
};

export class UnitError extends Error {}

export function listUnits(): readonly UnitDef[] {
  return DEFS;
}

/** Resolve a unit id or a log-file spelling. Returns null when unknown. */
export function resolveUnit(name: string | null | undefined): UnitDef | null {
  if (name == null) return null;
  const key = name.trim().toLowerCase();
  const alias = ALIASES[key];
  if (alias) return BY_ID.get(alias) ?? null;
  const direct = BY_ID.get(name.trim());
  return direct ?? null;
}

export function requireUnit(name: string): UnitDef {
  const unit = resolveUnit(name);
  if (!unit) throw new UnitError(`unknown unit "${name}"`);
  return unit;
}

/** Convert a value between two units of the same quantity. */
export function convert(value: number, from: string, to: string): number {
  const a = requireUnit(from);
  const b = requireUnit(to);
  if (a.quantity !== b.quantity) {
    throw new UnitError(`cannot convert ${a.quantity} (${a.id}) to ${b.quantity} (${b.id})`);
  }
  if (a.id === b.id) return value;
  const canonical = value * a.factor + a.offset;
  return (canonical - b.offset) / b.factor;
}

/** Convert a canonical value into the requested display unit. */
export function fromCanonical(value: number, to: string): number {
  return convert(value, canonicalUnitFor(requireUnit(to).quantity), to);
}

/** Convert a display value into the canonical unit of its quantity. */
export function toCanonical(value: number, from: string): number {
  return convert(value, from, canonicalUnitFor(requireUnit(from).quantity));
}

export function canonicalUnitFor(quantity: Quantity): string {
  switch (quantity) {
    case 'speed': return 'm/s';
    case 'distance': return 'm';
    case 'temperature': return 'degC';
    case 'pressure': return 'kPa';
    case 'angle': return 'deg';
    case 'duration': return 's';
    case 'ratio': return 'ratio';
    case 'acceleration': return 'm/s2';
    case 'percent': return '%';
    case 'rpm': return 'rpm';
    case 'count': return 'count';
  }
}

/** Preferred display unit for a unit system. */
export function preferredUnit(quantity: Quantity, system: UnitSystem): string {
  switch (quantity) {
    case 'speed': return system === 'imperial' ? 'mph' : system === 'nautical' ? 'kn' : 'km/h';
    case 'distance': return system === 'imperial' ? 'mi' : 'km';
    case 'temperature': return system === 'imperial' ? 'degF' : 'degC';
    case 'pressure': return system === 'imperial' ? 'psi' : 'kPa';
    case 'acceleration': return 'g';
    default: return canonicalUnitFor(quantity);
  }
}

export interface FormatOptions {
  /** Overrides the unit's default precision. */
  decimals?: number;
  /** Always show a leading + for positive values (useful for deltas). */
  sign?: boolean;
  /** Left-pad to a fixed character count with narrow spaces. */
  pad?: number;
  /** Emit `n/a` instead of throwing for non-finite input. */
  missing?: string;
}

/** Format a value already expressed in `unit`, without locale dependence. */
export function formatValue(value: number, unit: string, options: FormatOptions = {}): string {
  const def = requireUnit(unit);
  if (!Number.isFinite(value)) return options.missing ?? 'n/a';
  const decimals = options.decimals ?? def.decimals;
  const rounded = roundHalfAwayFromZero(value, decimals);
  let text = Math.abs(rounded).toFixed(decimals);
  if (options.sign) text = (rounded >= 0 ? '+' : '-') + text;
  else if (rounded < 0) text = '-' + text;
  if (options.pad && text.length < options.pad) {
    text = ' '.repeat(options.pad - text.length) + text;
  }
  return text;
}

/** Deterministic rounding; avoids binary-float surprises of toFixed alone. */
export function roundHalfAwayFromZero(value: number, decimals: number): number {
  const factor = 10 ** decimals;
  const scaled = Math.abs(value) * factor;
  // Nudge values that are a hair below .5 due to binary representation.
  const nudged = Math.round(scaled + 1e-9 * Math.max(1, scaled));
  return (Math.sign(value) || 1) * (nudged / factor);
}

/** Format a duration as m:ss.mmm (or h:mm:ss when it exceeds an hour). */
export function formatDuration(seconds: number, options: { milliseconds?: boolean } = {}): string {
  if (!Number.isFinite(seconds)) return 'n/a';
  const negative = seconds < 0;
  let rest = Math.abs(seconds);
  const hours = Math.floor(rest / 3600);
  rest -= hours * 3600;
  const minutes = Math.floor(rest / 60);
  rest -= minutes * 60;
  const wholeSeconds = Math.floor(rest);
  const ms = Math.round((rest - wholeSeconds) * 1000);
  const pad2 = (n: number) => (n < 10 ? `0${n}` : String(n));
  const body = options.milliseconds
    ? `${pad2(wholeSeconds)}.${String(ms).padStart(3, '0')}`
    : pad2(wholeSeconds);
  const head = hours > 0 ? `${hours}:${pad2(minutes)}` : String(minutes);
  return `${negative ? '-' : ''}${head}:${body}`;
}
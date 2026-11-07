/**
 * Spherical and local-plane geometry helpers.
 *
 * Everything here is deliberately dependency free and deterministic. Positions
 * are WGS84 degrees; local-plane coordinates are metres on an equirectangular
 * tangent plane, which is accurate to well under a metre across a race circuit
 * and keeps track maps stable frame to frame.
 */

export interface LatLon {
  lat: number;
  lon: number;
}

const EARTH_RADIUS_M = 6371008.8;

export function isValidLatitude(lat: number): boolean {
  return Number.isFinite(lat) && lat >= -90 && lat <= 90;
}

export function isValidLongitude(lon: number): boolean {
  return Number.isFinite(lon) && lon >= -180 && lon <= 180;
}

export function toRadians(deg: number): number {
  return (deg * Math.PI) / 180;
}

export function toDegrees(rad: number): number {
  return (rad * 180) / Math.PI;
}

/** Great-circle distance in metres. */
export function haversine(a: LatLon, b: LatLon): number {
  const dLat = toRadians(b.lat - a.lat);
  const dLon = toRadians(b.lon - a.lon);
  const lat1 = toRadians(a.lat);
  const lat2 = toRadians(b.lat);
  const h = Math.sin(dLat / 2) ** 2 + Math.cos(lat1) * Math.cos(lat2) * Math.sin(dLon / 2) ** 2;
  return 2 * EARTH_RADIUS_M * Math.asin(Math.min(1, Math.sqrt(h)));
}

/** Initial bearing from a to b, degrees clockwise from true north. */
export function bearing(a: LatLon, b: LatLon): number {
  const lat1 = toRadians(a.lat);
  const lat2 = toRadians(b.lat);
  const dLon = toRadians(b.lon - a.lon);
  const y = Math.sin(dLon) * Math.cos(lat2);
  const x = Math.cos(lat1) * Math.sin(lat2) - Math.sin(lat1) * Math.cos(lat2) * Math.cos(dLon);
  return normalizeDegrees(toDegrees(Math.atan2(y, x)));
}

export function normalizeDegrees(deg: number): number {
  const wrapped = deg % 360;
  return wrapped < 0 ? wrapped + 360 : wrapped;
}

/** Signed smallest difference `a - b` in degrees, in (-180, 180]. */
export function angleDifference(a: number, b: number): number {
  let diff = normalizeDegrees(a) - normalizeDegrees(b);
  if (diff > 180) diff -= 360;
  if (diff <= -180) diff += 360;
  return diff;
}

/**
 * Equirectangular projection around a fixed origin. Stable, invertible, and
 * cheap enough to run per frame.
 */
export class LocalPlane {
  readonly origin: LatLon;
  private readonly metresPerDegLat: number;

  constructor(origin: LatLon) {
    this.origin = origin;
    this.metresPerDegLat = (Math.PI / 180) * EARTH_RADIUS_M;
  }

  /** x east, y north, both metres. */
  project(p: LatLon): { x: number; y: number } {
    const metresPerDegLon = this.metresPerDegLat * Math.cos(toRadians(this.origin.lat));
    return {
      x: (p.lon - this.origin.lon) * metresPerDegLon,
      y: (p.lat - this.origin.lat) * this.metresPerDegLat,
    };
  }

  unproject(q: { x: number; y: number }): LatLon {
    const metresPerDegLon = this.metresPerDegLat * Math.cos(toRadians(this.origin.lat));
    return {
      lat: this.origin.lat + q.y / this.metresPerDegLat,
      lon: this.origin.lon + q.x / metresPerDegLon,
    };
  }
}

export interface Bounds {
  minX: number;
  minY: number;
  maxX: number;
  maxY: number;
}

export function emptyBounds(): Bounds {
  return {
    minX: Number.POSITIVE_INFINITY,
    minY: Number.POSITIVE_INFINITY,
    maxX: Number.NEGATIVE_INFINITY,
    maxY: Number.NEGATIVE_INFINITY,
  };
}

export function extendBounds(bounds: Bounds, p: { x: number; y: number }): void {
  if (!Number.isFinite(p.x) || !Number.isFinite(p.y)) return;
  if (p.x < bounds.minX) bounds.minX = p.x;
  if (p.y < bounds.minY) bounds.minY = p.y;
  if (p.x > bounds.maxX) bounds.maxX = p.x;
  if (p.y > bounds.maxY) bounds.maxY = p.y;
}

export function isEmptyBounds(bounds: Bounds): boolean {
  return !(bounds.maxX >= bounds.minX && bounds.maxY >= bounds.minY);
}

/**
 * Aspect-preserving fit of world bounds into a pixel box.
 *
 * World y grows north while canvas y grows south, so callers map a point with
 * `x = offsetX + p.x * scale` and `y = offsetY - p.y * scale`. `offsetY`
 * therefore refers to the bottom of the fitted area.
 */
export function fitBounds(
  bounds: Bounds,
  box: { x: number; y: number; w: number; h: number },
  padding = 0,
): { scale: number; offsetX: number; offsetY: number } {
  const innerW = Math.max(1, box.w - padding * 2);
  const innerH = Math.max(1, box.h - padding * 2);
  const spanX = Math.max(1e-6, bounds.maxX - bounds.minX);
  const spanY = Math.max(1e-6, bounds.maxY - bounds.minY);
  const scale = Math.min(innerW / spanX, innerH / spanY);
  const offsetX = box.x + padding + (innerW - spanX * scale) / 2 - bounds.minX * scale;
  const offsetY = box.y + padding + (innerH + spanY * scale) / 2 + bounds.minY * scale;
  return { scale, offsetX, offsetY };
}

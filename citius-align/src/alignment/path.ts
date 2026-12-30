import {
  LocalPlane,
  emptyBounds,
  extendBounds,
  fitBounds,
} from "../core/geo.ts";
import { at, connected, recorded, sampleRows, type Log } from "./model.ts";

export interface GpsPath {
  /** SVG path of the recorded fixes, north up. Recording gaps stay open. */
  d: string;
  pixelsPerMetre: number;
  /** Position at a telemetry time, or null where no nearby fixes were recorded. */
  locate(t: number): { x: number; y: number; heading: number | null } | null;
}

/** Below this extent the path is GPS noise, so do not magnify it to fill the view. */
const MIN_SPAN_METRES = 20;

export function gpsPath(
  log: Log,
  width: number,
  height: number,
  padding = 14,
): GpsPath | null {
  const lat = log.channels.find((c) => c.id === "gps.latitude"),
    lon = log.channels.find((c) => c.id === "gps.longitude"),
    heading = log.channels.find((c) => c.id === "gps.heading");
  if (!lat || !lon) return null;
  const fixes = sampleRows([lat, lon]).flatMap(({ t, ordinal }) => {
    const a = recorded(lat, t, ordinal),
      b = recorded(lon, t, ordinal);
    return a == null || b == null ? [] : [{ t, lat: a, lon: b }];
  });
  if (!fixes.length) return null;
  const plane = new LocalPlane(fixes[0]),
    points = fixes.map((f) => ({ t: f.t, ...plane.project(f) })),
    bounds = emptyBounds();
  for (const p of points) extendBounds(bounds, p);
  const growX = Math.max(0, MIN_SPAN_METRES - (bounds.maxX - bounds.minX)) / 2,
    growY = Math.max(0, MIN_SPAN_METRES - (bounds.maxY - bounds.minY)) / 2;
  bounds.minX -= growX;
  bounds.maxX += growX;
  bounds.minY -= growY;
  bounds.maxY += growY;
  const fit = fitBounds(bounds, { x: 0, y: 0, w: width, h: height }, padding),
    screen = (p: { x: number; y: number }) => ({
      x: fit.offsetX + p.x * fit.scale,
      y: fit.offsetY - p.y * fit.scale,
    });
  let d = "";
  points.forEach((p, i) => {
    const { x, y } = screen(p),
      joined = i > 0 && connected(lat, points[i - 1].t, p.t);
    d += `${joined ? "L" : "M"}${x.toFixed(1)},${y.toFixed(1)}`;
  });
  return {
    d,
    pixelsPerMetre: fit.scale,
    locate(t) {
      const a = at(lat, t),
        b = at(lon, t);
      return a == null || b == null
        ? null
        : {
            ...screen(plane.project({ lat: a, lon: b })),
            heading: at(heading, t),
          };
    },
  };
}

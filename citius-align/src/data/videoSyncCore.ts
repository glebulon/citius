/**
 * Automatic video↔telemetry synchronisation.
 *
 * The camera writes its media clock into the MP4 trailer (first frame in µs).
 * The app periodically probes the same clock while bracketing each probe with
 * the phone's monotonic clock. Mapping the first-frame timestamp through the
 * probes yields a measured session-time estimate at video t=0, bounded by
 * probe latency and the validity of the camera-clock relationship.
 */

import { suggestStartOffset } from "../core/timeline.ts";
import type { CameraProbe, Session } from "./session.ts";

export interface VideoSync {
  /** Session time (seconds) shown at video frame 0. */
  offsetSeconds: number;
  method: "camera-clock" | "start-event" | "none";
  uncertaintyMs: number | null;
  firstFrameUs: number | null;
  /** Camera wall clock (UTC ms) at video frame 0, from the trailer; null when absent. */
  cameraUtcMs: number | null;
  mediaTimeUnit: "ms" | "us" | null;
  probesUsed: number;
  warnings: string[];
}

export interface VideoSyncInput {
  trailer: { firstFrameUs: number; cameraUtcMs?: number } | null;
  probes: CameraProbe[];
  /** Session time origin on the phone clock (Session.originElapsedNs). */
  originElapsedNs: number;
  durationSeconds: number;
  events?: ReadonlyArray<{ t: number; kind: string }>;
  /** Session-time estimate (s) of video frame 0; picks the nearest start event. */
  frame0HintSessionSeconds?: number | null;
}

/** µs of slack around the recording span when deciding whether a probe fits. */
const FIT_TOLERANCE_US = 2e6;
/** Phase-best probes must span this much elapsed time for a drift fit. */
const DRIFT_FIT_MIN_SPAN_NS = 30e9;

/**
 * Resolve the sync offset from already-loaded data. Pure; unit tests feed
 * synthetic trailers and probes.
 */
export function computeVideoSync(input: VideoSyncInput): VideoSync {
  const warnings: string[] = [];
  const base: VideoSync = {
    offsetSeconds: 0,
    method: "none",
    uncertaintyMs: null,
    firstFrameUs: input.trailer?.firstFrameUs ?? null,
    cameraUtcMs: input.trailer?.cameraUtcMs ?? null,
    mediaTimeUnit: null,
    probesUsed: 0,
    warnings,
  };

  const fallbackToEvent = (): VideoSync => {
    const hint = input.events
      ? suggestStartOffset(input.events, undefined, input.frame0HintSessionSeconds)
      : null;
    if (hint) {
      warnings.push(`falling back to ${hint.from}; offset is approximate`);
      return {
        ...base,
        offsetSeconds: hint.offsetSeconds,
        method: "start-event",
      };
    }
    return base;
  };

  const trailer = input.trailer;
  if (trailer == null || input.probes.length === 0) return fallbackToEvent();
  const probes = input.probes.filter(p => Number.isFinite(p.mediaTime) && p.mediaTime > 0 && Number.isFinite(p.elapsedNs) && Number.isFinite(p.rttMs) && p.rttMs >= 0);
  if (!probes.length || (probes.length > 1 && new Set(probes.map(p => p.mediaTime)).size === 1 && Math.max(...probes.map(p => p.elapsedNs)) - Math.min(...probes.map(p => p.elapsedNs)) > 1e9)) {
    warnings.push("Camera-clock probes returned zero or a non-advancing clock; exact camera alignment is unavailable.");
    return fallbackToEvent();
  }

  // Detect whether fetchMediaTime reports ms or µs: a probe "fits" when it
  // lands inside the recording span under that scale.
  const span = [
    trailer.firstFrameUs - FIT_TOLERANCE_US,
    trailer.firstFrameUs + input.durationSeconds * 1e6 + FIT_TOLERANCE_US,
  ];
  const scales: Array<{ unit: "ms" | "us"; factor: number }> = [
    { unit: "ms", factor: 1000 },
    { unit: "us", factor: 1 },
  ];
  let chosen: { unit: "ms" | "us"; factor: number } | null = null;
  let fitting: CameraProbe[] = [];
  for (const scale of scales) {
    const fits = probes.filter((p) => {
      const us = p.mediaTime * scale.factor;
      return us >= span[0] && us <= span[1];
    });
    if (fits.length >= Math.ceil(probes.length * 0.8)) {
      chosen = scale;
      fitting = fits;
      break; // ms preferred when both interpretations fit
    }
  }
  if (chosen == null) {
    warnings.push(
      "camera media clock does not match the video's first-frame timestamp",
    );
    return fallbackToEvent();
  }

  // Best probe per phase = the one with the lowest round-trip time.
  const byPhase = new Map<string, CameraProbe>();
  for (const probe of fitting) {
    const best = byPhase.get(probe.phase);
    if (!best || probe.rttMs < best.rttMs) byPhase.set(probe.phase, probe);
  }
  const phaseBest = [...byPhase.values()];
  const overallMinRtt = fitting.reduce(
    (m, p) => (p.rttMs < m ? p.rttMs : m),
    Number.POSITIVE_INFINITY,
  );

  // Map elapsed_ns = s * (cam_us * 1e3 - x0) + y0. The fit is done in deltas
  // around an anchor probe so ~1e18 magnitudes don't lose precision to
  // cancellation in a raw a*x + b intercept.
  const anchor = fitting.reduce((m, p) => (p.rttMs < m.rttMs ? p : m));
  const x0 = anchor.mediaTime * chosen.factor;
  const y0 = anchor.elapsedNs;
  let s = 1000;
  const spanNs =
    Math.max(...phaseBest.map((p) => p.elapsedNs)) -
    Math.min(...phaseBest.map((p) => p.elapsedNs));
  if (phaseBest.length >= 2 && spanNs >= DRIFT_FIT_MIN_SPAN_NS) {
    let sxx = 0;
    let sxy = 0;
    for (const p of phaseBest) {
      const dx = p.mediaTime * chosen.factor - x0;
      sxx += dx * dx;
      sxy += dx * (p.elapsedNs - y0);
    }
    if (sxx > 0) s = sxy / sxx;
  }

  const frame0ElapsedNs = s * (trailer.firstFrameUs - x0) + y0;
  return {
    offsetSeconds: (frame0ElapsedNs - input.originElapsedNs) / 1e9,
    method: "camera-clock",
    uncertaintyMs:
      (Number.isFinite(overallMinRtt) ? overallMinRtt / 2 : 0) +
      (chosen.unit === "ms" ? 0.5 : 0),
    firstFrameUs: trailer.firstFrameUs,
    cameraUtcMs: trailer.cameraUtcMs ?? null,
    mediaTimeUnit: chosen.unit,
    probesUsed: fitting.length,
    warnings,
  };
}

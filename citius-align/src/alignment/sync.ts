import { computeVideoSync } from "../data/videoSyncCore.ts";
import type { Alignment, Log, VideoClock } from "./model.ts";
export const AHEAD =
  "Video ahead of telemetry? Increase (+) the offset to show later readings sooner.";
export const BEHIND =
  "Video behind telemetry? Decrease (−) the offset to show earlier readings.";
export function resolveVideoUtc(
  log: Log | null,
  video: VideoClock,
  offsetSeconds?: number | null,
): { utcMs: number | null; source: string } {
  if (video.utcMs != null) return { utcMs: video.utcMs, source: video.source };
  if (video.goproLocalMs != null && log?.cameraTimeZoneSeconds != null) {
    return {
      utcMs: video.goproLocalMs - log.cameraTimeZoneSeconds * 1000,
      source: "GoPro local clock + session timezone estimate",
    };
  }
  if (
    video.goproLocalMs != null &&
    log?.startUtcMs != null &&
    offsetSeconds != null &&
    Number.isFinite(offsetSeconds)
  ) {
    return {
      utcMs: Math.round(log.startUtcMs + offsetSeconds * 1000),
      source: "Session UTC at aligned video start",
    };
  }
  return { utcMs: null, source: video.source };
}

export function suggest(log: Log, video: VideoClock): Alignment {
  let result: Alignment = {
    offset: null,
    source: "Manual alignment needed",
    confidence: "manual",
    detail:
      "No matching clock was found. Zero aligns file starts; it does not establish that they were recorded together.",
    uncertaintyMs: null,
  };
  const mediaTrailer = video.trailer?.goproSamples ? null : video.trailer;
  if (log.embeddedOffset != null)
    result = {
      offset: log.embeddedOffset,
      source: "Embedded FIT video timing",
      confidence: "recorded",
      detail:
        "Uses the recorded video_time_s relationship. Confirm the FIT was exported for this video.",
      uncertaintyMs: null,
    };
  else if (log.cameraProbes.length || log.events.length) {
    // Estimate where this video sits in the session so a multi-clip log (or a
    // chaptered GoPro recording) picks the nearest start event, not the first.
    const frame0UtcMs =
      video.utcMs ??
      (video.goproLocalMs != null && log.cameraTimeZoneSeconds != null
        ? video.goproLocalMs - log.cameraTimeZoneSeconds * 1000
        : null);
    const sync = computeVideoSync({
      trailer: mediaTrailer,
      probes: log.cameraProbes,
      originElapsedNs: log.originElapsedNs,
      durationSeconds: video.duration ?? log.duration,
      durationKnown: video.duration != null,
      events: log.events,
      frame0HintSessionSeconds:
        frame0UtcMs != null && log.startUtcMs != null
          ? (frame0UtcMs - log.startUtcMs) / 1000
          : null,
    });
    if (sync.method !== "none")
      result = {
        offset: sync.offsetSeconds,
        source:
          sync.method === "camera-clock"
            ? "Recorded camera-clock alignment"
            : sync.method === "stop-event"
              ? "Camera stop-time estimate"
              : "Camera start-event estimate",
        confidence: sync.method === "camera-clock" ? "recorded" : "estimate",
        detail:
          sync.method === "camera-clock"
            ? "Mapped through the recorded camera-clock probes."
            : sync.method === "stop-event"
              ? [...sync.warnings, "Estimated from the logged stop command and the video length because the log has no usable camera clock. Recording over the camera's Wi-Fi connection provides one. Match a visible stop or turn before exporting."].join(" ")
              : [...sync.warnings, "This offset uses the camera command acknowledgement, not the first captured frame. Match a visible stop or turn before exporting; the event alone cannot establish frame sync."].join(" "),
        uncertaintyMs: sync.uncertaintyMs,
      };
  }
  if (result.confidence !== 'recorded' && mediaTrailer && Number.isFinite(log.originElapsedNs)) {
    const firstFrameMs = mediaTrailer.firstFrameUs / 1000;
    const candidates = (log.cameraCalibrations ?? []).filter(sample => {
      const cameraMs = sample.phoneUtcMs + sample.cameraMinusPhoneMs;
      // A measurement must be near this video's recording span, in the same media-clock domain.
      return cameraMs >= firstFrameMs - 30000 &&
        cameraMs <= firstFrameMs + (video.duration ?? log.duration) * 1000 + 2000;
    });
    const sample = candidates.sort((a, b) => a.uncertaintyMs - b.uncertaintyMs)[0];
    if (sample) {
      const cameraMs = sample.phoneUtcMs + sample.cameraMinusPhoneMs;
      const frameZeroNs = sample.elapsedNs + (firstFrameMs - cameraMs) * 1e6;
      result = {
        offset: (frameZeroNs - log.originElapsedNs) / 1e9,
        source: 'Recorded camera clock offset', confidence: 'recorded',
        detail: 'Applied camera-minus-phone metadata to the video media timestamp. Camera wall time remains unverified.',
        uncertaintyMs: sample.uncertaintyMs,
      };
    }
  }
  if (video.motion && result.confidence !== "recorded")
    result = {
      offset: video.motion.offset,
      source: "Automatic motion alignment",
      confidence: "matched",
      detail: video.motion.detail,
      uncertaintyMs: video.motion.uncertaintyMs,
    };
  if (result.offset == null && log.startUtcMs != null) {
    const resolved = resolveVideoUtc(log, video);
    if (resolved.utcMs != null) {
      result = {
        offset: (resolved.utcMs - log.startUtcMs) / 1000,
        source: resolved.source,
        confidence: "estimate",
        detail:
          "Estimated from file timestamps. Device clocks can differ; verify a turn, start or stop before exporting.",
        uncertaintyMs: null,
      };
    } else if (video.goproLocalMs != null) {
      return {
        offset: null,
        source: "GoPro local clock needs timezone or event match",
        confidence: "manual",
        detail:
          "GoPro MP4 creation metadata uses local camera time without a timezone or GPS lock. Match a visible event manually.",
        uncertaintyMs: null,
      };
    }
  }
  if (
    result.offset != null &&
    (result.offset > log.duration ||
      (video.duration != null && result.offset + video.duration < 0))
  )
    return {
      offset: null,
      source: "Timestamps do not overlap",
      confidence: "manual",
      detail:
        "These may be different recordings or device clocks. Match a visible event manually.",
      uncertaintyMs: null,
    };
  return result;
}

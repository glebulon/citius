import { computeVideoSync } from "../data/videoSyncCore.ts";
import type { Alignment, Log, VideoClock } from "./model.ts";
export const AHEAD =
  "Video ahead of telemetry? Increase (+) the offset to show later readings sooner.";
export const BEHIND =
  "Video behind telemetry? Decrease (−) the offset to show earlier readings.";
export function suggest(log: Log, video: VideoClock): Alignment {
  let result: Alignment = {
    offset: null,
    source: "Manual alignment needed",
    confidence: "manual",
    detail:
      "No matching clock was found. Zero aligns file starts; it does not establish that they were recorded together.",
    uncertaintyMs: null,
  };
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
    const sync = computeVideoSync({
      trailer: video.trailer,
      probes: log.cameraProbes,
      originElapsedNs: log.originElapsedNs,
      durationSeconds: video.duration ?? log.duration,
      events: log.events,
    });
    if (sync.method !== "none")
      result = {
        offset: sync.offsetSeconds,
        source:
          sync.method === "camera-clock"
            ? "Recorded camera-clock alignment"
            : "Camera start-event estimate",
        confidence: sync.method === "camera-clock" ? "recorded" : "estimate",
        detail:
          sync.method === "camera-clock"
            ? "Mapped through the recorded camera-clock probes."
            : [...sync.warnings, "This offset uses the camera command acknowledgement, not the first captured frame. Match a visible stop or turn before exporting; the event alone cannot establish frame sync."].join(" "),
        uncertaintyMs: sync.uncertaintyMs,
      };
  }
  if (result.confidence !== 'recorded' && video.trailer && Number.isFinite(log.originElapsedNs)) {
    const firstFrameMs = video.trailer.firstFrameUs / 1000;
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
  if (result.offset == null && log.startUtcMs != null && video.utcMs != null)
    result = {
      offset: (video.utcMs - log.startUtcMs) / 1000,
      source: video.source,
      confidence: "estimate",
      detail:
        "Estimated from file timestamps. Device clocks can differ; verify a turn, start or stop before exporting.",
      uncertaintyMs: null,
    };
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

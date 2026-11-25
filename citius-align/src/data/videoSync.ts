import { open } from "node:fs/promises";
import { readInsta360Trailer } from "./insta360.ts";
import { readVideoClock, readVideoMotion } from "../alignment/video.ts";
import { alignMotion } from "../alignment/motion.ts";
import { channel, type Log } from "../alignment/model.ts";
import { computeVideoSync, type VideoSync } from "./videoSyncCore.ts";
import type { Session } from "./session.ts";
export * from "./videoSyncCore.ts";

function fileSliceBlob(handle: Awaited<ReturnType<typeof open>>, size: number): Blob {
  return {
    size,
    slice(start = 0, end = size) {
      const s = Math.max(0, Math.min(size, start));
      const e = Math.max(s, Math.min(size, end));
      return {
        async arrayBuffer() {
          const len = e - s;
          const buf = Buffer.alloc(len);
          if (len > 0) await handle.read(buf, 0, len, s);
          return buf.buffer.slice(buf.byteOffset, buf.byteOffset + buf.byteLength);
        },
      };
    },
  } as Blob;
}

/** Resolve sync for a session against a video file on disk. */
export async function resolveVideoSync(
  session: Session,
  videoPath: string,
  video: { durationSeconds: number },
): Promise<VideoSync> {
  const trailer = await readInsta360Trailer(videoPath);
  const base = computeVideoSync({
    trailer,
    probes: session.cameraProbes,
    originElapsedNs: session.originElapsedNs,
    durationSeconds: video.durationSeconds,
    events: session.events,
  });
  if (base.method === "camera-clock" || trailer != null) return base;

  // Check for GoPro GPMF GPS UTC and 200 Hz IMU motion alignment via bounded slices.
  const handle = await open(videoPath, "r").catch(() => null);
  if (!handle) return base;
  try {
    const { size } = await handle.stat();
    const blob = fileSliceBlob(handle, size);
    const clock = await readVideoClock(blob);
    // GoPro mvhd is local time; pair it with the session's setLocalTime
    // time_zone_seconds to recover frame-0 UTC like the web path does.
    const pairedLocalUtcMs =
      clock.utcMs == null &&
      clock.goproLocalMs != null &&
      session.cameraTimeZoneSeconds != null
        ? clock.goproLocalMs - session.cameraTimeZoneSeconds * 1000
        : null;
    const estimatedUtcMs = clock.utcMs ?? pairedLocalUtcMs;
    let result: VideoSync = {
      ...base,
      cameraUtcMs: estimatedUtcMs ?? base.cameraUtcMs,
    };
    // With several recording cycles in one log, snap the event fallback to the
    // startCapture nearest this video's own timestamp rather than the first.
    if (
      result.method === "start-event" &&
      estimatedUtcMs != null &&
      Number.isFinite(session.startUtcMs)
    ) {
      result = computeVideoSync({
        trailer,
        probes: session.cameraProbes,
        originElapsedNs: session.originElapsedNs,
        durationSeconds: video.durationSeconds,
        events: session.events,
        frame0HintSessionSeconds: (estimatedUtcMs - session.startUtcMs) / 1000,
      });
      result = { ...result, cameraUtcMs: estimatedUtcMs ?? result.cameraUtcMs };
    }
    const cameraUtcMs = result.cameraUtcMs;
    if (clock.trailer?.goproSamples?.length) {
      const samples = await readVideoMotion(blob, clock.trailer);
      const channels = [...session.channels.values()].map((c) => ({
        ...channel(
          c.id,
          c.unit,
          Array.from(c.times, (t, i) => [t, c.values[i]]),
        ),
        label: c.label,
        maxGap: c.maxGapSeconds,
      }));
      const logView: Log = {
        name: videoPath,
        format: "Citius CSV",
        startUtcMs: session.startUtcMs,
        duration: session.spanSeconds,
        channels,
        samples: channels[0]?.times.length ?? 0,
        warnings: [],
        precision: "",
        embeddedOffset: null,
        cameraProbes: session.cameraProbes,
        originElapsedNs: session.originElapsedNs,
        events: session.events,
      };
      const matched = alignMotion(logView, samples);
      if (matched) {
        return {
          ...result,
          offsetSeconds: matched.offset,
          uncertaintyMs: matched.uncertaintyMs,
          cameraUtcMs,
          warnings: [...result.warnings, matched.detail],
        };
      }
      if (
        result.method === "none" &&
        cameraUtcMs != null &&
        Number.isFinite(session.startUtcMs)
      ) {
        return {
          ...result,
          offsetSeconds: (cameraUtcMs - session.startUtcMs) / 1000,
          method: "start-event",
          cameraUtcMs,
          warnings: [
            ...result.warnings,
            "aligned via GoPro GPMF GPS UTC estimate",
          ],
        };
      }
    }
    return result;
  } finally {
    await handle.close();
  }
}

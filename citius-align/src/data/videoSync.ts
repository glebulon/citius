import { readInsta360Trailer } from "./insta360.ts";
import { computeVideoSync, type VideoSync } from "./videoSyncCore.ts";
import type { Session } from "./session.ts";
export * from "./videoSyncCore.ts";

/** Resolve sync for a session against a video file on disk. */
export async function resolveVideoSync(
  session: Session,
  videoPath: string,
  video: { durationSeconds: number },
): Promise<VideoSync> {
  const trailer = await readInsta360Trailer(videoPath);
  return computeVideoSync({
    trailer,
    probes: session.cameraProbes,
    originElapsedNs: session.originElapsedNs,
    durationSeconds: video.durationSeconds,
    events: session.events,
  });
}

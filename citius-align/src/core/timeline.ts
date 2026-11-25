/**
 * Clock model bridging wall time, session time, and video frames.
 *
 * Session time is the only time base used by gauges: seconds since the first
 * telemetry sample. Video frames map onto it through an explicit offset, so a
 * sync point is always a number the user chose or a logged camera event, never
 * a silent assumption.
 */

export interface Rational {
  num: number;
  den: number;
}

/** Parse ffprobe style frame rates such as `60000/1001`, `30`, `29.97`. */
export function parseFps(text: string | number): Rational {
  if (typeof text === 'number') {
    if (!Number.isFinite(text) || text <= 0) throw new Error(`invalid frame rate ${text}`);
    if (Number.isInteger(text)) return { num: text, den: 1 };
    // Express 29.97 as 2997/100 rather than a float ratio.
    return { num: Math.round(text * 1000), den: 1000 };
  }
  const trimmed = text.trim();
  const slash = trimmed.indexOf('/');
  if (slash > 0) {
    const num = Number(trimmed.slice(0, slash));
    const den = Number(trimmed.slice(slash + 1));
    if (!Number.isFinite(num) || !Number.isFinite(den) || num <= 0 || den <= 0) {
      throw new Error(`invalid frame rate "${text}"`);
    }
    return simplify({ num: Math.round(num), den: Math.round(den) });
  }
  const value = Number(trimmed);
  if (!Number.isFinite(value) || value <= 0) throw new Error(`invalid frame rate "${text}"`);
  return parseFps(value);
}

export function fpsValue(fps: Rational): number {
  return fps.num / fps.den;
}

export function fpsLabel(fps: Rational): string {
  return fps.den === 1 ? String(fps.num) : `${fps.num}/${fps.den}`;
}

function simplify(r: Rational): Rational {
  const g = gcd(r.num, r.den);
  return { num: r.num / g, den: r.den / g };
}

function gcd(a: number, b: number): number {
  return b === 0 ? a : gcd(b, a % b);
}

export interface VideoTimebaseOptions {
  fps: Rational;
  /** Session time (seconds) shown at video time 0. */
  startOffsetSeconds: number;
  /** Video duration in seconds, when known. */
  durationSeconds?: number;
  frameCount?: number;
}

/** Maps output frame index to session time, and back. */
export class VideoTimebase {
  readonly fps: Rational;
  readonly startOffsetSeconds: number;
  readonly durationSeconds: number;
  readonly frameCount: number;

  constructor(options: VideoTimebaseOptions) {
    this.fps = options.fps;
    this.startOffsetSeconds = options.startOffsetSeconds;
    this.durationSeconds = options.durationSeconds ?? Number.NaN;
    if (options.frameCount != null) {
      this.frameCount = options.frameCount;
    } else if (Number.isFinite(options.durationSeconds)) {
      this.frameCount = Math.round((options.durationSeconds as number) * fpsValue(this.fps));
    } else {
      throw new Error('VideoTimebase needs either frameCount or durationSeconds');
    }
  }

  /** Session time displayed by frame `index`. */
  sessionTimeAt(frameIndex: number): number {
    return this.startOffsetSeconds + frameIndex / fpsValue(this.fps);
  }

  /** Nearest frame index for a session time. */
  frameAt(sessionTime: number): number {
    return Math.round((sessionTime - this.startOffsetSeconds) * fpsValue(this.fps));
  }

  /** Frames whose displayed time falls inside [t0, t1]. */
  frameRange(t0: number, t1: number): { first: number; last: number } {
    const first = Math.max(0, Math.ceil((t0 - this.startOffsetSeconds) * fpsValue(this.fps)));
    const last = Math.min(this.frameCount - 1, Math.floor((t1 - this.startOffsetSeconds) * fpsValue(this.fps)));
    return { first, last };
  }

  /** Same timebase shifted by `seconds` (used to apply a sync offset). */
  withOffset(seconds: number): VideoTimebase {
    return new VideoTimebase({
      fps: this.fps,
      startOffsetSeconds: this.startOffsetSeconds + seconds,
      frameCount: this.frameCount,
      durationSeconds: this.durationSeconds,
    });
  }
}

/**
 * Choose a video start offset from logged camera events.
 *
 * The session log stores when the phone called the camera SDK, not when the
 * first frame was captured, so this is a starting guess that the user is
 * expected to refine by hand. Returns null when no usable event exists.
 */
export function suggestStartOffset(
  events: ReadonlyArray<{ t: number; kind: string }>,
  preferredKinds: readonly string[] = ['startCapture', 'start_isWorking', 'start_record'],
  hintSessionSeconds?: number | null,
): { offsetSeconds: number; from: string } | null {
  for (const kind of preferredKinds) {
    const matches = events.filter((e) => e.kind === kind);
    if (!matches.length) continue;
    // A session can hold several recording cycles (and GoPro chaptering splits
    // one recording into multiple files), so when the video's own timestamp
    // places frame 0 somewhere in the log, pick the start event nearest to it.
    const match = hintSessionSeconds == null || !Number.isFinite(hintSessionSeconds)
      ? matches[0]
      : matches.reduce((a, b) =>
          Math.abs(b.t - hintSessionSeconds) < Math.abs(a.t - hintSessionSeconds) ? b : a);
    return { offsetSeconds: match.t, from: `camera event "${kind}"` };
  }
  return null;
}

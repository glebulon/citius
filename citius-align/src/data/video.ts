/**
 * Video metadata probing for synchronization. No video encoding or gauge drawing.
 */

import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { fpsValue, parseFps, type Rational } from '../core/timeline.ts';

const execFileAsync = promisify(execFile);

export interface VideoInfo {
  path: string;
  width: number;
  height: number;
  /** Stored dimensions before rotation is applied. */
  storedWidth: number;
  storedHeight: number;
  fps: Rational;
  durationSeconds: number;
  frameCount: number;
  codecName: string;
  pixelFormat: string;
  rotationDeg: number;
  hasAudio: boolean;
}

export interface ProbeOptions {
  ffprobePath?: string;
}

export async function probeVideo(path: string, options: ProbeOptions = {}): Promise<VideoInfo> {
  const ffprobe = options.ffprobePath ?? 'ffprobe';
  const { stdout } = await execFileAsync(
    ffprobe,
    ['-v', 'error', '-print_format', 'json', '-show_streams', '-show_format', path],
    { maxBuffer: 8 * 1024 * 1024 },
  );
  const parsed = JSON.parse(stdout) as {
    streams?: Array<Record<string, unknown>>;
    format?: Record<string, unknown>;
  };
  const streams = parsed.streams ?? [];
  const video = streams.find((s) => s['codec_type'] === 'video');
  if (!video) throw new Error(`no video stream in ${path}`);

  const width = Number(video['width']);
  const height = Number(video['height']);
  const avg = video['avg_frame_rate'] as string | undefined;
  const real = video['r_frame_rate'] as string | undefined;
  const fps = parseFps(avg && avg !== '0/0' ? avg : real ?? '30');

  const durationFromStream = Number(video['duration']);
  const durationFromFormat = Number(parsed.format?.['duration']);
  const durationSeconds = Number.isFinite(durationFromStream) && durationFromStream > 0
    ? durationFromStream
    : Number.isFinite(durationFromFormat)
      ? durationFromFormat
      : Number.NaN;

  const nbFrames = Number(video['nb_frames']);
  const frameCount = Number.isFinite(nbFrames) && nbFrames > 0
    ? nbFrames
    : Number.isFinite(durationSeconds)
      ? Math.round(durationSeconds * fpsValue(fps))
      : 0;

  const rotationDeg = readRotation(video);
  const quarterTurn = Math.abs(rotationDeg) % 180 === 90;

  return {
    path,
    width: quarterTurn ? height : width,
    height: quarterTurn ? width : height,
    storedWidth: width,
    storedHeight: height,
    fps,
    durationSeconds,
    frameCount,
    codecName: String(video['codec_name'] ?? 'unknown'),
    pixelFormat: String(video['pix_fmt'] ?? 'unknown'),
    rotationDeg,
    hasAudio: streams.some((s) => s['codec_type'] === 'audio'),
  };
}

function readRotation(video: Record<string, unknown>): number {
  const sideData = video['side_data_list'];
  if (Array.isArray(sideData)) {
    for (const entry of sideData) {
      const rotation = Number((entry as Record<string, unknown>)['rotation']);
      if (Number.isFinite(rotation)) return rotation;
    }
  }
  const tags = video['tags'] as Record<string, unknown> | undefined;
  const rotate = Number(tags?.['rotate']);
  return Number.isFinite(rotate) ? rotate : 0;
}


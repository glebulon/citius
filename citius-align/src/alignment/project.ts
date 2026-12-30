export interface SourceFile {
  name: string;
  size: number | null;
}
export interface SavedProject {
  version: 1;
  video: SourceFile | null;
  log: SourceFile;
  offset: number;
  source: string;
  referenceUtcMs: number | null;
  /** User-picked timed run, in video seconds; restored regardless of offset edits. */
  manualLap?: { startVideo: number; endVideo: number | null } | null;
}
export function readProject(text: string): SavedProject {
  const raw = JSON.parse(text);
  // Native projects stored absolute paths and UTC seconds. Browsers require
  // reselecting files; retain only the basename and the user's timing settings.
  const legacy = typeof raw.telemetry === "string";
  const source = (value: unknown): SourceFile | null => {
    if (legacy && typeof value === "string")
      return { name: value.split(/[\\/]/).at(-1)!, size: null };
    if (
      value &&
      typeof value === "object" &&
      "name" in value &&
      "size" in value &&
      typeof value.name === "string" &&
      value.name.length > 0 &&
      (value.size === null ||
        (typeof value.size === "number" &&
          Number.isFinite(value.size) &&
          value.size >= 0))
    )
      return { name: value.name, size: value.size };
    return null;
  };
  const log = source(legacy ? raw.telemetry : raw.log),
    video = source(raw.video);
  const reference = legacy
    ? raw.reference_utc == null
      ? null
      : raw.reference_utc * 1000
    : raw.referenceUtcMs;
  const label = legacy ? (raw.sync_source ?? "Custom offset") : raw.source;
  if (
    raw.version !== 1 ||
    !Number.isFinite(raw.offset) ||
    typeof label !== "string" ||
    !log ||
    !video ||
    (reference !== null &&
      (!Number.isFinite(reference) || Math.abs(reference) > 8.64e15))
  )
    throw new Error(
      "Choose a Citius alignment settings JSON with a video and log.",
    );
  const lap = raw.manualLap;
  const manualLap =
    lap &&
    typeof lap === "object" &&
    Number.isFinite(lap.startVideo) &&
    (lap.endVideo == null || Number.isFinite(lap.endVideo))
      ? { startVideo: lap.startVideo, endVideo: lap.endVideo ?? null }
      : null;
  return {
    version: 1,
    video,
    log,
    offset: raw.offset,
    source: label,
    referenceUtcMs: reference,
    manualLap,
  };
}
export function matches(
  saved: SourceFile | null,
  file: { name: string; size: number },
): boolean {
  return (
    saved != null &&
    saved.name === file.name &&
    (saved.size === null || saved.size === file.size)
  );
}

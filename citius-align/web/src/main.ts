import "./style.css";
import {
  at,
  connected,
  type Channel,
  type Log,
  type VideoClock,
  type Alignment,
  type ExportSettings,
  type ExportFormat,
} from "../../src/alignment/model.ts";
import { readVideoClock } from "../../src/alignment/video.ts";
import { resolveVideoUtc, suggest } from "../../src/alignment/sync.ts";
import {
  readProject,
  matches,
  type SavedProject,
} from "../../src/alignment/project.ts";

const el = <T extends HTMLElement = HTMLElement>(id: string) =>
  document.getElementById(id) as T;
const text = (id: string, value: string) => {
  el(id).textContent = value;
};
const video = el<HTMLVideoElement>("video"),
  offsetInput = el<HTMLInputElement>("offset"),
  clockInput = el<HTMLInputElement>("export-clock");
const worker = new Worker(new URL("./worker.ts", import.meta.url), {
  type: "module",
});
let requestId = 0;
const requests = new Map<
  number,
  { resolve: (value: unknown) => void; reject: (error: Error) => void }
>();
worker.onmessage = ({ data }) => {
  const pending = requests.get(data.id);
  if (!pending) return;
  requests.delete(data.id);
  data.error
    ? pending.reject(new Error(data.error))
    : pending.resolve(data.value);
};
worker.onerror = () => {
  for (const p of requests.values())
    p.reject(
      new Error("The file worker stopped. Reload the page and try again."),
    );
  requests.clear();
};
function request<T>(action: string, extra: object = {}): Promise<T> {
  const id = ++requestId;
  return new Promise((resolve, reject) => {
    requests.set(id, { resolve: (value) => resolve(value as T), reject });
    worker.postMessage({ id, action, ...extra });
  });
}
let log: Log | null = null,
  logFile: File | null = null,
  videoFile: File | null = null;
let clock: VideoClock = {
  utcMs: null,
  source: "No video clock",
  duration: null,
  trailer: null,
};
let suggestion: Alignment | null = null,
  offset = 0,
  source = "File starts (0 s)",
  busy = false,
  logGeneration = 0,
  videoGeneration = 0,
  operation = 0,
  parsedToken = 0;
let videoUrl = "",
  videoTime = 0,
  chartChannel: Channel | undefined,
  chartStart = 0,
  chartEnd = 1,
  chartLast = -Infinity,
  clockCustom = false;
let pendingProject: SavedProject | null = null,
  projectApplied = false;
let motionBusy = false, motionGeneration = 0;
const error = (value: unknown) => {
  text("error-text", value instanceof Error ? value.message : String(value));
  el("error").hidden = false;
};
const clearError = () => {
  el("error").hidden = true;
};
el("dismiss-error").onclick = clearError;
const format = () => el<HTMLSelectElement>("format").value as ExportFormat;
const validClock = () => {
  const value = clockInput.value.trim();
  return /(?:Z|[+-]\d\d:\d\d)$/i.test(value) &&
    Number.isFinite(Date.parse(value))
    ? Date.parse(value)
    : null;
};
const fmt = (seconds: number) => {
  const sign = seconds < 0 ? "−" : "";
  const t = Math.abs(seconds);
  return `${sign}${Math.floor(t / 60)
    .toString()
    .padStart(2, "0")}:${(t % 60).toFixed(3).padStart(6, "0")}`;
};
const signed = (v: number) => `${v >= 0 ? "+" : "−"}${Math.abs(v).toFixed(3)}`;
const settings = (): ExportSettings => ({
  offset,
  referenceUtcMs: validClock(),
  source,
  videoName: videoFile?.name ?? "",
  videoDuration: clock.duration,
  speedUnit: "mph",
  alignmentEvidence: source === "Automatic motion alignment" ? clock.motion : null,
});
const fileInfo = (f: File) =>
  `${(f.size / 1024 / 1024).toFixed(1)} MB · ${f.name.split(".").at(-1)?.toUpperCase()}`;
function updateAvailability() {
  const timingValid = Number.isFinite(offset),
    ready =
      !!log &&
      !!videoFile &&
      !busy &&
      !motionBusy &&
      timingValid &&
      (!pendingProject || projectApplied);
  offsetInput.setAttribute("aria-invalid", String(!timingValid));
  clockInput.setAttribute(
    "aria-invalid",
    String(
      format() !== "csv" &&
        validClock() == null &&
        clockInput.value.trim() !== "",
    ),
  );
  const utcReady = format() === "csv" || validClock() != null;
  const hasGPS =
    !!log?.channels.some((c) => c.id === "gps.latitude") &&
    !!log?.channels.some((c) => c.id === "gps.longitude");
  el<HTMLButtonElement>("download").disabled =
    !ready || !utcReady || (format() === "gpx" && !hasGPS);
  el<HTMLButtonElement>("download-report").disabled = !ready;
  el<HTMLButtonElement>("save-project").disabled = !ready;
  el("step-import").classList.toggle("current", !log || !videoFile);
  el("step-align").classList.toggle("current", !!log && !!videoFile);
  el("step-export").classList.toggle("current", ready && utcReady);
  if (!busy && !motionBusy)
    text(
      "export-status",
      !log
        ? "Choose a log to begin."
        : !videoFile
          ? "Choose its video to align the recording."
          : pendingProject && !projectApplied
            ? "Reselect the saved files, or adjust the offset to begin a new alignment."
            : !timingValid
              ? "Enter a finite offset in seconds."
              : !utcReady
                ? "Enter video frame zero as an ISO UTC timestamp, or choose CSV."
                : format() === "gpx" && !hasGPS
                  ? "No GPS positions in this log. Choose FIT or CSV."
                  : suggestion?.confidence === "matched"
                    ? "Ready. Video motion and GPS turns matched automatically."
                    : "Ready. Confirm a matching event before downloading.",
    );
}
function setOffset(value: number, label: string, writeInput = true) {
  offset = value;
  source = label;
  if (writeInput)
    offsetInput.value = Number.isFinite(value) ? value.toFixed(6) : "";
  text(
    "applied-offset",
    Number.isFinite(value) ? `${signed(value)} s` : "Enter an offset",
  );
  text(
    "alignment-badge",
    label.startsWith("Custom")
      ? "CUSTOM OFFSET"
      : label.startsWith("Saved")
        ? "SAVED OFFSET"
        : suggestion?.confidence === "matched" && label === suggestion.source
          ? "MOTION MATCH"
        : suggestion?.confidence === "recorded" && label === suggestion.source
          ? "RECORDED TIMING"
          : suggestion?.offset != null && label === suggestion.source
            ? "ESTIMATE · VERIFY"
            : "MANUAL ALIGNMENT",
  );
  el("alignment-badge").className =
    `tag ${label.startsWith("Custom") || label.startsWith("Saved") ? "custom" : suggestion?.offset != null && label === suggestion.source ? (suggestion.confidence === "recorded" || suggestion.confidence === "matched" ? "recorded" : "estimate") : "neutral"}`;
  text("export-status", "");
  chartLast = -Infinity;
  renderFrame();
  updateAvailability();
}
function updateSuggestion() {
  if (!log || !videoFile) return;
  suggestion = suggest(log, clock);
  if (!clockCustom && clock.utcMs == null) {
    const resolved = resolveVideoUtc(log, clock, suggestion.offset);
    if (resolved.utcMs != null) {
      clockInput.value = new Date(resolved.utcMs).toISOString();
      if (!video.error) text("video-meta", resolved.source);
    }
  }
  text(
    "suggestion-title",
    `${suggestion.source}${suggestion.offset == null ? "" : ` · ${signed(suggestion.offset)} s`}`,
  );
  text(
    "suggestion-detail",
    suggestion.detail +
      (suggestion.uncertaintyMs == null
        ? ""
        : ` ${suggestion.confidence === "matched" ? "Motion estimate uncertainty" : "Timing uncertainty"}: ±${suggestion.uncertaintyMs.toFixed(1)} ms.`),
  );
  el<HTMLButtonElement>("use-suggestion").disabled = suggestion.offset == null;
  if (
    !tryProject() &&
    !pendingProject &&
    !source.startsWith("Custom") &&
    !source.startsWith("Saved")
  )
    setOffset(
      suggestion.offset ?? 0,
      suggestion.offset == null ? "File starts (0 s)" : suggestion.source,
    );
  showDiagnostics();
}
async function matchMotion() {
  const generation = ++motionGeneration;
  clock.motion = null;
  if (!log || !videoFile || !clock.trailer) {
    motionBusy = false;
    updateAvailability();
    return;
  }
  motionBusy = true;
  updateAvailability();
  text("export-status", "Matching video motion to GPS turns automatically…");
  try {
    const result = await request<import("../../src/alignment/motion.ts").MotionMatch | null>("motion", {
      token: parsedToken, video: videoFile, trailer: clock.trailer,
    });
    if (generation !== motionGeneration) return;
    clock.motion = result;
    updateSuggestion();
  } catch (e) {
    if (generation === motionGeneration) text("suggestion-detail", `Motion matching unavailable: ${e instanceof Error ? e.message : String(e)}`);
  } finally {
    if (generation === motionGeneration) {
      motionBusy = false;
      updateAvailability();
    }
  }
}
function showDiagnostics() {
  const box = el("diagnostics");
  box.replaceChildren();
  if (!log) return;
  const gps = log.channels.find(c=>c.id==="gps.latitude");
  const intervals = gps?.times.slice(1).map((t,i)=>t-gps.times[i]) ?? [];
  const missing = intervals.filter(dt=>dt>(gps?.maxGap ?? Infinity));
  for (const line of [
    `${log.format}: ${log.samples.toLocaleString()} readings; ${log.precision}`,
    `Video clock: ${clock.source}${clock.utcMs == null ? "" : ` · ${new Date(clock.utcMs).toISOString()}`}`,
    `Applied offset: ${Number.isFinite(offset) ? signed(offset) : "invalid"} s (${source})`,
    "Telemetry time = video time + offset. UTC export = video frame zero + telemetry time − offset.",
    ...(gps ? [`GPS recording: ${gps.times.length.toLocaleString()} fixes; ${missing.length} intervals exceed ${gps.maxGap.toFixed(3)} s; longest interval ${intervals.reduce((max,dt)=>Math.max(max,dt),0).toFixed(3)} s. Sparse intervals remain timestamp gaps. Only explicit source track breaks create GPX segments.`] : []),
    ...log.warnings,
    ...log.channels.map(
      (c) =>
        `${c.label} · ${c.unit || "unitless"} · ${c.times.length.toLocaleString()} samples`,
    ),
  ]) {
    const p = document.createElement("p");
    p.textContent = line;
    box.append(p);
  }
}
function tryProject(): boolean {
  if (!pendingProject || !logFile || !videoFile) return false;
  if (
    !matches(pendingProject.log, logFile) ||
    !matches(pendingProject.video, videoFile)
  ) {
    text(
      "project-notice",
      `Saved alignment expects ${pendingProject.video?.name ?? "a video"} and ${pendingProject.log.name}. Reselect those files to restore its offset, or adjust the offset to start a new alignment.`,
    );
    return false;
  }
  if (projectApplied) return true;
  projectApplied = true;
  clockCustom = true;
  clockInput.value =
    pendingProject.referenceUtcMs == null
      ? ""
      : new Date(pendingProject.referenceUtcMs).toISOString();
  setOffset(
    pendingProject.offset,
    `Saved alignment · ${pendingProject.source}`,
  );
  text(
    "project-notice",
    `Restored your saved offset (${signed(pendingProject.offset)} s) and export clock.`,
  );
  return true;
}
function discardProject() {
  pendingProject = null;
  projectApplied = false;
  el("project-notice").hidden = true;
}
async function openLog(file: File) {
  ++motionGeneration;
  motionBusy = false;
  clock.motion = null;
  const generation = ++logGeneration,
    op = ++operation;
  log = null;
  logFile = file;
  busy = true;
  projectApplied = false;
  chartChannel = undefined;
  el("trace").setAttribute("d", "");
  el("cursor").setAttribute("d", "");
  el<HTMLSelectElement>("channel").disabled = true;
  if (!pendingProject) setOffset(0, "File starts (0 s)");
  clearError();
  text("log-name", file.name);
  text("log-file-meta", fileInfo(file));
  text("log-progress", "Reading and validating telemetry…");
  el("log-summary").hidden = true;
  updateAvailability();
  try {
    if (file.size > 64 * 1024 * 1024)
      throw new Error(
        "This browser version accepts telemetry logs up to 64 MB. Video files can be much larger.",
      );
    const bytes = await file.arrayBuffer();
    if (generation !== logGeneration) return;
    const parsed = await request<{ log: Log; token: number }>("parse", {
      name: file.name,
      bytes,
    });
    if (generation !== logGeneration) return;
    log = parsed.log;
    parsedToken = parsed.token;
    const select = el<HTMLSelectElement>("channel");
    select.replaceChildren();
    for (const c of log.channels) {
      const option = document.createElement("option");
      option.value = c.id;
      option.textContent = `${c.label} (${c.unit === "m/s" ? "mph" : c.unit || "value"})`;
      select.append(option);
    }
    select.disabled = false;
    select.value =
      log.channels.find((c) => c.id === "gps.speed")?.id ?? log.channels[0].id;
    selectChannel();
    text("sample-count", log.samples.toLocaleString());
    text("channel-count", String(log.channels.length));
    text(
      "log-clock",
      log.startUtcMs == null
        ? "No UTC clock recorded"
        : new Date(log.startUtcMs).toISOString(),
    );
    el("log-summary").hidden = false;
    text("log-progress", `Parsed ${log.format} · ${log.precision}`);
    updateSuggestion();
    void matchMotion();
    showDiagnostics();
  } catch (e) {
    if (generation === logGeneration) {
      text("log-progress", "Could not read this log.");
      error(e);
    }
  } finally {
    if (op === operation) {
      busy = false;
      updateAvailability();
    }
  }
}
async function openVideo(file: File) {
  ++motionGeneration;
  motionBusy = false;
  const generation = ++videoGeneration;
  videoFile = file;
  projectApplied = false;
  if (!pendingProject) setOffset(0, "File starts (0 s)");
  clock = {
    utcMs: null,
    source: "Reading video clock",
    duration: null,
    trailer: null,
  };
  clockCustom = false;
  clockInput.value = "";
  clearError();
  video.pause();
  if (videoUrl) URL.revokeObjectURL(videoUrl);
  videoUrl = URL.createObjectURL(file);
  video.src = videoUrl;
  video.hidden = false;
  el("video-empty").hidden = true;
  videoTime = 0;
  text("video-name", file.name);
  text("video-file-meta", fileInfo(file));
  text("preview-status", "LOADING");
  text("video-meta", "Reading local video metadata…");
  updateAvailability();
  try {
    const result = await readVideoClock(file);
    if (generation !== videoGeneration) return;
    clock = result;
    if (Number.isFinite(video.duration)) clock.duration = video.duration;
    if (!clockCustom)
      clockInput.value =
        clock.utcMs == null ? "" : new Date(clock.utcMs).toISOString();
    if (!video.error) text("video-meta", clock.source);
    text(
      "video-duration",
      ` / ${clock.duration == null ? "unknown" : fmt(clock.duration)}`,
    );
    updateSuggestion();
    void matchMotion();
    updateAvailability();
  } catch (e) {
    if (generation === videoGeneration) {
      text("video-meta", "No readable timestamp. Align an event manually.");
      error(e);
      updateSuggestion();
      updateAvailability();
    }
  }
}
function pick(input: string, open: (f: File) => void) {
  const field = el<HTMLInputElement>(input);
  field.onchange = () => {
    const file = field.files?.[0];
    if (file) open(file);
    field.value = "";
  };
}
pick("video-file", openVideo);
pick("log-file", openLog);
el("choose-video-main").onclick = () =>
  el<HTMLInputElement>("video-file").click();
for (const [zone, input, open] of [
  ["video-drop", "video-file", openVideo],
  ["log-drop", "log-file", openLog],
] as const) {
  const target = el(zone);
  target.onclick = () => el<HTMLInputElement>(input).click();
  target.ondragover = (e) => {
    e.preventDefault();
    target.classList.add("dragover");
  };
  target.ondragleave = () => target.classList.remove("dragover");
  target.ondrop = (e) => {
    e.preventDefault();
    target.classList.remove("dragover");
    const f = e.dataTransfer?.files[0];
    if (f) void open(f);
  };
}
el<HTMLSelectElement>("channel").onchange = selectChannel;
function selectChannel() {
  chartChannel = log?.channels.find(
    (c) => c.id === el<HTMLSelectElement>("channel").value,
  );
  chartLast = -Infinity;
  renderFrame();
}
function drawTrace() {
  if (!chartChannel || !log) return;
  // A stable overview lets users find an event anywhere in the recording.
  const span = Math.max(log.duration, 1);
  chartStart = 0;
  chartEnd = span;
  const c = chartChannel,
    indices: number[] = [];
  for (let i = 0; i < c.times.length; i++)
    if (c.times[i] >= chartStart && c.times[i] <= chartEnd) indices.push(i);
  let min = Infinity,
    max = -Infinity;
  for (const i of indices) {
    min = Math.min(min, c.values[i]);
    max = Math.max(max, c.values[i]);
  }
  if (max === min) {
    min -= 1;
    max += 1;
  }
  const x = (t: number) => ((t - chartStart) / span) * 1000,
    y = (v: number) => 120 - ((v - min) / (max - min)) * 100;
  // Bound visual detail to two points per pixel, while keeping segment breaks.
  let path = "",
    prev = -2,
    lastBucket = -1,
    broken = true;
  for (const i of indices) {
    const bucket = Math.floor(x(c.times[i]) * 2);
    broken =
      broken || prev !== i - 1 || !connected(c, c.times[prev], c.times[i]);
    prev = i;
    if (bucket === lastBucket && !broken && i !== indices.at(-1)) continue;
    path += `${broken ? "M" : "L"}${x(c.times[i]).toFixed(2)},${y(c.values[i]).toFixed(2)}`;
    lastBucket = bucket;
    broken = false;
  }
  el("trace").setAttribute("d", path);
  el("chart-empty").hidden = indices.length > 0;
  text("chart-empty", "No recorded samples in this time window.");
  text("chart-start", fmt(chartStart));
  text("chart-end", fmt(chartEnd));
}
function renderFrame() {
  text("video-time", fmt(videoTime));
  const t = videoTime + offset;
  text(
    "telemetry-time",
    Number.isFinite(t) ? `${fmt(t)} log time` : "Invalid offset",
  );
  const value = at(chartChannel, t);
  let shown = "No recorded data";
  if (value != null && chartChannel) {
    let n = value,
      unit = chartChannel.unit;
    if (unit === "m/s") {
      n /= 0.44704;
      unit = "mph";
    }
    shown = `${n.toFixed(2)} ${unit}`;
  }
  text("reading", shown);
  if (chartLast === -Infinity) {
    drawTrace();
    chartLast = videoTime;
  }
  const position = ((t - chartStart) / (chartEnd - chartStart)) * 1000;
  el("cursor").setAttribute(
    "d",
    Number.isFinite(position) && position >= 0 && position <= 1000
      ? `M${position},0V140`
      : "",
  );
}
el("chart").addEventListener("click", (event) => {
  if (!log || !videoFile) return;
  const bounds = el("chart").getBoundingClientRect();
  const t =
    chartStart +
    ((event.clientX - bounds.left) / bounds.width) * (chartEnd - chartStart);
  video.pause();
  discardProject();
  setOffset(t - videoTime, "Custom · matched event");
});
video.onloadedmetadata = () => {
  clock.duration = video.duration;
  text("video-duration", ` / ${fmt(video.duration)}`);
  for (const id of ["play", "back-frame", "next-frame"])
    el<HTMLButtonElement>(id).disabled = false;
  text("preview-status", "READY");
  updateSuggestion();
};
video.onerror = () => {
  text("preview-status", "PREVIEW UNAVAILABLE");
  text(
    "video-meta",
    "Browser cannot decode this video. Timing and export still work. Try H.264 MP4 for playback.",
  );
  for (const id of ["play", "back-frame", "next-frame"])
    el<HTMLButtonElement>(id).disabled = true;
};
video.onplay = () => text("play", "Pause");
video.onpause = () => text("play", "Play");
video.ontimeupdate = video.onseeked = () => {
  videoTime = video.currentTime;
  renderFrame();
};
el("play").onclick = () =>
  video.paused ? void video.play().catch(error) : video.pause();
el("back-frame").onclick = () => {
  video.pause();
  video.currentTime = Math.max(0, video.currentTime - 0.04);
};
el("next-frame").onclick = () => {
  video.pause();
  video.currentTime = Math.min(
    video.duration || Infinity,
    video.currentTime + 0.04,
  );
};
if (typeof video.requestVideoFrameCallback === "function") {
  const frame = (_now: number, meta: VideoFrameCallbackMetadata) => {
    videoTime = meta.mediaTime;
    renderFrame();
    video.requestVideoFrameCallback(frame);
  };
  video.requestVideoFrameCallback(frame);
} else {
  const frame = () => {
    if (!video.paused) {
      videoTime = video.currentTime;
      renderFrame();
    }
    requestAnimationFrame(frame);
  };
  requestAnimationFrame(frame);
}
const nudge = (amount: number) => {
  discardProject();
  setOffset((Number.isFinite(offset) ? offset : 0) + amount, "Custom offset");
  showDiagnostics();
};
offsetInput.oninput = () => {
  discardProject();
  setOffset(offsetInput.valueAsNumber, "Custom offset", false);
  showDiagnostics();
};
for (const button of document.querySelectorAll<HTMLButtonElement>(
  "[data-nudge]",
))
  button.onclick = () => nudge(Number(button.dataset.nudge));
el("offset-minus").onclick = () => nudge(-0.1);
el("offset-plus").onclick = () => nudge(0.1);
el("behind").onclick = () => nudge(-0.1);
el("ahead").onclick = () => nudge(0.1);
el("reset-offset").onclick = () => {
  discardProject();
  setOffset(0, "Custom · file starts");
};
el("use-suggestion").onclick = () => {
  if (suggestion?.offset != null) {
    discardProject();
    setOffset(suggestion.offset, suggestion.source);
    showDiagnostics();
  }
};
clockInput.oninput = () => {
  clockCustom = true;
  updateAvailability();
};
el<HTMLSelectElement>("format").onchange = () => {
  text(
    "format-help",
    format() === "gpx"
      ? "GPS track only for Insta360 Studio: its import did not display Citius acceleration extensions. Speed display units are controlled in Studio."
      : format() === "fit"
        ? "GPS and native X/Y acceleration fields in g. Insta360 Studio display remains unverified; select Imperial in Studio's dashboard settings."
        : "RaceRender CSV: MPH, Acceleration / braking (g), and Cornering acceleration (g). The same acceleration samples also appear as standard X/Y fields for automatic gauge mapping.",
  );
  updateAvailability();
};
function download(bytes: BlobPart, name: string, type: string) {
  const url = URL.createObjectURL(new Blob([bytes], { type }));
  const link = document.createElement("a");
  link.href = url;
  link.download = name;
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 30000);
}
const baseStem = () => logFile?.name.replace(/\.[^.]+$/, "") ?? "telemetry";
const stem = (fmt: string) => {
  const target = fmt === "fit" ? "insta360" : fmt === "gpx" ? "virb" : "racerender";
  return `${baseStem()}-${target}`;
};
async function exportFile(reportOnly = false) {
  if (!log || busy) return;
  busy = true;
  clearError();
  const chosen = format(),
    snapshot = settings(),
    op = ++operation,
    generation = logGeneration,
    vg = videoGeneration,
    name = stem(chosen),
    token = parsedToken;
  text("export-status", "Preparing your download…");
  updateAvailability();
  try {
    if (reportOnly) {
      const result = await request("report", {
        settings: snapshot,
        format: chosen,
        token,
      });
      if (generation !== logGeneration || vg !== videoGeneration) return;
      download(
        JSON.stringify(result, null, 2),
        `${name}-report.json`,
        "application/json",
      );
    } else {
      const result = await request<{ bytes: Uint8Array }>("export", {
        settings: snapshot,
        format: chosen,
        token,
      });
      if (generation !== logGeneration || vg !== videoGeneration) return;
      download(
        new Uint8Array(result.bytes).buffer,
        `${name}.${chosen}`,
        chosen === "gpx"
          ? "application/gpx+xml"
          : chosen === "fit"
            ? "application/octet-stream"
            : "text/csv",
      );
    }
  } catch (e) {
    error(e);
  } finally {
    if (op === operation) {
      busy = false;
      updateAvailability();
    }
  }
}
el("download").onclick = () => void exportFile();
el("download-report").onclick = () => void exportFile(true);
el("save-project").onclick = () => {
  if (!logFile) return;
  const descriptor = (f: File | null) =>
    f ? { name: f.name, size: f.size } : null;
  const project: SavedProject = {
    version: 1,
    video: descriptor(videoFile),
    log: descriptor(logFile)!,
    offset,
    source,
    referenceUtcMs: validClock(),
  };
  download(
    JSON.stringify(project, null, 2),
    `${baseStem()}-alignment.json`,
    "application/json",
  );
};
el("open-project").onclick = () => el<HTMLInputElement>("project-file").click();
pick("project-file", async (file) => {
  try {
    if (file.size > 1024 * 1024)
      throw new Error("This is too large to be an alignment settings file.");
    const p = readProject(await file.text());
    pendingProject = p;
    projectApplied = false;
    el("project-notice").hidden = false;
    text(
      "project-notice",
      `Reselect ${p.video!.name} and ${p.log.name} to restore your saved timing.`,
    );
    tryProject();
    updateAvailability();
  } catch (e) {
    error(e);
  }
});
updateAvailability();

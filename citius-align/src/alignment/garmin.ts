/** Garmin Connect Personal API heart-rate retrieval.
 * Pure conversion logic lives here without network or GUI dependencies;
 * fetch functions take an injected fetch implementation so tests never
 * touch the network. Only measured Garmin samples are used: gaps stay
 * gaps, nothing is interpolated, held, or zero-filled.
 */
import { Decoder, Stream } from "@garmin/fitsdk";
import { channel, type Channel, type Log } from "./model.ts";

export interface HeartRateSample {
  /** UTC epoch milliseconds of the wrist measurement. */
  utcMs: number;
  bpm: number;
}

export const TOKEN_PATH =
  "/personalapitoken-service/personal-api/personal-api-key/token";
export const DAILY_HEART_RATE_PATH = "/wellness-service/wellness/dailyHeartRate";
export const ACTIVITY_SEARCH_PATH =
  "/activitylist-service/activities/search/activities";
export const activityDownloadPath = (activityId: number | string) =>
  `/download-service/files/activity/${activityId}`;

/** UTC calendar dates (yyyy-mm-dd) overlapping the window, widened by one day
 * on each side because the API's date is the user's local calendar date and
 * the user's timezone is unknown here. Samples are filtered to the exact
 * window afterwards. */
export function utcDatesForWindow(
  startUtcMs: number,
  endUtcMs: number,
): string[] {
  if (!Number.isFinite(startUtcMs) || !Number.isFinite(endUtcMs)) return [];
  const day = 86400000;
  const first = Math.floor(startUtcMs / day) - 1;
  const last = Math.floor(Math.max(startUtcMs, endUtcMs) / day) + 1;
  const dates: string[] = [];
  for (let d = first; d <= last; d++)
    dates.push(new Date(d * day).toISOString().slice(0, 10));
  return dates;
}

const finite = (v: unknown): number | null => {
  const n = typeof v === "string" && v.trim() !== "" ? Number(v) : v;
  return typeof n === "number" && Number.isFinite(n) ? n : null;
};
/** Garmin has used both epoch milliseconds and epoch seconds in timestamp
 * arrays across its services; accept either rather than guessing silently. */
const epochMs = (v: number): number =>
  v > 1e11 ? v : v * 1000;

/** Parse one dailyHeartRate response. The spec types heartRateValues loosely
 * (arrays of objects); descriptors declare which inner index is `timestamp`
 * and which is `heartrate`. Malformed entries are skipped, never repaired. */
export function parseDailyHeartRate(body: unknown): HeartRateSample[] {
  if (!body || typeof body !== "object") return [];
  const root = body as Record<string, unknown>;
  const descriptors = Array.isArray(root.heartRateValueDescriptors)
    ? root.heartRateValueDescriptors
    : [];
  let timeIndex = 0,
    hrIndex = 1;
  for (const d of descriptors) {
    if (!d || typeof d !== "object") continue;
    const key = String((d as Record<string, unknown>).key ?? "").toLowerCase();
    const index = finite((d as Record<string, unknown>).index);
    if (index == null) continue;
    if (key === "timestamp") timeIndex = index;
    if (key === "heartrate") hrIndex = index;
  }
  const rows = Array.isArray(root.heartRateValues) ? root.heartRateValues : [];
  const samples: HeartRateSample[] = [];
  for (const row of rows) {
    let t: number | null = null,
      hr: number | null = null;
    if (Array.isArray(row)) {
      t = finite(row[timeIndex]);
      hr = finite(row[hrIndex]);
    } else if (row && typeof row === "object") {
      const o = row as Record<string, unknown>;
      t = finite(o.timestamp ?? o.time ?? o[timeIndex]);
      hr = finite(o.heartrate ?? o.heartRate ?? o.bpm ?? o[hrIndex]);
    }
    if (t == null || hr == null) continue;
    if (t <= 0 || hr < 1 || hr > 255) continue;
    samples.push({ utcMs: epochMs(t), bpm: hr });
  }
  return samples;
}

/** Normalise a pasted Personal API key: copies from Garmin's page often carry
 * stray spaces or line breaks, which are never part of the key itself but do
 * corrupt the Authorization header (Garmin then answers 400 "Authentication
 * missing" rather than rejecting the key). Stripping all whitespace is
 * lossless for a real key. Returns null when nothing usable remains. */
export function normalizeApiKey(pasted: string): string | null {
  const key = pasted.replace(/\s+/g, "");
  // Printable ASCII only; anything else means the paste was not the key.
  if (!key || !/^[\x21-\x7e]+$/.test(key)) return null;
  return key;
}

/** Merge days, sort by time, and drop exact duplicate timestamps, keeping the
 * first occurrence. Never interpolates across the gaps between entries. */
export function mergeHeartRateSamples(
  days: HeartRateSample[][],
): HeartRateSample[] {
  const merged = days.flat().sort((a, b) => a.utcMs - b.utcMs);
  const out: HeartRateSample[] = [];
  for (const s of merged) {
    if (out.length && out.at(-1)!.utcMs === s.utcMs) continue;
    out.push(s);
  }
  return out;
}

/** Keep only samples measured inside the log's recorded UTC window. */
export function samplesInWindow(
  samples: HeartRateSample[],
  startUtcMs: number,
  endUtcMs: number,
): HeartRateSample[] {
  return samples.filter((s) => s.utcMs >= startUtcMs && s.utcMs <= endUtcMs);
}

/** Convert UTC samples to a log-relative channel. Times are the measurement's
 * own UTC clock minus the log start, so asynchronous samples keep their
 * recorded times in every export. */
export function heartRateChannel(
  samples: HeartRateSample[],
  logStartUtcMs: number,
): Channel {
  return channel(
    "fitness.heart_rate",
    "bpm",
    samples.map((s) => [(s.utcMs - logStartUtcMs) / 1000, s.bpm]),
  );
}

/** Add measured Garmin heart rate to a parsed log. Refuses to overwrite or
 * blend with an existing heart-rate channel: two measured sources must not be
 * merged silently. Returns the channel added, or null when none was. */
export function addHeartRateToLog(
  log: Log,
  samples: HeartRateSample[],
): { channel: Channel | null; reason: string | null } {
  if (log.startUtcMs == null)
    return {
      channel: null,
      reason:
        "This log has no recorded UTC clock, so Garmin heart rate cannot be placed in its time frame.",
    };
  const existing = log.channels.find((c) => c.id === "fitness.heart_rate");
  if (existing && existing.times.length)
    return {
      channel: null,
      reason: `The log already contains ${existing.times.length.toLocaleString()} heart-rate samples; measured sources are not merged or overwritten.`,
    };
  const endUtcMs = log.startUtcMs + log.duration * 1000;
  const inside = samplesInWindow(samples, log.startUtcMs, endUtcMs);
  if (!inside.length)
    return {
      channel: null,
      reason:
        "Garmin returned no heart-rate measurements inside the log's time frame. Continuous wrist heart rate needs the watch worn with the wrist setting enabled.",
    };
  const c = heartRateChannel(inside, log.startUtcMs);
  if (existing) {
    const i = log.channels.indexOf(existing);
    log.channels[i] = c;
  } else {
    log.channels.push(c);
  }
  return { channel: c, reason: null };
}

/** Spacing statistics for honest reporting; no rate is invented. */
export function sampleSpacing(samples: HeartRateSample[]): {
  count: number;
  medianSeconds: number | null;
  largestGapSeconds: number | null;
} {
  const deltas = samples
    .slice(1)
    .map((s, i) => (s.utcMs - samples[i].utcMs) / 1000)
    .filter((d) => d > 0)
    .sort((a, b) => a - b);
  return {
    count: samples.length,
    medianSeconds: deltas.length ? deltas[Math.floor(deltas.length / 2)] : null,
    largestGapSeconds: deltas.length ? deltas.at(-1)! : null,
  };
}

/** A Garmin Connect activity whose recording overlaps the log window. */
export interface OverlappingActivity {
  activityId: number;
  name: string;
  startUtcMs: number;
  endUtcMs: number;
}

const obj = (v: unknown): Record<string, unknown> =>
  v && typeof v === "object" ? (v as Record<string, unknown>) : {};

/** Parse the activity search response and keep activities overlapping the UTC
 * window. `beginTimestamp` is epoch milliseconds per the spec; entries without
 * a trustworthy start or duration are skipped rather than guessed. */
export function parseOverlappingActivities(
  body: unknown,
  startUtcMs: number,
  endUtcMs: number,
): OverlappingActivity[] {
  if (!Array.isArray(body)) return [];
  const out: OverlappingActivity[] = [];
  for (const value of body) {
    const a = obj(value);
    const id = finite(a.activityId);
    const start = finite(a.beginTimestamp);
    const duration = finite(a.duration);
    if (id == null || start == null || duration == null || duration <= 0)
      continue;
    const end = start + duration * 1000;
    if (start >= endUtcMs || end <= startUtcMs) continue;
    out.push({
      activityId: id,
      name: typeof a.activityName === "string" ? a.activityName : "activity",
      startUtcMs: start,
      endUtcMs: end,
    });
  }
  return out.sort((a, b) => a.startUtcMs - b.startUtcMs);
}

/** Extract heart-rate records from a decoded activity FIT file. Timestamps
 * are the record's own UTC time; smart-recording gaps stay gaps. */
export function heartRateFromFit(bytes: Uint8Array): HeartRateSample[] {
  const decoder = new Decoder(Stream.fromByteArray(bytes));
  if (!decoder.checkIntegrity())
    throw new Error("The downloaded activity file failed its FIT integrity check.");
  const result = decoder.read();
  if (result.errors.length)
    throw new Error(`FIT decode failed: ${result.errors[0].message}`);
  const samples: HeartRateSample[] = [];
  const messages = result.messages as unknown as Record<string, unknown>;
  const records = Array.isArray(messages.recordMesgs) ? messages.recordMesgs : [];
  for (const value of records) {
    const r = obj(value);
    const stamp = r.timestamp instanceof Date ? r.timestamp.getTime() : finite(r.timestamp);
    const hr = finite(r.heartRate);
    if (stamp == null || hr == null || hr < 1 || hr > 255) continue;
    samples.push({ utcMs: stamp, bpm: hr });
  }
  return samples;
}

/** Inflate with the platform DecompressionStream. */
async function inflate(bytes: Uint8Array, format: "deflate-raw" | "gzip"): Promise<Uint8Array> {
  const stream = new Blob([bytes as unknown as BlobPart])
    .stream()
    .pipeThrough(new DecompressionStream(format));
  return new Uint8Array(await new Response(stream).arrayBuffer());
}
const hex = (bytes: Uint8Array) =>
  [...bytes].map((b) => b.toString(16).padStart(2, "0")).join(" ");

/** Whatever Garmin's download endpoint actually returns: normally a ZIP holding
 * one FIT file, but tolerate a raw FIT or a gzip-compressed body, and say what
 * arrived when it is none of those. */
export async function extractActivityFit(
  bytes: Uint8Array,
): Promise<{ name: string; content: Uint8Array }> {
  if (bytes.length >= 2 && bytes[0] === 0x1f && bytes[1] === 0x8b)
    bytes = await inflate(bytes, "gzip");
  const looksFit =
    bytes.length > 12 &&
    (bytes[0] === 12 || bytes[0] === 14) &&
    bytes[8] === 0x2e && // '.FIT' signature
    bytes[9] === 0x46 &&
    bytes[10] === 0x49 &&
    bytes[11] === 0x54;
  if (looksFit) return { name: "activity.fit", content: bytes };
  if (bytes.length >= 4 && bytes[0] === 0x50 && bytes[1] === 0x4b)
    return unzipFirstFile(bytes);
  throw new Error(
    `The activity download is neither a ZIP nor a FIT file (${bytes.length} bytes, starts ${hex(bytes.slice(0, 16))}).`,
  );
}

/** Minimal ZIP reader for Garmin's activity downloads: one stored or deflated
 * file per archive, inflated with the platform's DecompressionStream. */
export async function unzipFirstFile(
  bytes: Uint8Array,
): Promise<{ name: string; content: Uint8Array }> {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  // End of central directory: scan the last 64 KiB for its signature.
  const tail = Math.max(0, bytes.length - 65536);
  let eocd = -1;
  for (let i = bytes.length - 22; i >= tail; i--)
    if (view.getUint32(i, true) === 0x06054b50) {
      eocd = i;
      break;
    }
  if (eocd < 0)
    throw new Error(
      `Not a ZIP archive: no end-of-central-directory record (${bytes.length} bytes, starts ${hex(bytes.slice(0, 16))}).`,
    );
  const count = view.getUint16(eocd + 10, true);
  let offset = view.getUint32(eocd + 16, true);
  if (!count) throw new Error("The ZIP archive is empty.");
  // Zip64: the real offset sits in the zip64 end-of-central-directory record,
  // located just before the EOCD.
  if (offset === 0xffffffff) {
    const locator = eocd - 20;
    if (locator >= 0 && view.getUint32(locator, true) === 0x07064b50) {
      const zip64 = Number(view.getBigUint64(locator + 8, true));
      if (view.getUint32(zip64, true) === 0x06064b50)
        offset = Number(view.getBigUint64(zip64 + 48, true));
    }
  }
  // First central directory entry.
  if (offset + 46 > bytes.length || view.getUint32(offset, true) !== 0x02014b50)
    throw new Error(
      `Corrupt ZIP central directory (eocd at ${eocd}, directory offset ${offset}, signature ${hex(bytes.slice(offset, offset + 4))}, ${bytes.length} bytes total).`,
    );
  const method = view.getUint16(offset + 10, true);
  const compressedSize = view.getUint32(offset + 20, true);
  const nameLength = view.getUint16(offset + 28, true);
  const extraLength = view.getUint16(offset + 30, true);
  const commentLength = view.getUint16(offset + 32, true);
  const localOffset = view.getUint32(offset + 42, true);
  const name = new TextDecoder().decode(
    bytes.subarray(offset + 46, offset + 46 + nameLength),
  );
  void commentLength;
  void extraLength;
  // Local header: name/extra lengths can differ, so re-read them there.
  if (view.getUint32(localOffset, true) !== 0x04034b50)
    throw new Error("Corrupt ZIP local header.");
  const localName = view.getUint16(localOffset + 26, true);
  const localExtra = view.getUint16(localOffset + 28, true);
  const dataStart = localOffset + 30 + localName + localExtra;
  const compressed = bytes.subarray(dataStart, dataStart + compressedSize);
  if (compressed.length !== compressedSize)
    throw new Error("Truncated ZIP archive.");
  if (method === 0) return { name, content: compressed.slice() };
  if (method !== 8)
    throw new Error(`Unsupported ZIP compression method ${method}.`);
  const stream = new Blob([compressed as unknown as BlobPart])
    .stream()
    .pipeThrough(new DecompressionStream("deflate-raw"));
  const content = new Uint8Array(await new Response(stream).arrayBuffer());
  return { name, content };
}

/** Blend measured sources without inventing data: per-second activity samples
 * win inside their recording's time range because the same wrist sensor was
 * then in activity mode; sparser continuous samples fill the rest. Exact
 * duplicate timestamps collapse to the activity value. */
export function blendHeartRate(
  activitySamples: HeartRateSample[],
  activityRanges: Array<{ startUtcMs: number; endUtcMs: number }>,
  dailySamples: HeartRateSample[],
): HeartRateSample[] {
  const inActivity = (t: number) =>
    activityRanges.some((r) => t >= r.startUtcMs && t <= r.endUtcMs);
  const kept = dailySamples.filter((s) => !inActivity(s.utcMs));
  return mergeHeartRateSamples([activitySamples, kept]);
}

export interface GarminClientOptions {
  /** Same-origin prefix proxied to https://personal.connectapi.garmin.com. */
  baseUrl: string;
  fetchImpl?: typeof fetch;
}
export interface GarminClient {
  exchangeToken(apiKey: string): Promise<string>;
  fetchDailyHeartRate(token: string, date: string): Promise<unknown>;
  searchActivities(token: string, startDate: string, endDate: string): Promise<unknown>;
  downloadActivity(token: string, activityId: number): Promise<ArrayBuffer>;
}

async function checked(
  response: Response,
  what: string,
): Promise<Response> {
  if (response.ok) return response;
  const detail = (await response.text().catch(() => "")).slice(0, 300);
  const status =
    response.status === 401 || response.status === 403
      ? "Garmin rejected the key or token"
      : response.status === 429
        ? "Garmin rate limit reached; wait and try again"
        : `Garmin answered HTTP ${response.status}`;
  throw new Error(`${status} (${what})${detail ? `: ${detail}` : ""}`);
}

export function garminClient({ baseUrl, fetchImpl }: GarminClientOptions): GarminClient {
  const f = fetchImpl ?? fetch;
  return {
    async exchangeToken(apiKey: string) {
      const response = await checked(
        await f(`${baseUrl}${TOKEN_PATH}`, {
          method: "POST",
          headers: { Authorization: `ApiKey ${apiKey}` },
        }),
        "token exchange",
      );
      const token = (await response.text()).trim();
      if (!token)
        throw new Error("Garmin returned an empty access token.");
      return token;
    },
    async fetchDailyHeartRate(token: string, date: string) {
      const response = await checked(
        await f(`${baseUrl}${DAILY_HEART_RATE_PATH}?date=${date}`, {
          headers: { Authorization: `Bearer ${token}` },
        }),
        `heart rate ${date}`,
      );
      if (response.status === 204) return null;
      return response.json();
    },
    async searchActivities(token: string, startDate: string, endDate: string) {
      const params = new URLSearchParams({
        start: "0",
        limit: "100",
        startDate,
        endDate,
      });
      const response = await checked(
        await f(`${baseUrl}${ACTIVITY_SEARCH_PATH}?${params}`, {
          headers: { Authorization: `Bearer ${token}` },
        }),
        "activity search",
      );
      return response.json();
    },
    async downloadActivity(token: string, activityId: number) {
      // Garmin answers 406 to an application/json or zip-only Accept header.
      const response = await checked(
        await f(`${baseUrl}${activityDownloadPath(activityId)}`, {
          headers: {
            Authorization: `Bearer ${token}`,
            Accept: "application/zip, application/x-zip-compressed, application/octet-stream, */*",
          },
        }),
        `activity ${activityId} download`,
      );
      return response.arrayBuffer();
    },
  };
}

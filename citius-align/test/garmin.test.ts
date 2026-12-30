import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { deflateRawSync, gzipSync } from "node:zlib";
import { Decoder, Encoder, Stream, Profile } from "@garmin/fitsdk";
import {
  parseDailyHeartRate,
  utcDatesForWindow,
  mergeHeartRateSamples,
  parseOverlappingActivities,
  heartRateFromFit,
  unzipFirstFile,
  extractActivityFit,
  normalizeApiKey,
  blendHeartRate,
  addHeartRateToLog,
  garminClient,
  type HeartRateSample,
} from "../src/alignment/garmin.ts";
import { exportLog } from "../src/alignment/export.ts";
import { channel, type Log, type ExportSettings } from "../src/alignment/model.ts";

const utc = Date.parse("2026-11-05T15:11:23.406Z");
const day = 86400000;

describe("daily heart-rate parsing", () => {
  it("uses the descriptors for column positions and accepts epoch millis", () => {
    const body = {
      heartRateValueDescriptors: [
        { index: 0, key: "heartrate" },
        { index: 1, key: "timestamp" },
      ],
      heartRateValues: [
        [120, utc],
        [121, utc + 60000],
      ],
    };
    const samples = parseDailyHeartRate(body);
    assert.deepEqual(samples, [
      { utcMs: utc, bpm: 120 },
      { utcMs: utc + 60000, bpm: 121 },
    ]);
  });
  it("defaults to [timestamp, heartrate] order and converts epoch seconds", () => {
    const samples = parseDailyHeartRate({
      heartRateValueDescriptors: [],
      heartRateValues: [[Math.floor(utc / 1000), 100]],
    });
    assert.equal(samples.length, 1);
    assert.ok(Math.abs(samples[0].utcMs - utc) <= 1000);
    assert.equal(samples[0].bpm, 100);
  });
  it("skips malformed and implausible entries without repairing them", () => {
    const samples = parseDailyHeartRate({
      heartRateValues: [
        [utc, 0],
        [utc, 300],
        [NaN, 100],
        null,
        [utc + 1, "x"],
        [utc + 2, 88],
      ],
    });
    assert.deepEqual(samples, [{ utcMs: utc + 2, bpm: 88 }]);
  });
  it("returns nothing for empty or wrong-shaped responses", () => {
    assert.deepEqual(parseDailyHeartRate(null), []);
    assert.deepEqual(parseDailyHeartRate({}), []);
    assert.deepEqual(parseDailyHeartRate("x"), []);
  });
});

describe("window and date conversion", () => {
  it("covers the window's UTC dates plus one margin day on each side", () => {
    const dates = utcDatesForWindow(utc, utc + 3600_000);
    assert.deepEqual(dates, ["2026-11-04", "2026-11-05", "2026-11-06"]);
  });
  it("adds the next day when the window crosses midnight", () => {
    const start = Date.parse("2026-11-05T23:00:00Z");
    const dates = utcDatesForWindow(start, start + 3 * 3600_000);
    assert.deepEqual(dates, ["2026-11-04", "2026-11-05", "2026-11-06", "2026-11-07"]);
  });
  it("rejects invalid input", () => {
    assert.deepEqual(utcDatesForWindow(NaN, utc), []);
  });
});

describe("sample merging and blending", () => {
  const at = (s: number, bpm = 100): HeartRateSample => ({ utcMs: utc + s * 1000, bpm });
  it("sorts and drops exact duplicate timestamps", () => {
    const merged = mergeHeartRateSamples([
      [at(5), at(0, 90)],
      [at(0, 95), at(10)],
    ]);
    assert.deepEqual(merged.map((s) => [s.utcMs - utc, s.bpm]), [
      [0, 90],
      [5000, 100],
      [10000, 100],
    ]);
  });
  it("activity samples replace continuous ones inside the recording range", () => {
    const ranges = [{ startUtcMs: utc + 2000, endUtcMs: utc + 8000 }];
    const blended = blendHeartRate(
      [at(3, 130), at(4, 131)],
      ranges,
      [at(1, 90), at(3, 91), at(5, 92), at(9, 93)],
    );
    assert.deepEqual(
      blended.map((s) => [s.utcMs - utc, s.bpm]),
      [
        [1000, 90],
        [3000, 130],
        [4000, 131],
        [9000, 93],
      ],
    );
  });
});

describe("activity overlap", () => {
  it("keeps activities overlapping the window and sorts them", () => {
    const body = [
      { activityId: 1, activityName: "earlier", beginTimestamp: utc - 7200_000, duration: 1800 },
      { activityId: 2, activityName: "overlapping", beginTimestamp: utc - 1000, duration: 60 },
      { activityId: 3, activityName: "inside", beginTimestamp: utc + 10_000, duration: 60 },
      { activityId: 4, activityName: "later", beginTimestamp: utc + 7200_000, duration: 60 },
      { activityId: 5, beginTimestamp: NaN, duration: 60 },
    ];
    const hits = parseOverlappingActivities(body, utc, utc + 3600_000);
    assert.deepEqual(hits.map((h) => h.activityId), [2, 3]);
    assert.equal(hits[0].endUtcMs, utc - 1000 + 60_000);
  });
  it("returns nothing for wrong-shaped responses", () => {
    assert.deepEqual(parseOverlappingActivities({}, utc, utc + 1), []);
    assert.deepEqual(parseOverlappingActivities(null, utc, utc + 1), []);
  });
});

describe("ZIP extraction", () => {
  const zip = (content: Uint8Array, method: 0 | 8, name = "activity.fit") => {
    const compressed = method === 8 ? new Uint8Array(deflateRawSync(content)) : content;
    const encoder = new TextEncoder();
    const nameBytes = encoder.encode(name);
    const parts: number[] = [];
    const u16 = (v: number) => parts.push(v & 0xff, (v >> 8) & 0xff);
    const u32 = (v: number) => parts.push(v & 0xff, (v >> 8) & 0xff, (v >> 16) & 0xff, (v >> 24) & 0xff);
    // Local file header
    u32(0x04034b50); u16(20); u16(0); u16(method); u16(0); u16(0);
    u32(0); u32(compressed.length); u32(content.length);
    u16(nameBytes.length); u16(0);
    const localEnd = parts.length + nameBytes.length + compressed.length;
    void localEnd;
    const out: number[] = [...parts, ...nameBytes, ...compressed];
    const cdOffset = out.length;
    // Central directory
    const cd: number[] = [];
    const c16 = (v: number) => cd.push(v & 0xff, (v >> 8) & 0xff);
    const c32 = (v: number) => cd.push(v & 0xff, (v >> 8) & 0xff, (v >> 16) & 0xff, (v >> 24) & 0xff);
    c32(0x02014b50); c16(20); c16(20); c16(0); c16(method); c16(0); c16(0);
    c32(0); c32(compressed.length); c32(content.length);
    c16(nameBytes.length); c16(0); c16(0); c16(0); c16(0); c32(0); c32(0);
    out.push(...cd, ...nameBytes);
    const cdSize = cd.length + nameBytes.length;
    // End of central directory
    const end: number[] = [];
    const e16 = (v: number) => end.push(v & 0xff, (v >> 8) & 0xff);
    const e32 = (v: number) => end.push(v & 0xff, (v >> 8) & 0xff, (v >> 16) & 0xff, (v >> 24) & 0xff);
    e32(0x06054b50); e16(0); e16(0); e16(1); e16(1); e32(cdSize); e32(cdOffset); e16(0);
    out.push(...end);
    return new Uint8Array(out);
  };
  it("inflates a deflated member", async () => {
    const content = new TextEncoder().encode("fit-bytes-here");
    const file = await unzipFirstFile(zip(content, 8));
    assert.equal(file.name, "activity.fit");
    assert.deepEqual(new TextDecoder().decode(file.content), "fit-bytes-here");
  });
  it("reads a stored member", async () => {
    const content = new Uint8Array([1, 2, 3, 4]);
    const file = await unzipFirstFile(zip(content, 0));
    assert.deepEqual([...file.content], [1, 2, 3, 4]);
  });
  it("rejects non-ZIP input", async () => {
    await assert.rejects(() => unzipFirstFile(new Uint8Array(100)), /ZIP/);
  });
  it("extractActivityFit unwraps a gzip-compressed ZIP", async () => {
    const content = new TextEncoder().encode("fit-inside");
    const zipped = zip(content, 8);
    const gzipped = new Uint8Array(gzipSync(zipped));
    const file = await extractActivityFit(gzipped);
    assert.deepEqual(new TextDecoder().decode(file.content), "fit-inside");
  });
  it("extractActivityFit passes a raw FIT through", async () => {
    const fit = fitWithHeartRate([[Math.floor(utc / 1000) * 1000, 100]]);
    const file = await extractActivityFit(fit);
    assert.deepEqual([...file.content], [...fit]);
    assert.equal(heartRateFromFit(file.content)[0].bpm, 100);
  });
  it("extractActivityFit says what arrived when input is neither", async () => {
    await assert.rejects(
      () => extractActivityFit(new TextEncoder().encode('<html>error</html>')),
      /neither a ZIP nor a FIT/,
    );
  });
});

const fitWithHeartRate = (records: Array<[number, number]>) => {
  const enc = new Encoder();
  enc.onMesg(Profile.MesgNum.FILE_ID, {
    type: "activity",
    manufacturer: "garmin",
    product: 1,
    timeCreated: new Date(utc),
  });
  for (const [ms, bpm] of records)
    enc.onMesg(Profile.MesgNum.RECORD, {
      timestamp: new Date(ms),
      heartRate: bpm,
    });
  return enc.close();
};

describe("FIT heart-rate extraction", () => {
  it("reads per-second heart rate at record timestamps", () => {
    // FIT record timestamps are whole seconds; sub-second fractions do not exist.
    const whole = Math.floor(utc / 1000) * 1000;
    const bytes = fitWithHeartRate([
      [whole, 100],
      [whole + 1000, 101],
      [whole + 2000, 102],
    ]);
    const samples = heartRateFromFit(bytes);
    assert.equal(samples.length, 3);
    assert.deepEqual(samples[0], { utcMs: whole, bpm: 100 });
    assert.deepEqual(samples.at(-1), { utcMs: whole + 2000, bpm: 102 });
  });
  it("skips records without heart rate instead of inventing values", () => {
    const enc = new Encoder();
    enc.onMesg(Profile.MesgNum.FILE_ID, {
      type: "activity",
      manufacturer: "garmin",
      product: 1,
      timeCreated: new Date(utc),
    });
    enc.onMesg(Profile.MesgNum.RECORD, { timestamp: new Date(utc), heartRate: 100 });
    enc.onMesg(Profile.MesgNum.RECORD, { timestamp: new Date(utc + 1000) });
    const samples = heartRateFromFit(enc.close());
    assert.equal(samples.length, 1);
  });
  it("rejects corrupt input", () => {
    assert.throws(() => heartRateFromFit(new Uint8Array(30)), /integrity|decode/i);
  });
});

const makeLog = (): Log => ({
  name: "ride",
  format: "test",
  startUtcMs: utc,
  duration: 60,
  samples: 2,
  warnings: [],
  precision: "milliseconds",
  embeddedOffset: null,
  cameraProbes: [],
  originElapsedNs: NaN,
  events: [],
  channels: [
    channel("gps.latitude", "deg", [[0, 40], [60, 41]]),
    channel("gps.longitude", "deg", [[0, -75], [60, -76]]),
  ],
});

describe("adding heart rate to a log", () => {
  const at = (s: number, bpm = 100): HeartRateSample => ({ utcMs: utc + s * 1000, bpm });
  it("keeps only samples inside the log's time frame, converted to log time", () => {
    const log = makeLog();
    const result = addHeartRateToLog(log, [at(-5), at(10, 110), at(30, 120), at(120)]);
    assert.equal(result.reason, null);
    assert.deepEqual(result.channel!.times, [10, 30]);
    assert.deepEqual(result.channel!.values, [110, 120]);
    assert.equal(result.channel!.unit, "bpm");
    assert.equal(log.channels.filter((c) => c.id === "fitness.heart_rate").length, 1);
  });
  it("refuses to overwrite measured heart rate already in the log", () => {
    const log = makeLog();
    log.channels.push(channel("fitness.heart_rate", "bpm", [[5, 99]]));
    const before = log.channels.find((c) => c.id === "fitness.heart_rate")!;
    const result = addHeartRateToLog(log, [at(10)]);
    assert.equal(result.channel, null);
    assert.match(result.reason!, /already/);
    assert.equal(log.channels.find((c) => c.id === "fitness.heart_rate"), before);
  });
  it("refuses logs without a UTC clock", () => {
    const log = { ...makeLog(), startUtcMs: null };
    const result = addHeartRateToLog(log, [at(10)]);
    assert.equal(result.channel, null);
    assert.match(result.reason!, /UTC/);
  });
  it("reports an empty overlap without adding a channel", () => {
    const log = makeLog();
    const result = addHeartRateToLog(log, [at(-100), at(5000)]);
    assert.equal(result.channel, null);
    assert.equal(log.channels.some((c) => c.id === "fitness.heart_rate"), false);
  });
});

describe("heart rate in exports", () => {
  const settings: ExportSettings = {
    offset: 0,
    referenceUtcMs: utc,
    source: "test",
    videoName: "ride.mp4",
  };
  const logWithHr = () => {
    const log = makeLog();
    addHeartRateToLog(log, [
      { utcMs: utc + 10_000, bpm: 110 },
      { utcMs: utc + 30_000, bpm: 120 },
    ]);
    return log;
  };
  it("writes native FIT heart rate at the samples' own rows", () => {
    const decoded = new Decoder(
      Stream.fromByteArray(exportLog(logWithHr(), settings, "fit").bytes),
    ).read();
    assert.deepEqual(decoded.errors, []);
    const hrRows = decoded.messages.recordMesgs!.filter((r) => r.heartRate != null);
    assert.equal(hrRows.length, 2);
    assert.deepEqual(hrRows.map((r) => r.heartRate), [110, 120]);
  });
  it("keeps every sample in the GPX citius channel extension", () => {
    const xml = new TextDecoder().decode(exportLog(logWithHr(), settings, "gpx").bytes);
    const section = xml.match(/<citius:channel id="fitness.heart_rate" unit="bpm">([\s\S]*?)<\/citius:channel>/);
    assert.ok(section, "heart-rate channel present");
    assert.equal((section![1].match(/<citius:sample /g) ?? []).length, 2);
    assert.match(section![1], /value="110"/);
  });
  it("adds a Heart Rate column to RaceRender CSV with gaps left blank", () => {
    const csv = new TextDecoder().decode(exportLog(logWithHr(), settings, "csv").bytes);
    assert.match(csv, /Heart Rate \(bpm\)/);
    const rows = csv.trim().split("\r\n").filter((line) => !line.startsWith("#"));
    const header = rows[0].split(",");
    const index = header.indexOf("Heart Rate (bpm)");
    assert.ok(index > 0);
    // GPS rows have no simultaneous heart-rate measurement: the cell stays empty.
    const gpsRow = rows[1].split(",");
    assert.equal(gpsRow[index], "");
    const hrRows = rows.filter((row) => row.split(",")[index] !== "" && !row.startsWith("Time"));
    assert.equal(hrRows.length, 2);
  });
});

describe("API client", () => {
  const response = (status: number, body: string | object = "") =>
    new Response(typeof body === "string" ? body : JSON.stringify(body), { status });
  it("exchanges the key with the ApiKey header and reads a raw token", async () => {
    const calls: Array<{ url: string; init?: RequestInit }> = [];
    const client = garminClient({
      baseUrl: "/garmin-api",
      fetchImpl: (async (url: string, init?: RequestInit) => {
        calls.push({ url, init });
        return response(200, "jwt-token-here");
      }) as typeof fetch,
    });
    const token = await client.exchangeToken("the-key");
    assert.equal(token, "jwt-token-here");
    assert.equal(calls[0].url, "/garmin-api/personalapitoken-service/personal-api/personal-api-key/token");
    assert.equal(calls[0].init?.method, "POST");
    assert.deepEqual(calls[0].init?.headers, { Authorization: "ApiKey the-key" });
  });
  it("uses Bearer tokens and zip-friendly Accept on downloads", async () => {
    const calls: Array<{ url: string; init?: RequestInit }> = [];
    const client = garminClient({
      baseUrl: "/garmin-api",
      fetchImpl: (async (url: string, init?: RequestInit) => {
        calls.push({ url, init });
        return response(200, "bytes");
      }) as typeof fetch,
    });
    await client.downloadActivity("tok", 123);
    const headers = calls[0].init?.headers as Record<string, string>;
    assert.equal(headers.Authorization, "Bearer tok");
    assert.match(headers.Accept, /octet-stream/);
    assert.equal(calls[0].url, "/garmin-api/download-service/files/activity/123");
  });
  it("classifies auth, rate-limit and server failures", async () => {
    const failing = (status: number) =>
      garminClient({
        baseUrl: "/x",
        fetchImpl: (async () => response(status, "detail")) as typeof fetch,
      });
    await assert.rejects(() => failing(401).exchangeToken("k"), /rejected/);
    await assert.rejects(() => failing(429).exchangeToken("k"), /rate limit/);
    await assert.rejects(() => failing(500).exchangeToken("k"), /HTTP 500/);
  });
});

describe("API key normalization", () => {
  it("strips stray whitespace from copies", () => {
    assert.equal(normalizeApiKey("  abc123 \n"), "abc123");
    assert.equal(normalizeApiKey("abc 123\tdef"), "abc123def");
  });
  it("strips non-breaking spaces that copies can carry", () => {
    assert.equal(normalizeApiKey("key with nbsp"), "keywithnbsp");
  });
  it("rejects empty and non-ASCII pastes", () => {
    assert.equal(normalizeApiKey("   "), null);
    assert.equal(normalizeApiKey(""), null);
    assert.equal(normalizeApiKey("абв"), null);
  });
});

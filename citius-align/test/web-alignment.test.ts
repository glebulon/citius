import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { readFile, open } from "node:fs/promises";
import { Decoder, Stream } from "@garmin/fitsdk";
import { parseLog } from "../src/alignment/import.ts";
import { exportLog } from "../src/alignment/export.ts";
import {
  at,
  channel,
  type Log,
  type ExportSettings,
} from "../src/alignment/model.ts";
import { suggest } from "../src/alignment/sync.ts";
import {
  parseMovie,
  parseTrailer,
  readVideoClock,
} from "../src/alignment/video.ts";
import { readProject, matches } from "../src/alignment/project.ts";

const bytes = (s: string) => new TextEncoder().encode(s);
const csvLines = (bytes: Uint8Array) => new TextDecoder().decode(bytes).trim().split("\r\n").filter(line => !line.startsWith("#"));
const utc = Date.parse("2026-11-05T15:11:23.406Z");
const settings: ExportSettings = {
  offset: 2,
  referenceUtcMs: utc,
  source: "Custom offset",
  videoName: "ride.mp4",
};
const base: Log = {
  name: "ride",
  format: "test",
  startUtcMs: utc,
  duration: 13,
  samples: 3,
  warnings: [],
  precision: "milliseconds",
  embeddedOffset: null,
  cameraProbes: [],
  originElapsedNs: NaN,
  events: [],
  channels: [
    channel("gps.latitude", "deg", [
      [0, 40],
      [0.125, 40.001],
      [13, 40.002],
    ]),
    channel("gps.longitude", "deg", [
      [0, -75],
      [0.125, -75.001],
      [13, -75.002],
    ]),
    channel("obd.rpm", "rpm", [
      [0.05, 2300],
      [0.17, 0],
    ]),
    channel("accel.lateral", "m/s2", [[0.125, -2.45]]),
  ],
};

describe("browser alignment core", () => {
  it("exports native signed acceleration and legacy speed without inventing missing axes", () => {
    const input = { ...base, channels: [
      ...base.channels,
      channel("gps.speed", "m/s", [[0.125, 10]]),
      channel("accel.longitudinal", "m/s2", [[0.125, 0], [0.17, -9.80665]]),
    ] };
    const result = new Decoder(Stream.fromByteArray(exportLog(input, settings, "fit").bytes)).read();
    assert.deepEqual(result.errors, []);
    const accel = result.messages.accelerometerDataMesgs!;
    assert.equal(accel.length, 2);
    assert.deepEqual(accel[0].calibratedAccelX, [0]);
    assert.ok(Math.abs(accel[0].calibratedAccelY![0] + 2.45 / 9.80665) < 1e-7);
    assert.deepEqual(accel[1].calibratedAccelX, [-1]);
    assert.equal(accel[1].calibratedAccelY, undefined);
    assert.equal(accel[0].calibratedAccelZ, undefined);
    assert.deepEqual(accel[0].accelX, [32768]);
    assert.deepEqual(accel[0].accelY, [32768 - 250]);
    assert.deepEqual(accel[0].accelZ, [32768]);
    assert.equal(accel[1].accelX, undefined);
    const calibration = result.messages.threeDSensorCalibrationMesgs!;
    assert.equal(calibration.length, 1);
    assert.equal(calibration[0].sensorType, "accelerometer");
    assert.equal(calibration[0].levelShift, 32768);
    assert.equal(calibration[0].calibrationDivisor, 1000);
    assert.equal(accel[0].timestampMs, 531);
    const speed = result.messages.recordMesgs!.find(r => r.speed != null)!;
    assert.equal(speed.speed, 10);
    assert.equal(speed.enhancedSpeed, 10);
    assert.equal(result.messages.gpsMetadataMesgs![1].enhancedSpeed, 10);
    assert.equal(result.messages.userProfileMesgs![0].speedSetting, "statute");
    const xml = new TextDecoder().decode(exportLog(input, settings, "gpx").bytes);
    assert.match(xml, /<gpxtpx:speed>10<\/gpxtpx:speed>/);
    const accelerations = [...xml.matchAll(/<gpxacc:accel offset="0" x="([^"]+)" y="([^"]+)" z="0"\/>/g)];
    assert.equal(accelerations.length, 1);
    assert.equal(Number(accelerations[0][1]), 0);
    assert.ok(Math.abs(Number(accelerations[0][2]) + 2.45 / 9.80665) < 1e-9);
    assert.equal(parseLog("roundtrip.gpx", exportLog(input, settings, "gpx").bytes).samples > 0, true);
  });
  it("clips pre-roll and post-roll without resetting sample times or filling frame zero", () => {
    const s = { ...settings, offset: 0.1, videoDuration: 1, speedUnit: "mph" as const };
    const input = { ...base, channels: [...base.channels, channel("gps.speed", "m/s", [[0.125, 4.4704]])] };
    const csv = csvLines(exportLog(input, s, "csv").bytes);
    assert.match(csv[0], /,MPH/);
    assert.equal(csv.length, 3);
    assert.ok(csv[1].startsWith("0.025000000,"));
    assert.ok(csv[1].endsWith(",10"));
    assert.ok(csv[2].startsWith("0.070000000,"));
    const decoded = new Decoder(Stream.fromByteArray(exportLog(input, s, "fit").bytes)).read();
    assert.deepEqual(decoded.errors, []);
    assert.equal(decoded.messages.recordMesgs!.length, 2);
    assert.equal(decoded.messages.recordMesgs![0].timestamp!.getTime(), Math.floor((utc + 25) / 1000) * 1000);
    assert.equal(decoded.messages.gpsMetadataMesgs![0].timestampMs, 431);
    assert.equal(decoded.messages.videoFrameMesgs![0].frameNumber, 0);
    assert.equal(decoded.messages.videoFrameMesgs![0].timestampMs, 406);
    assert.equal(decoded.messages.sessionMesgs![0].startTime!.getTime(), Math.floor(utc / 1000) * 1000);
    const xml = new TextDecoder().decode(exportLog(input, s, "gpx").bytes);
    assert.equal((xml.match(/<trkpt /g) ?? []).length, 1);
    assert.match(xml, /<time>2026-11-05T15:11:23.431Z<\/time>/);
    assert.throws(() => exportLog(base, {...s, offset: 100}, "fit"), /overlap/);
  });
  it("uses one offset sign for preview and corrected UTC, without filling sensor samples", () => {
    const result = exportLog(base, settings, "gpx");
    const text = new TextDecoder().decode(result.bytes);
    assert.match(text, /<time>2026-11-05T15:11:21.406Z<\/time>/);
    const back = parseLog("roundtrip.gpx", result.bytes);
    assert.equal(back.startUtcMs, utc - 2000);
    assert.equal(back.samples, 3);
    assert.deepEqual(
      back.channels.find((c) => c.id === "obd.rpm")?.values,
      [2300, 0],
    );
    assert.deepEqual(
      back.channels.find((c) => c.id === "obd.rpm")?.times,
      [0.05, 0.17],
    );
    const csv = csvLines(exportLog(base, settings, "csv").bytes);
    assert.equal(csv[1], "-2.000000000,1,0,40,-75,,,");
    assert.equal(csv[2], "-1.950000000,0,1,,,2300,,");
    assert.equal(result.report.appliedOffsetSeconds, 2);
  });
  it("decodes FIT exports through Garmin independently and preserves asynchronous Float64 fields", () => {
    const result = exportLog(base, settings, "fit");
    const decoder = new Decoder(Stream.fromByteArray(result.bytes));
    assert.equal(decoder.checkIntegrity(), true);
    const decoded = decoder.read();
    assert.deepEqual(decoded.errors, []);
    const native = decoded.messages;
    assert.equal(native.recordMesgs?.length, 5);
    assert.equal(native.gpsMetadataMesgs?.length, 3);
    assert.equal(native.gpsMetadataMesgs?.[0].timestampMs, 406);
    const back = parseLog("roundtrip.fit", result.bytes);
    assert.equal(back.samples, 3);
    assert.equal(back.startUtcMs, utc - 2000);
    assert.equal(back.embeddedOffset, 2);
    for (const original of base.channels) {
      const c = back.channels.find((c) => c.id === original.id)!;
      assert.deepEqual(c.times, original.times);
      assert.deepEqual(c.values, original.values);
    }
  });
  it("carries native milliseconds across the next second rather than dropping a second", () => {
    const input = {
      ...base,
      channels: base.channels
        .slice(0, 2)
        .map((c) => channel(c.id, c.unit, [[0, c.values[0]]])),
    };
    const s = { ...settings, offset: 0, referenceUtcMs: utc + 593.8 };
    const decoded = new Decoder(
      Stream.fromByteArray(exportLog(input, s, "fit").bytes),
    ).read();
    assert.deepEqual(decoded.errors, []);
    assert.equal(
      decoded.messages.recordMesgs?.[0].timestamp?.getTime(),
      Date.parse("2026-11-05T15:11:24Z"),
    );
    assert.equal(decoded.messages.gpsMetadataMesgs?.[0].timestampMs, 0);
    assert.match(
      new TextDecoder().decode(exportLog(input, s, "gpx").bytes),
      /2026-11-05T15:11:24.000Z/,
    );
  });
  it("does not interpolate across an explicit GPX segment, extrapolate or hold data", () => {
    const text =
      '<gpx><trk><trkseg><trkpt lat="40" lon="-75"><time>2026-11-05T15:11:23.125Z</time></trkpt></trkseg><trkseg><trkpt lat="41" lon="-76"><time>2026-11-05T15:11:23.250Z</time></trkpt></trkseg></trk></gpx>';
    const log = parseLog("a.gpx", bytes(text)),
      lat = log.channels[0];
    assert.equal(log.startUtcMs, Date.parse("2026-11-05T15:11:23.125Z"));
    assert.equal(at(lat, 0.05), null);
    assert.equal(at(lat, 1), null);
    assert.equal(at(lat, 0), 40);
    const back = parseLog(
      "b.gpx",
      exportLog(log, { ...settings, offset: 0 }, "gpx").bytes,
    );
    assert.equal(at(back.channels[0], 0.05), null);
    const fitBack = parseLog(
      "b.fit",
      exportLog(log, { ...settings, offset: 0 }, "fit").bytes,
    );
    assert.equal(at(fitBack.channels[0], 0.05), null);
  });
  it("rejects ambiguous local-time GPX, invalid XML, entities and corrupt FIT", () => {
    assert.throws(
      () =>
        parseLog(
          "x.gpx",
          bytes(
            '<gpx><trk><trkseg><trkpt lat="1" lon="2"><time>2026-11-05T15:11:23</time></trkpt></trkseg></trk></gpx>',
          ),
        ),
      /No supported/,
    );
    assert.throws(() => parseLog("x.gpx", bytes("<gpx>")), /Invalid GPX/);
    assert.throws(
      () => parseLog("x.gpx", bytes('<!DOCTYPE gpx [<!ENTITY a "x">]><gpx/>')),
      /entity/,
    );
    assert.throws(() => parseLog("x.fit", new Uint8Array(20)), /integrity/);
  });
  it("distinguishes embedded alignment, UTC estimates and missing/incorrect clocks", () => {
    const video = {
      utcMs: utc + 3275,
      source: "Camera timestamp estimate",
      duration: 20,
      trailer: null,
    };
    assert.equal(suggest(base, video).offset, 3.275);
    assert.equal(suggest(base, video).confidence, "estimate");
    assert.equal(
      suggest({ ...base, embeddedOffset: -1.25 }, video).offset,
      -1.25,
    );
    assert.equal(
      suggest({ ...base, startUtcMs: null }, { ...video, utcMs: null }).offset,
      null,
    );
    assert.equal(
      suggest(base, { ...video, utcMs: utc + 100000 }).source,
      "Timestamps do not overlap",
    );
    assert.throws(
      () => exportLog(base, { ...settings, referenceUtcMs: null }, "fit"),
      /UTC/,
    );
    assert.doesNotThrow(() =>
      exportLog(base, { ...settings, referenceUtcMs: null }, "csv"),
    );
  });
  it("restores native saved projects without losing custom offsets or UTC precision", () => {
    const p = readProject(
      JSON.stringify({
        version: 1,
        video: "C:\\rides\\ride.mp4",
        telemetry: "C:\\rides\\ride.fit",
        offset: -2.875,
        sync_source: "Custom offset",
        reference_utc: utc / 1000,
        sets: [],
      }),
    );
    assert.equal(p.offset, -2.875);
    assert.equal(p.referenceUtcMs, utc);
    assert.equal(p.log.name, "ride.fit");
    assert.ok(matches(p.log, { name: "ride.fit", size: 10 }));
    assert.ok(!matches(p.log, { name: "other.fit", size: 10 }));
    assert.deepEqual(
      readProject(JSON.stringify({ ...p, log: { name: "ride.fit", size: 10 } }))
        .offset,
      -2.875,
    );
    assert.throws(() => readProject('{"version":1,"offset":null}'));
  });
});

describe("November 6 recording regression", () => {
  it("rejects zero camera probes and exports measurements without clock-only CSV rows", async t => {
    let input;
    try { input = await readFile(new URL("../../../testfiles-fit/11-6/original.csv", import.meta.url)).catch(()=>readFile(new URL("../../../testfiles-fit/11-6/20261106-163245.csv",import.meta.url))); }
    catch { t.skip("Local November 6 recording unavailable"); return; }
    const log = parseLog("20261106-163245.csv", input);
    assert.equal(log.samples, 2872);
    assert.ok(log.cameraProbes.length > 1);
    assert.ok(log.cameraProbes.every(p => p.mediaTime === 0));
    const alignment = suggest(log, { utcMs: 1794000772089, source: "Camera timestamp estimate", duration: 867.6834833333334, trailer: { firstFrameUs: 57875556 } });
    assert.equal(alignment.confidence, "estimate");
    assert.match(alignment.detail, /zero/);
    assert.ok(Math.abs(alignment.offset! - 3.56993740575) < 1e-8);
    const s = {...settings, offset: alignment.offset!, videoDuration: 867.6834833333334, speedUnit: "mph" as const};
    const csv = csvLines(exportLog(log, s, "csv").bytes);
    assert.ok(!csv.some(row => /gnss_clock|camera_clock/.test(row)));
    assert.equal(csv.length - 1, log.channels[0].times.filter(t => t >= s.offset).length);
    assert.ok(csv.slice(1).every(row => row.split(",").slice(1).some(value => value !== "")));
  });
});

describe("browser MP4 metadata", () => {
  it("uses MP4 creation UTC and parses duration with bounded blob reads", async () => {
    const header = Buffer.alloc(28);
    header.writeUInt32BE(28);
    header.write("mvhd", 4);
    header.writeUInt32BE(utc / 1000 + 2082844800, 12);
    header.writeUInt32BE(1000, 20);
    header.writeUInt32BE(2500, 24);
    const moov = Buffer.alloc(8);
    moov.writeUInt32BE(36);
    moov.write("moov", 4);
    const blob = new Blob([moov, header]);
    const result = await readVideoClock(blob);
    assert.equal(result.utcMs, Math.floor(utc / 1000) * 1000);
    assert.equal(result.duration, 2.5);
    assert.deepEqual(
      parseMovie(new Uint8Array([0, 0, 0, 1, 109, 111, 111, 118])),
      { utcMs: null, duration: null },
    );
    assert.equal(parseTrailer(new Uint8Array(72), 72), null);
  });
  it("reads the real camera trailer and all supplied FIT/GPX fixes without whole-second collapse", async (t) => {
    const dir = new URL("../../../testfiles-fit/11-5-2026/", import.meta.url);
    let file;
    try {
      file = await open(new URL("VID_20261105_111123_110.mp4", dir));
    } catch {
      t.skip("Local sample video unavailable");
      return;
    }
    let trailer;
    try {
      const { size } = await file.stat();
      const tail = Buffer.alloc(Math.min(size, 4 * 1024 * 1024));
      await file.read(tail, 0, tail.length, size - tail.length);
      trailer = parseTrailer(tail, size);
    } finally {
      await file.close();
    }
    assert.equal(trailer?.firstGpsUtcMs, utc);
    assert.equal(trailer?.firstFrameUs, 77974259);
    for (const [name, expected] of [
      ["20261105-101117-fit-2.fit", 3.27503555],
      ["20261105-101117.fit", 5.587],
      ["20261105-101117-gpx.gpx", 3.275],
    ] as const) {
      const log = parseLog(name, await readFile(new URL(name, dir)));
      assert.equal(log.samples, 761, name);
      const s = suggest(log, {
        utcMs: utc,
        duration: 80,
        source: "Camera timestamp estimate",
        trailer: trailer!,
      });
      assert.ok(
        s.offset != null && Math.abs(s.offset - expected) < 0.002,
        `${name}: ${s.offset}`,
      );
      const round = parseLog(
        "aligned.fit",
        exportLog(
          log,
          { ...settings, offset: s.offset!, referenceUtcMs: utc },
          "fit",
        ).bytes,
      );
      assert.equal(round.samples, 761, name);
      assert.deepEqual(
        round.channels
          .find((c) => c.id === "gps.latitude")!
          .times.map((v) => Math.round(v * 1000)),
        log.channels
          .find((c) => c.id === "gps.latitude")!
          .times.map((v) => Math.round(v * 1000)),
      );
    }
  });
});

import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { open } from "node:fs/promises";
import { readVideoClock, readVideoMotion } from "../src/alignment/video.ts";
import { alignMotion } from "../src/alignment/motion.ts";
import { resolveVideoUtc, suggest } from "../src/alignment/sync.ts";
import { parseLog } from "../src/alignment/import.ts";
import { exportLog } from "../src/alignment/export.ts";
import { channel } from "../src/alignment/model.ts";
import { Decoder, Stream } from "@garmin/fitsdk";

function box(kind: string, ...parts: Uint8Array[]): Buffer {
  const bodyLen = parts.reduce((n, p) => n + p.byteLength, 0);
  const out = Buffer.alloc(8 + bodyLen);
  out.writeUInt32BE(out.length, 0);
  out.write(kind, 4, 4, "latin1");
  let pos = 8;
  for (const p of parts) {
    out.set(p, pos);
    pos += p.byteLength;
  }
  return out;
}

function klv(
  key: string,
  typeChar: string | null,
  structSize: number,
  repeat: number,
  payload: Uint8Array,
): Buffer {
  const byteLen = structSize * repeat;
  const padded = (byteLen + 3) & ~3;
  const out = Buffer.alloc(8 + padded);
  out.write(key, 0, 4, "latin1");
  out[4] = typeChar ? typeChar.charCodeAt(0) : 0;
  out[5] = structSize;
  out.writeUInt16BE(repeat, 6);
  out.set(payload.subarray(0, byteLen), 8);
  return out;
}

function klvContainer(key: string, ...children: Uint8Array[]): Buffer {
  const body = Buffer.concat(children.map((c) => Buffer.from(c)));
  return klv(key, null, 1, body.length, body);
}

function buildGoProMp4Fixture(options: {
  localCreationSec: number;
  durationMs: number;
  gpsFixes?: Array<{ gpsu: string; fix: number }>;
  imuSeconds?: Array<{
    ax: number;
    ay: number;
    az: number;
    gx: (tInSec: number) => number;
    gy: (tInSec: number) => number;
    gz: (tInSec: number) => number;
  }>;
}): Buffer {
  const ftyp = box("ftyp", Buffer.from("mp42\0\0\0\0mp42isom", "latin1"));
  const count = Math.max(
    1,
    options.imuSeconds?.length ?? options.gpsFixes?.length ?? 1,
  );
  const payloads: Buffer[] = [];
  for (let s = 0; s < count; s++) {
    const strms: Buffer[] = [];
    const imu = options.imuSeconds?.[s] ?? {
      ax: 0,
      ay: 0,
      az: 9.81,
      gx: () => 0,
      gy: () => 0,
      gz: () => 0,
    };
    const rate = 50;
    const acclRaw = Buffer.alloc(rate * 6);
    const gyroRaw = Buffer.alloc(rate * 6);
    const aScale = 418;
    const gScale = 939;
    // Encode HERO7 "YxZ" orientation: c0 = +Y, c1 = -X, c2 = +Z.
    for (let i = 0; i < rate; i++) {
      const frac = (i + 0.5) / rate;
      acclRaw.writeInt16BE(Math.round(imu.ay * aScale), i * 6);
      acclRaw.writeInt16BE(Math.round(-imu.ax * aScale), i * 6 + 2);
      acclRaw.writeInt16BE(Math.round(imu.az * aScale), i * 6 + 4);
      gyroRaw.writeInt16BE(Math.round(imu.gy(frac) * gScale), i * 6);
      gyroRaw.writeInt16BE(Math.round(-imu.gx(frac) * gScale), i * 6 + 2);
      gyroRaw.writeInt16BE(Math.round(imu.gz(frac) * gScale), i * 6 + 4);
    }
    const scalA = Buffer.alloc(2);
    scalA.writeInt16BE(aScale, 0);
    const scalG = Buffer.alloc(2);
    scalG.writeInt16BE(gScale, 0);
    const orin = Buffer.from("YxZ", "latin1");
    strms.push(
      klvContainer(
        "STRM",
        klv("SCAL", "s", 2, 1, scalA),
        klv("ORIN", "c", 1, 3, orin),
        klv("ACCL", "s", 6, rate, acclRaw),
      ),
      klvContainer(
        "STRM",
        klv("SCAL", "s", 2, 1, scalG),
        klv("ORIN", "c", 1, 3, orin),
        klv("GYRO", "s", 6, rate, gyroRaw),
      ),
    );
    const gps = options.gpsFixes?.[s];
    if (gps) {
      const gpsf = Buffer.alloc(4);
      gpsf.writeUInt32BE(gps.fix, 0);
      const gpsu = Buffer.from(gps.gpsu, "latin1");
      const gps5 = Buffer.alloc(20);
      strms.push(
        klvContainer(
          "STRM",
          klv("GPSF", "L", 4, 1, gpsf),
          klv("GPSU", "U", 1, gpsu.length, gpsu),
          klv("GPS5", "l", 20, 1, gps5),
        ),
      );
    }
    payloads.push(klvContainer("DEVC", ...strms));
  }

  const mdatStart = ftyp.length + 8;
  const offsets: number[] = [];
  let cursor = mdatStart;
  for (const p of payloads) {
    offsets.push(cursor);
    cursor += p.length;
  }
  const mdat = box("mdat", ...payloads);

  const mvhdBody = Buffer.alloc(100);
  mvhdBody.writeUInt32BE(options.localCreationSec + 2082844800, 4);
  mvhdBody.writeUInt32BE(1000, 12);
  mvhdBody.writeUInt32BE(options.durationMs, 16);
  const mvhd = box("mvhd", mvhdBody);

  const udta = box("udta", box("GPMF", Buffer.alloc(16)));

  const mdhdBody = Buffer.alloc(24);
  mdhdBody.writeUInt32BE(1000, 12);
  mdhdBody.writeUInt32BE(count * 1000, 16);

  const hdlrBody = Buffer.alloc(26);
  hdlrBody.write("mhlrmeta", 4, 8, "latin1");
  hdlrBody.write("\x0bGoPro MET  ", 14, 12, "latin1");

  const stsdBody = Buffer.alloc(24);
  stsdBody.writeUInt32BE(1, 4);
  stsdBody.writeUInt32BE(16, 8);
  stsdBody.write("gpmd", 12, 4, "latin1");

  const sttsBody = Buffer.alloc(16);
  sttsBody.writeUInt32BE(1, 4);
  sttsBody.writeUInt32BE(count, 8);
  sttsBody.writeUInt32BE(1000, 12);

  const stscBody = Buffer.alloc(20);
  stscBody.writeUInt32BE(1, 4);
  stscBody.writeUInt32BE(1, 8);
  stscBody.writeUInt32BE(1, 12);
  stscBody.writeUInt32BE(1, 16);

  const stszBody = Buffer.alloc(12 + payloads.length * 4);
  stszBody.writeUInt32BE(0, 4);
  stszBody.writeUInt32BE(payloads.length, 8);
  payloads.forEach((p, i) => stszBody.writeUInt32BE(p.length, 12 + i * 4));

  const stcoBody = Buffer.alloc(8 + offsets.length * 4);
  stcoBody.writeUInt32BE(offsets.length, 4);
  offsets.forEach((off, i) => stcoBody.writeUInt32BE(off, 8 + i * 4));

  const trak = box(
    "trak",
    box(
      "mdia",
      box("mdhd", mdhdBody),
      box("hdlr", hdlrBody),
      box(
        "minf",
        box(
          "stbl",
          box("stsd", stsdBody),
          box("stts", sttsBody),
          box("stsc", stscBody),
          box("stsz", stszBody),
          box("stco", stcoBody),
        ),
      ),
    ),
  );
  const moov = box("moov", mvhd, udta, trak);
  return Buffer.concat([ftyp, mdat, moov]);
}

describe("GoPro HERO7 MP4 and GPMF alignment", () => {
  it("uses GPMF GPSU true UTC when GoPro has a satellite lock instead of local mvhd", async () => {
    // True UTC: 2026-11-23T22:12:00.250Z; camera local mvhd: 17:12:00 (-5h EST).
    const trueFrameZeroUtc = Date.parse("2026-11-23T22:12:00.250Z");
    const localMvhdSec = Math.floor(
      Date.parse("2026-11-23T17:12:00Z") / 1000,
    );
    const mp4 = buildGoProMp4Fixture({
      localCreationSec: localMvhdSec,
      durationMs: 2000,
      gpsFixes: [
        { gpsu: "261123221200.250", fix: 3 },
        { gpsu: "261123221201.260", fix: 3 },
      ],
    });
    const clock = await readVideoClock(new Blob([mp4]));
    assert.equal(clock.utcMs, trueFrameZeroUtc);
    assert.equal(clock.source, "GoPro GPMF GPS UTC estimate");
    assert.equal(clock.duration, 2);
  });

  it("resolves indoor GoPro local mvhd via Citius setLocalTime timezone instead of failing overlap", async () => {
    const localMvhdSec = Math.floor(
      Date.parse("2026-11-23T17:12:01Z") / 1000,
    );
    const mp4 = buildGoProMp4Fixture({
      localCreationSec: localMvhdSec,
      durationMs: 5000,
      gpsFixes: [{ gpsu: "261123000000.000", fix: 0 }],
    });
    const clock = await readVideoClock(new Blob([mp4]));
    assert.equal(clock.utcMs, null);
    assert.equal(clock.goproLocalMs, localMvhdSec * 1000);

    const sessionCsv = [
      "elapsed_ns,phone_utc_ms,iso_utc,source,gps_utc,latitude,longitude,altitude_m,speed_kmh,heading_deg,satellites,hdop,obd_pid,obd_channel,obd_value,obd_unit,obd_latency_ms,camera_action,camera_outcome,detail,accel_lateral_mps2,accel_lateral_g,accel_longitudinal_mps2,accel_longitudinal_g,camera_media_time,probe_rtt_ms,gnss_utc_ms,clock_uncertainty_ms,lap",
      "1000000000,1795471920000,2026-11-23T22:12:00.000Z,gps,221200.000,42.3601,-71.0589,10,36.0,90.0,10,0.8,,,,,,,,,,,,,,,,,",
      "1200000000,1795471920200,2026-11-23T22:12:00.200Z,camera,,,,,,,,,,,,,,setLocalTime,ok,phase=before_recording; phone_utc_ms=1795471920100; utc_seconds=1795471920; time_zone_seconds=-18000; api_resolution_ms=1000; frame_sync_verified=false; camera_clock_domain=local_no_tz,,,,,,,,,",
      "1800000000,1795471920800,2026-11-23T22:12:00.800Z,camera,,,,,,,,,,,,,,startCapture,ok,HERO7 Wi-Fi; shutterSent=true; stateConfirmed=true,,,,,,,,,",
      "4000000000,1795471923000,2026-11-23T22:12:03.000Z,gps,221203.000,42.3601,-71.0582,10,36.0,90.0,10,0.8,,,,,,,,,,,,,,,,,",
      "7000000000,1795471926000,2026-11-23T22:12:06.000Z,gps,221206.000,42.3601,-71.0575,10,36.0,90.0,10,0.8,,,,,,,,,,,,,,,,,",
    ].join("\n");

    const log = parseLog("session.csv", new TextEncoder().encode(sessionCsv));
    assert.equal(log.cameraTimeZoneSeconds, -18000);
    const alignment = suggest(log, clock);
    assert.equal(alignment.source, "Camera start-event estimate");
    assert.ok(Math.abs(alignment.offset! - 0.8) < 1e-6);

    const resolvedUtc = resolveVideoUtc(log, clock, alignment.offset);
    assert.equal(resolvedUtc.utcMs, Date.parse("2026-11-23T22:12:01Z"));
    const fit = exportLog(
      log,
      {
        offset: alignment.offset!,
        referenceUtcMs: resolvedUtc.utcMs,
        source: alignment.source,
        videoName: "GH010724.MP4",
        videoDuration: clock.duration,
      },
      "fit",
    );
    const decoded = new Decoder(Stream.fromByteArray(fit.bytes)).read();
    assert.deepEqual(decoded.errors, []);
  });

  it("matches 200 Hz GoPro GPMF gyroscope turns to GPS heading changes automatically", async () => {
    const durationSec = 180;
    const trueOffset = 6.75; // telemetry time = video time + 6.75 s
    const pulses: Array<[number, number, number]> = [
      [25, 14, 1.8],
      [42, -25, 3],
      [68, 17, 2],
      [91, -12, 1],
      [116, 35, 2.8],
      [142, -22, 1.8],
      [173, 27, 4],
    ];
    const yawRateDegPerSec = (telTime: number) =>
      pulses.reduce(
        (v, [center, strength, width]) =>
          v + strength * Math.exp(-(((telTime - center) / width) ** 2) / 2),
        0,
      );
    const pitchDeg = 18 * (Math.PI / 180);
    const sinP = Math.sin(pitchDeg),
      cosP = Math.cos(pitchDeg);

    const imuSeconds = Array.from({ length: durationSec }, (_, sec) => ({
      ax: 9.81 * sinP,
      ay: 0,
      az: 9.81 * cosP,
      gx: (frac: number) => {
        const wRad =
          (yawRateDegPerSec(sec + frac + trueOffset) * Math.PI) / 180;
        return wRad * sinP;
      },
      gy: () => 0,
      gz: (frac: number) => {
        const wRad =
          (yawRateDegPerSec(sec + frac + trueOffset) * Math.PI) / 180;
        return wRad * cosP;
      },
    }));

    const mp4 = buildGoProMp4Fixture({
      localCreationSec: Math.floor(Date.parse("2026-11-23T17:12:00Z") / 1000),
      durationMs: durationSec * 1000,
      imuSeconds,
    });
    const blob = new Blob([mp4]);
    const clock = await readVideoClock(blob);
    assert.ok(clock.trailer?.goproSamples?.length === durationSec);
    const motion = await readVideoMotion(blob, clock.trailer!);
    assert.equal(motion.length, durationSec * 5);

    const headingPts: Array<[number, number]> = [];
    const speedPts: Array<[number, number]> = [];
    let heading = 0;
    for (let i = 0; i <= 2000; i++) {
      const t = i / 10;
      heading += yawRateDegPerSec(t - 0.05) / 10;
      headingPts.push([t, ((heading % 360) + 360) % 360]);
      speedPts.push([t, 12]);
    }
    const log = {
      name: "track.csv",
      format: "Citius CSV",
      startUtcMs: Date.parse("2026-11-23T22:11:53.250Z"),
      duration: 200,
      channels: [
        channel("gps.heading", "deg", headingPts),
        channel("gps.speed", "m/s", speedPts),
      ],
      samples: headingPts.length,
      warnings: [],
      precision: "10 Hz GNSS",
      embeddedOffset: null,
      cameraProbes: [],
      originElapsedNs: 0,
      events: [],
    };
    const matched = alignMotion(log, motion);
    assert.ok(matched, "GoPro GPMF IMU turns must align with GPS heading");
    assert.ok(
      Math.abs(matched.offset - trueOffset) <= 0.1,
      `Expected ~${trueOffset}, got ${matched.offset}`,
    );
    assert.ok(matched.correlation > 0.95);
    assert.equal(matched.windows.length, 3);
    const suggestion = suggest(log, { ...clock, motion: matched });
    assert.equal(suggestion.source, "Automatic motion alignment");
    assert.equal(suggestion.confidence, "matched");
  });

  it("reads the pulled HERO7 Black sample MP4 with bounded metadata slices when present", async (t) => {
    const sampleUrl = new URL(
      "../output/hero7-sample/camera-test-20261123-172105/GH010724.MP4",
      import.meta.url,
    );
    let file;
    try {
      file = await open(sampleUrl);
    } catch {
      t.skip("Local HERO7 sample MP4 not present");
      return;
    }
    try {
      const { size } = await file.stat();
      let bytesRead = 0;
      const blob = {
        size,
        slice(start = 0, end = size) {
          return {
            async arrayBuffer() {
              const len = end - start;
              bytesRead += len;
              const buf = Buffer.alloc(len);
              await file.read(buf, 0, len, start);
              return buf.buffer.slice(buf.byteOffset, buf.byteOffset + buf.byteLength);
            },
          };
        },
      } as Blob;
      const clock = await readVideoClock(blob);
      assert.equal(clock.trailer?.goproSamples?.length, 4);
      assert.ok(clock.duration != null && Math.abs(clock.duration - 4.650666) < 0.01);
      const motion = await readVideoMotion(blob, clock.trailer!);
      assert.equal(motion.length, 21); // 4.004 s across 200 ms bins (0..20)
      const gNorm = Math.hypot(motion[0].ax, motion[0].ay, motion[0].az);
      assert.ok(gNorm > 9.0 && gNorm < 10.6, `Unexpected gravity norm ${gNorm}`);
      // Only tail probe + moov + 19 KB gpmd read — never the 17.8 MB video stream.
      assert.ok(bytesRead < 5 * 1024 * 1024, `Read ${bytesRead} bytes`);
    } finally {
      await file.close();
    }
  });
});

import assert from "node:assert/strict";
import { it } from "node:test";
import { open, readFile } from "node:fs/promises";
import { readVideoMotion, readVideoClock } from "../src/alignment/video.ts";
import { parseLog } from "../src/alignment/import.ts";
import { alignMotion } from "../src/alignment/motion.ts";
import { suggest } from "../src/alignment/sync.ts";
import { exportLog } from "../src/alignment/export.ts";
import { Decoder, Stream } from "@garmin/fitsdk";

function fixture(raw: boolean) {
  const width = raw ? 20 : 56, payload = width * 2;
  const b = Buffer.alloc(payload + 10 + 6 + 72);
  for (let i = 0; i < 2; i++) {
    b.writeBigUInt64LE(BigInt(2e6 + i * 1e5), i * width);
    for (let j = 0; j < 6; j++) {
      if (raw) b.writeUInt16LE(32768 + j + 1, i * width + 8 + j * 2);
      else b.writeDoubleLE(j + 1, i * width + 8 + j * 8);
    }
  }
  b[payload] = 3;
  b.writeUInt32LE(payload, payload + 2);
  b.writeUInt32LE(10, b.length - 76);
  b.writeUInt32LE(b.length, b.length - 40);
  b.writeUInt32LE(3, b.length - 36);
  b.write("8db42d694ccc418790edff439fe026bf", b.length - 32);
  return b;
}
it("reads raw and double IMU axes from validated trailer slots and bins without zero-fill", async () => {
  for (const rawGyro of [true, false]) {
    const b = fixture(rawGyro), motion = await readVideoMotion(new Blob([b]), {firstFrameUs: 1e6, rawGyro});
    assert.equal(motion.length, 1);
    assert.ok(Math.abs(motion[0].t - 1.05) < 1e-9);
    assert.equal(motion[0].ax, 1);
    assert.equal(motion[0].gz, 6);
    b.writeUInt32LE(b.length * 2, (rawGyro ? 40 : 112) + 6);
    assert.deepEqual(await readVideoMotion(new Blob([b]), {firstFrameUs: 1e6, rawGyro}), []);
  }
  assert.deepEqual(await readVideoMotion(new Blob([new Uint8Array(20)]), {firstFrameUs:0, rawGyro:true}), []);
});

it("automatically aligns the November 6 turns using bounded video metadata reads", async t => {
  const root = new URL("../../../testfiles-fit/11-6/", import.meta.url);
  let file;
  try { file = await open(new URL("VID_20261106_173252_111.mp4", root)); }
  catch { t.skip("Local November 6 recording unavailable"); return; }
  try {
    const {size} = await file.stat();
    let total = 0, largest = 0;
    const blob = {size, slice(start = 0, end = size) { return {async arrayBuffer() {
      const length = end-start;
      assert.ok(length <= 32 * 1024 * 1024, "Every video read is bounded metadata");
      total += length; largest = Math.max(largest,length);
      const bytes = Buffer.alloc(length); await file.read(bytes,0,length,start);
      return bytes.buffer.slice(bytes.byteOffset,bytes.byteOffset+bytes.length);
    }}; }} as Blob;
    const clock = await readVideoClock(blob);
    assert.equal(clock.trailer?.rawGyro, true);
    const motion = await readVideoMotion(blob, clock.trailer!);
    assert.equal(motion.length,4343);
    assert.ok(total < 64 * 1024 * 1024);
    const log = parseLog("original.csv", await readFile(new URL("original.csv", root)).catch(()=>readFile(new URL("20261106-163245.csv",root))));
    const matched = alignMotion(log,motion);
    assert.ok(matched, "Real camera turns must match recorded GPS turns automatically");
    assert.ok(Math.abs(matched.offset-5.75) < .2, `Offset ${matched.offset}`);
    assert.ok(matched.correlation > .75);
    assert.ok(matched.windows.length >= 2);
    const alignment = suggest(log,{...clock,motion:matched});
    assert.equal(alignment.source,"Automatic motion alignment");
    assert.equal(alignment.confidence,"matched");
    const s = {offset:matched.offset,referenceUtcMs:clock.utcMs,source:alignment.source,videoName:"VID_20261106_173252_111.mp4",videoDuration:clock.duration,speedUnit:"mph" as const,alignmentEvidence:matched};
    const fit = exportLog(log,s,"fit"), decoded = new Decoder(Stream.fromByteArray(fit.bytes)).read();
    assert.deepEqual(decoded.errors,[]);
    assert.ok(decoded.messages.accelerometerDataMesgs!.length > 2800);
    assert.equal(fit.report.alignmentEvidence!.offset, matched.offset);
    assert.equal(decoded.messages.userProfileMesgs![0].speedSetting,"statute");
    const gpx=exportLog(log,s,"gpx"), xml=new TextDecoder().decode(gpx.bytes);
    const originalGPS=log.channels.find(c=>c.id==="gps.latitude")!;
    const indices=originalGPS.times.flatMap((time,i)=>time>=s.offset && time<=s.offset+s.videoDuration! ? [i] : []);
    assert.equal((xml.match(/<trkseg>/g)??[]).length,1,"Sparse intervals must not restart Studio's track");
    assert.equal((xml.match(/<trkpt /g)??[]).length,indices.length);
    const parsedGPX=parseLog("studio.gpx",gpx.bytes), outputGPS=parsedGPX.channels.find(c=>c.id==="gps.latitude")!;
    assert.deepEqual(outputGPS.values,indices.map(i=>originalGPS.values[i]));
    assert.deepEqual(outputGPS.times.map(time=>Math.round(parsedGPX.startUtcMs!+time*1000)),indices.map(i=>Math.round(s.referenceUtcMs!+(originalGPS.times[i]-s.offset)*1000)));
    assert.ok(gpx.report.gpsContinuity.gapCount>200);
    console.log(JSON.stringify({offset:matched.offset,correlation:matched.correlation,uncertaintyMs:matched.uncertaintyMs,windows:matched.windows,metadataBytes:total,largestRead:largest}));
  } finally { await file.close(); }
});

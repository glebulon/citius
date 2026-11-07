import assert from "node:assert/strict";
import {readFile} from "node:fs/promises";
import {it} from "node:test";
import {parseCsv, parseCsvObjects} from "../src/core/csv.ts";
import {channel, type Log} from "../src/alignment/model.ts";
import {exportLog} from "../src/alignment/export.ts";

const settings = {offset: 2, referenceUtcMs: null, source: "test", videoName: "test.mp4"};
const decode = (bytes: Uint8Array) => parseCsvObjects(new TextDecoder().decode(bytes).split(/\r?\n/).filter(line=>!line.startsWith("#")).join("\n"));
const log = (channels: Log["channels"]): Log => ({name:"test",format:"test",channels,startUtcMs:null,duration:10,samples:2,warnings:[],precision:"test",embeddedOffset:null,cameraProbes:[],originElapsedNs:NaN,events:[]});

it("maps the working RaceChrono sample's speed, bearing, acceleration and RPM into native RaceRender fields", async (t) => {
  let example;
  try { example = await readFile(new URL("../../../testfiles-fit/old-runs/session_20240915_143043_porsche_lap3_v3.csv",import.meta.url),"utf8"); }
  catch { t.skip("Local RaceChrono sample unavailable"); return; }
  const lines = example.split(/\r?\n/), start = lines.findIndex(line=>line.startsWith("timestamp,"));
  assert.ok(start>0);
  assert.ok(lines.includes("Format,3"));
  // Three RaceChrono table headers: column IDs, units, then devices/sources.
  const parsed = parseCsv([lines[start],...lines.slice(start+3)].join("\n"));
  assert.equal(parsed.raggedRows,0);
  // The example has several speed columns. Select the first (GPS), not the OBD duplicate.
  const value = (row: string[], key: string) => Number(row[parsed.header.indexOf(key)]);
  const indices = [...new Set([0,1,2,
    parsed.rows.findIndex(row=>value(row,"speed")>5),
    parsed.rows.findIndex(row=>Math.abs(value(row,"lateral_acc"))>.1),
    parsed.rows.findIndex(row=>Math.abs(value(row,"longitudinal_acc"))>.1),
  ])].filter(i=>i>=0).sort((a,b)=>a-b);
  const source = indices.map(i=>Object.fromEntries([...new Set(parsed.header)].map(key=>[key,parsed.rows[i][parsed.header.indexOf(key)]])));
  assert.ok(source.some(r=>Number(r.speed)>5));
  assert.ok(source.some(r=>Math.abs(Number(r.lateral_acc))>.1));
  const channels = [
    ["gps.latitude","deg","latitude",1], ["gps.longitude","deg","longitude",1],
    ["gps.heading","deg","bearing",1], ["gps.speed","m/s","speed",1],
    ["accel.longitudinal","m/s2","longitudinal_acc",9.80665],
    ["accel.lateral","m/s2","lateral_acc",9.80665], ["obd.rpm","rpm","rpm",1],
  ] as const;
  const input = log(channels.map(([id,unit,key,factor])=>channel(id,unit,source.map(r=>[Number(r.elapsed_time),Number(r[key])*factor]))));
  const result=exportLog(input,{...settings,offset:Number(source[0].elapsed_time)},"csv"), csv=decode(result.bytes);
  assert.equal(csv.raggedRows,0);
  assert.deepEqual(csv.header,["Time","GPS_Update","OBD_Update","Latitude","Longitude","Heading","MPH","X","Acceleration / braking (g)","Y","Cornering acceleration (g)","RPM *OBD"]);
  assert.equal(csv.records.length,source.length);
  for(let i=0;i<source.length;i++) {
    const row=csv.records[i], original=source[i];
    assert.ok(Math.abs(Number(row.Time)-(Number(original.elapsed_time)-Number(source[0].elapsed_time)))<1e-8);
    assert.equal(Number(row.Heading),Number(original.bearing));
    assert.equal(Number(row.MPH),Number(original.speed)/.44704);
    assert.ok(Math.abs(Number(row.X)-Number(original.longitudinal_acc))<1e-12);
    assert.ok(Math.abs(Number(row.Y)-Number(original.lateral_acc))<1e-12);
    assert.equal(row["Acceleration / braking (g)"],row.X);
    assert.equal(row["Cornering acceleration (g)"],row.Y);
    assert.equal(Number(row["RPM *OBD"]),Number(original.rpm));
  }
  assert.equal(result.report.csvLayout,"RaceRender");
});

it("keeps duplicate samples and genuine zero without holding GPS or acceleration on asynchronous OBD rows", () => {
  const input=log([
    channel("gps.latitude","deg",[[2,42],[2,43]]),
    channel("gps.speed","m/s",[[2,4.4704],[2,0]]),
    channel("accel.longitudinal","m/s2",[[2,-9.80665],[2,0]]),
    channel("accel.lateral","m/s2",[[2,4.903325]]),
    channel("obd.rpm","rpm",[[2.123456789,2500]]),
  ]);
  const csv=decode(exportLog(input,settings,"csv").bytes);
  assert.equal(csv.records.length,3);
  assert.deepEqual(csv.records.map(r=>r.Time),["0.000000000","0.000000000","0.123456789"]);
  assert.deepEqual(csv.records.map(r=>r.MPH),["10","0",""]);
  assert.deepEqual(csv.records.map(r=>r.X),["-1","0",""]);
  assert.deepEqual(csv.records.map(r=>r.Y),["0.5","",""]);
  assert.deepEqual(csv.records.map(r=>r["Acceleration / braking (g)"]),["-1","0",""]);
  assert.deepEqual(csv.records.map(r=>r["Cornering acceleration (g)"]),["0.5","",""]);
  assert.deepEqual(csv.records.map(r=>r.GPS_Update),["1","1","0"]);
  assert.deepEqual(csv.records.map(r=>r.OBD_Update),["0","0","1"]);
  assert.equal(csv.records[2].Latitude,"");
  assert.equal(csv.records[2]["RPM *OBD"],"2500");
  const metric=decode(exportLog(input,{...settings,speedUnit:"m/s"},"csv").bytes);
  assert.equal(metric.records[0]["Speed (m/s)"],"4.4704");
});

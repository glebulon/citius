import assert from "node:assert/strict";
import {it} from "node:test";
import {channel,type Log} from "../src/alignment/model.ts";
import {exportLog} from "../src/alignment/export.ts";
import {parseLog} from "../src/alignment/import.ts";

it("keeps sparse GPS fixes in one track without inserting positions, while reporting missing intervals",()=>{
  const times=[0,.2,1,1.2], referenceUtcMs=Date.parse("2026-11-06T21:32:52Z");
  const log:Log={name:"sparse",format:"CSV",channels:[channel("gps.latitude","deg",times.map(t=>[t,42+t/1000])),channel("gps.longitude","deg",times.map(t=>[t,-71]))],startUtcMs:referenceUtcMs,duration:1.2,samples:4,warnings:[],precision:"test",embeddedOffset:null,cameraProbes:[],originElapsedNs:NaN,events:[]};
  const s={offset:0,referenceUtcMs,source:"test",videoName:"test.mp4"};
  const result=exportLog(log,s,"gpx"),xml=new TextDecoder().decode(result.bytes);
  assert.equal((xml.match(/<trkseg>/g)??[]).length,1);
  assert.equal((xml.match(/<trkpt /g)??[]).length,4);
  assert.match(xml,/<citius:gap from="2026-11-06T21:32:52.200Z" to="2026-11-06T21:32:53.000Z"/);
  assert.equal(result.report.gpsContinuity.gapCount,1);
  assert.equal(result.report.gpsContinuity.largestGapSeconds,.8);
  assert.deepEqual(parseLog("roundtrip.gpx",result.bytes).channels[0].times,times);
  log.channels.forEach(c=>c.breaks=[1]);
  const explicit=exportLog(log,s,"gpx"),native=new TextDecoder().decode(explicit.bytes);
  assert.equal((native.match(/<trkseg>/g)??[]).length,2);
  assert.equal(explicit.report.gpsContinuity.explicitTrackBreaks,1);
  assert.deepEqual(parseLog("roundtrip.gpx",explicit.bytes).channels[0].breaks,[1]);
});

it("applies the measured RaceRender data delay with the same sign in CSV, GPX and FIT",async()=>{
  const {Decoder,Stream}=await import('@garmin/fitsdk');
  const input:Log={name:"test",format:"test",channels:[channel("gps.latitude","deg",[[6.4,42]]),channel("gps.longitude","deg",[[6.4,-71]])],startUtcMs:null,duration:10,samples:1,warnings:[],precision:"test",embeddedOffset:null,cameraProbes:[],originElapsedNs:NaN,events:[]};
  const baseline={offset:5.75,referenceUtcMs:Date.parse("2026-11-06T21:32:52.089Z"),source:"Automatic",videoName:"test.mp4"};
  const corrected={...baseline,offset:5.75-.337,source:"Custom offset (RaceRender event verified)",editorCorrection:{application:"RaceRender",delaySeconds:.337,syncInputSeconds:63.634,referenceSeconds:63.971}};
  const before=parseLog('before.gpx',exportLog(input,baseline,'gpx').bytes),after=exportLog(input,corrected,'gpx');
  assert.equal(parseLog('after.gpx',after.bytes).startUtcMs!-before.startUtcMs!,337);
  assert.equal(after.report.appliedOffsetSeconds,5.413);
  assert.equal(after.report.editorCorrection?.delaySeconds,.337);
  const csv=new TextDecoder().decode(exportLog(input,corrected,'csv').bytes).split(/\r?\n/).filter(line=>!line.startsWith('#'));
  assert.ok(csv[1].startsWith('0.987000000,'));
  const decoded=new Decoder(Stream.fromByteArray(exportLog(input,corrected,'fit').bytes)).read();
  assert.deepEqual(decoded.errors,[]);
  assert.equal(decoded.messages.gpsMetadataMesgs![0].timestampMs,76);
});

import assert from 'node:assert/strict';
import { it } from 'node:test';
import { Decoder, Stream } from '@garmin/fitsdk';
import { XMLParser } from 'fast-xml-parser';
import { parseLog } from '../src/alignment/import.ts';
import { exportLog } from '../src/alignment/export.ts';
import { parseCsv, parseCsvObjects, csvRow } from '../src/core/csv.ts';
import { buildExport, type ExportContext } from '../src/data/exports.ts';
import { buildFitExport } from '../src/data/fit.ts';
import { sessionRowTimes } from '../src/data/session.ts';
import { CITIUS_HEADER } from './helpers.ts';

const utc=Date.UTC(2026,10,13,21,32,0);
const header=CITIUS_HEADER.split(',');
const row=(t:number, values:Record<string,unknown>) => csvRow(header.map(key=>({
  elapsed_ns:t*1e9,phone_utc_ms:utc+t*1000,iso_utc:new Date(utc+t*1000).toISOString(),...values,
} as Record<string,unknown>)[key]));
const fixture=[CITIUS_HEADER,
  ...[0,5,10,15,20].map((t,i)=>row(t,{source:'gps',latitude:42+i*.001,longitude:-71,speed_kmh:36,
    accel_lateral_mps2:i%2 ? -9.80665:9.80665,accel_longitudinal_mps2:i%2 ? 4.903325:-4.903325})),
  row(2.25,{source:'lap',detail:JSON.stringify({event:'start',lap:1})}),
  row(12.75,{source:'lap',detail:JSON.stringify({event:'finish',lap:1})}),
  row(17.125,{source:'lap',detail:JSON.stringify({event:'start',lap:2})}),
].join('\n');
const input=parseLog('run.csv',new TextEncoder().encode(fixture));
const settings={offset:1,referenceUtcMs:utc+1000,source:'test',videoName:'test.mp4'};
const readCsv=(text:string)=>parseCsvObjects(text.split(/\r?\n/).filter(line=>!line.startsWith('#')).join('\n'));

it('exports exact Start and Finish boundaries, an advancing timer and a completed duration in RaceRender CSV',()=>{
  assert.deepEqual(input.laps,[{index:1,start:2.25,end:12.75},{index:2,start:17.125,end:null}]);
  const text=new TextDecoder().decode(exportLog(input,settings,'csv').bytes);
  assert.match(text,/# Lap 1: 00:00:10.500/);
  const csv=readCsv(text);
  assert.equal(csv.records.find(r=>r.Time==='1.250000000')!.Lap,'1');
  assert.equal(csv.records.find(r=>r.Time==='1.250000000')!['Lap Time'],'0.000000');
  assert.equal(csv.records.find(r=>r.Time==='4.000000000')!['Lap Time'],'2.750000');
  assert.equal(csv.records.find(r=>r.Time==='11.750000000')!['Lap Time'],'10.500000');
  assert.equal(csv.records.find(r=>r.Time==='16.125000000')!['Lap Time'],'0.000000');
  assert.equal(csv.records.find(r=>r.Time==='1.250000000')!.Latitude,'');
  assert.equal(csv.records.find(r=>r.Time==='4.000000000')!.Y,'-1');
  assert.equal(csv.records.find(r=>r.Time==='4.000000000')!.X,'0.5');
});

for(const format of ['fit','gpx'] as const) it(`preserves timed laps and both acceleration signs through ${format} round-trip`,()=>{
  const exported=exportLog(input,settings,format);
  const imported=parseLog(`roundtrip.${format}`,exported.bytes);
  assert.ok(imported.laps?.length);
  const lap=imported.laps![0];
  assert.ok(Math.abs(lap.start*1000+imported.startUtcMs!-(utc+2250))<.001);
  assert.ok(Math.abs((lap.end!-lap.start)-10.5)<1e-6);
  for(const id of ['accel.lateral','accel.longitudinal']) {
    assert.ok(imported.channels.find(c=>c.id===id)!.values.some(v=>v>0));
    assert.ok(imported.channels.find(c=>c.id===id)!.values.some(v=>v<0));
  }
  if(format==='fit') {
    const decoded=new Decoder(Stream.fromByteArray(exported.bytes)).read();
    assert.deepEqual(decoded.errors,[]);
    assert.equal(decoded.messages.lapMesgs!.length,1); // incomplete run is not a completed lap
    assert.equal(decoded.messages.lapMesgs![0].totalElapsedTime,10.5);
    assert.ok(decoded.messages.accelerometerDataMesgs!.some(row=>row.calibratedAccelY?.[0]===-1));
  }
});

it('preserves timing in every CLI output format',()=>{
  const table=parseCsv(fixture), records=parseCsvObjects(fixture).records, timing=sessionRowTimes(fixture);
  const ctx:ExportContext={header:table.header,rows:table.rows,records,times:timing.times,clockMap:timing.clockMap,
    offsetSeconds:1,syncMethod:'test',cameraUtcMs:utc+1000,frame0UtcMs:utc+1000,videoName:'test.mp4'};
  for(const format of ['table','synced'] as const) assert.ok(buildExport(format,ctx).content.includes('lap'));
  const csv=buildExport('racerender',ctx).content;
  assert.match(csv,/# Lap 1: 00:00:10.500/);
  assert.equal(readCsv(csv).records.find(row=>row.Time==='4.000')!['Lap Time'],'2.750000');
  for(const format of ['gpx','gpx-utc'] as const) {
    const xml=new XMLParser({ignoreAttributes:false,removeNSPrefix:true}).parse(buildExport(format,ctx).content);
    assert.equal(xml.gpx.extensions.laps.lap[0]['@_start_ms'],String(utc+2250));
  }
  const decoded=new Decoder(Stream.fromByteArray(buildFitExport(ctx).content)).read();
  assert.deepEqual(decoded.errors,[]);
  assert.equal(decoded.messages.lapMesgs![0].totalElapsedTime,10.5);
});

it('does not invent a timing start from staging lap labels',()=>{
  const log=parseLog('old.csv',new TextEncoder().encode([CITIUS_HEADER,
    row(0,{source:'gps',latitude:42,longitude:-71}),row(1,{source:'gps',latitude:42.001,longitude:-71}),
  ].join('\n')));
  assert.deepEqual(log.laps,[]);
  const fit=new Decoder(Stream.fromByteArray(exportLog(log,settings,'fit').bytes)).read();
  assert.equal(fit.messages.lapMesgs?.length ?? 0,0);
});

it('times a manually picked run start/finish from Lap 1, overriding source laps',()=>{
  const manual={...settings,manualLaps:[{index:1,start:5,end:15}]};
  const text=new TextDecoder().decode(exportLog(input,manual,'csv').bytes);
  assert.match(text,/# Lap 0: 00:00:05.000/);
  assert.match(text,/# Lap 1: 00:00:10.000/);
  const csv=readCsv(text);
  assert.equal(csv.records.find(r=>r.Time==='4.000000000')!.Lap,'1');
  assert.equal(csv.records.find(r=>r.Time==='4.000000000')!['Lap Time'],'0.000000');
  assert.equal(csv.records.find(r=>r.Time==='9.000000000')!['Lap Time'],'5.000000');
  assert.equal(csv.records.find(r=>r.Time==='-1.000000000')!.Lap,'0');
  assert.equal(csv.records.find(r=>r.Time==='-1.000000000')!['Lap Time'],'');
  const fit=new Decoder(Stream.fromByteArray(exportLog(input,manual,'fit').bytes)).read();
  assert.deepEqual(fit.errors,[]);
  assert.equal(fit.messages.lapMesgs!.length,1);
  assert.equal(fit.messages.lapMesgs![0].totalElapsedTime,10);
  const gpx=parseLog('manual.gpx',exportLog(input,manual,'gpx').bytes);
  assert.equal(gpx.laps!.length,1);
  assert.ok(Math.abs(gpx.laps![0].start-5)<1e-6);
});
it('runs an open-ended manual lap to the end of the recording',()=>{
  const manual={...settings,manualLaps:[{index:1,start:5,end:null}]};
  const text=new TextDecoder().decode(exportLog(input,manual,'csv').bytes);
  const csv=readCsv(text);
  assert.equal(csv.records.at(-1)!['Lap Time'],'15.000000');
});
it('keeps the authoritative GPS duration when clock retiming slightly stretches the sample axis',()=>{
  const log={...input,laps:[{index:1,start:2.25,end:12.75,duration:10.5007}]};
  const text=new TextDecoder().decode(exportLog(log,settings,'csv').bytes);
  assert.match(text,/# Lap 1: 00:00:10.501/);
  assert.equal(readCsv(text).records.find(row=>row.Time==='11.750000000')!['Lap Time'],'10.500700');
  const fit=new Decoder(Stream.fromByteArray(exportLog(log,settings,'fit').bytes)).read();
  assert.equal(fit.messages.lapMesgs![0].totalElapsedTime,10.501);
  const gpx=parseLog('timed.gpx',exportLog(log,settings,'gpx').bytes);
  assert.equal(gpx.laps![0].duration,10.5007);
});

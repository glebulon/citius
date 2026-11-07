/** Alignment/conversion CLI retained for service adapters. No canvas or gauge dependencies. */
import { readFile, mkdir, writeFile } from 'node:fs/promises';
import { basename, resolve, dirname } from 'node:path';
import { parseCsv, parseCsvObjects } from './core/csv.ts';
import { loadSession } from './data/load.ts';
import { sessionRowTimes } from './data/session.ts';
import { resolveVideoSync } from './data/videoSync.ts';
import { probeVideo } from './data/video.ts';
import { buildExport, type ExportType } from './data/exports.ts';
import { buildFitExport } from './data/fit.ts';

const [command, input, ...rest] = process.argv.slice(2);
const flags = new Map<string,string>();
for(let i=0;i<rest.length;i+=2){if(!rest[i].startsWith('--')||rest[i+1]==null)throw new Error('Flags need a value');flags.set(rest[i].slice(2),rest[i+1]);}
async function main(){
  if(!input||!['inspect','sync'].includes(command))throw new Error('Usage: inspect log.csv|.insgps | sync log.csv --video clip.mp4 [--time-offset seconds] [--out-gpx file.gpx] [--out-fit file.fit] [--out-racerender file.csv]');
  const session=await loadSession(input);
  if(command==='inspect'){process.stdout.write(`${JSON.stringify(session.report,null,2)}\n`);return;}
  const videoPath=flags.get('video');if(!videoPath)throw new Error('sync requires --video');
  const video=await probeVideo(videoPath);const sync=await resolveVideoSync(session,videoPath,video);
  const requested=flags.get('time-offset');const offset=requested&&requested!=='auto'?Number(requested):sync.offsetSeconds;
  if(!Number.isFinite(offset))throw new Error('Offset must be finite');
  const text=await readFile(input,'utf8');const table=parseCsv(text);const records=parseCsvObjects(text).records;const resolved=sessionRowTimes(text);
  const ctx={header:table.header,rows:table.rows,records,times:resolved.times,clockMap:resolved.clockMap,offsetSeconds:offset,syncMethod:requested&&requested!=='auto'?'manual':sync.method,cameraUtcMs:sync.cameraUtcMs,frame0UtcMs:session.elapsedNsToUtcMs(session.originElapsedNs+offset*1e9),videoName:basename(videoPath)};
  const choices:Array<[string,ExportType|'fit']>=[['out-gpx','gpx'],['out-gpx-utc','gpx-utc'],['out-fit','fit'],['out-racerender','racerender'],['out','table'],['out-synced','synced']];
  if(!choices.some(([flag])=>flags.has(flag))){flags.set('out-gpx','aligned.gpx');flags.set('out-fit','aligned.fit');flags.set('out-racerender','aligned.csv');}
  for(const [flag,type]of choices){const name=flags.get(flag);if(!name)continue;const target=resolve('output',name);await mkdir(dirname(target),{recursive:true});const result=type==='fit'?buildFitExport(ctx):buildExport(type,ctx);await writeFile(target,result.content,{flag:'wx'});process.stdout.write(`Saved ${target}\n`);}
  process.stdout.write(`Applied offset ${offset.toFixed(6)} s (${ctx.syncMethod})\n`);
}
main().catch(e=>{process.stderr.write(`${e instanceof Error?e.message:String(e)}\n`);process.exitCode=1;});

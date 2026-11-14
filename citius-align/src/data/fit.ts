/** FIT activity export using Garmin's encoder, including acceleration developer fields. */
import { Encoder, Profile } from '@garmin/fitsdk';
import { sessionGpxPoints, type ExportContext } from './exports.ts';
import { sessionObdSamples, obdKey, nativeObdPayload } from './obd.ts';
import { lapEpochTimings, lapDuration } from './laps.ts';

export function buildFitExport(ctx: ExportContext): { content: Uint8Array; note: string } {
  const points = sessionGpxPoints(ctx.records, ctx.clockMap);
  const obd = sessionObdSamples(ctx.records, ctx.clockMap);
  if (!points.length) throw new Error('No GPS samples with timestamps available to export');
  const shiftMs = ctx.cameraUtcMs != null && ctx.frame0UtcMs != null ? ctx.cameraUtcMs - ctx.frame0UtcMs : 0;
  const timestamp = (ms: number) => new Date(Math.floor((ms + shiftMs) / 1000) * 1000);
  const events = [
    ...points.map((point) => ({ timeMs: point.timeMs, point })),
    ...obd.map((sample) => ({ timeMs: sample.timeMs, sample })),
  ].sort((a, b) => a.timeMs - b.timeMs);
  const start = timestamp(events[0].timeMs);
  const end = timestamp(events[events.length - 1].timeMs);
  const duration = (events[events.length - 1].timeMs - events[0].timeMs) / 1000;
  const encoder = new Encoder();
  encoder.onMesg(Profile.MesgNum.FILE_ID, {
    type: 'activity',
    manufacturer: 'garmin',
    product: 2909, // VIRB Ultra 30: G-Metrix tools gate accel channels on a camera source
    timeCreated: start,
  });
  encoder.onMesg(Profile.MesgNum.DEVICE_INFO, {
    timestamp: start,
    manufacturer: 'garmin',
    product: 2909,
    serialNumber: 1,
    deviceIndex: 'creator',
  });
  const developer = { developerDataIndex: 0, applicationId: [...Buffer.from('citius-overlay01')] };
  encoder.onMesg(Profile.MesgNum.DEVELOPER_DATA_ID, developer);
  const fields = [
    ['accel_lateral_mps2', 'm/s^2'],
    ['accel_lateral_g', 'g'],
    ['accel_longitudinal_mps2', 'm/s^2'],
    ['accel_longitudinal_g', 'g'],
    ['video_time_s', 's'],
    ['heading_deg', 'degrees'],
    ['sample_utc_ms', 'ms'],
    ['obd_latency_ms', 'ms'],
    ['citius_lap_start_ms', 'ms'],
    ['citius_lap_end_ms', 'ms'],
  ];
  const obdFields = new Map<string, number>();
  for (const sample of obd) {
    const key = obdKey(sample);
    if (obdFields.has(key)) continue;
    obdFields.set(key, fields.length);
    fields.push([`obd_${sample.pid}_${sample.channel}`, sample.unit]);
  }
  if (fields.length > 255) throw new Error('Too many OBD channels for one FIT developer-data namespace');
  fields.forEach(([fieldName, units], index) => {
    const description = {
      developerDataIndex: 0,
      fieldDefinitionNumber: index,
      fitBaseTypeId: 0x89,
      fieldName,
      units,
      nativeMesgNum: Profile.MesgNum.RECORD,
    };
    encoder.addDeveloperField(index, developer, description);
    encoder.onMesg(Profile.MesgNum.FIELD_DESCRIPTION, description);
  });
  encoder.onMesg(Profile.MesgNum.EVENT, { timestamp: start, event: 'timer', eventType: 'start' });
  for (const event of events) {
    const ms = (((event.timeMs + shiftMs) % 1000) + 1000) % 1000;
    if ('sample' in event) {
      const sample = event.sample;
      const developerFields: Record<number, number> = {
        6: sample.timeMs,
        [obdFields.get(obdKey(sample))!]: sample.value,
      };
      if (sample.latencyMs != null) developerFields[7] = sample.latencyMs;
      if (ctx.frame0UtcMs != null) developerFields[4] = (sample.timeMs - ctx.frame0UtcMs) / 1000;
      encoder.onMesg(Profile.MesgNum.RECORD, {
        timestamp: timestamp(sample.timeMs),
        time128: ms / 1000,
        developerFields,
      });
      const payload = nativeObdPayload(sample);
      if (payload)
        encoder.onMesg(Profile.MesgNum.OBDII_DATA, {
          timestamp: timestamp(sample.timeMs),
          timestampMs: ms,
          startTimestamp: timestamp(sample.timeMs),
          startTimestampMs: ms,
          timeOffset: [0],
          pid: [payload.pid],
          pidDataSize: [payload.rawData.length],
          rawData: payload.rawData,
        });
      continue;
    }
    const point = event.point;
    const values = [
      point.accelLateralMps2,
      point.accelLateralG,
      point.accelLongitudinalMps2,
      point.accelLongitudinalG,
      ctx.frame0UtcMs == null ? undefined : (point.timeMs - ctx.frame0UtcMs) / 1000,
      point.courseDeg,
      point.timeMs,
    ];
    const developerFields: Record<number, number> = {};
    values.forEach((value, index) => {
      if (value != null && Number.isFinite(value)) developerFields[index] = value;
    });
    encoder.onMesg(Profile.MesgNum.RECORD, {
      timestamp: timestamp(point.timeMs),
      time128: ms / 1000,
      positionLat: Math.round((point.lat * 2 ** 31) / 180),
      positionLong: Math.round(((point.lon === 180 ? -180 : point.lon) * 2 ** 31) / 180),
      ...(point.ele == null ? {} : { enhancedAltitude: point.ele }),
      ...(point.speedMs == null ? {} : { enhancedSpeed: point.speedMs }),
      developerFields,
    });
    encoder.onMesg(Profile.MesgNum.GPS_METADATA, {
      timestamp: timestamp(point.timeMs),
      timestampMs: ms,
      utcTimestamp: timestamp(point.timeMs),
      positionLat: Math.round((point.lat * 2 ** 31) / 180),
      positionLong: Math.round(((point.lon === 180 ? -180 : point.lon) * 2 ** 31) / 180),
      ...(point.ele == null ? {} : { enhancedAltitude: point.ele }),
      ...(point.speedMs == null ? {} : { enhancedSpeed: point.speedMs }),
      ...(point.courseDeg == null ? {} : { heading: point.courseDeg }),
    });
    if (point.accelLongitudinalG != null || point.accelLateralG != null)
      encoder.onMesg(Profile.MesgNum.ACCELEROMETER_DATA, {
        timestamp: timestamp(point.timeMs),
        timestampMs: ms,
        sampleTimeOffset: [0],
        ...(point.accelLongitudinalG == null ? {} : { calibratedAccelX: [point.accelLongitudinalG] }),
        ...(point.accelLateralG == null ? {} : { calibratedAccelY: [point.accelLateralG] }),
      });
  }
  encoder.onMesg(Profile.MesgNum.EVENT, { timestamp: end, event: 'timer', eventType: 'stopAll' });
  const summary = { timestamp: end, startTime: start, totalElapsedTime: duration, totalTimerTime: duration };
  const laps=lapEpochTimings(ctx.records).filter(lap=>lap.end!=null);
  for(const lap of laps) encoder.onMesg(Profile.MesgNum.LAP,{
    timestamp:timestamp(lap.end!),startTime:timestamp(lap.start),
    totalElapsedTime:lapDuration(lap,1000),totalTimerTime:lapDuration(lap,1000),
    messageIndex:lap.index-1,event:'lap',eventType:'stop',
    developerFields:{8:lap.start+shiftMs,9:lap.end!+shiftMs},
  });
  encoder.onMesg(Profile.MesgNum.SESSION, {
    ...summary,
    messageIndex: 0,
    sport: 'generic',
    subSport: 'generic',
    firstLapIndex: laps.length ? laps[0].index-1:0,
    numLaps: laps.length,
    event: 'session',
    eventType: 'stop',
  });
  encoder.onMesg(Profile.MesgNum.ACTIVITY, {
    timestamp: end,
    totalTimerTime: duration,
    numSessions: 1,
    type: 'manual',
    event: 'activity',
    eventType: 'stop',
  });
  return { content: encoder.close(), note: 'FIT downloaded' };
}

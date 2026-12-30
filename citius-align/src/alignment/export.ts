import { lapAt, lapDuration, lapDurationTag } from "../data/laps.ts";
import { Encoder, Profile } from "@garmin/fitsdk";
import {
  recorded,
  sampleRows,
  type ExportFormat,
  type ExportSettings,
  type Log,
} from "./model.ts";
const RAW_ACCEL_ZERO = 32768, RAW_ACCEL_PER_G = 1000;
const byIdHas = (channels: { id: string; times: number[] }[], id: string) => channels.some(c => c.id === id && c.times.length);
const encoder = new TextEncoder();
const esc = (s: string) =>
  s
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&apos;");
export function report(
  log: Log,
  settings: ExportSettings,
  format: ExportFormat,
) {
  return {
    version: 1,
    format,
    input: log.name,
    video: settings.videoName,
    appliedOffsetSeconds: settings.offset,
    alignmentSource: settings.source,
    alignmentEvidence: settings.alignmentEvidence ?? null,
    cameraClockCalibrations: log.cameraCalibrations ?? [],
    editorCorrection: settings.editorCorrection ?? null,
    timingAccuracy: "Repeated calculations are deterministic. Motion matching and command acknowledgements do not establish frame-accurate camera/GNSS synchronization; that requires a valid measured link between the camera and telemetry clocks. A user editor adjustment is recording-specific, not a hardware-clock calibration.",
    exportVideoStartUtc:
      settings.referenceUtcMs == null
        ? null
        : new Date(settings.referenceUtcMs).toISOString(),
    sourceStartUtc:
      log.startUtcMs == null ? null : new Date(log.startUtcMs).toISOString(),
    precision: log.precision,
    channels: log.channels
      .filter((c) => !c.id.startsWith("derived."))
      .map((c) => ({ id: c.id, unit: c.unit, samples: c.times.length })),
    warnings: log.warnings,
    videoDuration: settings.videoDuration ?? null,
    csvLayout: format === "csv" ? "RaceRender" : null,
    lapTiming: lapsOf(log, settings).map(lap => ({...lap, startVideoSeconds:lap.start-settings.offset,
      finishVideoSeconds:lap.end == null ? null:lap.end-settings.offset})),
    manualLapTiming: settings.manualLaps != null,
    accelerationSigns: "Positive longitudinal = speeding up; negative = braking. Positive lateral = turning right; negative = turning left. These are vehicle motion accelerations, not occupant inertial forces.",
    csvAccelerationFields: format === "csv" ? {
      X: {channel:"accel.longitudinal",meaning:"Forward acceleration / braking",readableAlias:"Acceleration / braking (g)",unit:"g"},
      Y: {channel:"accel.lateral",meaning:"Side-to-side cornering acceleration",readableAlias:"Cornering acceleration (g)",unit:"g"},
    } : null,
    csvSpeedUnit: settings.speedUnit ?? "mph",
    exportedChannels: measured(log, settings).map(c => ({ id: c.id, samples: c.times.length })),
    gpsContinuity: gpsContinuity(log, settings),
    editorSupport: {
      gpxAcceleration: "Garmin gpxacc:AccelerationExtension in g (z is an unmeasured 0 g, required by the schema) plus Citius m/s2 extensions. VIRB Edit's GMetrixConverter lists eAcceleration for it; Insta360 Studio does not display it.",
      fitAcceleration: "Calibrated X/Y in g plus raw X/Y/Z counts and a 3D sensor calibration message (z is an unmeasured 0 g). VIRB Edit's GMetrixConverter lists eAcceleration for it; Insta360 Studio display is not verified.",
      heartRate: "Measured heart rate is written at its own recorded timestamps. FIT carries it as native heart rate, which VIRB Edit reads; Insta360 Studio FIT heart-rate display is not verified. GPX writes standards-compliant gpxtpx:hr only where a heart-rate sample shares a track point's exact time (rare for asynchronous wrist measurements); the lossless citius:channels extension always keeps every sample.",
      displayUnits: "Controlled by the destination dashboard, not GPX/FIT numeric units. Insta360 Studio uses measureUnit=british for Imperial.",
    },
    acceleration: "Recorded acceleration; Citius GPS acceleration is GPS-derived, not an IMU measurement. FIT maps longitudinal to X and lateral to Y in g; Z remains absent. GPX acceleration uses Citius extensions and may be ignored by editors.",
    units: "GPX/FIT speed remains m/s as required by their formats. Select imperial/statute units in the destination editor; FIT includes a statute display preference.",
    rule: "export UTC = video start UTC + telemetry time − offset; CSV Time = telemetry time − offset",
    compatibility:
      "Only imported measurements are exported. No resampling or held values. Destination support for extensions and developer fields varies; validate in your editor.",
  };
}
export function exportLog(
  log: Log,
  settings: ExportSettings,
  format: ExportFormat,
): { bytes: Uint8Array; report: ReturnType<typeof report> } {
  if (!Number.isFinite(settings.offset))
    throw new Error("Enter a valid offset.");
  if (
    format !== "csv" &&
    (settings.referenceUtcMs == null ||
      !Number.isFinite(settings.referenceUtcMs))
  )
    throw new Error(
      "GPX/FIT needs the UTC time your editor associates with video frame zero. Enter an export clock or choose video-relative CSV.",
    );
  if (!log.channels.length) throw new Error("Import telemetry first.");
  if (settings.videoDuration != null && (!Number.isFinite(settings.videoDuration) || settings.videoDuration <= 0))
    throw new Error("Video duration must be a positive number.");
  if (!measured(log, settings).some(c => c.times.length))
    throw new Error("No measurements overlap the video's time window. Check the offset.");
  const bytes =
    format === "fit"
      ? fit(log, settings)
      : encoder.encode(
          format === "gpx" ? gpx(log, settings) : csv(log, settings),
        );
  return { bytes, report: report(log, settings, format) };
}
const epoch = (t: number, s: ExportSettings) =>
  (s.referenceUtcMs ?? NaN) + (t - s.offset) * 1000;
const lapsOf = (log: Log, s: ExportSettings) => s.manualLaps ?? log.laps ?? [];
const measured = (log: Log, s: ExportSettings) =>
  log.channels.filter((c) => !c.id.startsWith("derived.")).map(c => {
    if (s.videoDuration == null) return c;
    const keep = c.times.flatMap((t, i) => t >= s.offset && t <= s.offset + s.videoDuration! ? [i] : []);
    return { ...c, times: keep.map(i => c.times[i]), values: keep.map(i => c.values[i]) };
  });
/** Recorded gaps remain visible as time intervals, without inventing receiver loss.
 * A sparse time interval is not itself an explicit end/start of a GPS track.
 */
export function gpsContinuity(log: Log, s: ExportSettings) {
  const lat = measured(log, s).find(c => c.id === "gps.latitude");
  const gaps = lat ? lat.times.slice(1).flatMap((t,i) => {
    const from = lat.times[i], duration = t-from;
    return duration > lat.maxGap ? [{fromTelemetrySeconds:from,toTelemetrySeconds:t,fromVideoSeconds:from-s.offset,toVideoSeconds:t-s.offset,durationSeconds:duration}] : [];
  }) : [];
  const span = lat && lat.times.length > 1 ? lat.times.at(-1)!-lat.times[0] : 0;
  return {
    samples:lat?.times.length ?? 0,
    observedRateHz: span > 0 ? (lat!.times.length-1)/span : null,
    gapThresholdSeconds:lat?.maxGap ?? null,
    gapCount:gaps.length,
    largestGapSeconds:gaps.reduce((max,gap)=>Math.max(max,gap.durationSeconds),0),
    explicitTrackBreaks:lat?.breaks.filter(t=>s.videoDuration==null || (t>=s.offset && t<=s.offset+s.videoDuration)).length ?? 0,
    gaps,
    interpretation:"Intervals without recorded fixes. This log alone cannot distinguish receiver loss, transport loss, and capture loss. Inferred gaps do not create GPX track segments; explicit source track breaks do. No samples are added or held.",
  };
}
function gpx(log: Log, s: ExportSettings): string {
  const channels = measured(log, s),
    lat = channels.find((c) => c.id === "gps.latitude"),
    lon = channels.find((c) => c.id === "gps.longitude");
  if (!lat || !lon)
    throw new Error(
      "GPX needs recorded GPS positions. Choose FIT or CSV for sensor-only data.",
    );
  const lines = [
    `<?xml version="1.0" encoding="UTF-8"?><gpx version="1.1" creator="Citius Align" xmlns="http://www.topografix.com/GPX/1/1" xmlns:citius="urn:citius:telemetry:1" xmlns:gpxtpx="http://www.garmin.com/xmlschemas/TrackPointExtension/v2" xmlns:gpxacc="http://www.garmin.com/xmlschemas/AccelerationExtension/v1"><metadata><name>${esc(s.videoName)}</name><time>${new Date(s.referenceUtcMs!).toISOString()}</time></metadata><trk><name>${esc(log.name)}</name><trkseg>`,
  ];
  let previous: number | null = null,
    count = 0;
  let ordinal = 0;
  for (let i = 0; i < lat.times.length; i++) {
    const t = lat.times[i];
    ordinal = i > 0 && lat.times[i - 1] === t ? ordinal + 1 : 0;
    const b = recorded(lon, t, ordinal);
    if (b == null) continue;
    if (previous != null && lat.breaks.some(start => start > previous! && start <= t))
      lines.push("</trkseg><trkseg>");
    previous = t;
    lines.push(`<trkpt lat="${lat.values[i]}" lon="${b}">`);
    const altitude = recorded(
      channels.find((c) => c.id === "gps.altitude"),
      t,
      ordinal,
    );
    if (altitude != null) lines.push(`<ele>${altitude}</ele>`);
    lines.push(
      `<time>${new Date(Math.round(epoch(t, s))).toISOString()}</time><extensions>`,
    );
    for (const [id, tag] of [
      ["gps.speed", "speed"],
      ["gps.heading", "course"],
      ["accel.lateral", "accel_lateral_mps2"],
      ["accel.longitudinal", "accel_longitudinal_mps2"],
    ] as const) {
      const v = recorded(
        channels.find((c) => c.id === id),
        t,
        ordinal,
      );
      if (v != null) lines.push(`<citius:${tag}>${v}</citius:${tag}>`);
    }
    // VIRB Edit reads G-Force from gpxacc (x/y/z required, in g); z is an unmeasured neutral 0 g, not a reading.
    const lonA = recorded(channels.find(c => c.id === "accel.longitudinal"), t, ordinal),
      latA = recorded(channels.find(c => c.id === "accel.lateral"), t, ordinal);
    if (lonA != null && latA != null)
      lines.push(`<gpxacc:AccelerationExtension><gpxacc:accel offset="0" x="${lonA / 9.80665}" y="${latA / 9.80665}" z="0"/></gpxacc:AccelerationExtension>`);
    const speed = recorded(channels.find(c => c.id === "gps.speed"), t, ordinal),
      heading = recorded(channels.find(c => c.id === "gps.heading"), t, ordinal),
      hr = recorded(channels.find(c => c.id === "fitness.heart_rate"), t, ordinal),
      cad = recorded(channels.find(c => c.id === "fitness.cadence"), t, ordinal);
    if (speed != null || heading != null || hr != null || cad != null) {
      lines.push("<gpxtpx:TrackPointExtension>");
      if (hr != null) lines.push(`<gpxtpx:hr>${hr}</gpxtpx:hr>`);
      if (cad != null) lines.push(`<gpxtpx:cad>${cad}</gpxtpx:cad>`);
      if (speed != null) lines.push(`<gpxtpx:speed>${speed}</gpxtpx:speed>`);
      if (heading != null) lines.push(`<gpxtpx:course>${heading}</gpxtpx:course>`);
      lines.push("</gpxtpx:TrackPointExtension>");
    }
    lines.push("</extensions></trkpt>");
    count++;
  }
  if (!count)
    throw new Error("GPX needs matching latitude and longitude timestamps.");
  lines.push("</trkseg></trk><extensions>");
  const continuity = gpsContinuity(log, s);
  if (continuity.gaps.length) {
    lines.push(`<citius:gaps threshold_seconds="${continuity.gapThresholdSeconds}">`);
    for (const gap of continuity.gaps)
      lines.push(`<citius:gap from="${new Date(Math.round(epoch(gap.fromTelemetrySeconds,s))).toISOString()}" to="${new Date(Math.round(epoch(gap.toTelemetrySeconds,s))).toISOString()}" duration_seconds="${gap.durationSeconds}"/>`);
    lines.push("</citius:gaps>");
  }
  lines.push("<citius:channels>");
  for (const c of channels) {
    lines.push(`<citius:channel id="${esc(c.id)}" unit="${esc(c.unit)}">`);
    c.times.forEach((t, i) =>
      lines.push(
        `<citius:sample time="${new Date(Math.round(epoch(t, s))).toISOString()}" value="${c.values[i]}"/>`,
      ),
    );
    lines.push("</citius:channel>");
  }
  lines.push("</citius:channels>");
  const laps=lapsOf(log,s).map(lap=>`<citius:lap index="${lap.index}" start_ms="${epoch(lap.start,s)}"${lap.duration == null ? "":` duration_s="${lap.duration}"`}${lap.end == null ? "":` end_ms="${epoch(lap.end,s)}"`}/>`).join("");
  if(laps) lines.push(`<citius:laps>${laps}</citius:laps>`);
  lines.push("</extensions></gpx>");
  return lines.join("\n");
}
function csv(log: Log, s: ExportSettings): string {
  const channels = measured(log, s), laps = lapsOf(log, s);
  const rows = sampleRows(channels);
  const within = (t: number) => s.videoDuration == null || t >= s.offset && t <= s.offset+s.videoDuration;
  for (const lap of laps) for (const t of [lap.start, lap.end])
    if (t != null && within(t) && !rows.some(row=>row.t===t)) rows.push({t,ordinal:0});
  rows.sort((a,b)=>a.t-b.t || a.ordinal-b.ordinal);
  const fields: Array<{name:string; id:string; factor:number}> = [];
  const names: Record<string,string> = {
    "gps.latitude":"Latitude", "gps.longitude":"Longitude", "gps.altitude":"Altitude",
    "gps.heading":"Heading", "gps.satellites":"Satellites", "gps.hdop":"HDOP",
    "fitness.heart_rate":"Heart Rate (bpm)", "fitness.cadence":"Cadence (rpm)", "fitness.power":"Power (W)",
  };
  for (const c of channels) {
    if (c.id === "gps.speed") fields.push({name:s.speedUnit === "m/s" ? "Speed (m/s)":"MPH",id:c.id,factor:s.speedUnit === "m/s" ? 1:1/.44704});
    else if (c.id === "accel.longitudinal") fields.push({name:"X",id:c.id,factor:1/9.80665},{name:"Acceleration / braking (g)",id:c.id,factor:1/9.80665});
    else if (c.id === "accel.lateral") fields.push({name:"Y",id:c.id,factor:1/9.80665},{name:"Cornering acceleration (g)",id:c.id,factor:1/9.80665});
    else if (c.id.startsWith("obd.")) {
      const key=c.id.slice(4), name=["rpm","engine_rpm","engine_speed"].includes(key)&&c.unit==="rpm" ? "RPM" : `${key}${c.unit ? ` (${c.unit})`:""}`;
      fields.push({name:`${name} *OBD`,id:c.id,factor:1});
    } else fields.push({name:names[c.id] ?? `${c.id}${c.unit ? ` (${c.unit})`:""}`,id:c.id,factor:1});
  }
  const cell=(v:string)=>/[",\r\n]/.test(v) ? `"${v.replace(/"/g,'""')}"`:v;
  const lines=["# RaceRender Data", "# Citius Align; Time = seconds since video frame 0"];
  if(laps[0]?.index===1 && rows[0] && laps[0].start>rows[0].t)
    lines.push(lapDurationTag(0,laps[0].start-rows[0].t));
  for (const lap of laps) if (lap.end != null) lines.push(lapDurationTag(lap.index,lapDuration(lap)));
  lines.push(["Time","GPS_Update","OBD_Update",...fields.map(f=>f.name),...(laps.length ? ["Lap","Lap Time"]:[])].map(cell).join(","));
  const byId=new Map(channels.map(c=>[c.id,c]));
  for (const {t,ordinal} of rows) {
    const timing=lapAt(laps,t);
    // Lap numbers are transitions: 0 is staging/out-lap; finish opens in-lap.
    const last=laps.findLast(lap=>lap.start<=t+1e-8);
    const index=last?.end != null && t>=last.end-1e-8 ? last.index+1:timing.index;
    const row=[(t-s.offset).toFixed(9),
      channels.some(c=>c.id.startsWith("gps.")&&recorded(c,t,ordinal)!=null)?"1":"0",
      channels.some(c=>c.id.startsWith("obd.")&&recorded(c,t,ordinal)!=null)?"1":"0",
      ...fields.map(f=>{const v=recorded(byId.get(f.id),t,ordinal);return v==null?"":String(v*f.factor);}),
      ...(laps.length ? [String(index),timing.elapsed==null ? "":timing.elapsed.toFixed(6)]:[])];
    lines.push(row.map(cell).join(","));
  }
  return lines.join("\r\n")+"\r\n";
}
function fit(log: Log, s: ExportSettings): Uint8Array {
  const channels = measured(log, s);
  if (channels.length > 80)
    throw new Error(
      "FIT export supports up to 80 imported channels. Choose CSV to keep a larger set.",
    );
  const rows = sampleRows(channels),
    times = rows.map((r) => r.t);
  if (!times.length) throw new Error("No timed samples to export.");
  const startMs = s.videoDuration == null ? epoch(times[0], s) : s.referenceUtcMs!,
    endMs = epoch(times.at(-1)!, s);
  if (startMs < Date.UTC(1990, 0, 1) || endMs >= Date.UTC(2126, 0, 1))
    throw new Error("FIT needs an export clock between 1990 and 2125.");
  const enc = new Encoder();
  // SDK Mesg exposes only common fields; message-specific fields are runtime profile-driven.
  const write = (id: number, mesg: Record<string, unknown>) =>
    enc.onMesg(id, mesg as Parameters<Encoder["onMesg"]>[1]);
  const stamp = (ms: number) => new Date(Math.floor(ms / 1000) * 1000);
  write(Profile.MesgNum.FILE_ID, {
    type: "activity",
    manufacturer: "garmin",
    product: 2909, // VIRB Ultra 30: G-Metrix tools gate accel channels on a camera source
    timeCreated: stamp(startMs),
  });
  write(Profile.MesgNum.DEVICE_INFO, {
    timestamp: stamp(startMs),
    manufacturer: "garmin",
    product: 2909,
    serialNumber: 1,
    deviceIndex: "creator",
  });
  write(Profile.MesgNum.USER_PROFILE, { speedSetting: "statute", distSetting: "statute" });
  // VIRB Edit ignores accelerometer_data without raw counts and this calibration (verified with GMetrixConverter).
  if (byIdHas(channels, "accel.longitudinal") && byIdHas(channels, "accel.lateral"))
    write(Profile.MesgNum.THREE_D_SENSOR_CALIBRATION, {
      timestamp: stamp(startMs), sensorType: "accelerometer",
      calibrationFactor: 1, calibrationDivisor: RAW_ACCEL_PER_G, levelShift: RAW_ACCEL_ZERO,
      offsetCal: [0, 0, 0], orientationMatrix: [1, 0, 0, 0, 1, 0, 0, 0, 1],
    });
  const developer = {
    developerDataIndex: 0,
    applicationId: [...encoder.encode("citius-align-web")],
  };
  write(Profile.MesgNum.DEVELOPER_DATA_ID, developer);
  const fields = [
    ["citius_time_ms", "ms"],
    ["video_time_s", "s"],
    ["citius_segment_start", ""],
    ...channels.map((c) => [c.id, c.unit]),
  ];
  fields.forEach(([fieldName, units], i) => {
    if (encoder.encode(fieldName).length > 240)
      throw new Error("A FIT channel name is too long. Choose CSV.");
    const desc = {
      developerDataIndex: 0,
      fieldDefinitionNumber: i,
      fitBaseTypeId: 0x89,
      fieldName,
      units,
      nativeMesgNum: Profile.MesgNum.RECORD,
    };
    enc.addDeveloperField(i, developer, desc);
    write(Profile.MesgNum.FIELD_DESCRIPTION, desc);
  });
  for (const [i,fieldName] of [[240,"citius_lap_start_ms"],[241,"citius_lap_end_ms"]] as const) {
    const desc={developerDataIndex:0,fieldDefinitionNumber:i,fitBaseTypeId:0x89,fieldName,units:"ms",nativeMesgNum:Profile.MesgNum.LAP};
    enc.addDeveloperField(i,developer,desc);
    write(Profile.MesgNum.FIELD_DESCRIPTION,desc);
  }
  write(Profile.MesgNum.EVENT, {
    timestamp: stamp(startMs),
    event: "timer",
    eventType: "start",
  });
  if (s.videoDuration != null) {
    const zeroMs = Math.round(s.referenceUtcMs!);
    write(Profile.MesgNum.VIDEO_FRAME, {
      timestamp: stamp(zeroMs), timestampMs: zeroMs % 1000, frameNumber: 0,
    });
  }
  const byId = new Map(channels.map((c) => [c.id, c])),
    breaks = new Set(channels.flatMap((c) => c.breaks));
  for (const { t, ordinal } of rows) {
    const exactMs = epoch(t, s),
      ms = Math.round(exactMs),
      fraction = ((ms % 1000) + 1000) % 1000;
    const developerFields: Record<number, number> = {
      0: exactMs,
      1: t - s.offset,
    };
    if (ordinal === 0 && breaks.has(t)) developerFields[2] = 1;
    channels.forEach((c, i) => {
      const v = recorded(c, t, ordinal);
      if (v != null) developerFields[i + 3] = v;
    });
    const native: Record<string, number | Date | Record<number, number>> = {
      timestamp: stamp(ms),
      time128: Math.min(127, Math.round((fraction / 1000) * 128)) / 128,
      developerFields,
    };
    const lat = recorded(byId.get("gps.latitude"), t, ordinal),
      lon = recorded(byId.get("gps.longitude"), t, ordinal);
    if (lat != null) native.positionLat = Math.round((lat * 2 ** 31) / 180);
    if (lon != null)
      native.positionLong = Math.round(
        ((lon === 180 ? -180 : lon) * 2 ** 31) / 180,
      );
    for (const [id, key] of [
      ["gps.speed", "enhancedSpeed"],
      ["gps.altitude", "enhancedAltitude"],
      ["fitness.heart_rate", "heartRate"],
      ["fitness.cadence", "cadence"],
      ["fitness.power", "power"],
    ] as const) {
      const v = recorded(byId.get(id), t, ordinal);
      if (v != null) native[key] = v;
    }
    // Older video editors read the legacy speed/altitude fields rather than enhanced fields.
    if (typeof native.enhancedSpeed === "number" && native.enhancedSpeed < 65.535)
      native.speed = native.enhancedSpeed;
    if (typeof native.enhancedAltitude === "number" && native.enhancedAltitude >= -500 && native.enhancedAltitude < 12606.8)
      native.altitude = native.enhancedAltitude;
    write(Profile.MesgNum.RECORD, native);
    if (lat != null && lon != null)
      write(Profile.MesgNum.GPS_METADATA, {
        timestamp: stamp(ms),
        timestampMs: fraction,
        positionLat: native.positionLat as number,
        positionLong: native.positionLong as number,
        utcTimestamp: stamp(ms),
        ...(native.enhancedSpeed == null ? {} : { enhancedSpeed: native.enhancedSpeed }),
        ...(native.enhancedAltitude == null ? {} : { enhancedAltitude: native.enhancedAltitude }),
        ...(recorded(byId.get("gps.heading"), t, ordinal) == null ? {} : { heading: recorded(byId.get("gps.heading"), t, ordinal) }),
      });
    const longitudinal = recorded(byId.get("accel.longitudinal"), t, ordinal),
      lateral = recorded(byId.get("accel.lateral"), t, ordinal);
    // Raw counts need all three axes. VIRB Edit needs the whole triple; Z is an unmeasured neutral 0 g, not a reading.
    const raw = (g: number) => RAW_ACCEL_ZERO + Math.round((g / 9.80665) * RAW_ACCEL_PER_G),
      rawX = longitudinal == null ? NaN : raw(longitudinal), rawY = lateral == null ? NaN : raw(lateral),
      hasRaw = [rawX, rawY].every(v => v >= 0 && v <= 0xffff);
    if (longitudinal != null || lateral != null)
      write(Profile.MesgNum.ACCELEROMETER_DATA, {
        timestamp: stamp(ms), timestampMs: fraction, sampleTimeOffset: [0],
        ...(hasRaw ? { accelX: [rawX], accelY: [rawY], accelZ: [RAW_ACCEL_ZERO] } : {}),
        ...(longitudinal == null ? {} : { calibratedAccelX: [longitudinal / 9.80665] }),
        ...(lateral == null ? {} : { calibratedAccelY: [lateral / 9.80665] }),
      });
  }
  write(Profile.MesgNum.EVENT, {
    timestamp: stamp(endMs),
    event: "timer",
    eventType: "stopAll",
  });
  const summary = {
    timestamp: stamp(endMs),
    startTime: stamp(startMs),
    totalElapsedTime: (endMs - startMs) / 1000,
    totalTimerTime: (endMs - startMs) / 1000,
  };
  const laps=lapsOf(log,s).filter(lap=>lap.end!=null);
  for (const lap of laps) write(Profile.MesgNum.LAP,{
    timestamp:stamp(epoch(lap.end!,s)), startTime:stamp(epoch(lap.start,s)),
    totalElapsedTime:lapDuration(lap),totalTimerTime:lapDuration(lap),
    messageIndex:lap.index-1,event:"lap",eventType:"stop",lapTrigger:"manual",
    developerFields:{240:epoch(lap.start,s),241:epoch(lap.end!,s)},
  });
  write(Profile.MesgNum.SESSION, {
    ...summary,
    sport: "generic",
    subSport: "generic",
    firstLapIndex: laps.length ? laps[0].index-1:0,
    numLaps: laps.length,
    event: "session",
    eventType: "stop",
  });
  write(Profile.MesgNum.ACTIVITY, {
    timestamp: stamp(endMs),
    totalTimerTime: (endMs - startMs) / 1000,
    numSessions: 1,
    type: "manual",
    event: "activity",
    eventType: "stop",
  });
  return enc.close();
}

# File formats — verified knowledge

Everything below was verified against live captures (Nov 2026, Insta360 Ace Pro
fw v1.1.0_build1, XGPS160, Insta360 Studio, Virb Edit, Garmin FIT SDK decoder).
Sample files are no longer needed — this document is the record.

## Export pipeline ownership

Citius Align (web app, port 5173) is the only exporter. The Android app records;
it does not emit `.fit`. Exported files carry the destination editor in the name:

| File | Editor | Verification |
|---|---|---|
| `<stem>-insta360.fit` | Insta360 Studio | accel gauge verified (FIT `accelerometer_data`) |
| `<stem>-virb.gpx` | Virb Edit | `eAcceleration` verified with GMetrixConverter (gpxacc namespace); FIT also works |
| `<stem>-racerender.csv` | RaceRender | RaceChrono format-2 layout |
| `<stem>-alignment.json` | project file | unchanged |

Session folders on the phone: `sessions/<track>-yyyyMMdd-HHmmss/` (`session-`
fallback when no track is armed, `-2` suffix on collision). Autocross run stems
`run-NNN` inside the folder are unchanged. Session contents: unified `<stem>.csv`,
`gps.csv`, `nmea.csv`, `camera.csv`, `clock.csv`, `events.log`, `session.txt`,
`gps-bytes.csv` (diagnostic, bounded 2 MB). No `.fit`.

## Insta360 MP4 trailer (boot-clock domain)

The trailer is appended after mdat: sequence of records (u16 id + u32 size +
payload), then a 72-byte footer (32 zero bytes, u32 total trailer size,
u32 version =3, 32-byte ASCII magic). Walk records backward from the footer.

- Record `0x0101` = metadata protobuf. Field 24 = `firstFrameUs`: timestamp of
  the first video frame in **microseconds on a boot-relative camera clock**
  (≈ camera uptime). Field 36 = `firstGpsUtcMs`: a phone-fed GPS timestamp,
  NOT a frame anchor. Fields 1/2/3 = serial, model, firmware.
- Other observed records: `0x0000` (small, ~200 B), `0x0200` (large; contains
  file metadata — DCIM path, preset strings, resolution).
- MP4 container `creation_time` is the camera RTC (set via `setLocalTime`,
  whole-second granularity → up to ~1 s error; measured truncation ~69 ms).

## Camera clock feed (the sync fix)

- `fetchMediaTime()` returns 0 over BLE *and* WiFi on this firmware — dead end.
- `mediaOffset/V2/V3` return calibration blobs, `V6` empty, `activateTime` is a
  first-boot timestamp — none are a clock map.
- `setLocalTime` writes whole Unix seconds only — never use as frame sync.
- **Working channel:** WiFi preview stream `PreviewStreamFrame.timestamp`.
  Units = **milliseconds**, boot-relative, same domain as `firstFrameUs`×1000.
  Camera clock ran **+865 ppm fast** (~52 ms/min) vs phone — must be drift-fit,
  not assumed 1:1.
- Frames arrive at ~30 fps while recording; WiFi one-way latency p50 ≈ 14 ms,
  p95 ≈ 64 ms folds into the mapped offset as a small constant bias.
- Rows land as `preview_stream` in `clock.csv` and `camera_clock` rows in the
  unified CSV (mediaTime ms). Citius-align's `computeVideoSync` uses them to map
  `firstFrameUs` → recorded "camera-clock" alignment (verified offset 2.0146 s,
  method `camera-clock`, zero warnings on a real session).
- Gotcha fixed: camera start ack over WiFi lands ~2 s late; start the preview
  feed from the recording-state poller's idle→recording transition, not from a
  one-shot read-back.

## GPS injection into the MP4 (GpsInfo)

Official SDK recipe (2.2.6 demo): `GpsInfo(lat, lon, alt, timestampMs)` —
`startCapture(gpsInfo)`, `setGpsInfo(gpsInfo)` every ~1 s while recording,
`stopCapture(gpsInfo)`. Camera aligns the track to frames by `timestampMs` and
writes an embedded GPS record. Citius injects from `lastFix` at start/stop and
~1.5 s ticks. Note: Insta360 Studio does NOT read embedded MP4 telemetry for
its dashboard — it imports sidecar files; embedding only matters to
telemetry-parser-style tools.

## FIT — Insta360 Studio path

- Studio Dashboard imports `.fit`/`.gpx`/`.insgps`.
- Acceleration must be `accelerometer_data` (mesg 165) `calibratedAccelX/Y` in g
  (X = longitudinal, Y = lateral). Z absent — never fabricated.
- FILE_ID `manufacturer: "garmin", product: 2909` (VIRB Ultra 30) + `device_info`
  present the file as a camera source for G-Metrix classification.
- Citius accel is GPS-derived (lateral = v·dω/dt, longitudinal = dv/dt), not IMU.

## GPX — Virb Edit path

- Virb reads **`gpxacc:AccelerationExtension`**:
  `xmlns:gpxacc="http://www.garmin.com/xmlschemas/AccelerationExtension/v1"`,
  `<gpxacc:accel offset="0" x="lon_g" y="lat_g" z="0"/>` inside each trkpt's
  `<extensions>`. Values are in g; x/y/z are all required by the schema. Z is an
  unmeasured neutral 0 g (earlier exports used 1).
- Virb also reads FIT `accelerometer_data`, but only when the file has raw
  `accel_x/y/z` counts (uint16, zero = 32768) AND a `three_d_sensor_calibration`
  message (factor 1, divisor 1000, level_shift 32768). Calibrated fields alone, or
  raw X/Y without Z, or calibration without raw counts, give no acceleration.
- Check any export without the GUI: `GMetrixConverter.exe -i file -a` must list
  `eAcceleration_5` next to `eGenericBegin_4` (position); add `-o out.json -d
  eAcceleration_5` to see the decoded x/y/z values.
- Plain `gpxtpx` TrackPointExtension has NO accel element — irrelevant for G-force.
- Lap time: neither file type puts lap data into VIRB's converter output. Insta360
  Studio is believed not to support laps at all (unverified). RaceRender CSV is the
  only verified lap-time path.

## RaceRender CSV — RaceChrono "format 2"

Reference layout (from a real RaceChrono Pro export):

```
This file is created using <tool>.
Format,2,"..."
Session title,"..."
Session type,Lap timing
Track name,"..."
Driver name,
Export scope,Session start
Created,DD/MM/YYYY,HH:MM

Note,

Time (s),Session fragment #,Lap #,Trap name,<channels...>
<epoch_seconds>,<0>,<>,<>,<values...>
```

- `Time (s)` = **epoch seconds** (ms precision), not video-relative.
- Channels keyed by exact names: `Latitude (deg)`, `Longitude (deg)`,
  `Altitude (m)`, `Speed (m/s)`, `Bearing (deg)`, `Satellites (sats)`,
  `Coordinate precision (DOP)`, `Lateral acceleration (G) *calc`,
  `Longitudinal acceleration (G) *calc`; vehicle channels `*obd` suffix
  (`RPM (rpm) *obd`, `Accelerator position (%) *obd`, `Speed (m/s) *obd`).
- Accel values in **g**.

## `.insgps` (Insta360 sidecar GPS)

Fixed 53-byte little-endian records, no header: u64 UTC sec, u16 ms, u8 valid
('A'), f64 |lat|, u8 'N'/'S', f64 |lon|, u8 'E'/'W', f64 speed, f64 course,
f64 geoid undulation. Filename = epoch ms. ~0.5 s cadence. Raw positions form
plateaus; GPX may interpolate. The last field is geoid undulation, not altitude.

## Clock model summary

| Clock | Domain | How to reach another clock |
|---|---|---|
| GPS UTC | TAI−18 s ≈ UTC | authoritative |
| Phone monotonic | ns, boot | arrival stamps in clock.csv |
| Phone UTC | ms | phone-minus-GNSS offset ≈ +2 s (drifts) |
| Camera media | ms/µs, boot | preview-stream pairs ↔ phone monotonic |
| MP4 firstFrameUs | µs, boot | same domain ×1000 as preview ms |
| Camera RTC | UTC whole s | setLocalTime, ±1 s |

Rule: telemetry time = video time + offset. Offset source precedence:
measured camera-clock fit > start-event estimate (±1 s) > manual.

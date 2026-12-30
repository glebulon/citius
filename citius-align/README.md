# Citius Align

A TypeScript webpage for aligning telemetry to video and downloading corrected
logs for your preferred overlay editor. The web app needs no Rust, FFmpeg,
backend, video uploads, gauges, or video rendering.

## Run locally

Install Node 23.6+ (24 LTS or later works), then from this folder:

```powershell
npm ci
npm run dev
```

Open **http://127.0.0.1:5173/**. This development server serves the webpage;
it does not accept your files. Parsing and conversion run in a browser worker.

1. Choose a video and Citius CSV, FIT, GPX, or `.insgps` log. Telemetry logs are
   limited to 64 MB; videos are not loaded into memory in full.
2. Check the suggested offset and its source. Recorded camera-clock probes and
   embedded FIT `video_time_s` take priority. For supported Insta360 and GoPro
   (`gpmd` / `GoPro MET`) files the worker also matches camera gyroscope turns
   to GPS heading changes automatically, ahead of camera-command and wall-clock
   estimates. Without either, an Insta360 original is placed by its logged stop
   command and video length (about ±0.25 s). A `MOTION MATCH` reports correlation, agreement across separate
   time windows, and timing uncertainty.
3. Pause on a recognizable turn, start, or stop. Click the matching event on the
   telemetry trace, or adjust the offset:
   - **Video ahead of telemetry → increase (+)** to show later readings sooner.
   - **Video behind telemetry → decrease (−)** to show earlier readings.

   The GPS path beside the trace shows the recorded position and heading at the
   current frame. It is drawn from the log alone, with no map tiles or network
   requests, and the marker disappears where no nearby fixes were recorded.
4. Choose GPX, FIT, or CSV and download the corrected log. Download the separate
   sync report for the exact settings, preserved channels, and limitations.
5. Save alignment settings to return later. Opening settings requires reselecting
   the original files; browsers cannot reopen arbitrary paths automatically.
   Saved custom offsets and UTC clocks are preserved. Native `.citius.json`
   projects with video/log paths are also supported by basename.

Example: a turn at video 10 seconds and telemetry 12 seconds needs **+2 s**.
If its telemetry is at 8 seconds, use **−2 s**.

## Garmin heart rate (optional)

The import panel can add your watch's measured wrist heart rate to the log's
time frame. Paste a [Garmin Personal API
key](https://connect.garmin.com/app/settings/personalApiToken) and choose
**Fetch heart rate**. The key is never saved; it is exchanged for a 24-hour
token, held in memory only, and both go only to Garmin.

Garmin's API does not allow cross-origin browser requests (verified: preflight
and credentialed fetches fail from any web page), so the app calls it through
the local dev/preview server at the same-origin `/garmin-api` prefix, which
forwards requests verbatim and logs nothing. This feature needs `npm run dev`
or `npm run preview`; a statically hosted copy has nowhere to forward the
request.

Two measured sources are combined, never merged in overlapping time:

- **Recorded activities** overlapping the log are downloaded
  (`/download-service/files/activity/{id}`) and contribute their per-second
  heart-rate records. This is the only source of dense heart rate; a
  3-minute race window yields about 180 samples if the watch was recording.
- **Continuous wrist heart rate** (`/wellness-service/wellness/dailyHeartRate`,
  typically minute-level spacing) fills the rest of the window.

Because the API's dates are user-local calendar days and the timezone is
unknown, requests are widened by one day on each side and samples are filtered
to the exact recorded window afterwards. Activity samples win where both
sources exist (same wrist sensor, denser recording). Gaps stay gaps; nothing
is interpolated, held, or filled. If the log already contains heart-rate
samples, nothing is overwritten.

Exports carry the samples at their own recorded timestamps: FIT writes native
`heart_rate` record fields (readable by VIRB Edit; Insta360 Studio display is
unverified), RaceRender CSV adds a `Heart Rate (bpm)` column with blanks where
no measurement exists, and GPX writes standards-compliant `gpxtpx:hr` only
where a sample shares a track point's exact time (rare for asynchronous wrist
measurements) plus every sample in the lossless `citius:channels` extension.

## Timing and compatibility

`telemetry time = video time + offset`

`export UTC = video frame-zero UTC + telemetry time − offset`

The same offset drives preview readings and downloads. Device timestamps are
estimates unless there is a recorded alignment relationship. Confirm an event
visually, especially when recording clocks differ. This tool applies a constant
offset; it does not repair speed changes, removed sections, or clock drift over
long recordings. Playback follows the browser's decoded frames. The trace
interpolates only between nearby recorded samples; exports contain measured
samples without resampling, held values, or fabricated fractions.

Motion matching reads the indexed Insta360 IMU trailer in chunks of at most
about 1.8 MB and averages it into 200 ms bins inside the worker. It searches
±120 seconds, requires a distinct correlation peak and at least two consistent
moving sections, and rejects stationary, repetitive, or insufficient motion.
The derived traces establish alignment only and are never exported as sensor
measurements. Supported raw and double-axis IMU trailers need the video's
first-frame timestamp. A rigid camera mount and recorded GPS heading/speed are
required. Missing metadata falls back to the other clock estimates.

For the supplied November 6 recording, the automatic match is **+5.750 s**,
correlation **0.809**, conservative estimated uncertainty **at least 500 ms**. Bluetooth media probes
were all zero; their command-event fallback of +3.570 s preceded actual first-frame
motion by about 2.18 s. Camera command acknowledgement is not frame acquisition.
The user subsequently matched a RaceRender data event at 63.634 s to video
63.971 s. That recording-specific 0.337 s data delay yields **+5.413 s** and is
saved separately in the `-editor` exports and settings. It is not a general
correction for other sessions. Initial 163 ms peak statistics understated absolute
accuracy because GPS course filtering and editor delay were not included.
See `test/video-motion.test.ts` for the local regression.

The stop-time estimate is `stopCapture + 0.15 s − video length`. It is used only
when camera-clock and motion alignment are unavailable, and only if it falls
between `startCapture` and shortly after the camera first reported recording.
Trimmed or split videos and recordings the camera ended itself fail that check
and use the start command. The 0.15 s stop delay is approximate: the one session
with a camera-clock reference (Ace Pro, November 14) measured 0.20 s. GoPro logs
its stop event after a blocking call, so it is excluded.

GPX/FIT need the UTC timestamp your destination editor assigns to video frame
zero. The editable clock initially uses MP4/MOV creation metadata as an estimate.
GoPro HERO7 MP4 `mvhd` creation metadata stores local camera time without a
timezone; when outdoor GoPro GPMF `GPSU` (`GPSF >= 2`) is present, Citius Align
derives true GNSS UTC for frame zero, and otherwise resolves local `mvhd` time
using the timezone logged by Citius's `setLocalTime` event.
Insta360 field 36 is a first-GPS timestamp and is not assumed to be frame-zero
UTC. Field 62 selects raw IMU samples; field 42 is FlowState. Enter a different clock if your editor uses
one. Missing clocks need manual entry; CSV needs no UTC clock.

Setting the camera to phone time is a separate capture operation. It does not
establish the first-frame timestamp or calibrate subsecond RTC phase. The Android
app now calls `setLocalTime` while idle on BLE connection and immediately before
starting a new recording, recording the Unix-second payload, timezone in seconds,
before/after phone UTC and monotonic times, result, and API resolution in the log.
The clock is never rewritten during an existing recording. Frame-level accuracy
still needs an observed camera/phone clock relationship; motion correlation remains
an estimate. Phone wall time and GNSS UTC must not be silently treated as equal:
they differed by roughly 2.03 seconds in the supplied November 6 session.

Browser exports retain only measurements within the video window and preserve
their video-relative times. FIT also carries a native frame-zero timestamp.
Clock-only and camera-event source rows do not become measurement rows in any
corrected CSV. Keep the original unified log: its GNSS references remove receiver
arrival delays and are necessary for alignment. Empty cells for asynchronously
sampled measurements remain empty.

The browser and CSV speed output use **mph**. GPX/FIT speed fields retain their
required m/s units. Set **Imperial** in Insta360 Studio's Stats → Adjustments,
or **Statute** in VIRB Edit's unit settings; FIT also includes the statute
display preference. FIT includes both legacy and enhanced speed, complete GPS
metadata, and native calibrated acceleration X (longitudinal) / Y (lateral) in g.
Citius records GPS-derived acceleration, not an IMU measurement; Z is absent.
GPX uses Garmin TrackPointExtension v2 for speed/course and the Garmin
`gpxacc:AccelerationExtension` (g) for VIRB Edit; Insta360 Studio ignores it. FIT adds raw X/Y/Z
counts and a 3D sensor calibration message, which VIRB Edit requires before it reads
`accelerometer_data`. Z is an unmeasured 0 g in both. Verify with VIRB Edit's
`GMetrixConverter.exe -i file -a`, which must list `eAcceleration`. Studio's FIT acceleration
display has not been verified. Studio separately saves both the enabled widgets and
the units in each dashboard. Its Imperial setting is `measureUnit: "british"`;
neither importing a file nor converting its numeric speed enables the gauge or
changes that display setting.

Sparse GPS intervals are reported in the sync report and retained as timestamp
gaps and Citius gap extensions. They do not automatically create GPX segments:
an inferred 0.6-second interpolation limit was previously splitting the November
6 recording into 228 segments. Only explicit track breaks imported from a source
file split the exported track. The source contains real missing-fix intervals
up to 4.1 seconds; the exporter neither reconstructs nor zero-fills them.

**RaceRender CSV** downloads use the native layout documented at
https://racerender.com/Developer/DataFormat.html: `# RaceRender Data`, `Time`
in video-relative seconds, `Latitude`, `Longitude`, `Altitude`, `MPH`, `Heading`,
and acceleration `X` (forward acceleration/braking) / `Y` (side-to-side cornering)
in g. These are acceleration channel names, not coordinates. The same samples
also have readable aliases `Acceleration / braking (g)` and `Cornering acceleration (g)`
for the field picker. GPS and OBD update flags
identify asynchronous measurements; OBD fields use the ` *OBD` suffix. Only
available channels are included. Values are never held or filled onto another
sensor's rows. The supplied working RaceChrono CSV uses a different supported
import layout with separate names, units, and device rows; it is covered by a
regression test that maps its readings to the native RaceRender layout.

| Format | Output                                                                                                                                                                                       |
| ------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| GPX    | Positions, corrected millisecond UTC timestamps, elevation, Garmin speed/course extensions, and custom Citius acceleration. Explicit source breaks become segments; sparse intervals stay timestamp gaps and are reported. |
| FIT    | Standard GPS/fitness fields, native GPS millisecond timestamps, exact Float64 timing and measured sensor developer fields, and segment markers. Asynchronous sensors retain their own times. |
| CSV    | Video-relative `Time`, conventional GPS column names, and sensor columns. Missing readings stay blank. Repeated timestamps are retained.                                                     |

Whole-second FIT files cannot recover lost fractions. Unsupported original
messages and fields are reported rather than reconstructed. Editors vary in
support for extensions, developer fields, subsecond timing, and CSV mappings;
validate downloads in your selected editor. Activity-platform compatibility
is not guaranteed.

Video inspection reads bounded MP4/MOV metadata and the Insta360 trailer.
Playback depends on browser/OS codecs. H.264 MP4 is a useful fallback when HEVC
or proprietary footage cannot play. Timing inspection and export still work
without video decoding. GoPro telemetry and other camera-specific clock formats
are not inferred.

## Build and future hosting

```powershell
npm run build
npm run preview
```

The production site is **`output/web/`**. Preview it at
**http://127.0.0.1:4173/**; ES modules/workers need HTTP, rather than opening
`index.html` as a file. Relative asset paths support hosting in a subdirectory.

The build can later be served by a static HTTPS host with JavaScript module
MIME types and same-origin worker access. No site has been published by this
rewrite. Visitors would still process files locally; hosting the webpage does
not require uploading large videos.

`src/alignment/` contains in-memory parsing, alignment, metadata inspection,
and exports, separate from `web/src/` UI and file selection. The core can be
reused by a future server adapter if hosted processing becomes useful.

## Verify

```powershell
npm test
npm run build
# With npm run dev in another terminal and Chrome or Edge installed:
npm run test:browser
```

Tests cover fractional FIT timing, GPX segments, duplicate timestamps,
asynchronous sensors, saved native projects, offset direction, malformed files,
and Garmin SDK decoding of generated FIT files. The local browser suite uses
the supplied November 5 sample files and `test/fixtures/source.mp4` H.264
fixture. It checks playback, downloads, settings, mobile layouts, and absence
of upload requests. Override `ALIGN_URL` or `ALIGN_BROWSER` for a different
preview URL or Chromium executable. Artifacts go to `output/web-qa/`.

The older Node CLI remains available for reference:

```powershell
node src/cli.ts inspect path/to/session.csv
node src/cli.ts sync path/to/session.csv --video path/to/video.mp4 --time-offset 3.275 --out-gpx aligned.gpx --out-fit aligned.fit --out-racerender aligned.csv
```

The CLI uses the original CSV conversion modules and needs ffprobe for video
inspection. The browser uses `src/alignment/` and has no FFmpeg dependency.
# Camera diagnostic metadata

Android session CSVs may include `camera_sync` rows with a measured
camera-minus-phone offset, media-clock unit, phone UTC and monotonic probe
brackets, uncertainty, and status in `detail`. The web importer retains these
calibrations and can apply them to the video's first-frame media timestamp
when regular camera-clock probes are unavailable. This is a media-clock
mapping, not a camera wall-time verification or an adjustment to MP4 creation
UTC. Clock writes and failed checks invalidate previous calibration; stale
pre-session checks are ignored. Calibration evidence is retained in export
reports. Existing embedded timing and valid camera-clock probes take priority.


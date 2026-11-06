# Citius (Android)

A single Android app for track sessions. It logs a Bluetooth GPS, controls an
Insta360 Ace Pro, and logs OBD-II data from an ELM327 adapter. Native Kotlin,
programmatic Views, no Compose. Package `com.citius`, minSdk 28, target/compile SDK 36.

## What it does

- **GPS**: a paired Bluetooth Classic SPP/NMEA receiver (tested with a Dual
  XGPS160). Rejects bad checksums, no-fix RMC, bad timestamps, and impossible
  coordinates. Shows the RMC rate and the rate of distinct sub-second GPS
  timestamps, and reports "10 Hz VERIFIED" after 3+ s at 9+ unique timestamps/s.
- **Camera**: an Insta360 camera controlled over **BLE only** (no camera Wi-Fi)
  through Insta360 Android SDK 2.1.5. CONNECT CAMERA scans for 10 s, then you
  pick the camera. Recording starts and stops with the log. The camera's
  recording state is read back every 1.5 s.
- **OBD-II**: a paired Bluetooth Classic ELM327 (PIN-paired). Uses automatic
  protocol selection and discovers supported Service 01 PIDs (00/20/40/...)
  from every ECU. It then polls the decodable PIDs from the
  [Wikipedia OBD-II PID table][obd-pids] (`ObdPids.kt`), at three rates:
  - driving channels (RPM, speed, throttle, pedal, load, MAF, torque) every cycle
  - temperatures, trims, and pressures every 2 s
  - counters every 30 s

  Shows the measured rate per PID. After 5 failed replies in a row, a PID is
  shown as `n/a` and dropped. Bit-encoded or enumerated PIDs are not decoded.
  The per-PID rate depends on the adapter, the ECU, and how many PIDs the car
  supports. It is **not** promised to reach 10 Hz.
- **Map**: follows the GPS on OpenStreetMap tiles in a WebView. The route is
  kept in memory only.

## Session logs

**START LOG** creates a session folder, keeps the screen on, and starts camera
recording if a camera is connected. **STOP LOG** stops the camera and closes
the files. GPS and OBD are written only while logging. Each folder is
`Android/data/com.citius/files/sessions/<yyyyMMdd-HHmmss>/`:

| File | Contents |
|---|---|
| `<session>.fit` | Garmin VIRB X compatible FIT activity file with 10 Hz `gps_metadata`, `record`, `obdii_data`, and `camera_event` messages |
| `<session>.csv` | Unified chronological CSV combining GPS fixes, OBD-II channels, and camera start/stop events |
| `session.txt` | wall-clock and monotonic anchor, app, phone, connected devices |
| `nmea.csv` | every raw NMEA sentence received |
| `gps.csv` | validated RMC fixes: GPS UTC, latitude, longitude, speed, plus derived lateral/longitudinal acceleration (m/s² and g) |
| `obd.csv` | one row per decoded channel: PID, channel, value, unit, request latency |
| `camera.csv` | phone timestamps before and after each start/stop SDK call, with outcome |
| `clock.csv` | clock reference points: camera media-clock probes and GNSS UTC↔phone-clock pairs |
| `events.csv` | connection and status messages from GPS, OBD, and camera |

Tap **EXPORT / EMAIL** in the app header after stopping a session to share or
email both `<session>.fit` and `<session>.csv` (or either file individually)
via Android's share sheet or email client. **Export RaceRender .CSV** builds
`<session>-racerender.csv` from the unified CSV in
[RaceRender's data format](https://racerender.com/Developer/DataFormat.html):
`Time` in seconds since log start, `GPS_Update`, position, altitude, speed (MPH),
heading, `X`/`Y` g (longitudinal/lateral, derived from GPS), `OBD_Update`, and one
`*OBD` column per OBD channel. Camera start/stop times are listed as `#` comment
lines to help sync video.

Every row has `elapsed_ns`, the phone's monotonic `elapsedRealtimeNanos`
clock, which all files share. `phone_utc_ms` is derived from the single anchor
in `session.txt`, so it does not jump if the phone changes its clock. Camera
call timestamps show when the phone called the SDK. They are **not** when the
first video frame was captured — instead the log carries two clock
references so the overlay can align video exactly:

- `camera_clock` rows (and `clock.csv` kind `camera`) record probes of the
  camera's media clock via `fetchMediaTime`, bracketed by phone timestamps
  with the round-trip time in `probe_rtt_ms`; five run right after recording
  starts, one every ~10 s while recording, five right before stopping. The
  video's first-frame timestamp is read from the MP4 trailer, so the overlay
  maps it onto `elapsed_ns` — no manual offset needed.
- `gnss_clock` rows (and `clock.csv` kind `gnss`) pair each phone-GPS fix's
  `elapsedRealtimeNanos` with the receiver's own UTC (`gnss_utc_ms`) and its
  reported `clock_uncertainty_ms`. That lets the overlay retime GPS samples
  from Bluetooth arrival time (which lags and jitters) to true GNSS time.

Both are written only to the unified CSV and `clock.csv`, never to the FIT
file. The unified CSV ends with four extra columns for them:
`camera_media_time,probe_rtt_ms,gnss_utc_ms,clock_uncertainty_ms`.

To copy the logs to a PC:

```powershell
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" pull /sdcard/Android/data/com.citius/files/sessions .
```

## Autocross sessions

**AUTOCROSS** opens a course setup dialog separate from manual **START LOG**
(the two modes are mutually exclusive). For each of the start and finish
gates you set:

- the gate center, either from the current GPS position (requires a fix
  younger than 2 seconds) or by panning/zooming the map under a crosshair and
  tapping **USE CENTER**;
- the heading — the direction of travel in degrees clockwise from north
  (optionally captured from a fresh moving GPS course);
- the gate width in meters (default 10).

The record buffer (default 3.048 m = 10 ft) sets two extra parallel gates: one
before the start line and one after the finish line. **ARM SESSION** creates a
flat session folder `autox-<yyyyMMdd-HHmmss>` immediately and stays armed
until **END SESSION**:

- crossing the pre-start gate opens a `run-NNN` log (`.fit`, `.csv`, and
  `run-NNN-*` tables) and starts camera recording;
- crossing the start line starts the timer; crossing the finish line stops
  it. Both times are interpolated between GPS samples using the fix's own GPS
  UTC clock, and the duration excludes the buffers;
- crossing the post-finish gate stops recording and closes the run log; the
  next approach starts the next run.

`runs.csv` in the session folder summarizes every run (GPS start/finish
times, duration, `completed`/`aborted` status). Ending the session mid-run
still saves the run with `aborted` status — or `completed` if the finish line
was already crossed. `course.txt` stores the course geometry, and the last
course is remembered between app launches. Gate positions are fixed while
armed. Export options offer the whole session (run files plus `runs.csv`),
individual runs, per-run RaceRender CSV, and a run results list.

Times are **GPS-derived estimates, not official timing**. BLE camera latency,
GPS position error (typically meters at autocross speeds), and the 10 ft
trigger buffer all add uncertainty, and no frame-exact video boundary is
claimed. Fixes with stale (>2 s), duplicated, or backward GPS timestamps are
never bridged into inferred crossings.

## Build

Requires the Android SDK and the Android Studio JBR (system Java 26 is too new).
From this folder in `cmd`:

```bat
set "JAVA_HOME=C:\Program Files\Android\Android Studio\jbr"
set "ANDROID_HOME=%LOCALAPPDATA%\Android\Sdk"
gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`. Install it with
`adb install -r` or from Android Studio.

The Insta360 SDK (`com.arashivision.sdk:sdk-camera:2.1.5`) comes from
Insta360's authenticated Maven repository. This machine's Gradle cache already
has it. On a fresh machine, set `insta360MavenUser` / `insta360MavenPassword` in
`~/.gradle/gradle.properties`, or set `INSTA360_MAVEN_USER` /
`INSTA360_MAVEN_PASSWORD`. Never commit them.

## Use

1. Pair the GPS and the ELM327 in Android Bluetooth settings. The app does not
   pair them. The Ace Pro is found by the app's own BLE scan.
2. Grant Nearby devices. Android 9-11 asks for Location instead, and Location
   must be on for the BLE scan.
3. Connect GPS, CAMERA, and OBD in any order. Turn the ignition on before OBD
   discovery. The app retries until an ECU answers.
4. Tap **START LOG** before the session and **STOP LOG** after it, or set up
   and arm an autocross course with **AUTOCROSS** / **END SESSION**.

## Limits

- Logging runs in the foreground activity with the screen kept on. It is not a
  background service, so closing the app ends the session.
- One SDK-controlled camera at a time. No camera Wi-Fi, file download, or
  frame-accurate sync.
- No automatic reconnect. Only Bluetooth Classic SPP is supported for GPS and
  OBD. Some ELM327 clones handle commands unreliably.
- Never fabricate channels the car does not report (see `docs/ai-race-coach-plan.md`).

## Layout

```
app/src/main/java/com/citius/
  MainActivity.kt        UI, permissions, wiring, session start/stop
  SessionLog.kt          per-session CSV writer on a background thread
  BluetoothGpsClient.kt  SPP NMEA reader
  NmeaParser.kt          RMC/GGA parsing, GPS rate meter
  Elm327Client.kt        ELM327 session (init, PID discovery, reads) + polling loop
  ObdPids.kt             Service 01 PID table, response parsing, scheduler
  InstaCamera.kt         Insta360 SDK BLE control and timing hooks
  AutocrossTiming.kt     gate-crossing run timer on GPS fixes (JVM-testable)
  AutocrossSession.kt    flat autocross session folder (course.txt, runs.csv)
  CameraReconciler.kt    single-flight camera desired-state reconciler
app/src/main/assets/map.html
docs/                    roadmap and hardware measurements
```

[obd-pids]: https://en.wikipedia.org/wiki/OBD-II_PIDs

# Citius (Android)

A single Android app for track sessions. It logs a Bluetooth GPS, controls an
Insta360 Ace Pro or GoPro HERO7 Black, and logs OBD-II data from an ELM327 adapter. Native Kotlin,
Jetpack Compose Material 3 recorder and telemetry dashboards, with themed native
Views for equipment setup, session dialogs, and GPS gate picking.
Package `com.citius`, minSdk 28, target/compile SDK 36.

## Download

When a build is published, download the APK from the [GitHub Releases page](https://github.com/glebulon/citius/releases).
The project currently configures a debug build only; its APK is intended for
testing. It is not a production-signed release build.

### Cockpit interface

The launcher is the actual recorder dashboard: service-owned session timing,
GPS speed/sample rate/satellites, equipment connections, tracks, recorded sessions,
and analysis. **DAYLIGHT / CARBON** switches the persistent app-wide palette,
including device setup, session dialogs and map controls. Recording continues in
the existing service across a theme change.

**ANALYZE** opens recorded-session/imported-CSV telemetry in the cockpit layout:
elapsed split and real sector cards, GPS speed heatmap, speed/reference/delta and
recorded accelerator pedal charts, sector jumps, and a pinned replay slider.
Choose a lap with the lap selector and the comparison with the reference pill.
The full comparison table retains sector, summary, split and channel modes.
Source notes explain analysis limitations and derived metrics.

All scrubbing uses normalized recorded distance. Replay follows recorded elapsed
time and suspends in the background. There is no demo entry or generated vehicle
data. Missing channels remain blank: brake pressure and gear are unavailable in
the current telemetry model, and GPS deceleration is labeled as a proxy rather
than brake input. Cyan/orange deltas include arrows and signs, best sectors use a
star and text, reference speed is dashed, and numbers use tabular numerals.
Small colored text is adjusted for contrast against the cockpit surfaces.

## What it does

- **GPS**: a paired Bluetooth Classic SPP/NMEA receiver (tested with a Dual
  XGPS160). Rejects bad checksums, no-fix RMC, bad timestamps, and impossible
  coordinates. Shows the RMC rate and the rate of distinct sub-second GPS
  timestamps, and reports "10 Hz VERIFIED" after 3+ s at 9+ unique timestamps/s.
- **External camera** starts and stops with the log or timed run. In **CONNECT CAMERA**,
  choose **Insta360** or **GoPro HERO7 Black** for the 10-second BLE scan (pair the
  HERO7 once via *Preferences → Connections → Connect Device → GoPro App*). Citius
  picks the right transport for each camera and polls recording state every 1.5 seconds.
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

**START SESSION** lets you continue an existing session or start a new log,
track-day, or autocross session. **END SESSION** stops recording and closes the
session files. GPS and OBD are written while a session is active. Each folder is
`Android/data/com.citius/files/sessions/<yyyyMMdd-HHmmss>/`:

Manual logs and armed autocross/track-day sessions are owned by a foreground
service. GPS, OBD, timing and Insta360 control continue when minimized or the
screen is locked. The recording notification opens the app and has a **Stop**
action that ends the session and waits for camera finalization. Allow
notifications to keep this control visible. Location must be enabled and
precise location permission granted before starting.

Phone-camera video is foreground-only in this first implementation: leaving
the activity stops and finalizes its MP4 while the other sources continue.
Returning restores the aiming preview; phone video starts again with the next
run/log. It does not overwrite or append to the current run's MP4.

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

Open **SESSIONS** after a session ends and choose **EXPORT** to share its files
via Android's share sheet. The unified `<session>.csv` carries every channel
plus the clock references the PC needs.
Downstream formats (RaceRender CSV, GPX, synced CSV) are produced on the PC by
the Citius Align web tool (`citius-align/`), which also needs the video file to
compute sync.

Every row has `elapsed_ns`, the phone's monotonic `elapsedRealtimeNanos`
clock, which all files share. `phone_utc_ms` is derived from the single anchor
in `session.txt`, so it does not jump if the phone changes its clock. Camera
call timestamps show when the phone called the SDK. They are **not** when the
first video frame was captured — instead the log carries two clock
references so Citius Align can align video exactly:

- `camera_clock` rows (and `clock.csv` kind `camera`) record probes of the
  camera's media clock via `fetchMediaTime`, bracketed by phone timestamps
  with the round-trip time in `probe_rtt_ms`; five run right after recording
  starts, one every ~10 s while recording, five right before stopping. The
  video's first-frame timestamp is read from the MP4 trailer, so the tool
  maps it onto `elapsed_ns` — no manual offset needed.
- `gnss_clock` rows (and `clock.csv` kind `gnss`) pair each phone-GPS fix's
  `elapsedRealtimeNanos` with the receiver's own UTC (`gnss_utc_ms`) and its
  reported `clock_uncertainty_ms`. That lets the tool retime GPS samples
  from Bluetooth arrival time (which lags and jitters) to true GNSS time.

Both are written only to the unified CSV and `clock.csv`, never to the FIT
file. The unified CSV ends with four extra columns for them:
`camera_media_time,probe_rtt_ms,gnss_utc_ms,clock_uncertainty_ms`.

To copy the logs to a PC:

```powershell
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" pull /sdcard/Android/data/com.citius/files/sessions .
```

## Autocross sessions

## Camera clock diagnostics

Run finalization is separate from ending an armed session. After a
finished run stops recording, entering staging opens the next run log and starts
the camera again. Only END SESSION disarms the session. Closed runs can be
examined and exported between runs. If camera Stop cannot be confirmed within
30 seconds, telemetry closes and remains exportable; the session stays armed,
but staging waits for camera recovery. CAMERA STOP UNCONFIRMED persists across
app restarts until a connected camera reports idle.

Insta360 connections stay on BLE unless USE WIFI TRANSPORT is selected while idle.
Losing the camera WiFi invalidates its Android network handle; recovery tries
BLE rather than opening sockets repeatedly on the expired handle.

Camera diagnostics includes RECORDING TEST UTILITY. It can scan/connect, start,
queue Stop behind Start, retry, select minimal/production traffic, toggle GPS,
preview, clocks and periodic polling, log observations, and save/share test logs.
It uses the same service and recording command queue as real sessions. Test logs
live under `Android/data/com.citius/files/camera-tests/`. Debug APKs additionally
provide a shell-only ADB entry; see [the live test instructions](docs/2026-11-13-session-lockup.md).

Unified CSVs now include `source=lap` rows with exact interpolated GPS start and
finish boundaries and the GPS-derived duration. Citius Align retains them in
native RaceRender CSV, GPX extensions and FIT lap summaries; staging labels
alone never establish a timing start. Recorded acceleration uses positive
longitudinal for speeding up and positive lateral for turning right.

Tap **DIAGNOSTICS** beside the camera status to check the phone UTC time,
camera media-clock reading, measured camera-minus-phone offset, read latency,
uncertainty, and sync status. **CHECK CLOCK NOW** only reads the clock;
**SET CAMERA TO PHONE TIME** sends phone time while the camera is idle.
The SDK cannot read back the camera's wall clock, so the menu distinguishes
phone time sent from a measured media-clock mapping. Zero, frozen, unknown-unit,
and failed readings do not establish synchronization. Checks older than 30 s
are labeled stale.

Session CSVs include `source=camera_sync` metadata with the signed offset,
clock kind/unit, phone UTC and monotonic probe brackets, uncertainty, and status.
Checks made during recording are exported automatically; a recent pre-session
check is also captured when logging starts. The web alignment app can apply
this mapping to a matching video media timestamp. It never treats the media
clock as the camera's displayed date/time.

## Autocross course setup

Choose **New autocross course...** from **START SESSION** to configure a course.
Manual logging and timed sessions are mutually exclusive. For each of the start
and finish gates you set:

- the gate center, either from the current GPS position (requires a fix
  younger than 2 seconds) or by panning/zooming the map and tapping **SAVE**;
- the travel direction by rotating the map with two fingers or the rotation
  buttons until the course goes toward the upward arrow;
- the gate width in meters (default 10), with a slider and a live line preview
  on the map, or a numeric width in the setup dialog.

Set a **STAGING AREA** where you wait before the start, with its position and
radius on the map. Entering this circle starts telemetry and camera recording,
including when already stationary inside it when arming. **STAGE NOW** also
starts recording manually before a run. The timer waits for the start line.
The finish buffer (default 3.048 m = 10 ft) controls how far past the finish
recording continues. **ARM SESSION** creates a
flat session folder `autox-<yyyyMMdd-HHmmss>` immediately and stays armed
until **END SESSION**:

- staging opens a `run-NNN` log (`.fit`, `.csv`, and
  `run-NNN-*` tables) and starts camera recording;
- crossing the start line starts the timer; crossing the finish line stops
  it. Both times are interpolated between GPS samples using the fix's own GPS
  UTC clock, and the duration excludes the buffers;
- crossing the post-finish gate stops recording and closes the run log; the
  next visit to staging starts the next run, after camera finalization.

`runs.csv` in the session folder summarizes every run (GPS start/finish
times, duration, `completed`/`aborted` status). Ending the session mid-run
still saves the run with `aborted` status — or `completed` if the finish line
was already crossed. `course.txt` stores the course geometry, and the last
course is remembered between app launches. Gate positions are fixed while
armed. Export options offer the whole session (run files plus `runs.csv`),
individual runs, and a run results list.

Times are **GPS-derived estimates, not official timing**. BLE camera latency,
GPS position error (typically meters at autocross speeds), and camera startup
time all add uncertainty. Stage early and check CAMERA RECORDING before
launching; no frame-exact video boundary is
claimed. Fixes with stale (>2 s), duplicated, or backward GPS timestamps are
never bridged into inferred crossings.

## Build

Requires Android Studio (including Android SDK 36) and JDK 17. From this folder
in a terminal:

```bat
gradlew.bat :app:assembleDebug
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`. Install it with
`adb install -r app/build/outputs/apk/debug/app-debug.apk` or from Android
Studio. To run the unit tests, use `gradlew.bat :app:testDebugUnitTest`.

The Insta360 SDK (`com.arashivision.sdk:sdk-camera:2.2.6`) is fetched from
Insta360's Maven repository. If your account requires repository credentials,
set `insta360MavenUser` / `insta360MavenPassword` in your user-level
`~/.gradle/gradle.properties`, or set `INSTA360_MAVEN_USER` /
`INSTA360_MAVEN_PASSWORD` in the environment. Never commit these credentials.

## Use

### GoPro HERO7 Black

1. Power on the HERO7 with an SD card installed and enable wireless connections in
   **Preferences → Connections**. For the first pairing only, open
   **Connect Device → GoPro App** on the camera so it accepts a new Bluetooth bond.
2. In Citius equipment setup choose **CONNECT CAMERA → GoPro HERO7 Black**, pick the
   camera from the BLE scan, and accept the pairing prompt on first use. Citius checks
   the camera model and serial over the GoPro BLE service before showing it as
   connected. All recording control and clock sync then run over Bluetooth, so the
   phone keeps its normal Wi-Fi and cellular connections.
3. Start and stop a log, or stage and finish a timed run. Citius selects normal
   video mode and waits for the camera to report encoding on Start and idle on Stop.
   To check the setup without a run, use **DIAG → RECORDING TEST UTILITY**.

Wi-Fi control ([legacy Wi-Fi commands](https://github.com/KonradIT/goprowifihack/blob/master/HERO7/HERO7-Commands.md))
remains in the test utility (`tools/camera-test.ps1 gopro`, `gopro-pull`) for
diagnostics and pulling clips. The USB cable to a PC is outside the
recording-control path. Command timestamps go into the session CSV. Frame-level
GoPro video alignment lives in `citius-align` (GPMF `gpmd` gyro/IMU + GPS UTC).

### Other equipment

1. Pair the GPS and the ELM327 in Android Bluetooth settings. The app does not
   pair them. The Ace Pro is found by the app's own BLE scan.
2. Grant Nearby devices. Android 9-11 asks for Location instead, and Location
   must be on for the BLE scan.
3. Connect GPS, CAMERA, and OBD in any order. Turn the ignition on before OBD
   discovery. The app retries until an ECU answers.
4. Tap **START SESSION**, choose a log or timed session, then tap **END SESSION**
   when finished.

## Limits

- Background recording still needs real-device validation with the screen
  locked and Bluetooth equipment connected. Force-stop or process death can
  truncate a log and leave an external camera recording; automatic recovery
  has not been implemented. Swiping away the task keeps an active service.
- One external camera at a time alongside the optional phone camera. External video
  stays on the camera's card.
- No automatic reconnect. Only Bluetooth Classic SPP is supported for GPS and
  OBD. Some ELM327 clones handle commands unreliably.
- Never fabricate channels the car does not report (see `docs/ai-race-coach-plan.md`).

## Layout

```
app/src/main/java/com/citius/
  MainActivity.kt        UI, permissions, bound recorder client
  SessionService.kt      foreground recording, device connections, timing, finalization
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
citius-align/            Citius Align web app: video/telemetry alignment and
                         corrected GPX/FIT/CSV exports (see citius-align/README.md)
```

[obd-pids]: https://en.wikipedia.org/wiki/OBD-II_PIDs

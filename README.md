# Citius (Android)

A single Android app for track sessions and other moving activities such as
biking or skiing. It logs phone-internal GNSS or a Bluetooth GPS receiver,
controls an Insta360 Ace Pro or GoPro HERO7 Black, can record an optional
phone-camera view alongside the external camera, and logs OBD-II data from an
ELM327 adapter. The synchronized video and telemetry can be exported for use in
overlay-video tools. Native Kotlin, Jetpack Compose Material 3 recorder and
telemetry dashboards, with themed native Views for equipment setup, session
dialogs, and GPS gate picking.
Package `com.citius`, minSdk 28, target/compile SDK 36.

## Install

Download the latest signed APK from the [Releases page](../../releases) and sideload it onto your Android phone (you may need to allow installs from unknown sources). Updates install over previous versions because all releases are signed with the same key.
## Download

When a build is published, download the APK from the [GitHub Releases page](https://github.com/glebulon/citius/releases).
The project currently configures a debug build only; its APK is intended for
testing. It is not a production-signed release build.

## Cockpit interface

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

- **GPS**: phone-internal GNSS or a paired Bluetooth Classic SPP/NMEA receiver
  (tested with a Dual XGPS160). The external-receiver path rejects bad checksums,
  no-fix RMC, bad timestamps, and impossible coordinates. Shows the fix rate and
  the rate of distinct sub-second GPS timestamps, and reports "10 Hz VERIFIED"
  after 3+ s at 9+ unique timestamps/s when the source supports it.
- **External camera** starts and stops with the log or timed run. In **CONNECT CAMERA**,
  choose **Insta360** or **GoPro HERO7 Black** for the BLE scan (pair the HERO7
  once via *Preferences → Connections → Connect Device → GoPro App*). Citius picks
  the right transport for each camera and polls recording state every 1.5 seconds.
- **OBD-II**: a paired Bluetooth Classic ELM327 (PIN-paired). Uses automatic
  protocol selection and discovers supported Service 01 PIDs (00/20/40/...)
  reported by the vehicle. It then polls the decodable PIDs from the
  [Wikipedia OBD-II PID table][obd-pids] (`ObdPids.kt`), at three rates:
  - driving channels (RPM, speed, throttle, pedal, load, MAF, torque) in a fast round-robin
  - temperatures, trims, and pressures about every 2 s
  - counters and mostly static values about every 30 s

  Shows the measured rate per PID. After 5 failed replies in a row, a PID is
  shown as `n/a` and dropped. Bit-encoded or enumerated PIDs are not decoded.
  The per-PID rate depends on the adapter, the ECU, and how many PIDs the car
  supports. It is **not** promised to reach 10 Hz. OBD-II logging is implemented
  but currently untested on a real vehicle.
- **Map**: follows the GPS on OpenStreetMap tiles in a WebView. The route is
  kept in memory only.

## Session logs

**START SESSION** lets you continue an existing timed session or start a new
log, track-day, or autocross session. **END SESSION** stops recording and closes
the session files. GPS and OBD are written while a session is active. Manual log
folders are named `session-yyyyMMdd-HHmmss`; timed session folders are named
`race-<track-slug>-yyyyMMdd-HHmmss` under
`Android/data/com.citius/files/sessions/` (with a numeric suffix if needed).
Manual logs use the folder name as their file stem; timed runs use `run-NNN`.

Manual logs and armed autocross/track-day sessions are owned by a foreground
service. GPS, OBD, timing and external-camera control continue when minimized or
the screen is locked. The recording notification opens the app and has a
**Stop** action that ends the session and waits for camera finalization. Allow
notifications to keep this control visible. Precise location permission is
required before starting; phone GNSS and its clock references also require
Location to be enabled.

Phone-camera video is foreground-only in this first implementation: leaving
the activity stops and finalizes its MP4 while the other sources continue.
Returning restores the aiming preview; phone video starts again with the next
run/log. It does not overwrite or append to the current run's MP4. Phone videos
are saved in `DCIM/Citius`; small `<stem>.mp4.uri` link files in the session
folder identify them for export.

In a timed session folder, auxiliary per-run tables carry the `run-NNN-` prefix
(`run-001-gps.csv`, `run-001-clock.csv`, and so on). In a manual log they are
unprefixed:

| File | Contents |
|---|---|
| `<stem>.csv` | Unified chronological CSV combining GPS fixes, OBD-II channels, camera/clock references, and lap markers |
| `session.txt` / `<stem>.txt` | wall-clock and monotonic anchor, app, phone, connected devices (`session.txt` for manual logs; `run-NNN.txt` for timed runs) |
| `nmea.csv` | every raw NMEA sentence received from an external receiver |
| `gps.csv` | validated fixes: GPS UTC, latitude, longitude, speed, plus derived lateral/longitudinal acceleration (m/s² and g) and lap index |
| `obd.csv` | one row per decoded channel: PID, channel, value, unit, request latency |
| `camera.csv` | phone timestamps before and after camera SDK calls, with outcome |
| `clock.csv` | clock reference points: camera media-clock references and GNSS UTC↔phone-clock pairs |
| `events.log` | connection and status messages from GPS, OBD, camera, and timing |
| `gps-bytes.csv` | bounded raw external-GPS byte evidence, written only by debug builds |

Open **SESSIONS** after a session ends and choose **EXPORT**. Export choices
share zipped CSV/diagnostic bundles through Android's share sheet; multiple
sessions export as one zip per session, while phone-camera MP4s are shared
directly rather than copied into a zip. External-camera video remains on the
camera card. The Android app intentionally writes CSV logs rather than FIT
files. The unified `<stem>.csv` carries every channel plus the clock references
the PC needs. Downstream formats (corrected GPX/FIT, RaceRender CSV, and synced
CSV) are produced on the PC by the Citius Align web tool (`citius-align/`),
which also needs the video file to compute sync.

The unified CSV and the main telemetry tables use `elapsed_ns`, the phone's
monotonic `elapsedRealtimeNanos` clock. `phone_utc_ms` is derived from the
single wall-clock/monotonic anchor in the metadata file, so it does not jump if
the phone changes its clock. Diagnostic tables have their own formats:
`camera.csv` brackets each call with before/after phone stamps, `clock.csv`
uses before/after or reference stamps, and `events.log` uses elapsed seconds
plus ISO UTC. Camera call timestamps show when the phone called the SDK. They
are **not** when the first video frame was captured — instead the log carries
clock references and camera metadata that Citius Align can use for alignment:

- For Insta360, `camera_clock` rows (and `clock.csv` kind `camera`) record
  probes of the camera's media clock via `fetchMediaTime`, bracketed by phone
  timestamps with the round-trip time in `probe_rtt_ms`; five run right after
  recording starts, then one every ~10 s while recording. On an Insta360 WiFi
  connection, preview-frame media timestamps add higher-rate references. The
  video's first-frame timestamp is read from the MP4 trailer, so the tool maps
  it onto `elapsed_ns` — no manual offset needed when those references are
  usable. GoPro HERO7 does not use this media-clock probe path; it logs its
  1-second local-clock synchronization in `camera.csv`, and Citius Align uses
  embedded GoPro GPMF GPS UTC plus gyroscope motion matching outdoors.
- `gnss_clock` rows (and `clock.csv` kind `gnss`) come from Android's phone
  GNSS location clock, independently of the telemetry GPS source. They pair
  `elapsedRealtimeNanos` with full UTC (`gnss_utc_ms`) and the reported
  `clock_uncertainty_ms`; they do not add position telemetry. Citius Align
  uses them as its preferred UTC↔monotonic clock map when interpreting the GPS
  samples.

Both clock references remain CSV-only alignment metadata; any FIT export is
produced later by Citius Align. The unified CSV ends with five extra columns
for clock/lap metadata:
`camera_media_time,probe_rtt_ms,gnss_utc_ms,clock_uncertainty_ms,lap`.

To copy the logs to a PC:

```powershell
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" pull /sdcard/Android/data/com.citius/files/sessions .
```

## Timed track-day and autocross sessions

Manual logging and timed sessions are mutually exclusive. **START SESSION**
offers saved tracks, **No track — log only**, **New track day...**, and
**New autocross course...**. A timed session stays armed until **END SESSION**.

### Track day

A track-day course has one Start/Finish gate. Recording opens when the car
reaches the Start/Finish approach, or immediately with **START STINT**. The
first actual Start/Finish crossing starts lap 1. Each later crossing ends the
current lap and starts the next; recording continues until
**END SESSION**. Lap boundaries are written as `source=lap` rows and in the
trailing `lap` column of the active run CSV, so one stint can contain multiple
numbered laps without losing the exact crossing times.

### Autocross

An autocross course has separate start and finish gates. Current courses derive
the staging circle behind the start line; its radius is adjustable in the map
view while placing the start gate. Entering staging — including already being
stationary inside it when the session is armed — opens a `run-NNN` log and
starts camera recording. **STAGE NOW** starts recording manually. The timer
still waits for the start line.

Crossing the start line starts the timer; crossing the finish line stops it.
Both times are interpolated between GPS samples using the fix's own GPS UTC
clock, and the duration excludes the recording buffers. Recording stops at the
post-finish gate or after the car has remained stationary post-finish, then the
run log closes. The next visit to staging opens the next run after camera
finalization.

### Course setup and session files

Choose **New track day...** or **New autocross course...** to configure a
course. For each required gate you set:

- the gate center, either from the current GPS position (requires a fix
  younger than 2 seconds) or by panning/zooming the map and tapping **SAVE**;
- the travel direction by rotating the map with two fingers or the rotation
  buttons until the course goes toward the upward arrow;
- the gate width in meters (default 10), with a slider and a live line preview
  on the map, or a numeric width in the setup dialog.

Autocross setup also asks for the finish buffer (default 3.048 m = 10 ft).
**START SESSION** saves the named track and creates a flat session folder
`race-<track-slug>-yyyyMMdd-HHmmss` immediately; **SAVE TRACK** stores the
course for later without starting a session. Saved tracks can be reused, and a
non-lapping start/finish track can be armed as either track-day or autocross.

`runs.csv` summarizes every run or lap (GPS start/finish times, duration, and
`completed`/`aborted` status). Ending the session mid-run still saves it with
`aborted` status — or `completed` if the finish line was already crossed.
`course.txt` stores the course geometry, and the last course drafts are
remembered between app launches. Gate positions are fixed while armed. Export
options offer the whole session, individual runs/stints, run results, and
sector analysis.

Run finalization is separate from ending an armed session. Closed runs can be
examined and exported while the session remains armed. If camera Stop cannot be
confirmed within 30 seconds, telemetry closes and remains exportable; the
session stays armed, but staging waits for camera recovery. CAMERA STOP
UNCONFIRMED persists across app restarts until a connected camera reports idle.

Times are **GPS-derived estimates, not official timing**. BLE camera latency,
GPS position error (typically meters at autocross speeds), and camera startup
time all add uncertainty. Stage early and check CAMERA RECORDING before
launching; no frame-exact video boundary is claimed. GPS gaps longer than 2 s,
duplicated or backward GPS timestamps, implausible jumps, and near-stationary
segments are never bridged into inferred crossings.

## Camera control and diagnostics

Insta360 connections stay on BLE unless USE WIFI TRANSPORT is selected while
idle. Losing the camera WiFi invalidates its Android network handle; recovery
tries BLE rather than opening sockets repeatedly on the expired handle.

Camera diagnostics includes RECORDING TEST UTILITY. It can scan/connect, start,
queue Stop behind Start, retry, select minimal/production traffic, toggle GPS,
preview, clocks and periodic polling, log observations, and save/share test logs.
It uses the same service and recording command queue as real sessions. Test logs
live under `Android/data/com.citius/files/camera-tests/`. Debug APKs additionally
provide a shell-only ADB entry; see [the live test instructions](docs/2026-11-13-session-lockup.md).

Unified CSVs include `source=lap` rows with exact interpolated GPS start and
finish boundaries and the GPS-derived duration. Citius Align retains them in
native RaceRender CSV, GPX extensions and FIT lap summaries; staging labels
alone never establish a timing start. Recorded acceleration uses positive
longitudinal for speeding up and positive lateral for turning right.

Tap **DIAG** beside the camera status for camera-specific clock diagnostics.
For Insta360 it shows connection/recording state, the last media-clock probe's
age, round-trip latency, measured clock rate where available, uncertainty, and
sync status. For GoPro it shows transport, recording state, and local-clock
sync status. **CHECK CLOCK NOW** only reads the clock; **SET CAMERA TO PHONE
TIME** sends phone time while the camera is idle.

For Insta360, the SDK cannot read back the camera's wall clock, so the menu
distinguishes phone time sent from a measured media-clock mapping. Zero,
frozen, unknown-unit, and failed readings do not establish synchronization.
GoPro uses a 1-second local-clock API without timezone or frame-rate media-clock
readback, so its clock sync is a coarse recording aid rather than frame-exact
alignment evidence.

Insta360 session CSVs include `source=camera_sync` metadata with the signed
media-clock offset, clock kind/unit, phone UTC and monotonic probe brackets,
uncertainty, and status. Checks made during recording are exported
automatically; the latest pre-session check is also captured when logging starts.
The web alignment app can apply this mapping to a matching video media
timestamp. It never treats the media clock as the camera's displayed date/time.
GoPro clock-set/check commands are instead preserved as command rows in
`camera.csv`.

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

1. If using external devices, pair the GPS receiver and the ELM327 in Android
   Bluetooth settings. The app does not pair them. Phone-internal GPS needs no
   pairing. The Ace Pro is found by the app's own BLE scan.
2. Grant Nearby devices and precise Location. Android 9-11 uses Location for
   Bluetooth scanning, and Location must be on for the BLE scan and phone GNSS.
3. Connect GPS, CAMERA, and OBD in any order. The GPS picker offers
   **Phone GPS (internal)** first, followed by paired Bluetooth receivers. Turn
   the ignition on before OBD discovery. The app retries until an ECU answers.
4. Tap **START SESSION**, choose an existing session/track, **No track — log
   only**, or create a track-day/autocross course, then tap **END SESSION** when
   finished.

## Roadmap

Racing-coaching features are planned but not implemented yet; see
`docs/ai-race-coach-plan.md` for the current design direction.

## Limits

- Background recording still needs real-device validation with the screen
  locked and Bluetooth equipment connected. Force-stop or process death can
  truncate a log and leave an external camera recording; automatic recovery
  has not been implemented. Swiping away the task keeps an active service.
- One external camera at a time alongside the optional phone camera. External video
  stays on the camera's card.
- Bluetooth GPS/OBD and the GoPro do not automatically reconnect. Insta360 link
  recovery is best-effort while the app process is alive. Only Bluetooth Classic
  SPP is supported for external GPS and OBD. Some ELM327 clones handle commands
  unreliably.
- Never fabricate channels the car does not report (see `docs/ai-race-coach-plan.md`).

## Layout

```
app/src/main/java/com/citius/
  MainActivity.kt        UI, permissions, bound recorder client
  SessionService.kt      foreground recording, device connections, timing, finalization
  SessionLog.kt          per-session CSV writer on a background thread
  SessionStore.kt        session discovery, metadata, sizes and exportable files
  SessionExport.kt       zip packaging rules for share-sheet exports
  BluetoothGpsClient.kt  external SPP NMEA reader
  InternalGpsClient.kt   phone-internal GNSS source
  NmeaParser.kt          RMC/GGA parsing, GPS rate meter
  Elm327Client.kt        ELM327 session (init, PID discovery, reads) + polling loop
  ObdPids.kt             Service 01 PID table, response parsing, scheduler
  InstaCamera.kt         Insta360 SDK BLE/WiFi control and timing hooks
  GoProCamera.kt         HERO7 BLE recording control and clock handling
  PhoneCamera.kt         optional foreground phone-video recorder
  AutocrossTiming.kt     gate-crossing run/lap timer on GPS fixes (JVM-testable)
  AutocrossSession.kt    flat timed-session folder (course.txt, runs.csv)
  TrackStore.kt          named reusable track storage
  CameraReconciler.kt    single-flight camera desired-state reconciler
  telemetry/             Compose recorder and recorded-session analysis UI
app/src/main/assets/map.html
docs/                    research notes, plans, protocol and file-format documentation
citius-align/            Citius Align web app: video/telemetry alignment and
                         corrected GPX/FIT/CSV exports (see citius-align/README.md)
```

[obd-pids]: https://en.wikipedia.org/wiki/OBD-II_PIDs

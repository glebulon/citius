# Background logging: investigation and implementation plan

Prepared November 8, 2026. This documents why sessions currently cannot
survive the app being minimized ("start a run, keep the phone in my pocket")
and what it takes to fix it. The investigation below describes the original
foreground-only behavior; see implementation progress for the current code.

## Implementation progress — November 9, 2026

The first implementation moves session ownership into `SessionService`:

- Manual logs, GPS/OBD connections, GNSS clock references, Insta360 control
  (including WiFi callbacks), camera reconciliation, autocross timing and run
  commits, and camera-settle finalization live in the service.
- The activity binds to the recorder, restores current status on return, and
  detaches its listener and phone preview on stop. Destroying the activity
  does not stop an active recording. The map remains activity-owned.
- Manual start and autocross arm/resume promote the service from the visible
  activity, after requesting precise location and optional notification
  permission. The service declares `location|connectedDevice`, posts a
  notification with Open/Stop controls, and holds a partial wake lock through
  recording, arming, and finalization. Stop uses the same path as the UI.
- Phone-camera recording remains foreground-only. Leaving the activity stops
  its MP4; returning restores preview but does not restart or overwrite the
  current run's video. A later run can record phone video again.
- The service uses `START_NOT_STICKY`. Persisted recovery after process death
  is deferred; neither force-stop nor abrupt process death guarantees log
  finalization or an Insta360 stop command. Task dismissal is a separate case:
  the service declares `stopWithTask=false` and keeps an active session alive.

Runtime choices follow Android's [foreground service type requirements](https://developer.android.com/develop/background-work/services/fgs/service-types)
and [notification permission rules](https://developer.android.com/develop/ui/views/notifications/notification-permission).
No background-location or battery-optimization-exemption permission is added.

Local validation: debug APK assembly succeeded; 134 JVM tests passed and one
was skipped. Lint has four existing errors (Bluetooth permission checks in
`BluetoothGpsClient`/`Elm327Client`, and legacy back navigation in
`MainActivity`); no service lint errors remain. No Android device was attached
for lifecycle or hardware acceptance testing.

Still required: on-device acceptance testing below, especially five-minute
internal/external GPS and OBD continuity with Home and screen lock, activity
recreation/task dismissal, background autocross crossings, notification Stop
during camera start/stop, permission denial, and comparison of finalized files.

## Current state: foreground-only

Every component that produces or writes session data is owned by
`MainActivity`. There is no `Service` in the manifest at all — the
`FOREGROUND_SERVICE` permissions contributed by the Insta360 SDK are even
explicitly stripped (`tools:node="remove"` in `AndroidManifest.xml`). There is
no `ACCESS_BACKGROUND_LOCATION` permission and no wake lock.

`MainActivity.onDestroy` carries the confirming comment:
"Foreground-only limitation: nothing continues in the background after the
activity is destroyed."

What actually happens on Home/minimize (activity paused/stopped but process
alive):

| Source | Behavior when minimized / screen off |
|---|---|
| Internal phone GPS (`InternalGpsClient`, `GnssClockReference`) | **Stops.** `LocationManager` does not deliver fixes to a backgrounded app without `ACCESS_BACKGROUND_LOCATION` (targetSdk 36) |
| Bluetooth GPS (XGPS160 over RFCOMM, `BluetoothGpsClient`) | **Keeps streaming** while the process lives — Bluetooth sockets are not background-throttled — but the process has no protection against being killed |
| OBD ELM327 (`Elm327Client`, RFCOMM polling thread) | Same: works until the process dies; CPU dozing with screen off can also stall the poll loop without a wake lock |
| Phone camera (`PhoneCamera`, Camera2) | **Stops.** The OS disconnects cameras held by backgrounded apps (`onDisconnected` fires, recording ends) |
| Insta360 (`InstaCamera`, BLE) | Keeps recording on its own once started, but no further commands or media-clock probes reach it; on process death the camera may be left recording orphaned |
| `FLAG_KEEP_SCREEN_ON` | Only applies while the window is visible; does nothing in a pocket |

The failure mode is not "stops cleanly" — it is "keeps some streams until the
OS kills the cached process, then the log closes wherever it happened to be."
Result: truncated sessions, orphaned camera recordings, silently missing GPS
or OBD spans.

## Goal

A session, once started (manually or by the autocross engine), must keep all
configured data sources running until explicitly stopped, with the app
minimized and the screen off. Persistent user-visible indication while
recording. Graceful close-out identical to today's `STOP LOG` path.

## Design: session-owning foreground service

The standard Android pattern, already sketched in
`ai-race-coach-plan.md` ("Use a foreground Android recording service to own
the device connections"):

- New `SessionService` (foreground service) owns everything a session needs:
  `SessionLog`, the active `GpsClient` (internal or Bluetooth), `Elm327Client`,
  `GnssClockReference`, `PhoneCamera`, `InstaCamera` control, the camera
  arbiter, `pendingRunClose` finalization, and the autocross engine
  (`autoEngine`/`AutocrossSession`/`commitAutoRun`).
- `MainActivity` becomes a client: it binds to the service, mirrors state into
  the UI, and forwards button presses. On unbind/stop it must not tear down
  session state. `onDestroy` cleanup of session resources moves into the
  service's `onDestroy`/stop path.
- Service lifecycle is tied to the session, not the activity: started on
  `START LOG` / autocross arm, stopped after the log finalizes (the existing
  "wait for camera to settle" logic — `maybeFinalizeRunLog` — must live in the
  service so close-out survives minimization).
- `START_STICKY` semantics are a poor fit alone; consider persisting minimal
  session state (open session dir) so a killed service can either resume or
  at least close out cleanly on restart.

### Manifest changes

- Remove the two `tools:node="remove"` lines that strip `FOREGROUND_SERVICE`
  and `FOREGROUND_SERVICE_CONNECTED_DEVICE`.
- Add permissions: `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_LOCATION`,
  `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `FOREGROUND_SERVICE_CAMERA`,
  `FOREGROUND_SERVICE_MICROPHONE`, `POST_NOTIFICATIONS` (API 33+), and
  `WAKE_LOCK` if a partial wake lock is used.
- Declare the service with
  `android:foregroundServiceType="location|connectedDevice|camera|microphone"`.
  Include only `camera`/`microphone` if background phone-camera recording is
  in scope (see below).
- `ACCESS_BACKGROUND_LOCATION` is **not** needed: a `location`-type FGS
  started while the app is in the foreground continues receiving fixes under
  the existing while-in-use `ACCESS_FINE_LOCATION`. Do not request background
  location — it adds Play-review friction for no benefit here.

### Runtime rules to respect

- `startForegroundService()` then `startForeground(id, notification, types)`
  within ~10 s; on Android 14+ the runtime type bitmask must match the
  manifest declaration.
- The service must be started while the app is visibly in the foreground —
  starting a `location`/`camera`/`microphone` FGS from the background throws.
  This is naturally satisfied since sessions start from a button in
  `MainActivity`.
- Notification: one persistent low-priority notification ("Citius is
  recording — GPS 10 Hz, OBD, camera") with a Stop action that routes through
  the same stop path as `STOP LOG`, and a content intent back to
  `MainActivity`. Runtime `POST_NOTIFICATIONS` permission prompt needed on
  API 33+.
- Phone camera in background: `camera` FGS type (API 29+) permits a camera
  already open to keep recording in background; `microphone` type covers
  audio. The `TextureView` preview surface is destroyed when backgrounded, so
  the capture session must be re-created with only the `MediaRecorder` surface
  — Camera2 requires at least one output target. If this adds too much churn,
  ship v1 with phone camera documented as foreground-only.
- Wake lock: a partial `PARTIAL_WAKE_LOCK` held during an active session is
  the standard guarantee that the Bluetooth read/poll threads and the
  SessionLog writer keep running when the screen is off. Evaluate necessity
  empirically (BT data interrupts do wake the CPU, but doze can batch them);
  hold one if timing jitter or stalls appear.
- Battery-optimization exemption (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`) is
  optional and review-sensitive — do not add unless FGS proves insufficient on
  the target phones.

### What stays in the activity

UI, the OSM WebView map (`map.destroy()` stays), the camera aiming preview,
dialogs, and permission prompts. All "session" fields move out: `session`,
`pendingRunClose`, `runTimingSink`, `cameraArbiter`, `gnssClock`, `phoneCamera`
lifecycle, `autoSession`, `autoEngine`, `sessionStartNanos`.

## Edge cases

- **Process death mid-session:** without the FGS this is silent truncation.
  With it, Android still may kill the process under extreme pressure — accept
  best-effort close-out; the FGS makes this rare rather than impossible.
- **Activity destroyed while session runs** (rotation is already covered by
  `configChanges`; swiping away the task): service keeps logging; reopening
  the app re-binds and renders current state including GPS/OBD/camera status
  and elapsed time.
- **Autocross sessions:** the engine must live in the service so arming,
  run detection, `commitAutoRun`, and camera stop-settle finalization all work
  with no UI.
- **Stop action from notification** must honor the same constraints as
  `stopLog`/`scheduleLogClose`: wait for camera settle, then close.
- **Permission revoked mid-session** or GPS provider toggled: keep existing
  `event()` logging; the FGS does not change that path.
- **Two activities:** `SectorAnalysisActivity` must not implicitly tear down a
  running session when opened over `MainActivity`.

## Testing / acceptance

- Start a manual log, press Home, leave it 5+ minutes: `gps.csv`, `nmea.csv`,
  `obd.csv` rows continue uninterrupted; `events.csv` shows no disconnects.
- Same with screen locked/off (power button): identical result.
- With internal GPS selected (not the XGPS160): fixes continue at 1 Hz in
  background — this is the case that is broken today.
- Autocross session armed, phone pocketed: runs are detected, logged, and
  closed with camera settle, hands-free.
- Phone camera enabled + minimized: mp4 continues growing (v2 scope; document
  if deferred).
- Notification Stop produces an identical finalized session folder to
  `STOP LOG`.
- `adb shell am kill` / swiping the task away mid-session: no unclosed
  session; Insta360 is sent a stop if it was recording.
- Reopen app mid-session: UI reflects recording state; `STOP LOG` works.

## Interim workaround (no code changes)

Mount the phone with the app visibly in front — `FLAG_KEEP_SCREEN_ON` holds —
rather than pocketing it. Pocketing today keeps only the Bluetooth streams,
unreliably, and loses internal GPS and the phone camera.

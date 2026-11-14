# November 13 session lockup, timing exports, and camera bench test

Investigated `../testfiles/race-track-20261113-163207`, including the later supplied
`exported.csv`. Original evidence is unchanged. App changes are in version 0.17
(version code 17). No phone was visible in `adb devices` during verification.

## What happened

The run finished correctly. The camera control connection failed long before
the finish. Four application Stop attempts then failed during reconnection,
before any Stop capture call. The application kept the log pending forever
because it required the camera to report idle while retaining an old recording
flag after losing contact. This was a state-machine lockout, with asynchronous
reconnection still running; these files do not establish an Android thread
deadlock or an ANR.

Times below are relative to `run-001.txt`'s monotonic anchor. The run log opened
at 16:32:45.010 EST (21:32:45.010 UTC) on November 13.

| Elapsed | Evidence |
| --- | --- |
| -0.005 s | Staging opens `run-001`; recording begins before the timed run. |
| 0.002 s | Reconciler requests Start. |
| 0.104–0.107 s | `startCapture` returns after 2.745 ms. This is not first-frame proof. |
| 0.859 s | Early status read says false. |
| 2.012 s | SDK callback reports capture working. |
| 2.361 s | Poll reports recording=true. |
| 2.673 s | Media clock returns zero; periodic media-clock probes are disabled. |
| 11.126 s | Start gate crossed; GPS timer starts. |
| 18.678 s | Android camera WiFi network is lost. Last known recording flag remains true. |
| 18.716 s | SDK reports capture finished with an empty file list. |
| 19.196 s | First automatic reconnect begins. |
| 24.237 s | Reconnect fails with `camera connect failed -214`. |
| 177.393 s | Finish detected; GPS duration is 166.723 s. |
| 177.964 s | Post-finish gate detected, 3.048 m beyond finish. |
| 177.987 s | `runs.csv` commits a completed result; first Stop attempt starts. |
| 186.255 s | First Stop attempt fails in reconnection. |
| 189.255 / 199.332 / 209.399 s | Three Stop retries begin. |
| 216.456 s | Fourth Stop attempt fails. No further capture Stop retries are scheduled. |
| 1060.102 s | Final event still records automatic reconnection, about 14 min 42 s after the stop request. |

There are 162 reconnect attempts and four reconciler Stop requests. Camera CSV
contains one `startCapture`, eleven status polls, eleven GPS pushes, one time
setting call and one failed media-clock probe. It contains **no `stopCapture`**.
The Stop task calls `liveDevice()` before `stopCapture`; its reconnect throws.
This explains why a Stop request appears in events without a Stop SDK timing row.

The official [connection error reference](https://insta360develop.github.io/Insta360-Developer_Docs/en/x/android/error-codes/)
identifies -214 in this connection channel as socket connection failure.

## Why the session could not be closed or inspected

`scheduleLogClose()` moves the run from `session` to `pendingRunClose` and requests
recording=false. `maybeFinalizeRunLog()` previously returned whenever the camera
was logically connected and recording/busy, or a command was in flight. Link
loss retained `connected=true, recording=true`; neither flag was fresh evidence.
Exhausting the four Stop attempts did not close the log or offer an escape.

GPS fixes stop being written at 177.983979 s because `handleAutoGpsEvent` returns
while a close is pending. That explains the telemetry endpoint without requiring
a GPS failure. The foreground service, GNSS reference writer and reconnect loop
continue: the unified CSV has 1,772 GPS rows, 1,060 GNSS clock rows, 476 preview
clock rows and 26 camera rows. Camera/clock rows do not prove continued video.

END SESSION clears the armed timing engine but previously did not release the
pending log. The session manager excluded the pending directory, and also
excluded an armed session's directory even between successful runs. Those two
rules explain the inability to inspect/email it until process restart.

Recovery repeatedly reused `wifiNetworkHandle` after Android's `onLost`. Opening
another SDK socket is not an Android network rejoin; the old handle was no
longer usable. This is a concrete recovery defect. The supplied evidence does
not establish *why* the camera WiFi disappeared.

The empty SDK finish callback is not proof that the physical camera saved or
stopped its file. No MP4, camera-side logs, packet capture, ANR trace, or phone
logcat from that instant was supplied. WiFi loss precedes this callback by 38 ms;
SDK cleanup is a possible explanation. No application Stop precedes either.

## Run completion and session completion

For this course `lapping=0`: staging starts recording, START starts the timer,
FINISH stops the timer, and the post-finish buffer stops the recording. A run
ending leaves the session armed. Once finalization completes, entering staging
again opens `run-002` and sends a new recording Start. Only END SESSION disarms.
Circuit mode (`lapping=1`) instead records continuously across lap crossings.

Version 0.17 bounds external camera finalization to 30 seconds. On expiry it
closes telemetry with CAMERA STOP UNCONFIRMED, keeps the armed session, and
blocks further GPS/manual staging until camera recovery. A connected, healthy,
idle state releases that block. Stop recovery can continue independently of
the saved run while the service exists. Unconfirmed-stop status survives app
restart; closed runs can be inspected/exported between runs. Active sessions
cannot be deleted. Local phone-video finalization remains separate.

BLE remains the default. WiFi is an explicit idle-only choice. Losing WiFi
invalidates the handle and permits recovery over the saved BLE target. Status,
GPS pushes and command waits have bounded coroutine deadlines. The app does
not claim a healthy idle state from cached status on a lost link. An uncertain
Start also remains pending long enough for its asynchronous acknowledgement;
a queued Stop is still sent even if Start never confirms recording.

## The zero RaceRender timer

The supplied `exported.csv` has blank `Lap #` and `Trap name` fields throughout.
The exporter hardcoded those cells. More fundamentally, the old unified CSV
contained a run label from staging but no exact timing boundaries. Its actual
start/finish were written only to the event log and `runs.csv`. A constant run
label cannot distinguish staging from the timed start.

Independent geometric interpolation of the supplied GPS through `course.txt`
reproduces start at GPS seconds-of-day 77576.843505, finish at 77743.566440 and
the post-finish crossing at 177.964430 run-relative seconds. The GPS duration
rounds to **166.723 s**. The summary file independently agrees.

New app CSVs carry sparse `source=lap` metadata rows with interpolated GPS time,
run number, start/finish kind and authoritative GPS duration. Align retimes
those boundaries through the same clock map as GPS. It retains the GPS duration
even when fitting phone-clock drift changes the normalized sample span slightly.

The browser CSV now uses the [documented native RaceRender format](https://racerender.com/Developer/DataFormat.html),
including Lap transitions at exact boundaries, completed `# Lap` durations,
and a readable `Lap Time` field that advances from START and freezes at FINISH.
Metadata-only rows do not invent GPS or acceleration measurements. GPX carries
explicit Citius lap extensions; FIT carries native completed-lap summaries and
precise boundary developer fields. CLI table/synced outputs retain timing rows;
CLI RaceRender, GPX, true-UTC GPX and FIT also retain timing. Files without
boundaries do not acquire an invented staging-based lap.

GPX has no standard racing-lap timer. Preservation in Citius extensions does not
guarantee that RaceRender or another editor uses those extensions. FIT has been
checked with Garmin's decoder; direct RaceRender UI validation remains to do.

Recovered artifacts are in `citius-align/output/race-track-20261113-163207/`:

- `run-001-with-timing.csv`: original source rows plus independently recovered
  timing metadata; open this in Align to align against the actual video.
- `run-001-repaired.csv`, `.gpx`, `.fit`: the supplied export's sample window
  and clock mapping, with timing restored. CSV time zero is its **first exported
  sample**, not a verified camera frame zero. Reapply/check video alignment.
- `repair-report.json`: exact settings, provenance and compatibility limits.

## Acceleration signs

The recorder computes longitudinal acceleration as change of speed divided by
GPS-time interval. Positive means speeding up; negative means braking. Lateral
is speed times heading change per second. Heading increases clockwise, so
positive is a right turn and negative is a left turn. North crossings use the
short signed angular difference.

All 1,771 consecutive GPS intervals were independently recomputed. Differences
are consistent with rounding to 0.001 m/s² (maximum below 0.0005 m/s²). There
were no sign disagreements for nontrivial acceleration values. Matching 1,746
exported positions to the source also found zero sign reversals on either axis;
differences stay below 0.0005 g, consistent with the export's decimal precision.

RaceRender X is longitudinal and Y is lateral, in g. FIT calibrated X/Y use
the same mapping and signs; GPX Citius acceleration fields retain m/s². The
legacy FIT adapter no longer writes signed milli-g into unsigned raw sensor
fields. Unrecorded axes remain absent; fabricated GPX zero axes/gravity were
removed. These are vehicle motion accelerations, not the opposite-direction
inertial force felt by an occupant.

## Live camera test

Install `app/build/outputs/apk/debug/app-debug.apk` (0.17). In Equipment → camera
DIAG → RECORDING TEST UTILITY, grant permissions and enable phone Location.
Connect the camera over BLE. Minimal mode disables GPS injection, preview and
clock traffic while keeping status polling. Profile/transport changes require
an idle camera. The test uses the production service, mutex and reconciler.

From the project directory, with a USB-debugging phone authorized:

```powershell
& "$env:LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe" install -r app/build/outputs/apk/debug/app-debug.apk
./tools/camera-test.ps1 open
./tools/camera-test.ps1 scan
./tools/camera-test.ps1 connect 'ADDRESS_FROM_SCAN'
./tools/camera-test.ps1 start
./tools/camera-test.ps1 note 'Camera screen shows recording and its counter is advancing'
./tools/camera-test.ps1 stop
./tools/camera-test.ps1 status
./tools/camera-test.ps1 end
```

Use `adb logcat -v threadtime -s CitiusCamTest:I CitiusCam:D '*:S'` to observe
requests and results. SDK calls have before/after timestamps, outcomes and
exception stacks in each test's camera CSV; callbacks and human observations
are in its event log. ADB command launch success is not capture success. Requests
have IDs; duplicates are ignored. The ADB entry exists only in debug builds and
requires the shell's DUMP permission. Base64 carries observation text safely.

Test one variable at a time: BLE minimal repeated cycles; Stop immediately after
Start; polling disabled; GPS enabled; explicit WiFi without preview; preview;
clocks; production profile. Confirm physical camera behavior and saved clips
after every cycle. Repeat after screen lock, a dropped link and reconnect.
Finally exercise two staged runs and END SESSION against real GPS.

END TEST requests Stop and saves after confirmation or its 30-second deadline.
SAVE NOW closes the files with an unconfirmed-stop warning when needed. It does
not assert the physical camera stopped. SHARE SAVED TEST LOGS creates a ZIP.
Alternatively pull `/sdcard/Android/data/com.citius/files/camera-tests/` with ADB.
No stable-hardware or universal-editor result is claimed from offline tests.

## Verification

Android: 160 unit tests pass; debug APK builds as 0.17/code 17. Coverage includes
staging twice in one session with Start/Stop/Start/Stop, Stop during an uncertain
Start, lost-link stale idle, bounded finalization, portable timing CSV rows,
braking, and a left turn across north. Alignment/export tests and TypeScript/web
build pass, including independent Garmin decoding and GPX parsing. Five legacy
local-video tests skip because their external sample files are unavailable.

An optional release-manifest build could not resolve uncached Insta360 release
artifacts without Maven credentials. This does not block the built debug APK;
release packaging has not been validated. No credentials were changed.

Reproduce the evidence summary with:

```powershell
python tools/analyze-camera-session.py ../testfiles/race-track-20261113-163207 --output docs/measurements/2026-11-13-lockup-summary.json
```

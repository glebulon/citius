# Recording workflow audit (0.18)

Compared the production service, automatic-run engine, SDK wrapper, reconciler,
phone recorder and diagnostic utility against the command audit in
`output/camera-command-audit-20261113/results.md` and the original failed run.

## Corrected differences and failure paths

- Diagnostic BLE disconnect released Android's Wi-Fi route before the SDK
  validated whether disconnect was safe. A rejected operation could destroy
  the only working Stop path. Main UI and diagnostics now use the same service
  operation, validating/disconnecting before releasing the route.
- Automatic staging lacked the readiness checks applied at session startup.
  Manual start, automatic staging, explicit staging and diagnostic Start now
  share one readiness policy. Busy, scanning, already-recording and uncertain
  cameras cannot be adopted into a new run. Automatic staging leaves the engine
  armed and breaks trajectory continuity while blocked.
- Two production reconciler state reports implicitly treated the camera as
  available. They now pass the actual connection/capture certainty.
- Stop could fail before sending its command if optional GPS generation or
  metadata serialization failed. Stop now sends `stopCapture(null)` directly.
  GPS is still sent at Start and periodically during recording; optional GPS
  generation failures are logged and omitted rather than blocking capture.
- Cached `isWorking=false` did not prove the file was saved. An active recording
  now requires a healthy saved-file callback as well as idle read-back. Stop
  waits up to 12 seconds after submission, with bounded outer command/retry
  limits. Recovery of an already-idle camera accepts acknowledged Stop plus
  stable idle. Missing confirmation remains explicitly uncertain.
- A duplicate completion could release a newer command's single-flight guard.
  Reconciler completion is now idempotent. Retry cannot reset an active command;
  the utility explains when there is nothing to retry. Busy idle is not satisfied.
- SDK objects may be reused across reconnects. Connection generations reject
  stale queued capture/disconnect callbacks. Preview generations reject old
  stream frames, and each stream retains its original log's clock sink.
- Health polling no longer times out merely while waiting behind a camera
  command's mutex. Periodic GPS writes have their own bounded timeout.
- Start notification used to run even when Start threw. It now runs only after
  recording is observed.
- The test utility previously omitted preview clock rows and clock diagnostics
  that production recorded. It now binds those same log outputs.
- Read-only diagnostic Status works during a real session. Foreground-service
  rejection retains the actual error rather than replacing it with a misleading
  Location-permission diagnosis. Completed commands clear stale progress text;
  connecting idle with clocks disabled no longer says the camera is recording.
- Unsupported media-clock probes are suppressed for the connection after a
  recording-time zero response. Writing phone time no longer re-enables them
  on every run. An idle zero does not establish recording-time support.
- A queued phone Start was invisible until its worker ran. Pending Start is now
  published synchronously. Local video writes to `.mp4.part` and is renamed only
  after successful recorder Stop. A stuck local worker cannot keep telemetry
  open beyond the finalization deadline; unfinished video is excluded from
  sharing and another run is blocked while that worker remains busy.
- GPS/clock rows capture their lap label when received, before asynchronous
  writing, so a later lap transition cannot relabel queued rows.

Finishing an autocross run closes that run's capture/log and preserves the
session's armed state. The next stage opens a new log and new capture request.
Ending the session disarms it. Circuit/lapping courses intentionally continue
recording across Start/Finish until the session is ended.

## Synchronization

GPS embedded in the camera file is a location track, not a precise clock mapping.
Removing GPS from Stop does not remove camera-call phone timestamps, per-run
timing markers, or Wi-Fi preview timestamp references. This camera returned zero
for `fetchMediaTime`; no successful mapping from that API is claimed. Preview
references and command brackets remain available to alignment/export tools.

## Validation

169 JVM tests pass with zero failures/errors; 0.18/code 18 debug APK builds.
New regressions cover readiness, cached-idle/save evidence, duplicate completion,
Retry during active work, two successive capture cycles, busy idle, local-worker
deadline and exclusion of unfinished phone video from sharing.

`CameraRecordingWorkflowTest` is an explicit opt-in Android hardware test. It
uses the real SessionService, real camera SDK and physical camera, feeding a
clearly labeled synthetic course through the service's existing GPS event
handler. It checks two automatic runs in one armed session, saved-file callbacks,
separate run files, idle state and End Session. No replay entry point ships in
the app. The test disconnects live GPS first to avoid mixing it with the fixture.

Live results are stored in `output/recording-audit-20261114`. Initial bench
attempts encountered live/synthetic GPS interference and then missing BLE
advertisements after reinstall; these attempts are preserved and are not passes.
The isolated Wi-Fi test successfully discovered the camera after a camera
restart, connected BLE, joined Wi-Fi, armed the real session service and opened
run-001 on staging. The SDK then reported:
`CameraCaptureException: The camera battery is too low to start recording`.
The user confirmed the depleted battery and asked to continue tomorrow.
No successful recording/save cycle is claimed for 0.18 yet. Instrumentation
cleanup ended its synthetic session; logs were pulled, the app stopped to prevent
background retries, and USB stay-awake was restored to its original value, 0.

Resume with a charged, idle camera and unlocked phone. Run the opt-in test with:

```powershell
adb shell am instrument -w -r -e class com.citius.CameraRecordingWorkflowTest -e cameraWorkflow true -e cameraAddress B8:2D:28:97:31:3B -e cameraTransport wifi com.citius.test/androidx.test.runner.AndroidJUnitRunner
```

The APK and instrumentation APK are already installed. Then verify rapid
Start/Stop, rejected transport changes preserving the current connection, link
loss/finalization recovery, and phone-video finalization separately. Capture
error callbacks currently reach diagnostic logs but can leave generic Start
progress text; make explicit capture errors visible in the next follow-up.

## Resumed verification: 0.19

Version 0.19/code 19 is built and installed. All 169 JVM tests pass. Capture
errors now remain visible in camera state and terminate Start's confirmation
wait instead of being replaced with generic progress text. An initial BLE
connection failure clears the GATT connection and retries once with bounded
timeouts. The hardware run reproduced a GATT exception and verified that this
retry successfully connected without a camera restart.

The expanded opt-in hardware test passed on the Pixel 11 Pro and Ace Pro over
Wi-Fi (`resumed/workflow-v019.txt`, 56.274 seconds):

| Case | Observed result |
| --- | --- |
| Stage, cross Start and Finish, then recording buffer | Run 1 completed, camera saved clip 014, log finalized. |
| Stage again in the same session | Run 2 completed, camera saved clip 015, log finalized. Session stayed armed between runs. |
| Disconnect while recording | Rejected for each run; Wi-Fi, capture availability and recording remained intact. |
| End Session | Disarmed and released session state after the two completed runs. |
| Start manual log and immediately Stop in the same main-thread turn | Stop queued behind Start, then saved clip 016 and finalized the log. |
| Physical camera after all three clips | User confirmed idle, no error. |

Pulled files independently show 219/209 unified rows, 178/167 preview-clock
references, three GPS writes per run, exactly one Stop per run, and no camera
command errors (the explicitly unsupported media-clock probe is excluded).
The timing summaries contain completed runs of 2.008 and 2.011 seconds on the
synthetic course. Saved-file callbacks preceded finalization. For the immediate
Stop case, the actual Stop command followed the Start command by about 1.274 s;
the queued request was not dropped or sent concurrently.

Evidence is in `output/recording-audit-20261114/resumed`, including logcat,
instrumentation output, both run logs, and the immediate-Stop log. These are
synthetic bench sessions, not driving results. Actual MP4 contents have not
been downloaded or decoded.

An additional explicit `cameraFailure=true` hardware case now checks loss of
the physical camera during a production log, deadline-based telemetry release,
ZIP export, reconnect/Stop recovery and a subsequent successful recording.
Its first launch was blocked because ADB lost the USB device before installation
or execution; it is not counted as a pass.

The phone initially disappeared from ADB and the test could not launch. After
USB reconnection, a scan found no camera advertisement; restarting the camera
restored discovery. These attempts are retained and not counted as passes.

The 0.19 physical-loss/recovery test subsequently passed in 195.559 seconds:
the user powered the recording camera off; the production log closed and a ZIP
was packaged in 30.230 seconds after Stop despite unavailable camera control.
The warning correctly said CAMERA STOP UNCONFIRMED. After the user powered on,
the app reconnected over BLE, confirmed idle with Stop, cleared recovery state,
and started/stopped a new recording, saving clip 018 without force-closing.
Evidence: `lost-camera-restarted-v019.txt`, `lost-camera-logcat-v019.txt` and
`session-20261114-124324` under the resumed output directory.

This test also exposed an additional transition defect: before Android reported
Wi-Fi loss, the SDK returned an empty finish/cached idle and the desired-state
logic attempted another Start. The SDK still appeared connected at that point.
Version 0.20/code 20 marks idle after an active capture, or an empty finish, as
uncertain until trusted capture evidence or explicit Stop resolves it. The
reconciler waits rather than issuing Start when control is unavailable. Real
capture-working and saved-file callbacks clear previous capture errors.

0.20 builds and all 172 JVM tests pass with zero failures/errors. The final
combined hardware test includes both the healthy-run cases and physical
loss/recovery, and additionally asserts exactly one Start in the interrupted
log. Its outcome is recorded below after completion.

### Final-build results and handoff

0.20's hardware run again passed both automatic runs, rejected disconnects
during capture, End Session and immediate queued Stop. It saved camera clips
019, 020 and 021. The additional failure-test clip 022 was stopped and saved
normally when its two-minute manual power-off window expired; the user's
power-off reply arrived just afterward. Accordingly `combined-v020.txt` reports
an overall timeout, not a pass for the physical-loss case. No extra Start assertion
was reached in that attempt.

The test APK was rebuilt with five-minute manual power-off/on windows. The app
APK is unchanged. The failure-only case subsequently passed as detailed below.

All 0.20 bench logs were pulled into the resumed output directory. A stable APK
copy is `resumed/citius-0.20-debug.apk`, SHA-256
`CDCB99D180848506298102441062CFF415296DFDCB3932CECB19CF552E3649E9`.
At handoff there is no running SessionService/foreground recording service,
and USB stay-awake has been restored and verified as 0. No forced app shutdown
was needed for the successful physical-loss/recovery test.

### Completed final 0.20 hardware failure test

`failure-only-v020.txt` reports **OK (1 test)** in 251.630 seconds, including
manual power steps. The user powered the recording camera off and back on.

- Empty finish and cached idle were marked uncertain. The interrupted log
  contains exactly **one** `startCapture`: no extra Start was sent during loss.
- The app closed the production log, retained CAMERA STOP UNCONFIRMED and
  packaged a shareable ZIP in **30.245 seconds** after Stop. No SDK `stopCapture`
  could reach the powered-off camera; failed reconnects were logged honestly.
- After power-on, the app reconnected over BLE, sent Stop, established idle,
  cleared the recovery warning, then recorded and saved clip **024** without
  force-closing. Its new log contains one Start and one Stop.
- The exported ZIP was pulled independently and every entry passed ZIP CRC
  validation. It contains the interrupted session CSV and clock table. This
  verifies packaging, not delivery through an email provider.

Evidence: `failure-only-v020-logcat.txt`, `verification-v020.json`,
`bench-camera-loss-v020.zip`, `session-20261114-131756` and
`session-20261114-132137` in the resumed output directory. Combined with the
earlier 0.20 healthy-run results, all planned Insta360 production workflow
checks have now been exercised successfully. Phone-recorder failure/deadline
and partial-video exclusions have JVM coverage; local phone-camera hardware
recording was not part of this final external-camera bench run. MP4 contents
and exact frame alignment were not decoded or validated here.

Final cleanup is complete: 0.20/code 20 remains installed, camera restored to
healthy Wi-Fi/idle, production options restored, test log closed, desired state
null, no command in flight, no failed command and no unconfirmed-stop warning.
The normal MainActivity was reopened. Temporary stay-awake was restored and
verified as 0. Restoring the camera connection needed no camera power cycle.

This verifies specific software and hardware cases, not every firmware, storage,
power-loss or radio failure. An unconfirmed stop is never represented as a
confirmed saved recording.

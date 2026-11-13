# November 11 camera follow-up

Scope: correlate both supplied MP4s with the original run logs; review the
documented SDK contract and Citius control flow. No camera was connected.
Original logs and videos are unchanged. The user's clarification is that
they physically stopped the camera after ending the run in Citius.

## Findings and boundaries

| Question | Result | Evidence / remaining gap |
| --- | --- | --- |
| Was the interruption real? | Yes | Two captures with about 2.062161 s between recorded coverage intervals on the camera clock. |
| Was polling special at 25 seconds? | No | Citius loops after a 1500 ms delay plus time spent awaiting SDK work; only changes were logged. |
| Is `isWorking()` intended to stop video? | No | Official API describes a query, separate from `startCapture` / `stopCapture`. Firmware implementation is untested here. |
| Did that query cause the interruption? | Unresolved, no direct evidence | First clip ends approximately 24.506 s into the run; idle is detected at 25.485 s. Original poll entry times were not logged. |
| Why did the camera stop initially? | Unresolved | Original integration did not register capture-error/finish callbacks; camera logs are absent. |
| Did End Session invoke Stop? | Yes, at the SDK boundary | Camera CSV brackets `stopCapture` at 84.105–84.111 s. It does not prove a stop packet reached the camera. |
| Did that stop end the video? | No | Clip 2 continues until approximately 91.650 s; user reports physically stopping it. |
| Exact origin of `Unexpected end group`? | Unresolved | Original logs retain only message text, not exception type, cause, or stack. |

## Video evidence

`VID_20261111_152720_001.mp4`: duration 23.406717 s, 1403 frames.
`VID_20261111_152745_002.mp4`: duration 65.081683 s, 3901 frames.
Both are 60000/1001 fps and identify an Ace Pro running v1.1.0_build1.

The Insta360 trailers' first-frame clocks are 279029906 and 304498784 us.
Their difference is 25.468878 s. Subtract the first clip's duration to obtain
the 2.062161 s gap. This calculation does not depend on phone UTC.

Using the minimum arrival-minus-preview-media offset from 2405 preview
rows gives approximate run coverage of 1.100–24.506 s and 26.569–91.650 s.
The second clip therefore extends about 7.55 s beyond End Session at
84.102 s. Absolute run-relative estimates have unknown preview latency;
whole-second MP4 creation timestamps do not improve that bound. Preview
continues across the capture interruption, so preview traffic alone cannot
prove recording continuity. Sources: ffprobe streams, format and final video
packets; existing `citius-align/src/data/insta360.ts` trailer parser.

## Polling and the second start

`InstaCamera` launches a coroutine which waits 1500 ms, queries `isWorking`,
then optionally pushes GPS and probes the media clock. These operations add
time to the loop; this is not an exact 1.5-second sampling schedule. Unchanged
polls were not written to camera.csv or events.log, so absence of log entries
does not mean absence of queries.

At 25.485 s `isWorking` has returned false. `update(recording=false)` invokes
the service synchronously. Its reconciler still desires recording and sends
another Start. This callback re-entry accounts for the Start-request event
appearing before the outer Idle event at 25.488 s. Start is invoked at
25.528 s; the camera confirms Recording at 26.990 s.

The application issued no Stop before this recovery. It does not branch from
the poll to Stop or toggle a shutter command itself. The SDK contract says
the query observes capture state. Neither that contract nor the offline
timeline establishes the absence of a firmware bug. The old integration
also allowed a session command to begin while another coroutine was awaiting
GPS/status SDK work; overlap is a possible confounder, not a demonstrated
cause. The earlier mutex change serializes these application calls.

## End Session and failed Stop

`SessionService.endAutocross()` commits the run as aborted because no finish
timestamp exists, then calls `scheduleLogClose`. This moves the log into
`pendingRunClose` and asks the reconciler for recording=false. Aborting a run
does not suppress camera Stop. The log stays open while external recording,
camera busy/in-flight work, or phone capture remain active.

The original `InstaCamera.stopRecording` first stopped the preview, then
obtained GPS and invoked `capture.stopCapture(gps)`. It would next query
`isWorking`, but the exception bypassed that statement. The task wrapper
caught the exception, exposed Error, cleared busy, and called the reconciler's
settlement callback. The original reconciler marked this failed and had
automatic retries only for Start. No Stop retry was scheduled. The phone
camera stopped independently and successfully.

The SDK call throws after 5.895 ms with `Unexpected end group`. This wording
is associated with protobuf parsing: Square Wire's public ProtoReader throws
a ProtocolException when an END_GROUP marker appears outside its expected
group. That describes why a parser rejects bytes, not which bytes the SDK
was parsing. Possible paths include local GPS conversion, response decoding,
or a schema/framing problem. A trace is required to distinguish them. Calling
this definitely a malformed *camera response* or definitely an on-wire Stop
was too strong. No packet capture or full SDK trace was supplied.

## Documented SDK and versions

Citius pins sdk-camera 2.1.5. Its packaged public declarations were checked
with `javap -public`, without decompiling implementation code: it exposes
`isWorking`, Start/Stop with optional GPS, and CaptureStatusListener with
starting, working, stopping, finish, error, time, count and sub-status events.

The official integration guide and local 2.2.6 demo show registering these
listeners; the demo catches capture-command failure and still performs a
status query afterward. Citius originally did neither capture-callback
logging nor read-back on a failed Stop.

The official 2.2.6 release notes list GPS serialization changes and stability
fixes. This is a relevant upgrade candidate because Citius passes GPS to
Start/Stop and pushes it during recording. The notes do not identify this
particular error or promise a fix. Dependency upgrade remains separate from
this diagnosis; the diagnostic APK still uses 2.1.5.

Sources:

- [Insta360 API](https://insta360develop.github.io/Insta360-Developer_Docs/en/x/android/camera-api/)
- [Integration and listeners](https://insta360develop.github.io/Insta360-Developer_Docs/en/x/android/camera-integration/)
- [Capture errors](https://insta360develop.github.io/Insta360-Developer_Docs/en/x/android/error-codes/)
- [Release notes](https://insta360develop.github.io/Insta360-Developer_Docs/en/x/android/changelog)
- [Square Wire ProtoReader](https://github.com/square/wire/blob/master/wire-runtime/src/commonMain/kotlin/com/squareup/wire/ProtoReader.kt)
- Local sample: `../../other-apk/insta-360-Android-SDK-2.2.6/app/src/main/java/com/insta360/kmpsdk/demo/ui/capture/CameraCaptureViewModel.kt`

## Changes for the later live test

Added observational capture callbacks on the active connection, detached on
transport switch/release. They log SDK finish/error events but issue no
commands and do not replace polling as the control source. Poll queries and
GPS pushes now have timing rows; Boolean results explicitly record
`recording=true/false`. Camera failure CSV rows retain exception types,
causes and full stacks. Changed the Stop diagnostic text to say SDK call
failed rather than claiming a reply failed. Existing earlier changes retain
Stop read-back after errors, bounded retries, and delayed idle recovery.

Validation: 146 unit tests pass; debug APK builds. Added a CSV regression
test proving exception class, cause and stack survive export.

For live isolation, record a stationary run using only Start/Stop, status
queries and capture callbacks; then repeat with GPS injection, then preview,
then both. Preserve SDK logs and camera logs. If Stop fails, compare with a
separate `stopCapture(null)` trial to isolate optional GPS processing. Make
one change at a time, and use a physical stop if capture remains active.
Only then compare the same cases against 2.2.6. This can distinguish a poll
effect from GPS, preview, concurrency, or firmware faults. No live result is
claimed by this investigation.

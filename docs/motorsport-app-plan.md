# Motorsport lap timer and camera app: implementation plan

## Goal and release requirements

Build an original Android app for recording motorsport sessions, timing laps and
splits, reviewing data, and synchronizing external-camera video.

The first release must:

- Use a selected external GPS receiver as the primary timing source.
- Remotely start and stop recording on an **Insta360 Ace Pro** and show the
  camera's confirmed recording state. "Command sent" is not confirmation.
- Link an Ace Pro video to the recorded session and allow sync adjustment.
- Preserve recoverable session data through temporary device disconnections
  and app interruption.

Camera control and external GPS are release gates, not post-MVP enhancements.
An unsupported camera may still have its video linked manually, but that does
not satisfy the Ace Pro control requirement.

## Technology and boundaries

- Android-first: Kotlin, Jetpack Compose, and native Android Bluetooth, Wi-Fi,
  location, storage, and media APIs.
- A foreground recording service owns the session and device connections;
  screens observe it rather than owning long-running connections themselves.
- Persist raw timestamped samples and device events separately from calculated
  laps. Use Room for metadata and an append-friendly format for high-rate samples.
- Define `GpsSource` and `CameraController` interfaces so each device/protocol
  can be integrated and tested independently.
- Use documented SDKs and formats where possible. Do not copy RaceChrono code,
  bundled track data, artwork, or vendor app assets into the product.

## Phase 0: hardware and SDK feasibility (must pass before full build)

1. Identify the exact Ace Pro firmware and select the first external GPS model.
   Start with Bluetooth NMEA if the receiver supports it; document its actual
   transport, update rate, timestamps, and reconnect behavior.
2. Obtain authorized access to Insta360's **Android SDK V2** Camera SDK
   (`com.arashivision.sdk:sdk-camera`), its repository credentials, and any
   required developer app ID. Check SDK terms before distribution; keep
   credentials out of source control.
3. Build a small Ace Pro test app: discover and connect, complete camera
   authorization, check supported model/capabilities, start/stop video, read
   actual recording state, and recover from a disconnect.
4. Test passing external-GPS fixes to `startCapture`, `setGpsInfo`, and
   `stopCapture`; verify the resulting file really contains usable position and
   time data on this model and firmware.
5. Test media listing and download over the supported connection. Treat preview
   and wireless transfer as separate capabilities; BLE may suffice for control
   while large media transfers require Wi-Fi or a manual copy.

**Exit criterion:** record a short drive with the chosen GPS and Ace Pro, stop
both safely, link the resulting video, and measure synchronization error. Record
SDK version, firmware, phone model, Android version, and failures. Do not claim
Ace Pro support based only on ACE-series documentation.

**If the official SDK fails:** determine whether the failure is access,
authorization, model support, or a missing API. The linked BLE remote project
is a research lead but reports testing on Ace Pro 2, not Ace Pro. Inspect a
user-provided Insta360 app APK only if a specific gap remains; validate any
finding on the physical camera and respect applicable terms. Insta360 OSC is
documented for X/ONE 360-camera models, not Ace Pro. Insta360 ProCameraApi
targets the separate Pro, Pro 2, and Titan camera line, not Ace Pro; its HTTP
recording commands are not an Ace Pro fallback.

## Phase 1: recording and lap-timing core

- External GPS setup, explicit source selection, fix quality, satellite/accuracy
  indication, and visible loss-of-signal status. Do not silently substitute
  phone GPS in a session configured for an external receiver.
- Store received time, GPS time when available, monotonic phone time, location,
  accuracy, speed, and source identity. Detect missing/out-of-order samples.
- Track editor for start/finish and split lines, crossing direction, and a
  configurable track width. Compute crossings between successive fixes with
  filtering for GPS jitter and duplicate crossings.
- Live elapsed/current/previous/best lap display; session pause/stop/recovery.
- Deterministic replay tests using recorded NMEA/routes, including poor fixes,
  reversed crossings, gaps, and high-speed crossings.

**Exit criterion:** a complete session timed using the external receiver
produces reproducible laps and survives GPS interruption without data loss.

## Phase 2: Ace Pro integration and synchronization

- Implement `CameraController` through the validated Insta360 SDK V2 path.
  Model disconnected, connecting, authorized, idle, starting, recording,
  stopping, and error states. Read back state after commands and reconnects;
  never retry a toggle blindly.
- Log request, response, and confirmed camera-state timestamps on the session
  timeline. Pair them with GPS time and monotonic time; estimate command
  latency and clock offset instead of assuming that "start requested" equals
  the first video frame.
- Link the exact resulting media file to the session; provide a manual
  synchronization adjustment and a visible sync-quality indication.
- Support manual video linking as a fallback for file transfer, not for the
  mandatory remote-control feature.
- Keep device control in the foreground service and test Android background,
  permission, Wi-Fi switching, and Bluetooth reconnect behavior.

**Exit criterion:** on the actual Ace Pro, the app starts and stops recording,
displays the confirmed state, links a video, and recovers predictably from
lost connection or rejected commands.

## Phase 3: analysis, export, and expansion

- Session list; map replay; speed and GPS-quality graphs; lap and split
  comparison; CSV and GPX exports.
- Backup and restore for sessions and tracks, with explicit treatment of
  linked video (do not imply large video files are included automatically).
- Gauge overlays and queued MP4 export after sync is reliable. Add media
  download, live preview, additional GPS protocols, OBD-II, and other camera
  adapters as independently tested capabilities.
- Each additional camera adapter declares discover/connect, start/stop,
  recording-state query, media access, and GPS-metadata capabilities separately.

## Validation and release gates

- Unit/replay tests: crossing geometry, time normalization, gaps, duplicate
  packets, session recovery, and video-offset calculations.
- Hardware tests: long sessions, phone locked, app backgrounded, low battery,
  low storage, hot camera, GPS dropouts, BLE reconnect, and camera commands
  racing with user actions on the camera itself.
- Release only with a tested external GPS model and tested Ace Pro firmware
  combination; publish a compatibility matrix and any feature limitations.

## Existing research and open decisions

- The RaceChrono Pro 10.2.4 APK contains example session, track, and linked-video
  metadata useful for understanding data-model needs; its native timing engine
  was not decompiled. These examples are not a complete format specification.
- The new JADX output exposes Java-side architecture: Bluetooth Classic RFCOMM
  (serial-port UUID) for some external devices, a 50 ms recording update loop,
  and a native API for channel values, trigger checks, and new laps. The Java
  wrappers show where lap timing crosses into the still-unexamined native engine,
  not the lap-detection algorithm itself. GoPro camera types route to a separate
  camera controller. Use these as design/test leads, not code to copy.
- Insta360's current Android SDK V2 documentation covers the ACE series and
  describes capture control, state checks, GPS injection, and file management.
  The older Android-SDK repository README describes V1 and lists only X models.
- The similarly named ProCameraApi is for Insta360 Pro/Pro 2/Titan professional
  360 cameras; it does not document support for the Ace Pro action camera.
- Choose the first external GPS receiver and target Android phone; obtain SDK
  access and an Ace Pro for the Phase 0 hardware proof.

Sources:

- https://github.com/Insta360Develop/Insta360-Developer_Docs/blob/main/docs/en/sdk/x-ace-go/android/guide.md
- https://github.com/Insta360Develop/Insta360-Developer_Docs/blob/main/docs/en/sdk/x-ace-go/android/camera-integration.md
- https://github.com/Insta360Develop/Insta360-Developer_Docs/blob/main/docs/en/sdk/x-ace-go/android/environment.md
- https://github.com/Insta360Develop/Insta360-Developer_Docs/blob/main/docs/en/sdk/x-ace-go/osc/guide.md
- https://github.com/Insta360Develop/ProCameraApi
- https://github.com/marcelpallares/insta360-m5stick-remote

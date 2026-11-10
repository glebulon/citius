# CircuitStorm deep dive — video overlay, sync, and driver coaching

Reverse-engineering notes from CircuitStorm v686 (`com.petrel.circuitstorm`, 78 MB APK)
for use as an implementation reference for Citius.

## Sources

- APK: `other-apk/circuitstorm.apk` (APKPure, v686, sha256 `ea83ca56…41d11`)
- Full jadx decompile: `cs_src/` (36,465 classes, `--no-imports --show-bad-code`)
- Dex string tables: `other-apk/cs_dex/classes*.strings.txt`
- Product docs: petreldata.com SoloStorm + CircuitStorm User Guide, FAQ, GP Link help
- In-app help HTML shipped in APK: `assets/app-storm-user-guide/*.html`

Class/method names below are mostly unobfuscated Kotlin; single-letter names
(`a`–`g`, `p88`, `wp4`, `au0`, `kz2`, …) are R8-obfuscated. `defpackage` is
jadx's catch-all package for obfuscated/library classes.

The app is a shared codebase (`com.petrel.datastorm`) powering both SoloStorm
(autocross) and CircuitStorm (circuit racing).

---

# Part 1 — External camera → on-device video overlay

## 1.1 Camera integration matrix

All under `cs_src/sources/com/petrel/datastorm/video/recorder/`.

| Camera | Control | Media path | Evidence |
|---|---|---|---|
| GoPro Hero 3–5 | Wi-Fi HTTP `10.5.5.9:80/8080` | HTTP download | `gopro/camera/network/a.java` (OpenGoProHttpClient), enums `LEGACY_GOPRO`, `GOPRO_WIFI` |
| GoPro Hero 6+ | BLE (OpenGoPro protobufs) | Wi-Fi HTTP download | `gopro/GoProBleCamera`, `open_gopro/*` (Cohn, LiveStreaming, NetworkManagement, PresetStatus) |
| GoPro Hero 10/12/13 via "GP Link" | **USB CDC-Ethernet → HTTP** | USB | `gopro/opengopro/UsbOpenGoProCamera.java`, `lib/usb/cdc/USBEthernetDriver.java` |
| Garmin VIRB X/XE/Ultra 30 | Wi-Fi HTTP `192.168.0.1:80/virb` | HTTP download | `garmin/parser/model/GarminCameraState.java` |
| Polaroid Cube+, Yi | Wi-Fi HTTP | HTTP download | `com/xiaoyi/action/*`, Polaroid parsers |
| Phone internal camera | CameraX (`CameraXVideoCameraCameraController`) or legacy Camera API | local file | `internal/CameraXVideoCameraCameraController.java` |
| Auxiliary (any) | none (manual) | file import | up to 2 aux videos per log |

### Key control endpoints (OpenGoPro HTTP, `gopro/camera/network/a.java`)

```
GET /gopro/camera/shutter/                start/stop record
GET /gopro/camera/state                   camera status
GET /gopro/camera/setting?setting=N&option=M
GET /gopro/camera/set_date_time?...       sync camera clock
GET /gopro/camera/keep_alive              periodic keep-alive
GET /gopro/media/list                     file listing
GET /gopro/media/info?path=...            per-file info
GET /gopro/media/hilight/moment           drop HiLight tag (sync!)
GET /gopro/camera/stream/start|stop       preview stream
GET /gopro/webcam/start?res=...           webcam mode (RTMP out)
GET /gopro/camera/control/wired_usb?p=    USB control mode
GET /gopro/camera/control/set_ui_controller?p=
```

- Keep-alive coroutine job so the camera doesn't sleep:
  `UsbOpenGoProCamera$startCameraPolling$1$keepAliveJob$1.java`
- USB transport: `libusbcdcdriver.so` + `libusb1.0.so` — a **native lwIP
  TCP/IP stack** over the GoPro's CDC-ECM interface (`.gopro.cdceth`),
  doing its own DHCP and exposing `Socket`/`DatagramSocket` to Kotlin via
  `lib/usb/cdc/socket/LWIPSocketImpl` + `lib/exoplayer/LWIPUdpDataSource`.
  Optional `.pcap` capture for debugging (`libpcap.so`).
  GP Link = Petrel's hub hardware; supports up to 4 USB cameras
  (`logger_gp_hub_camera_1..4` resources).
- Camera types: `settings/logging/video/VideoCameraType.java`,
  controller types `VideoCameraControllerType`, `usb/UsbCameraType` with
  serial-number filters `Hero10BlackSerialNumberFilter`,
  `Hero12BlackSerialNumberFilter`, `OpenGoProSerialNumberFilter`.

## 1.2 Media acquisition

- **Low-res first**: after logging stops, the low-resolution proxy (LRV)
  is downloaded by default (~30 s/run). Full-res is downloaded on demand
  and is *required only for overlay export*.
  `settings/logging/video/VideoDownloadSelection` (Disabled/Low/High).
- **Chapter merging**: cameras split long recordings into ~4 GB chapters.
  `VideoChapterQueries` — `GoProChapterQuery`, `GarminChapterQuery`,
  `YiChapterQuery` — match filename patterns (e.g. `^\S*((VIRB\d{4})…)`),
  then `video/android/VideoConcat.java` **re-muxes** chapters
  sample-by-sample (no re-encode). `MaximumFAT32FileSizeException` → the
  documented 4 GB cap on Android ≤10.
- **Auxiliary video**: up to 2 arbitrary files per log; videos can also be
  associated across logs (one clip spanning multiple laps).
- **Preview**: `gopro/opengopro/RtspToRtmpRelay.java` — pulls camera RTSP
  (`:554/live`), parses RTP/H.264 incl. GoPro's FU-A/embedded-start-code
  quirk, relays to a local RTMP endpoint for ExoPlayer (`androidx.media3`)
  playback. Legacy path: UDP MPEG-TS via `LWIPUdpDataSource`.

## 1.3 Synchronization (four layered mechanisms)

### a) Camera clock set

`OpenGoProHttpClient.A()` → `/gopro/camera/set_date_time` before recording.

### b) Red-flash record-start-delay calibration

Sequence in `activity/settings/calibration/video/e.java`
(VideoCalibrationThread):

1. `recorder.b(videoTiming)` → start command; controller stamps
   `videoStartTime` (wall clock of command issue).
2. `sleep(5000)` — let the camera actually get rolling.
3. `p2()` → `VideoCalibrationFragment.T4()`: show `view_flash`
   (`res/layout/calibrate_video_record.xml` — a `match_parent` view,
   `#ffff0000`, initially `gone`) and stamp `videoFlashTime`.
4. `sleep(1000)` → stop recording; remote cameras download the clip.
5. `p88.g()` extracts frames (`frame-NNNNN.jpg`) and scores each:
   `defpackage/cx2.a(bitmap)` = **mean red channel of the whole frame**
   (`(px & 0xFF0000) >> 16` averaged over pixels). Largest jump between
   consecutive frames → `autoSelectedFrame`; user can override in a
   ViewPager (`VideoFramePagerAdapter`, `VelocityViewPager`).

Delay formula (`calibration/video/d.java` `A4()`):

```
videoStartDelay = (videoFlashTime - videoStartTime) - (selectedFrame.ptsMicros / 1000)
```

i.e. wall-time command→flash minus video-time of first red frame = camera
start latency. Persisted per camera + per quality in
`settings/logging/video/VideoCameraSettings.videoStartDelay`
(pref key `*.videoStartDelay`).

At log time: `videoFrame.logTime = T_command + videoStartDelay + framePTS`.

**Variance caveat**: the measured delay is a sample, not a constant —
transport jitter, camera state, frame quantization (±1 frame), and drift
during long recordings all move it. Mitigations:

- Docs say calibrate twice to confirm consistency.
- Manual "Sync – Select Frame" (coarse) and "Sync – Real Time" (±10/100 ms
  nudges) tools: `fragment/analysis/video/sync/VideoSyncFragment.java`.
- Saving a manual sync on an app-controlled camera **writes back** to
  `videoStartDelay` — running-estimate self-correction.
- Delay stored per camera *and* per video quality.

### c) USB event tagging (GP Link, Hero10+)

`/gopro/media/hilight/moment` — `OpenGoProHttpClient.t()`. App drops a
HiLight tag at record start and reads the true start timestamp back from
the file. In-app docs: "no need to calibrate … the USB interface supports
event tagging and retrieval." Eliminates run-to-run variance entirely.

### d) GPMF embedded timestamps (imported files)

`classes8.dex`: mp4parser (`org.mp4parser`) box parsing + GPMF telemetry
(`DEVC`/`STRM`/`GPSU`, "Error parsing GPSU time string"). Importing a
GoPro file as auxiliary video auto-syncs it from the embedded UTC time.

## 1.4 Overlay render pipeline — exact mechanics

Core package: `com/petrel/datastorm/video/android/` (`g`, `d`, `e`, `a`,
`b`, `c`, `f`, `VideoConcat`, `EOSException`, `AudioSampleEncoding`).
Job dispatch: `defpackage/p88.java`; overlay UI:
`com/petrel/datastorm/view/overlay/OverlayController.java` +
`defpackage/{vp4,wp4,yp4,i58}.java`; layouts:
`core/video/overlay/OverlayLayout.java` + `res/layout/video_overlay_*.xml`.

### Pipeline per output frame

```
MediaExtractor → MediaCodec decoder → SurfaceTexture output surface (au0)
    → glReadPixels → master/slave frame Bitmap
OverlayController.renderFrame(logTimeMs)
    → data-bind log values → View.draw(canvas) → overlay Bitmap
OutputVideo.b(overlayBmp)
    → draw Bitmap as GL texture onto MediaCodec encoder input Surface (kz2)
OutputVideo.d(pts)
    → eglPresentationTimeANDROID → eglSwapBuffers → drain → MediaMuxer
```

### Frame loop — `video/android/g.java`

- `g.c(...)` = main transcode (master + optional slave video, 3 bitmaps).
- `g.a(...)` = chroma-key export (no master video; background = chroma color).
- `g.d(...)` = frame-extraction job (analysis jogging).
- Frame step: `jRoundToLong = round((1e6 / fps) * 0.99)` — requests frames
  ~1% ahead so decoder lands on the right PTS.
- Slave frame fetch: `slave.p(masterPTS + toMicros(getSlaveLogTimeDelta(jM)))`.

### Classes

- **`d.java` (InputVideo)**: MediaExtractor + decoder onto `au0`
  (`CodecOutputSurface`, Grafika-style EGL + texture; requires no-Looper
  thread). `releaseOutputBuffer(i,true)` → `awaitNewImage` → `drawImage`;
  `au0.d(bitmap)` = `glReadPixels` → Bitmap. Decoder tuning:
  `operating-rate=MAX`, `priority=0`, `low-latency=1` (API 30+), codec
  exception 1100 fallback (retry without operating rate). Optional audio
  decoder feeding the mixer.
- **`e.java` (OutputVideo)**: `MediaMuxer` + `video/avc` `MediaCodec`
  encoder (`zt0`/`CodecFactory` — picks codec, verifies
  `COLOR_FormatSurface`, clamps to `VideoCapabilities` ranges).
  `createInputSurface()` → `kz2` (`InputSurface`): EGL on encoder surface,
  uploads composited Bitmap as texture, sets PTS via
  `eglPresentationTimeANDROID`, `eglSwapBuffers`. Encoder output drained to
  muxer with per-track PTS reorder queues; audio track only added if it
  produces output within 2 s of video frames; out-of-order samples dropped.
- **`a.java` (AudioMixer)**: decoded PCM (8/16/32-bit) mixed from N
  sources, per-track level + **waveform inversion** (phase-cancellation
  fix for two engine tracks), level normalization → audio encoder.
- **`b.java`**: muxer/sample buffer pool. **`c.java`**: queued sample.
- **`o28.java`**: input codec probing (`MediaCodecInfo` capability check —
  why 4K60 gets rejected on weaker devices).

### Overlay UI — the elegant part

`view/overlay/OverlayController.java implements mp4` (renderFrame /
getSlaveLogTimeDelta). The whole output frame is **a real Android View
hierarchy drawn off-screen into a Bitmap** — video frames are `ImageView`s
inside the layout (`master_video_frame`, `secondary_video_frame` in
`res/layout/video_overlay_single_landscape.xml`).

- `wp4` (OverlayRenderer): `Looper.prepare()` on render thread; window
  context (API 31+: `createWindowContext(display, 2038)`);
  `ContextThemeWrapper`; **`densityDpi = 420 * min(w,h)/1080`** — same
  dp-based layout scales to any output resolution. Host `FrameLayout`
  measured+layout'd to output rect. Per frame: `executePendingBindings()`,
  re-layout only when observables dirty, `canvas.drawColor(0, CLEAR)`,
  `root.draw(canvas)`.
- `vp4` (OverlayPresenter): samples the log at the frame's log-time
  (`RenderControl`, `RenderSamplesType.RENDER_DATA_MAIN`) → writes
  `yp4` ObservableFields/Ints (gauge values, map position, frame bitmaps).
- `OverlayLayout` enum → data-binding layouts: `LANDSCAPE`,
  `LANDSCAPE_LOW_PROFILE`, `LANDSCAPE_PICTURE_IN_PICTURE`,
  `LANDSCAPE_LOW_PROFILE_PICTURE_IN_PICTURE`, `PORTRAIT`,
  `PORTRAIT_TOP_AND_BOTTOM`, `PORTRAIT_LOW_PROFILE`,
  `PORTRAIT_LOW_PROFILE_TOP_AND_BOTTOM`,
  `LANDSCAPE_SIDE_BY_SIDE_DUAL_SEQUENCE`. ~50 `video_overlay_*.xml`
  layouts (header, lap info/times, sector times, dash gauges, intro card,
  sponsors).
- Custom gauge views: `core/video/overlay/view/{SpeedGaugeView,
  AccelGaugeView, SteeringGaugeView, MapView, DashProgressView,
  GradientProgressView}.java`.
- Intro animation: `w13`/`lp4` slide-off (`0 → -height` over 500 ms);
  lead-in/out handled by timestamp offsets in `g`.
- Slave sync by distance: `getSlaveLogTimeDelta` → when
  `VideoSyncKey.DISTANCE`, `slaveLog.j(masterLog, t)` = slave's log time at
  the same track distance — position-for-position comparison even with
  different lap times. Otherwise fixed `SectorType.START` offset.

### Jobs

`VideoService` / `OwnProcessVideoService` — manifest
`android:process=":videoService"`, foreground service + wakelock,
notification-cancel. Jobs persisted in Room (`storage/model/video/
VideoJob.java`, `VideoJobType`, `VideoJobState`, JSON options:
`VideoTranscodeOverlayJobOptions`, `VideoChromaKeyOverlayJobOptions`,
`VideoFrameExtractJobOptions`) → exports survive process death; abandoned
jobs retried. `p88` allocates three recycled `ARGB_8888` bitmaps
(`b10`/`z00`), probes input codec support first, registers output as a new
`VideoRendition` + media-scan.

---

# Part 2 — Analysis & coaching

## 2.1 The math-channel layer (the whole game)

Analysis never reads raw channels. Logs are first expanded into computed
channels — `model/analyze/MathsSampleField.java` (~50 fields):

```
MATH_GRID_X/Y/Z + deltas/speeds/accels        position grid
MATH_DISTANCE_FROM_PREV, MATH_ELAPSED_DISTANCE
MATH_CALC_SPEED, MATH_CORRECTED_SPEED, MATH_GNSS_SPEED_ERROR
MATH_HEADING
MATH_RADIUS, MATH_RADIUS_DIFFERENTIAL, MATH_DETECTED_RADIUS
MATH_TURN_NUMBER, _BRAKE, _ENTRY, _EXIT       turn segmentation
MATH_TURN_CENTER_X/Y, MATH_TURN_DIRECTION     circle fitting
MATH_ACCEL_2D_SUM, MATH_CALC_ACCEL_X/Y, ACCEL_X/Y_QUALITY
MATH_THROTTLE_DIFFERENTIAL
MATH_ELAPSED_TIME, MATH_ELAPSED_DISTANCE_NORMALIZED
MATH_DELTA_TIME(+DIFF), MATH_DELTA_DISTANCE(+DIFF)   vs reference log
MATH_RPM_SPEED_RATIO(+STD_DEV), MATH_CALC_GEAR_CHANGE, MATH_GEAR_NUMBER
MATH_CALC_BOOST_PRESSURE
MATH_AVG_TIRE_TEMPERATURE_FL/FR/RL/RR
MATH_LAP_NUMBER, MATH_LAP_ELAPSED_TIME
MATH_SECTOR_NUMBER, MATH_SECTOR_ELAPSED_TIME
MATH_SAMPLE_COUNT, MATH_SAMPLE_PERIOD         diagnostics
MATH_USER_DEFINED_1-4                          mXparser user formulas
```

User maths channels: `settings/logging/video` … actually
`MathsSampleField` + mXparser (`org.mariuszgromada.math.mxparser`) — free
formulas over input channels. Channel sources selectable raw/filtered/
calculated.

## 2.2 Predictive lap timer (live coaching)

`activity/circuit/CircuitTimerViewModel.java` + `SectorsView.java`.

All comparisons are **position-matched, not time-matched**:

- **Delta time** = myElapsed(at distance D) − bestElapsed(at distance D).
- **Delta speed** = mySpeed − bestSpeed at same position (braking/exit
  judgement).
- **Sector progress**: flash green/red per completed sector vs. best.
- **Delta-rate bar color**: rate of change of delta (green gaining /
  red losing / white flat, blended) — shows within-corner effect of a
  line change.
- Best lap selectable (current event or another), or target-lap-time mode.
- Stint timer (endurance): orange under warn threshold, red past max.

The same `MATH_DELTA_*` / "time at same position" machinery is reused for
video distance-sync (`OverlayController.getSlaveLogTimeDelta`).

## 2.3 Sector analysis ("where and why you gained/lost time")

`fragment/analysis/sectors/SectorsFragment.java`. Per sector vs. baseline
log:

- Times: elapsed, entry time, exit time + **theoretical best** (sum of
  each sector's best time across logs). Green/red vs baseline.
- Channels: entry speed, exit speed, avg speed, distance, avg lateral
  accel, avg throttle % (OBD/CAN required), sector distance.
- Sector map: animated position markers replaying all logs through the
  sector simultaneously.
- Time-delta trace: shaded area + **background highlights at sharp delta
  changes** — auto-flags where time was won/lost.

## 2.4 Event Optimal Lap

`fragment/analysis/optimal/OptimalLapSectorsFragment.java`. Fastest
sector per log across the event → synthesized theoretical best lap; only
contributing logs shown.

## 2.5 Apex Coach (beta) — turn-by-turn coaching

`model/analyze/turn/` + `fragment/analysis/turns/TurnCoachFragment.java`
(+ `view/turns/TurnsMapView.java`).

- **Detection** via math channels (radius estimation + circle-center
  solving): `MATH_RADIUS`, `MATH_RADIUS_DIFFERENTIAL`,
  `MATH_DETECTED_RADIUS`, `MATH_TURN_CENTER_X/Y`, `MATH_TURN_DIRECTION`,
  `MATH_HEADING`, `MATH_TURN_NUMBER*`.
- `turn/a.java` (`TurnsParser`): assigns samples to turn N, builds `Turn`
  = `TurnComponent`s — **BRAKE → ENTRY → EXIT** sample ranges.
- `TurnMetric` (8): BRAKE_START_SPEED, BRAKE_ELAPSED_DISTANCE,
  BRAKE_ELAPSED_TIME, ENTRY_EXIT_ELAPSED_TIME, ENTRY_SPEED, APEX_SPEED,
  APEX_DISTANCE, EXIT_SPEED.
- `Turn.Geometry`: `EARLY_APEX` / `LATE_APEX` / `CONSTANT_RADIUS` — from
  where min-speed (apex) falls relative to turn geometry.
- UI: per-turn metrics comparison across logs on a turn map.

## 2.6 Analysis widgets & charts

- Map callouts at position markers: Δ time, Speed, Throttle, Brake.
- Friction circle view: lat vs. long accel scatter per log (unused-grip
  gaps). `view/FrictionCircleView.java`.
- 14 prebuilt charts (`fragment/analysis/charts/LineFragment.java`):
  speed & Δtime vs dist, speed & throttle vs dist, lat+combined accel vs
  dist, RPM vs speed (gearing from `MATH_RPM_SPEED_RATIO` clusters +
  `MATH_CALC_GEAR_CHANGE`), accel/speed/turn-radius histograms.
- Video jog widget ties extracted frames to analysis position.

## 2.7 Supporting pieces

- `SectorType.START` markers drive lap timing AND video slave offset.
- `model/analyze/position/PositionFilterField.java`, `d.java` —
  filtering/interpolation so deltas compute on smoothed data; raw logger
  data preferred when available.
- `model/analyze/render/RenderControl.java` + `RenderSamplesType` —
  shared sample-selection used by both on-screen analysis and video
  overlay data binding.

---

# Part 3 — Implementation notes for Citius

Ranked by leverage:

1. **Overlay = off-screen View tree → Bitmap → encoder input Surface.**
   Inflate/build layout, draw to `Canvas` over reused `ARGB_8888` bitmap
   per frame, upload as GL texture onto `MediaCodec.createInputSurface()`,
   `eglPresentationTimeANDROID` + swap. Density-dpi override
   (`420 * min(w,h)/1080`) = free output-resolution scaling. No FFmpeg.
2. **Camera frame compositing**: `MediaExtractor` → decoder →
   `SurfaceTexture` output surface → `glReadPixels` → Bitmap →
   `ImageView` inside the same layout (PiP/side-by-side for free).
   Reuse bitmaps; run in dedicated process.
3. **Sync layers**:
   - confirmed-start timestamp when SDK provides it (better than
     calibrated delay — your plan already requires confirmed state);
   - red-flash calibration fallback (~1 `View` + mean-red-channel scan +
     `flashWall - cmdTime - flashPTS`);
   - `.insgps` sidecar = our GPMF equivalent for auto-sync;
   - manual nudge UI that writes back to per-camera delay estimate.
4. **LRV/proxy-first download**; full-res lazily at export.
   **Chapter remux** (sample-level concat), never re-encode.
5. **`:videoService` separate process + Room-persisted jobs** —
   transcodes survive app death.
6. **Probe `MediaCodecInfo`/`VideoCapabilities`** before offering output
   qualities; "experimental" escape hatch.
7. **Math-channel layer** computed once over normalized samples → powers
   lap timing, sectors, optimal lap, turn detection, delta analysis, and
   overlay data binding alike.
8. **Position-matched delta** (`time at same distance` queries) is the
   primitive under predictive timer, sector analysis, optimal lap, and
   video distance-sync.
9. **Turn detection**: radius+differential math channels → BRAKE/ENTRY/
   EXIT segmentation → 8 metrics + apex classification ≈ the entire Apex
   Coach in ~3 classes.
10. **Coaching = comparisons**: vs best lap / baseline log / other logs —
    delta-rate coloring, sector flash, theoretical-best synthesis,
    friction-circle gaps, sharp-delta highlights.

## File index (decompiled)

| Area | Path under `cs_src/` |
|---|---|
| Transcode engine | `sources/com/petrel/datastorm/video/android/{a,b,c,d,e,f,g}.java`, `VideoConcat.java`, `EOSException.java`, `AudioSampleEncoding.java` |
| Job dispatch | `sources/defpackage/p88.java`, `b88.java` |
| Codec/GL helpers | `sources/defpackage/{au0,kz2,zt0,o28,b10,z00,cx2}.java` |
| Overlay UI | `sources/com/petrel/datastorm/view/overlay/OverlayController.java`, `defpackage/{vp4,wp4,yp4,i58,lp4,w13}.java` |
| Overlay layouts | `sources/com/petrel/datastorm/core/video/overlay/OverlayLayout.java`, `resources/res/layout/video_overlay_*.xml` |
| Gauge views | `sources/com/petrel/datastorm/core/video/overlay/view/*.java` |
| Camera control | `sources/com/petrel/datastorm/video/recorder/**` (http, gopro, garmin, internal, opengopro) |
| USB / GP Link | `sources/com/petrel/datastorm/lib/usb/cdc/**`, `video/recorder/gopro/opengopro/UsbOpenGoProCamera.java` |
| RTSP preview | `video/recorder/gopro/opengopro/RtspToRtmpRelay.java` |
| Calibration | `sources/com/petrel/datastorm/activity/settings/calibration/video/{VideoCalibrationFragment,d,e,a,b,c,VideoTiming,VideoCalibrationFrameList,VideoFrame,VideoFramePagerAdapter}.java` |
| Video service | `sources/com/petrel/datastorm/activity/service/{VideoService,OwnProcessVideoService,InProcessVideoService,VideoServiceProcess}.java` |
| Video job model | `sources/com/petrel/datastorm/storage/model/video/VideoJob*.java` |
| Math channels | `sources/com/petrel/datastorm/model/analyze/MathsSampleField.java` |
| Predictive timer | `sources/com/petrel/datastorm/activity/circuit/{CircuitTimerViewModel,SectorsView,a,b,c,d}.java` |
| Sectors | `sources/com/petrel/datastorm/fragment/analysis/sectors/*` |
| Optimal lap | `sources/com/petrel/datastorm/fragment/analysis/optimal/*` |
| Apex coach | `sources/com/petrel/datastorm/model/analyze/turn/{Turn,TurnMetric,TurnComponent,a}.java`, `fragment/analysis/turns/*`, `fragment/analysis/view/turns/TurnsMapView.java` |
| Analysis model | `sources/com/petrel/datastorm/model/analyze/{Analyze,AnalyzePosition,d,e,f,g,h,position,render}.java` |
| In-app docs | `other-apk/circuitstorm.apk` → `assets/app-storm-user-guide/*.html` |

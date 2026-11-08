# November 7 run-001 investigation

Status: offline investigation completed November 7, 2026. Capture-side loss localization, actual first-frame alignment, and destination-editor acceptance remain open. Scope: diagnose the supplied recording and write a separate, evidence-based fix plan; no application changes made.

## Investigation plan

1. Inventory and preserve `../../testfiles/run-001*` and the supplied MP4; distinguish Android capture artifacts from alignment exports.
2. Reconstruct GNSS, phone monotonic, phone UTC, camera command, and video frame-zero clocks. Reproduce the alignment result and identify why Wi-Fi did not establish synchronization.
3. Count acceleration measurements in the source CSV, GPX, and FIT; trace generation and serialization. Separate absence of data from editor support and physical accuracy.
4. Quantify speed sample intervals before and after import. Determine whether trace gaps originate in acquisition, clock conversion, channel merging, or rendering.
5. Compare the CSV in the RaceRender screenshot with the actual capture and corrected-export schemas; verify header, time, units, and asynchronous rows.
6. Trace creation and sharing of `run-001.fit`, treated as the unwanted artifact in item 5 of the request.
7. Run relevant existing checks and independent FIT decoding; document limits of verification in external editors.
8. Write `run-001-fix-plan.md` with prioritized changes, regression checks, and acceptance criteria.

## Progress and evidence

### Initial inspection

- Repository instructions read. Raw files will remain unchanged. Missing measurements must remain missing; GPS-derived acceleration must not be represented as measured IMU data.
- Supplied artifacts include the Android unified CSV, GPS/NMEA/clock/camera diagnostics, FIT, `run-001-synced.gpx`, and a 662,603,204-byte MP4.
- The camera log explicitly reports Wi-Fi connected, but the recording media-clock request returned zero. The event log says “no camera/phone clock mapping established.” Transport changed; the required clock relationship is still absent.
- The supplied `run-001.csv` has Android diagnostic headers (`elapsed_ns,phone_utc_ms,...`), not the alignment export's RaceRender headers. This distinction requires checking before changing the browser exporter.
- Android `SessionLog` creates a FIT automatically and `SessionStore` includes FIT in shareable files. The unwanted artifact is therefore explainable in source, pending a closer trace.

### Timing reproduction completed

- Video metadata: duration **91.674917 s**, MP4 creation UTC **2026-11-07T22:27:34.000Z**, first-frame media timestamp **526593416 microseconds**. These are different clock domains; creation UTC is not a verified frame-zero clock.
- CSV import: first GPS UTC **22:27:29.500Z**, duration **93.815964 s**, 469 GPS samples. GNSS-clock rows show phone UTC minus GNSS UTC between **2.008 and 2.094 s**, median **2.036 s**. This includes clock-reference sampling effects; it is not a calibrated camera correction.
- The importer removes receiver arrival delay: median GPS retiming is **-0.315 s**. Android FIT instead timestamps GPS using phone arrival UTC (`SessionLog.fix` -> `FitWriter.writeGps`): its first GPS timestamp is **22:27:32.017Z**, **2.517 s** later than that fix's GNSS UTC. This difference is not constant across fixes.
- `setLocalTime` sent phone time at one-second resolution; `startCapture` completed about 0.080 s after run start, while recording status arrived about 3.200 s after run start. Neither callback timestamps the first acquired frame.
- Camera media-time probe returned zero over Wi-Fi. There are **zero usable camera probes** in the imported log.
- Bounded video reads recovered **460 motion bins**. Instrumenting a temporary copy of `alignment/motion.ts` located rejection at line 73: only **89 GPS yaw samples** survive its continuity filter; the matcher requires at least 100. No match was obtained, and no threshold was relaxed.
- `suggest()` then chooses `startCapture`, yielding **+0.57896625725 s**, exactly the screenshot's **00:00.579 log time** at frame zero. The UI label beside the video describes its UTC estimate; the selected alignment itself is the camera-command fallback.
- Regenerating GPX with this fallback, the MP4 creation UTC, and the video duration produces a **byte-for-byte match** to supplied `run-001-synced.gpx`. Thus the misleading result is reproduced through the current code, not merely inferred from screenshots.
- A creation-time-only subtraction would yield +4.500 s, but mixes unverified camera UTC with GNSS UTC. Neither this nor the prior recording's offset is an established correction for this run.

Relevant code: `citius-align/src/alignment/sync.ts`, `alignment/motion.ts` (`gpsYaw` continuity filter), `data/session.ts`, `core/timeline.ts` (`suggestStartOffset`), `app/.../SessionLog.kt`, and `FitWriter.kt`.

### Acceleration traced through each artifact

| Artifact | Observation | Conclusion |
| --- | --- | --- |
| Android `run-001.csv` | 468 samples for each acceleration axis; first fix has no derivative | Acceleration was captured as a GPS-derived estimate |
| Android `run-001.fit` | Independent Garmin decoder: 469 record and 469 GPS metadata messages, **no accelerometer messages or developer acceleration fields** | This FIT cannot supply the recorded acceleration |
| Supplied `run-001-synced.gpx` | 456 samples per acceleration axis in Citius extensions | Data exists, but editor interpretation of these custom fields is unverified; the user reports no display |
| Diagnostic browser FIT generated in memory | 456 native accelerometer messages, no Garmin decode errors; first X = 0.157342 g, Y = 0.013052 g | Browser FIT and Android FIT are different implementations; decoder success does not prove VIRB/Studio display support |

`GpsAccelTracker` computes unsmoothed `dv/dt` and `speed * d(course)/dt` using GPS UTC. Recomputed all 468 derivatives: maximum disagreement is below **0.0005 m/s²**, consistent with CSV rounding. Longitudinal range is -6.173 to +5.144 m/s²; lateral is -6.630 to +5.017 m/s². There is no evidence here of a unit/formula serialization error in the CSV. This does not establish physical accuracy: course noise, GPS filtering, and sparse intervals affect the estimates.

`SessionLog.fix` calculates acceleration for CSV, but calls `fitWriter.writeGps(fix, utc, alt)` without acceleration. Android `FitWriter` never emits it. The browser imports the estimates as `accel.*` and writes native calibrated acceleration fields, losing an important distinction between GPS-derived acceleration and measured IMU acceleration. The current model needs explicit provenance, consistent with repository rules for `derived.*` channels.

### Speed continuity quantified

- **469 / 469** source speed measurements survive browser import. None are blank. Source GNSS span is **93.8 s**, average observed rate about **4.99 Hz**, despite a nominal median interval of **0.1 s**.
- There are **96 intervals greater than 0.3 s**, including **14 greater than 0.6 s**; largest is **1.1 s**, at GNSS **22:27:34.500–22:27:35.600Z**. The current drift-mapped render threshold is 0.300051 s and produces exactly 96 breaks. Comparisons to a literal 0.300000 s after clock mapping overcount threshold-edge intervals; use the channel's own threshold.
- The NMEA log contains 467 RMC sentences, all marked valid. It contains the same 96 gaps and the same largest gap. All but the last RMC timestamp occur in the unified GPS CSV; the raw NMEA log begins after the first three GPS fixes and ends one fix later. These boundary differences do not explain the internal gaps.
- Therefore these are missing measurements **by the NMEA logging stage**, not speed values lost during browser import or export. Receiver output, Bluetooth delivery, framing, and capture scheduling remain possible upstream causes. Calling them satellite-fix outages is not justified by these files.
- The camera's Wi-Fi transport is separate from the external GPS client's Bluetooth SPP connection (`BluetoothGpsClient.kt`). Switching camera transport does not replace the GPS data link.
- `drawTrace()` breaks the path using `connected()`; `at()` refuses interpolation across those gaps. This explains the dashed appearance without a chart-only rendering bug. Increasing the threshold would conceal missing data and alter motion matching; it is not a capture fix.
- `GpsAccelTracker` permits derivatives over gaps up to 3 s, while display continuity stops around 0.3 s. This inconsistent policy needs an explicit decision and tests.

### RaceRender CSV diagnosis

- Supplied unified CSV: **567 rows, zero ragged rows**, 469 GPS, 91 GNSS-clock, 6 camera, and 1 camera-sync row. It is structurally valid as a Citius capture log.
- It has **no `Time` column in seconds**, no RaceRender column contract, and mixes diagnostic rows with sensor rows. Renaming it or selecting arbitrary numeric fields cannot fix that.
- The screenshot shows raw data values treated as field names and a **one-second duration**. The raw schema is incompatible with automatic RaceRender interpretation; the precise heuristic that selected a data row as a header is not verified without the application.
- The browser's `alignment/export.ts` already emits `# RaceRender Data`, `Time`, `MPH`, `Heading`, and `X`/`Y` in g. The screenshot references `testfiles/run-001.csv`, which is the raw Android log, not this output. There is no corrected RaceRender CSV among the supplied files.
- RaceRender's [official format specification](https://racerender.com/Developer/DataFormat.html) requires chronological sample time and documents these channel names. The problem includes artifact naming/export routing, not only CSV serialization.

### Unwanted FIT creation and sharing

Item 5 is interpreted as referring to the explicitly named `testfiles/run-001.fit`.

- `SessionLog` unconditionally opens `FitWriter` during initialization and writes/flushes/closes it throughout capture.
- `SessionStore.RUN_FILE` matches both `run-NNN.fit` and `run-NNN.csv`; `Info.shareable` includes those run files and standalone FIT files.
- Android UI text still advertises `.fit + .csv`. This is an active legacy capture/export path, not a browser-generated duplicate.
- The FIT passes Garmin integrity validation. It is unwanted and semantically incomplete for this workflow, not a corrupt file. Existing evidence files were not deleted.

### Verification and reproducibility

- Diagnostic harness: `citius-align/output/investigate-run-001.mjs`; run from `citius-align` with `node output/investigate-run-001.mjs`.
- Detailed evidence: `citius-align/output/run-001-evidence.json`. Temporary instrumented motion code stays under ignored `output/`; production source is untouched.
- CSV SHA-256: `c572a18b86adf0d596fa2eb420bd72d5b0f7375f2665db7185ed0a6b63502bda`.
- Video inspection read **9,473,570 bytes**, largest individual read **4,194,304 bytes**; no full-video load or upload.
- Existing `npm test`: **90 passed, 5 skipped, 0 failed** (95 total). Initial sandbox run could not spawn workers (`EPERM`); authorized retry succeeded. Skips include unavailable older local recordings. Passing tests do not cover this recording's complete user workflow.
- No Android build was needed for this documentation-only investigation. No claim of successful imports in RaceRender, VIRB Edit, or Studio is made.

## Remaining work

Package comparison follow-up: see [GPS app comparison](gps-app-comparison.md).
The user reports steady 10 Hz in both vendor SkyPro and RaceChrono, making
Citius's capture path and connection configuration the priority comparison.

1. Establish a visible-event alignment for this run, then verify another event near its end. No trustworthy final offset has yet been established.
2. Instrument byte/frame/queue counts in a new GPS capture to localize loss before the logged NMEA stream.
3. Validate acceleration and timing in the actual destination editors using distinctly named outputs and recorded app versions.
4. Implement the accompanying [fix plan](run-001-fix-plan.md). Original supplied files remain unchanged.

## Live ADB follow-up

- Pixel 11 Pro connected and authorized over ADB. Installed `com.citius` permits `run-as`, confirming it is debuggable; no reinstall or data clearing performed.
- Launched Citius and connected the paired `XGPS160-45E83A` through its setup UI.
- Initial live status: receiver is communicating, but reports **no valid position**, **fix quality 0**, **0 satellites**, **HDOP 99.9**. The rejected-message counter reached 46 during the initial observation. This is not evidence of checksum failures: the displayed rejection reason is no valid position.
- Camera remains disconnected. No new recording started. A usable satellite fix is needed before reproducing speed/position gaps; simultaneous internal-position comparison still requires additional instrumentation.

### Stationary baseline recordings after satellite acquisition

Conducted November 7, 2026, approximately 19:40–19:43 America/New_York. Used the existing debuggable app; no application code changes or reinstall. These are sequential samples, not a simultaneous accuracy comparison.

| Measurement | External XGPS160 | Phone GPS |
| --- | --- | --- |
| Session | `20261107-194003` | `20261107-194145` |
| Recorded fixes | 264 | 50 |
| First-to-last fix span | 68.9 s | 49.0 s |
| Observed rate | 3.817 Hz | 1.000 Hz |
| Smallest/largest fix interval | 0.1 / 0.9 s | 1.0 / 1.0 s |
| Interval distribution | 132 × 0.1 s; 98 × 0.4 s; remaining intervals 0.2–0.9 s | 49 × 1.0 s |
| Camera | Disconnected | Disconnected |

- External GPS acquired fix quality 1 with 13 satellites and HDOP 4.5 in the initial screen observation. The UI showed a checksum warning, but that status is not necessarily a current failure: the subsequent baseline contained **593 framed sentences and zero checksum failures under the app's standard-or-XGPS checksum rule**.
- All **264 valid RMC sentences** in the NMEA baseline have corresponding GPS CSV fixes. **117 intervals exceed 0.3 s**, already present in the NMEA log. Thus the camera need not be connected for the irregular cadence to occur, and these captured fixes are not being lost between framed NMEA logging and GPS CSV writing.
- Phone GPS showed 21 satellites in the setup screen and supplied a steady 1 Hz stream. Its one-second intervals are its observed cadence, not evidence of 49 dropouts. The generic analyzer's `gapsOver300ms` field must not be interpreted as loss for this source.
- The external run also recorded 63 phone GNSS clock references. Internal position/speed was not recorded simultaneously with external GPS; the current clock-reference sink retains only timing.
- Baselines and per-session `analysis.json` are under `output/live-gps/20261107-194003/` and `output/live-gps/20261107-194145/`. Analyzer: `citius-align/output/analyze-live.mjs`. Files remain on the phone too. The existing app automatically produced FIT files, reproducing the unwanted-artifact behavior; these evidence files were retained.
- Both logs were stopped. External GPS was selected again after the comparison; camera and phone-camera recording remained off.
- Next discriminating measurement: record bounded raw Bluetooth bytes and receive timestamps **before** `NmeaStreamFramer`, together with framing reset/skip counters. Current sentence logs cannot distinguish missing receiver output, delivery problems, and discarded pre-sentence bytes. Do not change rate commands or relax checksum validation based on this baseline alone.

### External retry with full GNSS measurements enabled

- User enabled **Force full GNSS measurements**, following [Sean Barbeau's article](https://barbeau.medium.com/gnss-interrupted-the-hidden-android-setting-you-need-to-know-d812d28a3821). ADB readback of `enable_gnss_raw_meas_full_tracking` returned **1** at the end of this test. The setting was not toggled by the agent.
- This setting concerns the phone GNSS measurement subsystem and duty cycling; it does not configure the external receiver's Bluetooth stream. Citius uses the phone's GNSS location timestamps for clock references, but external fixes are received through `BluetoothGpsClient`. No controlled on/off comparison was performed, so do not infer the setting caused the rate difference below.
- Reconnected XGPS160; initial screen showed fix quality 1, 14 satellites, HDOP 1.2, 2.6 Hz, and two rejected messages.
- Session **20261107-195906**, approximately 19:59–20:00 America/New_York: **186 valid GPS fixes over 58.5 s = 3.162 Hz**, maximum interval **1.2 s**, **101 intervals over 0.3 s**. Camera remained disconnected. Log stopped and pulled to `output/live-gps/20261107-195906/`.
- Captured **464 framed NMEA sentences**, including **195 RMC**, **186 valid RMC**, and **13 checksum failures across RMC/GGA**. All 186 valid RMC fixes reached CSV. Unlike the earlier clean baseline, this run includes concrete malformed/truncated/mixed sentence evidence.
- Examples retained in `analysis.json` and `events.log`: a GGA prefix followed by RMC-style speed/course/date fields; a shortened RMC ending `4235.6209126,,,A*78`; and an RMC with embedded GGA-style fields. These prove corruption or byte loss by the post-framing logging stage, not which upstream stage introduced it. Do not accept malformed sentences to inflate the update rate.
- The enabled full-GNSS setting did **not** restore 10 Hz external fixes in this retry. Keep investigating receive/framing behavior against the working apps and collect pre-framing raw bytes.

### Pre-framing raw capture isolates the loss stage (Nov 7, ~20:24)

- Added `android.util.Log` mirroring in `BluetoothGpsClient` (tag `CitiusGps`): every raw socket chunk (`raw[N]`) and every framed sentence (`nmea $...`). Live capture via `adb logcat` — no session recording needed.
- **First connect (no keep-alive):** stream opened with a binary firmware-response frame (response to cmd 0x1B kick), then ~5 s of **perfect 10 Hz** RMC (every 0.1 s epoch present: 12415.8→12420.9), then collapsed into **~500 ms delivery bursts** covering only ~half the epochs (e.g., .0/.3/.4/.8/.9 present, .1/.2/.5/.6/.7 absent). Effective ~4–5 Hz — matching the 3.16 Hz recorded-session baseline.
- **Zero malformed/checksum-bad sentences in this capture.** The framer and parser are clean; missing epochs never arrive at `inputStream.read()` — the loss is upstream of the app, in the Bluetooth link or the receiver's UART bridge.
- Interpretation: after TX goes silent (~5 s), the link throttles into ~500 ms windows; the XGPS160's bridge buffer overflows between windows and epochs are dropped. This is the same failure mode RaceChrono's `otherExpertRfcommUpdateRateWorkaround` addresses with a timed 1000 ms ASCII-space write.

### Keep-alive fix verified (Nov 7, ~20:29)

- `BluetoothGpsClient` now runs a `gps-keepalive` thread writing one space byte + flush every 1000 ms while connected.
- Result: **794 consecutive unique RMC epochs at exact 10 Hz over ~79 s, zero gaps >100 ms, zero malformed sentences.** The only flagged interval was a minute-rollover artifact in epoch math (59.9→00.0).
- Rate no longer decays: 10 Hz sustained for the entire observation window, not just the first 5 s.
- Caveat: debug `CitiusGps` logcat mirroring is still enabled and emits ~30 lines/s; remove or gate before release.
- Earlier corrupted-sentence captures (13 checksum failures, session 20261107-195906) were likely the same throttle-overflow mechanism under worse RF conditions; revisit if they recur with keep-alive active.
- Implication for the five export issues: speed-graph dropouts and uneven CSV cadence were caused by real upstream sample loss, not export formatting. Fixes downstream (smoothing, CSV, video sync) can now assume genuine 10 Hz input.

## Camera↔phone clock: the real sync failure (Nov 7, ~20:40–21:00)

### Root cause found

`startRecording` reads back `isWorking()` once at 750 ms. Over WiFi the Ace Pro's start acknowledgement consistently lands ~2 s late, so `working` was false, the `if (working)` block was skipped, and `startPreviewForSync` **never ran in any real session**. The periodic poller later flipped state to Recording but never started the preview feed. Verified live: logcat showed "Start sent; camera not reporting recording yet" at +2.1 s, poller-detected Recording at +4 s, zero preview callbacks in every run. This is why "switching to WiFi did nothing" — the WiFi clock channel was built but never activated.

### What the camera actually offers (fw v1.1.0_build1)

- `fetchMediaTime` returns **0 over BLE *and* WiFi** — dead end on this firmware.
- `mediaOffset/V2/V3` return **calibration blobs** (IMU/lens parameters), not a media↔RTC clock map; V6 empty. `activateTime` = 2024-03 first-boot timestamp.
- Preview-stream `PreviewStreamFrame.timestamp` is the working channel: **millisecond units, boot-relative, same domain as MP4 trailer field 24 `firstFrameUs`** (×1000).
- `setLocalTime` remains whole-second only (measured truncation ~69 ms in the Nov-6 run; up to ~1 s + RTT worst case).

### Verified end-to-end (session 20261107-205532, VID_20261107_205534_001.mp4)

- Fix: `startPreviewForSync(device)` now also fires from the poller's idle→recording transition.
- 1,755 `preview_stream` clock rows captured; camera clock runs +865 ppm fast (~52 ms/min — inside drift-fit range).
- Trailer: `firstFrameUs = 1010066443` (1010.066 s uptime) vs first probe 1011190 ms — domains match.
- `computeVideoSync` on real data: **method=camera-clock, offset=2.0146 s, unit=ms, 1755 probes, zero warnings** — replaces the prior start-event estimate (the ~337 ms error band).
- Unified CSV carries all 1756 `camera_clock` rows; web parser path (`source=camera_clock`) confirmed.
- Residual bias: WiFi one-way latency (p50 ≈14 ms, p95 ≈64 ms) folds into the mapped offset as a roughly constant shift; acceptable for autocross, worth a visible-event sanity check once.
- Note: `firstGpsUtcMs` (trailer field 36) = phone-fed GPS embed timestamp, not a frame anchor — camera has no GPS; SDK `startCapture(gpsInfo)`/`setGpsInfo` can inject ours (relevant for Virb/Studio telemetry).

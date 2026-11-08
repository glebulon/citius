# run-001 fix plan

Prepared November 7, 2026, after the [recording investigation](run-001-investigation.md). This is a proposed implementation sequence, not a claim that fixes have shipped.

## 1. Remove the misleading capture/export paths

**Confirmed defects:** Android creates/shares an unwanted FIT lacking acceleration and using arrival timestamps; its raw CSV is being opened as an editor CSV.

- Stop automatic Android FIT creation and default attachment in both manual and autocross sessions. Update `SessionLog`, `SessionStore`, export selection, UI labels, and related tests/documentation together.
- Preserve old FIT files on disk and keep intentional FIT import/conversion available. Browser FIT remains an explicitly selected output; do not delete the independent converter as part of removing capture-time FIT.
- Give artifacts distinct roles and names: retain a raw capture CSV with all clock evidence, and emit `run-001-racerender.csv` only through a destination-specific converter. Preserve compatibility with existing raw filenames on import.
- Make Android sharing accurately describe raw capture data. Route the editor-ready workflow through the corrected exporter; do not imply the raw shared CSV is ready for RaceRender.

**Acceptance:** new manual and autocross sessions create no unsolicited FIT; default sharing excludes historical FIT files; raw CSV keeps clock/camera evidence; existing old sessions still load. RaceRender output has one recognized header, seconds-based chronological time, correct mph/g units, no diagnostic-only rows, and the expected roughly 91-second retained span for this sample—not one second. Verify in RaceRender, including its field picker.

## 2. Make synchronization failure explicit

**Confirmed defect:** unsuccessful clock/motion methods fall back to +0.579 s, which can be exported as “synced” without an established first-frame relationship.

- Return structured motion failure reasons and coverage counts. For this fixture report “89 usable heading-rate samples; minimum 100,” alongside the unavailable media clock.
- Separate candidate clock/command offsets from a verified alignment. Keep candidates useful for preview, but display their origin and uncertainty prominently beside the offset and in the export report/name.
- Require a concrete alignment step before presenting an export as verified: valid clock mapping or user-selected matching video/telemetry event. Allow an intentional estimate export with an explicit unverified status.
- Provide an event-pair workflow and a second-event check near the end. Retain the existing sign convention: `telemetry time = video time + offset`. Report residual drift instead of silently forcing a constant shift to fit both events.
- Do not hard-code +4.500 s, a Wi-Fi delay, the previous recording's +5.413 s, or a lower motion threshold. Phone, GNSS, camera UTC, and media clocks must stay distinct.
- Keep bounded video reads. Record camera command brackets and unsupported media-clock results; another camera time setter call does not establish frame synchronization.

**Acceptance:** the supplied files reproduce the failure reason and unverified +0.578966 candidate; no automatic “recorded” status. A saved manual event alignment survives reload and produces the same timing in preview, CSV, GPX, and FIT. Validate the beginning and end against visible events; define the measured residual tolerance before claiming frame accuracy.

## 3. Find and fix GPS sample loss before changing smoothing

**Confirmed condition:** 96 speed gaps already exist in NMEA. Exact upstream cause is still unknown.

Live follow-up: a camera-disconnected stationary recording reproduced irregular external cadence (264 fixes / 68.9 s, 117 intervals over 0.3 s, maximum 0.9 s). Every logged valid RMC reached CSV, with no checksum failures during that recording. A separate phone-GPS recording was exactly 1 Hz. Prioritize raw-byte capture before framing; these results narrow the investigation but do not identify receiver versus transport versus framing loss. See the investigation log for artifacts and limitations.

A second external retry with the user's full-GNSS setting enabled captured 186 valid fixes / 58.5 s and **13 malformed/checksum-failing NMEA sentences**. The user reports 10 Hz operation in SkyPro and RaceChrono. Compare their transport/parser paths (see `gps-app-comparison.md`) and preserve malformed raw evidence; neither changing phone GNSS duty cycling nor loosening checksums fixes the demonstrated external-stream corruption.

- Add bounded capture diagnostics around `BluetoothGpsClient`, `NmeaStreamFramer`, parser callbacks, main-thread dispatch, and log queues: bytes read, completed frames by type, framing resets, checksum failures, enqueued/processed fixes, queue depth/age, and receiver UTC intervals. Keep payload logs local and optional.
- Replay logged NMEA and crafted chunk/binary-boundary cases through the framer/parser. Count every accepted RMC through to the GPS CSV; test run-start/run-stop boundaries separately.
- Compare a new recording with camera idle and camera recording on Wi-Fi using the same GPS setup. Verify receiver output-rate configuration rather than assuming 10 Hz. Measure enough steady recording time to distinguish bursts from missing UTC ticks.
- Fix the stage shown to lose samples. Avoid blaming Bluetooth, the receiver, or UI scheduling without stage counters.
- Preserve actual gaps in exports and numeric lookups. Show continuity statistics and missing regions clearly; a smoother line must not invent speed values. Any optional filtered display must be explicitly derived and segmented at gaps.

**Acceptance:** all valid received RMC fixes survive the capture pipeline, except explicitly documented run boundaries. At a verified configured 10 Hz rate, sustained capture shows the expected cadence or reports a quantified upstream shortfall. Existing run-001 continues to retain all 469 samples and all 96 known gaps; no zero-fill or held samples appear.

## 4. Define acceleration provenance and validate editor support

**Confirmed defects/limitations:** Android FIT has no acceleration; GPX custom fields are not displaying for the user; browser native acceleration messages have only decoder validation.

- Model recorded GPS derivatives as `derived.*` channels with source, units, axis/sign convention, differentiation interval, and gap policy. Migrate legacy `accel.*` imports without dropping values. Preserve original values and avoid rebranding derivatives as an IMU measurement.
- Reconcile the 3 s derivative limit with the display's roughly 0.3 s continuity policy. Default derived computation should not bridge intervals the application declares missing. If filtering is added, use actual sample times, preserve breaks, and document latency.
- Keep RaceRender mappings explicit: longitudinal -> X, lateral -> Y, both in g. Preserve positive/negative/zero values and missing first derivative.
- Treat GPX acceleration as unsupported for the user's editor workflow until an actual import proves otherwise. Do not promise that custom tags will activate native editor widgets.
- Build a small compatibility fixture with known signed acceleration, subsecond times, and missing axes, plus a distinctly named real-run FIT. Decode independently, then import into VIRB Edit and Insta360 Studio and record versions, import options, observed fields, units, and timing.
- If native calibrated FIT fields fail there, investigate the editor's accepted schema against a known-working file before further writer changes. A valid FIT checksum or Garmin SDK decode is not the acceptance criterion. Keep provenance even if a target requires conventional acceleration fields.

**Acceptance:** a real import visibly reproduces signed acceleration and speed in each claimed supported editor. Unsupported combinations are labeled honestly. CSV retains the 468 recorded derivatives before video clipping; clipping uses the selected alignment and produces consistent counts across formats. Derivative arithmetic matches source to rounding, without claiming GPS derivatives equal physical IMU acceleration.

## 5. Regression and release checklist

- Add a portable sanitized fixture representing this run's zero camera probe, sparse GPS cadence, and raw/corrected artifact distinction. Keep full local-file regressions separate so missing recordings cannot silently stand in for end-to-end coverage.
- Cover unwanted FIT creation/sharing, raw CSV routing, motion rejection reasons, clock-domain separation, signed derived acceleration, duplicate timestamps, asynchronous rows, and gap preservation.
- Run existing TypeScript tests and build after implementation; run Android unit tests and assemble after capture/export changes. Current baseline: 90 pass, 5 skip, 0 fail.
- Record editor screenshots/results for the specific corrected artifacts, plus two visible timing landmarks. Publish compatibility claims only for tested combinations.
- Update the investigation log after each phase with changes, commands/results, measured before/after behavior, and unresolved items. Do not mark the overall issue fixed while capture loss or editor acceptance remains unverified.

Implementation order: artifact routing and unwanted FIT removal; explicit synchronization failure and manual verification; capture instrumentation and loss fix; acceleration provenance and editor compatibility. Some acceptance checks require new hardware recordings or interactive editor imports and remain pending.

## Fix 1 — XGPS160 link keep-alive (verified)

**Problem:** Citius's TX side goes silent after the connect-time firmware kick. ~5 s later the XGPS160 SPP link collapses into ~500 ms delivery bursts and drops roughly half of the 10 Hz epochs before they reach the socket. This produced the 3–5 Hz effective rate, the speed-graph dropouts, and (under worse conditions) truncated/mixed sentences.

**Fix:** `BluetoothGpsClient` starts a `gps-keepalive` thread on connect that writes a single ASCII space to the socket every 1000 ms (mirroring RaceChrono's `otherExpertRfcommUpdateRateWorkaround`). Thread is interrupted on disconnect/error; write failure exits the loop quietly.

**Verification:** live `adb logcat -s CitiusGps` capture, Nov 7 ~20:29 — 794 consecutive 100 ms RMC epochs (~79 s), zero gaps, zero malformed sentences vs. prior ~50% epoch loss after 5 s. See `run-001-investigation.md`.

**Follow-ups:**
- Re-record a real driving session and re-check speed-graph smoothness + fix cadence in the exported CSV.
- Remove or build-gate the `CitiusGps` raw/nmea logcat mirroring before release (high volume).
- If corrupted sentences ever reappear with keep-alive active, capture pre-framing bytes again (the `gpsBytes` session-table hook is still in place).

## Fix 2 — camera clock feed: start preview on late recording detection (verified)

**Problem:** `startRecording` read `isWorking()` once at 750 ms; over WiFi the Ace Pro's start ack lands ~2 s late, so `startPreviewForSync` never ran — the WiFi clock channel produced zero rows in every real session, and sync fell back to the ~1 s-granularity start-event estimate.

**Fix:** `startPreviewForSync(device)` now also fires from the periodic poller's idle→recording transition — the one reliable detection point regardless of ack latency or who initiated the recording (manual, autocross, camera button).

**Verified:** session 20261107-205532 — 1755 preview_stream probes, trailer firstFrameUs same domain (ms×1000), `computeVideoSync` → camera-clock method, offset 2.0146 s, zero warnings. See investigation doc.

**Follow-ups:**
- Visible-event check in citius-align (one turn) to confirm residual WiFi-latency bias is small.
- SDK can inject phone GPS into the MP4 (`startCapture(gpsInfo)`/`setGpsInfo`) — path to embedded telemetry/acceleration for Virb Edit & Insta360 Studio.
- CitiusCam logcat mirroring is debug-useful and bounded (first 20 frames + every 300th); review before release.

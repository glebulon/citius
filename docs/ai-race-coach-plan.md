# AI race coach: build plan for Fast Coach

## Goal

Turn recorded laps and vehicle telemetry into specific, verifiable coaching:
where on the track time was lost, what changed between laps, and which single
experiment to try next. Start with **post-lap and post-session analysis**.
Treat live voice coaching as a separate, safety-gated feature, not the MVP.

This extends [the existing motorsport app plan](../motorsport-app-plan.md);
it does not replace its external-GPS and Ace Pro release requirements.

## What the article demonstrates (and what it does not)

The [Google Developers Blog article][article] describes a Sonoma Raceway
prototype with a 10 Hz vehicle telemetry feed via a custom USB interface,
Android dashboard, local Gemma 4 for low-latency/offline feedback, and Gemini
for heavier cloud-based driver analysis. It also names Python, Agent
Development Kit (ADK), and Antigravity in the development/orchestration stack,
and reports a Turn 2 throttle-zone finding associated with a 0.1 s gain.

The transferable idea is **instrument -> validate -> compare -> explain**,
with time-sensitive decisions kept local and cloud reasoning off the critical
path. The article is a case study, not a reproducible sensor specification,
independent performance benchmark, or guarantee that an arbitrary phone can
run the same model. Antigravity is optional development tooling, not a
dependency for Fast Coach's Android runtime. The [companion codelab][codelab]
uses a *virtual* race car and illustrates summarizing telemetry and combining
model suggestions with explicit rules; it is not proof of track-ready safety.

## Starting point and hard constraints

- `README.md` describes a Kotlin Android prototype with Bluetooth Classic
  NMEA GPS, timestamp-based 10 Hz verification, ELM327 polling of RPM and
  vehicle speed, and an in-memory route map. It does **not** yet persist
  sessions, time laps, or control the camera.
- A 10 Hz GPS timestamp rate is not 10 Hz accurate vehicle telemetry. ELM327
  PID rates are variable; RPM and speed alone cannot reveal braking pressure,
  throttle position, steering, or a mid-corner throttle application zone.
- Do not assert those signals exist until an actual ECU/adapter or dedicated
  logger exposes them with measured rates and calibrated timestamps. Mark
  absent channels as absent rather than estimating a "brake point" as fact.
- GPS + speed can support corner entry/exit speed and time-delta comparisons,
  but position noise, differing racing lines, traffic, weather, and driver
  intent can confound causal claims. Every insight needs source signals and
  uncertainty shown.
- Keep the Ace Pro hardware/SDK feasibility work in the existing plan; video
  is useful for review but should not block a separate coaching prototype.
  If shipping one combined product, the existing camera release gate still
  applies.

## Architecture to build

```text
GPS NMEA + optional OBD / future ECU logger
       -> timestamped raw samples + device/quality events (on phone)
       -> session recorder + track/lap engine + signal-quality checks
       -> distance-aligned lap comparison + deterministic candidate insights
       -> validated coaching cards (local, replayable)
       -> optional summarized, consented data -> cloud model
       -> schema-checked suggestions -> grounded cards for driver review
```

Use a foreground Android recording service to own the device connections and
persist raw samples and disconnects. Keep sensor I/O, timing, analysis, and UI
behind separate interfaces; screens observe session state. Store both device
time (where available) and monotonic phone receive time, plus source ID,
quality, units, and gaps. Retain raw data so derived laps and insights can be
recomputed after fixing an algorithm. Store metadata in Room and high-rate
samples in an append-friendly session file or equivalent tested format.

The deterministic layer computes crossings, lap/split times, distance-aligned
delta-to-reference, and candidates such as "exit speed was lower here." Each
candidate records lap IDs, track segment, signal coverage, numeric comparison,
confidence/limitations, and a link back to the plotted traces. A model may
phrase or prioritize validated candidates; it must not invent sensor readings,
claim causality, or generate an unchecked live command. An ungrounded response
is discarded. No vehicle actuation or autonomous driving control.

## Milestones and acceptance criteria

### 0. Prove the inputs (hardware gate)

- [ ] Choose receiver, phone, vehicle, OBD adapter, and a legal closed-course
  test location; measure GPS fix rate, timestamp precision, dropouts, and
  positioning error on that combination.
- [ ] Measure supported OBD PIDs, actual update rates per PID, and latency
  while GPS runs; inventory available throttle/brake channels, if any.
- [ ] Record a short reference dataset with consent and annotate a few known
  corners; include disconnected and low-quality intervals.

**Done when:** a saved sample dataset and channel/rate inventory distinguish
measured signals from wished-for signals. Stop any throttle/braking-specific
coaching if those channels cannot be measured reliably.

### 1. Record and time laps without AI

- [ ] Move GPS/OBD connection and recording ownership out of `MainActivity`
  into a foreground service with explicit start/stop and crash recovery.
- [ ] Persist raw telemetry, units, source clock/receive clock, permissions,
  quality events, and track/session metadata; add export/replay.
- [ ] Implement configurable start/finish and split lines, crossing direction,
  jitter rejection, and reproducible lap times from external GPS.
- [ ] Show connection health and live lap times; don't silently substitute
  phone GPS when the selected external GPS fails.

**Done when:** replaying the same recording reproduces lap/split times, and
dropouts, duplicate NMEA timestamps, and app interruption are visible rather
than silently corrupting a session.

### 2. Deliver a useful deterministic coach

- [ ] Align clean laps by progress around the track (distance/position), not
  by wall-clock timestamp alone; choose a reference lap and label traffic or
  missing data as unknown.
- [ ] Compute segment time delta, entry/apex/exit speed where geometry and
  coverage permit, and cross-lap consistency. Require minimum signal quality
  before reporting a difference; keep thresholds configurable and documented.
- [ ] Surface one or two evidence-backed cards after each lap or session:
  e.g., "You lost 0.3 s through segment 3; exit speed was 6 km/h lower than
  your reference lap." Show both lap traces and data-quality warnings.
- [ ] Let a driver dismiss or annotate a suggestion; save accepted/rejected
  examples for later evaluation, not automatic model training.

**Done when:** a replay test catches known differences, rejects corrupted
segments, and every displayed number is traceable to stored samples.

### 3. Add optional Gemini analysis, off the live path

- [ ] Summarize only relevant segments and channel quality into a compact,
  versioned input contract; opt in before sending location/driving telemetry
  to a cloud provider. Document retention, cost, and deletion.
- [ ] Ask for structured suggestions that cite supplied segment IDs and
  metrics; validate the response schema, references, bounds, and prohibited
  claims before display. Show "not enough evidence" if validation fails.
- [ ] Compare model suggestions against deterministic cards and human review;
  record false positives and latency. Cache completed analysis locally.
- [ ] Keep API credentials server-side if using a backend; never ship a
  reusable Gemini key in the Android APK. Offline recording and lap timing
  must work when cloud analysis is unavailable.

**Done when:** the feature improves reviewed suggestions on held-out sessions
without affecting recording or timing during network outages.

### 4. Consider live coaching only after supervised validation

- [ ] First test recorded-session playback with timed voice prompts. Define
  explicit "speak / defer / suppress" rules for speed, corner phase, stale
  data, GPS quality, prompt age, and repeat frequency; give the driver a
  physical or easily accessible mute.
- [ ] Prefer short pre-approved prompts selected by local rules. Evaluate a
  device-supported on-device model only if measured cold start, inference
  latency, battery/thermal behavior, and offline reliability beat this simpler
  baseline. Do not assume Gemma 4 runs acceptably on the target phone.
- [ ] Have a qualified driving coach review phrasing and track tests; begin
  with supervised closed-course sessions, with no distracting mid-corner
  instructions and no public-road use.

**Done when:** measured end-to-end freshness/latency, suppression behavior,
and field feedback pass predefined safety gates. Otherwise keep the product
post-lap only.

### 5. Integrate video and richer telemetry (separate gates)

- [ ] Link synced Ace Pro video to the session using confirmed recording
  state and measured clock offset per the existing camera plan; show clips
  alongside accepted coaching cards.
- [ ] Add verified throttle, brake, and steering channels only through
  independently tested device adapters; rerun clock, coverage, and signal
  validation before claiming braking/throttle insights.
- [ ] Consider Compose and a richer cockpit UI once the recording pipeline
  is stable; the current app need not be rewritten to prove the analysis.

## Tests and safety checks

- Replay tests for duplicate/out-of-order fixes, clock drift, dropouts,
  crossing jitter, opposite-direction crossings, and distance alignment.
- Golden sessions with human-annotated corner comparisons; track useful
  insight rate and false-positive rate separately from model fluency.
- Failure drills: no GPS, stale OBD, missing PID, no network, low storage,
  app backgrounded/phone locked, device reconnect, model timeout, and invalid
  model JSON. Default to silence or "insufficient data," never speculation.
- Measure on-device battery, temperature, storage, recording continuity, and
  UI frame rate on the actual target phone. Driver safety and local track
  rules take priority over lap-time gains.

## Decisions to make before implementation

1. Is the first deliverable **post-session coach** or **post-lap coach**? Both
   avoid in-corner distractions; post-session is simplest.
2. Which exact GPS receiver, phone, car/ECU, and adapter will provide test
   data? Is there a legitimate throttle/brake feed, or only GPS/RPM/speed?
3. Is cloud upload acceptable for track/location data, and is there a budget
   for a backend and Gemini API usage?
4. Is this an extension of the existing camera-required product or a separate
   coaching experiment? The existing release gates remain if it is one app.

## Sources

- [Google Developers Blog: Bridging the Domain Gap][article] (case study).
- [Google codelab: Building Trustable AI at 100 MPH][codelab] (simulation and
  guardrail example, not hardware validation).
- [`README.md`](README.md) and [the existing motorsport plan](../motorsport-app-plan.md)
  (current implementation and prior hardware/release constraints).

[article]: https://developers.googleblog.com/bridging-the-domain-gap-ai-race-coach-built-with-antigravity-and-gemini/
[codelab]: https://codelabs.developers.google.com/codelabs/trustable-at-100-mph

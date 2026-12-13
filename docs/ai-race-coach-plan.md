# AI race coach: approach and implementation plan

> **Status (2026-12-12): milestones 1–7 implemented.** Telemetry channels, format-2
> importer, coaching PIDs, car profiles, setup log, fact engine, rules, templates, pack,
> prompts, validator, tier selection, model catalog/download/install, LiteRT-LM runtime,
> report orchestration with cache, chat, coach tab on the analysis screen, car editor,
> post-run feedback sheet, and the launch download prompt are all in. 358 unit tests pass
> and `assembleDebug` builds. Not yet done: gyroscope logging (M8), live coaching (M9),
> video integration (M10), the benchmark-driven tier-downgrade prompt, and on-device
> verification of the LiteRT-LM generation path (the API usage compiles against 0.18.0
> but has not run on hardware).

_Amended 2026-12-12. Supersedes the original cloud-first draft: analysis now runs
on the phone with a local model, and car setup (tire pressure, swaybars, ...) is
part of the advice._

## Goal

Turn recorded laps/runs, GPS-derived acceleration, and OBD-II data into
specific, verifiable coaching **after** a run or session:

1. **Driving tips**: where time was lost and what to try: braking point, brake
   intensity, coasting, throttle timing, turn-in/apex, minimum speed, gear
   choice (downshift / hold gear / short-shift).
2. **Setup tips**, limited to what the driver says can be changed on *their*
   car (tire pressure is always adjustable; swaybars, dampers, brake bias, etc.
   only when configured), using how grip, speeds, and times changed **across
   runs** and what setup was used on each run.
3. **Follow-up chat**: the driver can ask "why was run 4 slower in sector 3?"
   and get an answer grounded in the computed data.

Everything runs on the phone, offline. Live in-car voice coaching stays a
separate, safety-gated milestone.

This extends [the existing motorsport app plan](motorsport-app-plan.md).

## What the article demonstrates (and what it does not)

The [Google Developers Blog article][article] describes a Sonoma Raceway
prototype with a 10 Hz vehicle telemetry feed, an Android dashboard, a local
Gemma model for low-latency feedback, and Gemini for heavier cloud analysis.
The transferable idea is **instrument -> validate -> compare -> explain**, with
the model explaining facts that deterministic code computed. The article is a
case study, not a sensor specification or proof that a given phone can run a
given model. The [companion codelab][codelab] shows the same pattern: summarize
telemetry, combine model suggestions with explicit rules.

## Current starting point (v0.20)

Already implemented, and reused by this plan:

- Foreground recording service, persisted sessions, track-day laps and
  autocross runs with GPS-interpolated gate timing (`AutocrossTiming`,
  `AutocrossSession`, `runs.csv`, `invalid.txt`).
- Unified CSV with GPS fixes, GPS-derived lateral/longitudinal G
  (`GpsAccel`), and every decoded OBD PID (`ObdPids`: RPM, vehicle speed,
  throttle, accelerator pedal D/E/F/relative, load, temps, gear ratio PID A4,
  ...).
- `SectorTelemetry` -> `TelemetryLap`/`TelemetryPoint` and `SectorAnalysis`:
  fixed spatial sector gates, turn/slalom/sweeper detection, per-sector entry/
  apex/exit speed, decel onset (braking **proxy**), acceleration onset, gas
  pickup / full pedal (when pedal data exists), peak lateral/decel/combined G,
  turn time, theoretical best, and text `insights`.
- Recorded-session analysis UI (`SectorAnalysisActivity` +
  `telemetry/RecordedTelemetryScreen`).

Gaps this plan must close:

| Gap | Consequence |
|---|---|
| `TelemetryPoint` carries only speed, lat/long G and pedal | RPM, throttle and temperatures never reach analysis, so no shifting advice and no power-fade attribution |
| No per-run setup or driver feedback is recorded | Grip changes can't be attributed to tires vs. driver; swaybar advice has no basis |
| No car profile | No gear ratios, power band, drivetrain, or list of adjustables |
| G is GPS-derived, no IMU or steering angle | Understeer/oversteer **cannot be measured**, only inferred weakly; driver feedback is required for balance advice |
| RaceChrono importer reads only the `timestamp`-header (v3) export | The RaceChrono **format 2** export (`Time (s)`, `Lap #`, `Trap name`, m/s² accel, `*OBD` suffix) is rejected |
| `insights` are free strings | Not machine-checkable, so a model can't cite them |

Observations from a RaceChrono format-2 sample (`session_autox_lap1_...csv`):
acceleration is in **m/s²** (Citius uses g); lateral is **negative in a right
turn** (Citius: positive = right), so the importer must normalize the sign;
`Lap #` is populated only between `Start`/`Fin` trap rows; OBD columns
(`RPM (rpm) *OBD`) may exist with every value empty, which must be treated as
**absent**, not zero.

## Hard constraints (unchanged in spirit)

- Missing channels stay absent; never estimate or fabricate them (AGENTS.md).
  GPS deceleration is a braking *proxy*, labeled as such. No brake pressure,
  steering angle, or gear is claimed unless a channel provides it (gear can be
  *derived* from RPM + speed with a stated confidence).
- The model never sees raw samples and never does arithmetic. It selects,
  orders, and phrases **pre-computed, validated** facts and candidate tips.
  Any card whose numbers or references don't match the facts is discarded.
- Setup advice is only ever about adjustables the driver enabled, within
  their configured range, one change at a time.
- Nothing is shown while driving. Coaching is generated after a run closes /
  session ends, and on the analysis screen.
- Protocol and analysis logic stays free of Android types (JVM-testable);
  only the model runtime, downloader, and UI touch Android.

## Approach

### 1. Compute, then narrate

```text
session folder (unified CSV, runs.csv, setup.csv)      car profile (cars/<name>.txt)
            |                                                    |
   SectorTelemetry (+ RPM, throttle, temps, RaceChrono v2)       |
            |                                                    |
   SectorAnalysis (existing per-sector metrics)                  |
            |                                                    |
   CoachFacts: cross-run fact engine  <--------------------------+
     (deltas vs best/previous run, grip envelope trend, gear model,
      coasting, input consistency, attribution driver/car/environment)
            |
   CoachRules: deterministic candidate tips (driving + setup), each citing fact IDs
            |
   CoachPack: compact, token-budgeted JSON (facts + candidates + profile)
            |
   CoachModel (Gemma 4 E2B via LiteRT-LM | template fallback)
            |
   CoachValidator: schema, references, numbers, setup bounds -> cards / chat answers
            |
   CoachStore cache (per session) -> Coach tab on the analysis screen
```

The deterministic layers (facts + rules) are useful on their own: they ship
first as **template cards** and remain the fallback whenever no model is
available, the phone is too small, or the model output fails validation.

### 2. Model choice: the best fit for mid-range phones

| Option | Reach | Size / RAM | Speed on mid-range | Verdict |
|---|---|---|---|---|
| **Gemma 4 E2B** (`.litertlm`, LiteRT-LM) | Any arm64 phone with ~8 GB RAM | 2.58 GB file, ~2–3.5 GB RAM on CPU | ~7–12 tok/s decode, TTFT ~1–2.5 s (Snapdragon 7 Gen 1/2 CPU) | **Primary.** Best quality that runs on mid-range phones; same model everywhere, so one prompt to tune and evaluate |
| Gemini Nano (ML Kit GenAI Prompt API) | Flagships only (Pixel 9+, Galaxy S26, select foldables/Chinese flagships) | 0 download (AICore) | Fast | Optional later adapter for supported phones; output differs by Nano version, so needs its own eval |
| **Qwen3-1.7B** (`.litertlm`, int4, LiteRT-LM) | 6 GB phones | 0.98 GB file | Faster than E2B on CPU (to be measured) | **Low-RAM tier.** Apache-2.0, ungated. Good enough to phrase template cards and answer short chat questions; run with thinking disabled to save tokens |
| Gemma 3 1B (LiteRT) | 6 GB phones | ~0.5 GB, ~1.2 GB RAM | 15–25 tok/s | Rejected: the Hugging Face repo is gated (login + Gemma licence), so the app can't download it anonymously |
| Gemma 4 E4B | 12 GB+ flagships | 3.65 GB | Slower | Not worth it: the model only narrates computed facts |
| Template (no model) | All | 0 | Instant | Always available fallback |

Decisions that follow from the numbers:

- **Backend:** CPU by default. GPU only when the device has >= 12 GB RAM and
  passes an on-device smoke test (GPU loading on 8 GB phones is reported to
  crash natively alongside the UI).
- **Token budget:** at ~8 tok/s, a 300-token report takes ~40 s. Keep the
  input pack <= ~2,500 tokens and output <= ~300 tokens per report
  (<= ~150 per chat answer). Stream output. Generate the report in the
  background after a session ends or a run closes, and cache it.
- **Distribution:** the model is **not** in the APK. It is an opt-in download
  straight from Hugging Face into the app's own storage
  (`getExternalFilesDir("models")`), offered when the app opens (section
  2b), checked against a SHA-256 pinned in code, with its size shown and a
  delete button.
  Both repositories below are Apache-2.0 and ungated, so no Hugging Face
  account or token is needed. Download URLs are pinned to a commit
  (`/resolve/<commit>/<file>`), not `main`, so the SHA-256 stays valid and a
  repo update can't silently change the model.

| Model ID (app) | Hugging Face repo | File | Size | SHA-256 |
|---|---|---|---|---|
| `gemma4-e2b` | `litert-community/gemma-4-E2B-it-litert-lm` | `gemma-4-E2B-it.litertlm` | 2,588,147,712 B | `181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c` |
| `gemma4-e2b-gpu` | same | `gemma-4-E2B-it-gpu.litertlm` | 2,340,870,772 B | `d3cfec6ae2e027a994e51366d44dbf522ec7531a4a35fbbfcd3e9cc9b927afc1` |
| `qwen3-1.7b` | `litert-community/Qwen3-1.7B` | `Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm` | 977,184,032 B | `2a72330b504a6596d53a2c00923c57173b10f1b83e6a541213ffec08d1fc5de8` |

  Hashes were read from the Hugging Face file API on 2026-12-12. Re-check them
  and pin the commit when implementing. The repo also publishes
  Tensor G5/G6-specific E2B builds (3.2–3.5 GB) for Pixel 10/11 accelerators;
  consider them only after the generic path works.

### 2a. Picking a model per phone

Yes, the app picks automatically, mainly by **total RAM**, with a few
other checks and a quick on-device benchmark as a safety net. The user can
always pick a smaller tier or turn AI off.

**Static checks** (`DeviceCapability`, read once, JVM-testable via an
interface):

| Signal | Android source | Use |
|---|---|---|
| Total RAM | `ActivityManager.MemoryInfo.totalMem` | Primary tier selector |
| Low-RAM flag | `ActivityManager.isLowRamDevice()` | Forces the template tier |
| ABI | `Build.SUPPORTED_ABIS` contains `arm64-v8a` | Required for any model |
| Free storage | `StatFs` on the models dir | Needs model size + 1 GB margin |
| Performance class | `Build.VERSION.MEDIA_PERFORMANCE_CLASS` | Secondary hint for GPU eligibility |
| SoC | `Build.SOC_MODEL` | Logged with benchmarks; future Tensor-specific builds |

**Tiers:**

| Tier | Condition (total RAM) | Model / backend | Features |
|---|---|---|---|
| A | >= 12 GB, GPU smoke test passes | Gemma 4 E2B, GPU file | Report + chat, ~6k context |
| B | >= 7.5 GB (an "8 GB" phone reports ~7–7.6 GB) | Gemma 4 E2B, CPU | Report + chat, ~4k context |
| C | >= 5.5 GB | Qwen3-1.7B, CPU | Report phrasing + short chat, ~3k context, smaller pack |
| D | Below C, low-RAM flag, no arm64, not enough storage, or AI turned off | none | Template cards; chat replaced by suggested-question chips answered from templates |

**Runtime checks** run every time, because a phone that qualified can still be
short on memory or hot:

- **Free memory at load:** `MemoryInfo.availMem` must exceed the model's
  measured peak + 1 GB. Otherwise wait and retry later, or use the next tier
  down for this report only.
- **Memory pressure:** `onTrimMemory(TRIM_MEMORY_RUNNING_LOW)` or worse
  unloads the engine.
- **Heat:** `PowerManager.getThermalHeadroom()` /
  `currentThermalStatus >= THERMAL_STATUS_SEVERE` postpones generation. A
  phone left on a dash in the sun is common at events.
- **Battery:** battery saver on or battery below 15 % and not charging:
  postpone, and show "Coach report waiting".
- **Recording:** never load or run the model while a session is recording.

**Benchmark on first load**, per device and model: one fixed ~1k-token prompt
measures load time, time to first token, decode tok/s, and peak RSS, and
stores them in `models/benchmarks.csv`. If decode is below 4 tok/s or TTFT
is above 6 s, recommend the next tier down. The stored peak RSS replaces the
estimate in the free-memory check. GPU tier A is only enabled after its
benchmark completes without a native crash. A crash marker written before
the run and cleared after it keeps a crashing GPU off on the next launch.

The prompt and validator are shared across tiers; only the pack budget
(top-K sectors, facts per sector) and max output tokens change per tier.
Golden evaluations must pass on both the Gemma and Qwen models.
- **Dependency:** `com.google.ai.edge.litertlm:litertlm-android`, pinned to a
  version published >= 7 days earlier (0.18.0 or later), **never**
  `latest.release`. `litertlm-jvm` lets the same model run on a PC for an
  offline evaluation harness.
- **Concurrency:** one single-thread executor owns `Engine` + `Conversation`;
  initialize in the background (seconds); close exactly once; never run
  inference while a session is recording.

### 2b. Download prompt when the app opens

Yes: the app offers the download on launch, and the file goes straight into
Citius's own app storage. No browser, file picker, or Hugging Face account is
involved, and Android deletes the model when Citius is uninstalled.

**When the prompt appears.** The prompt shows once the recorder dashboard is
built (after `MainActivity` binds `SessionService`), and only if **all** of
these are true:

- the tier selector picks A, B, or C, so the phone can run a model;
- that tier's model is not installed and no download is in progress;
- no session is armed or recording (`recorder.active == false`), so it never
  interrupts staging or a run;
- the user hasn't chosen "Don't ask again". "Not now" suppresses the launch
  prompt; it is offered again when the user opens the Coach tab, and is
  always available in Coach settings.

Tier D phones never see the prompt. Coach settings explain why, e.g. "AI
coach needs about 6 GB RAM; this phone has 4 GB. Rule-based tips are still
available."

**Dialog** (themed `AlertDialog`, like the app's other dialogs):

```text
Download Citius Coach AI?

Citius can analyze your runs on this phone and give driving and setup tips.
After the download, no internet is needed.

Model: Gemma 4 E2B (2.6 GB)        Free space: 41 GB
Downloads in the background on Wi-Fi. You can keep using the app
and recording while it downloads. Licence: Apache 2.0.

[ ] Allow mobile data

[DON'T ASK AGAIN]                     [NOT NOW]   [DOWNLOAD]
```

The model name and size come from `ModelCatalog` for the selected tier
(Qwen3-1.7B, 0.98 GB, on tier C). If free space is below model size + 1 GB,
the message says how much to free, and the positive button becomes
**MANAGE STORAGE** (`Settings.ACTION_INTERNAL_STORAGE_SETTINGS`).

**How it downloads: Android `DownloadManager`.** It writes straight into the
app's folder with
`setDestinationInExternalFilesDir(context, "models", "<file>.download")`.
This gives the app, with no new dependency, permission, or foreground service:

- downloading in a system process that keeps going if Citius is closed or
  swiped away, and never competes with the recording service;
- automatic retry and resume across network drops;
- `setAllowedNetworkTypes(NETWORK_WIFI)` unless "Allow mobile data" is checked;
- a system progress notification
  (`VISIBILITY_VISIBLE_NOTIFY_COMPLETED`), plus in-app progress from
  `DownloadManager.query`: "Coach AI: downloading 43 % (1.1 / 2.6 GB)",
  with a Cancel button on the main screen and in Coach settings.

Hugging Face `resolve` URLs redirect to a signed CDN URL. DownloadManager
follows the redirect, but test a long pause/resume: if a resume fails because
the signed URL expired (HTTP 403), the app restarts the download from the
pinned `resolve` URL.

**After the download** (`ModelInstaller`, triggered by
`ACTION_DOWNLOAD_COMPLETE` or the next app start):

1. Hash the file (SHA-256, streamed, on a background thread; takes about
   10–30 s for 2.6 GB). This is deferred while a session is recording.
2. If the hash matches, rename `<file>.download` to `<file>` and write the
   installed model ID, file, size, and hash to `models/installed.json`.
   If it doesn't match, delete the file and show "Download was corrupted —
   retry".
3. Run the first-load benchmark (section 2a) the next time the Coach tab
   opens or a report is due while not recording. If it recommends a lower
   tier, offer that model (for example, "This phone runs Gemma slowly;
   download the faster 1 GB model?").
4. Generate reports for existing sessions only when the user opens them,
   never in bulk.

Download state (`DownloadManager` ID, model ID, start time, network choice)
is stored in `models/download.json` so progress survives app restarts. On
launch, a stale ID (unknown to DownloadManager) is cleared and partial
`.download` files are removed.

### 3. Cross-run context (relative times and speeds)

Each piece of advice is relative to other runs. The fact engine builds:

- **References per sector:** session-best run in that sector, the previous
  run, the session-best complete run, and (optional) the best run on the same
  saved track from earlier sessions when the course geometry matches.
- **Per-run sector facts:** time delta vs. each reference, entry/apex/exit
  speed deltas, decel-onset and gas-pickup distance shifts, peak decel and
  lateral G deltas, coasting time, sector driven distance.
- **Run-level trends** ordered by run time: total and per-sector times,
  **grip envelope** (p95 combined G and p95 lateral G inside turn zones),
  straight-line acceleration at full pedal in fixed speed bands (power proxy),
  temperatures (ambient, intake air, coolant, oil when reported), time since
  the previous run, and setup changes between runs.
- **Attribution** for every run-to-run change, a label of `driver`, `car`,
  `environment`, or `unknown`:
  - *driver*: inputs moved (decel onset, pickup, apex speed) and explain the
    delta;
  - *car/tire*: inputs within tolerance but grip envelope or corner speeds
    dropped (or rose);
  - *environment*: intake/ambient temperature shift with lower straight-line
    acceleration, or a driver annotation (wet, traffic, cones, off-course,
    course change);
  - *unknown* when coverage or run count is insufficient. Unknown is shown as
    such, never guessed.
- **Learning-curve control:** drivers usually get faster run over run
  regardless of setup. When judging a setup change, compare the change in the
  sectors it should affect (e.g. slow corners for a swaybar) against
  sectors it should not (straights), a difference-in-differences, and report
  "inconclusive" below a threshold or with fewer than 2 runs per side.

### 4. Driving advice catalog

Each tip is a rule with required channels, thresholds (configurable,
documented, unit-tested), and suppression conditions. If a required channel
is absent, the tip is not produced; a coverage note explains how to enable it
(e.g. "connect OBD with RPM to enable shifting advice").

| Tip | Needs | Detection (sketch) |
|---|---|---|
| Brake later | GPS speed | Decel onset >= 15 ft (5 m) earlier than the sector-best run with similar entry speed and lower/equal peak decel; phrased as "deceleration started", not "brake applied" |
| Brake harder / shorter | GPS speed | Peak decel >= 0.10 g below the run's own envelope in that sector type, with a longer decel zone |
| Stop coasting | GPS speed (+ pedal if present) | >= 0.4 s between decel end (> −0.05 g) and accel onset / pedal > 10 % |
| Throttle earlier | Pedal | Gas pickup >= 15 ft (5 m) later relative to apex than the sector-best run |
| Throttle too early | Pedal | Pickup followed by a > 20 % pedal lift within 1 s (driver catching the car) |
| Commit to full throttle | Pedal | Pickup-to-full-pedal time >= 0.3 s longer than the best run |
| Carry more minimum speed | GPS speed | Apex speed >= 1.5 mph below the sector-best run with similar peak lateral G |
| Later apex / turn-in | GPS position + speed | Apex location >= 15 ft (5 m) earlier and exit speed lower than the best run (GPS accuracy limits this to clear cases) |
| Tighter line | GPS position | Sector driven distance >= 3 % longer than the best run, only when HDOP and fix rate pass quality gates |
| Downshift | RPM + speed (+ gear ratios) | Corner-exit RPM below the profile's power-band floor, and the next-lower gear keeps RPM below the shift point until the next decel zone |
| Hold gear / skip a shift | RPM + speed | Upshift followed by a downshift within < 3 s, or the lower gear covers the segment's max speed below redline (autocross) |
| Shift earlier | RPM | RPM >= limiter − 200 for >= 0.3 s |
| Focus area | Sector times | Highest sector time standard deviation across runs |

**Gear model** (`GearModel`): with a car profile (ratios, final drive, tire
size) the expected speed/RPM per gear is computed directly. Without one,
cluster stable speed/RPM ratios (RPM > 1,500, ratio steady >= 0.5 s) into
gears and report confidence. OBD round-robin dilutes RPM rate, so add an
optional **coaching PID set** (RPM, vehicle speed, accelerator pedal,
throttle) that polls only those FAST PIDs while recording.

### 5. Car profile and adjustables

A reusable **car profile** (multiple cars supported), stored as JSON
(`kotlinx.serialization`) under `filesDir/cars/<name>.json`. `CarStore`
follows the `TrackStore` patterns for naming, sanitizing, renaming, and
listing; JSON is used because the profile holds a nested list of adjustables:

- Identity: name, drivetrain (FWD/RWD/AWD), transmission (manual/auto/DCT).
- Optional drivetrain data: gear ratios, final drive, tire size (e.g.
  `225/45R17`, which gives rolling circumference), redline/limiter, power-band
  floor, preferred shift RPM.
- Tires: category (street / 200TW / R-comp / slick), target **hot**
  pressure window (front/rear), in psi.
- **Adjustables:** a list of `{id, kind, axle, unit, min, max, step,
  baseline, current, direction label}`. Built-in kinds, each with a template:

| Kind | Default | Notes |
|---|---|---|
| Tire pressure (F/R or per corner) | **Always enabled** | Cold set pressure; hot pressure optional per run |
| Swaybar front / rear | Off | Positions/holes, or "disconnected" |
| Damper compression / rebound (F/R) | Off | Clicks; direction label (e.g. "+ = stiffer") |
| Brake bias | Off | % front or knob position |
| Wing / splitter | Off | Angle or position |
| TC / ESC / drive mode | Off | Enumerated modes |
| Ride height, alignment (camber/toe), springs, diff | Off | Usually not trackside; marked "between events" so advice defers them |
| Custom | Off | Free-text label + numeric range + driver-declared effect direction |

Every kind maps to entries in a fixed **setup knowledge table**
(`SetupKnowledge`): symptom -> direction -> expected effect, plus caveats.
The model cannot add physics; it can only choose among table-backed
candidates.

### 6. Per-run setup log and driver feedback

Stored in the session folder as `setup.csv` so it exports with the session
and stays attached to runs:

```text
run,kind,id,value,unit,source,note
0,setup,tire_pressure_fl,32.0,psi,profile,
3,setup,swaybar_rear,3,pos,user,"+1 stiffer"
3,hot_pressure,tire_pressure_fl,38.5,psi,user,
3,feedback,balance_mid,understeer,,user,"slow corners"
3,annotation,cones,1,,user,
```

- `run 0` = baseline snapshot copied from the profile when the session
  starts; later rows record **changes only**, and the effective setup for run N
  is the last value at or before N. Track-day laps in one stint share the
  stint's setup.
- **Quick sheet after a run closes** (never while moving; shown only once the
  run log is finalized and the car is below walking speed): one-tap chips for
  balance by corner phase (entry/mid/exit: understeer / neutral / oversteer),
  grip feel (more / same / less), annotations (cones, off-course, traffic,
  wet), "changed setup" (opens adjustables with +/- steppers), and optional
  hot pressures.
- The profile's `current` values update when the driver logs a change, so the
  next session starts from the real state.

### 7. Setup advice rules (initial, conservative)

| Evidence | Candidate (if enabled and within range) |
|---|---|
| Hot pressure entered above the target window | Lower cold pressure on that axle by (hot − window mid), rounded to the step |
| Hot pressure below the window, or "sidewall rolling" note | Raise cold pressure toward the window |
| Grip envelope falls >= 4 % over >= 2 later runs, inputs consistent (attribution = car), no hot pressure logged | "Check hot pressures; likely above target. Bleed toward target" (lower confidence) |
| Early runs low grip, rising later | No setup change (tire warm-up); note it |
| Mid-corner/exit understeer reported on >= 2 runs (or 1 run + data proxy: lateral G plateau below envelope while speed falls, delayed pickup) | Soften front bar **or** stiffen rear bar by one step; secondary: front pressure toward window |
| Mid-corner/exit oversteer reported on >= 2 runs (or pickup-lift proxy) | Stiffen front bar **or** soften rear bar by one step; RWD exit: TC mode up (if enabled) |
| Entry instability / entry oversteer | Brake bias forward (if enabled); driving tip on brake release first |
| Last change made affected sectors and feedback worse (difference-in-differences) | Revert that change |

Constraints: one setup change per recommendation; never past min/max; prefer
the adjustable already moved in the right direction least; tag
"between events" kinds as deferred; each applied change becomes an
**experiment** whose outcome is reported after the next runs.

### 8. Coach output and validation

The model receives the `CoachPack` and returns
`{"summary":"...","cards":[{"c":"C1","title":"...","body":"..."}]}`. The
exact prompts and a worked example are in section 11. The model inserts
measured values as `{F12}` placeholders, which the app replaces with the
fact's display value (for example `30 ft`), so it never has to copy or
compute numbers.

`CoachValidator` rules:

- The JSON decodes into the `@Serializable` output class; 1..`maxCards`
  cards; each `c` is a candidate ID in the pack, used at most once.
- `title` <= 60 characters, `body` <= 320, `summary` <= 200, after
  placeholder expansion.
- Placeholders in a card reference only facts listed on that card's
  candidate. The summary may use any fact.
- **Number rule:** after expansion, every number in a card must appear
  verbatim in that card's candidate text or its facts (`about` or `v`), or be
  a run/lap/sector number that exists in the pack. This also covers gear
  words like "2nd". Any other number rejects the card.
- SETUP cards: the body must not name any *other* adjustable. The app
  always shows the candidate's exact change as a structured line
  ("Front swaybar: position 2 → 1 (softer)") under the model's text, so the
  model can't change the part, direction, or step.
- Banned claims (case-insensitive list): brake pressure, steering angle,
  "guaranteed", "always", "definitely", and gear names when the pack has no
  gear facts.

On failure: one retry with the error list (section 11). After that, valid
cards are kept, and each rejected card falls back to its candidate's
template text. Each card shows its evidence (fact values, the runs compared)
and links to the sector on the existing chart/map. The driver can mark a
card helpful / not helpful / applied; feedback is stored locally for
evaluation, not training.

### 9. Follow-up chat

- Small on-device models call tools unreliably, so retrieval is
  **deterministic**: parse the question for runs, sectors, laps, and topics
  (brake, throttle, gear, tire, swaybar, grip, consistency) with
  keyword/regex matching. Pull the matching facts into the prompt within the
  token budget, along with the report summary and the last 2–3 turns.
- Answers are short (<= ~80 words), use `{F#}` placeholders, and pass the
  same number rule against the facts that were supplied. If the facts don't
  answer the question, the model replies with the fixed sentence "I can't
  tell that from this session's data." The app recognizes it and shows the
  closest relevant facts and the pack's `missing` notes. An answer that fails
  validation is replaced the same way.
- Suggested chips: "Where am I losing the most time?", "Why was run N
  slower?", "Should I change tire pressure?", "What does the swaybar change
  look like so far?".

### 10. Units and serialization

- **Units:** for now, everything shown to the driver is in **mph** for speed
  and **psi** for pressure. Distances are in feet, G in g, and temperatures in
  °F. Analysis keeps SI internally (m/s, m, kPa, °C) as it does today, and
  converts only at the edges: the profile editor, the post-run sheet,
  template text, and the `CoachPack`. The pack carries **display-unit** values
  so the model never converts and the validator compares numbers in the
  same unit the driver reads. A single `DisplayUnits` object holds the
  conversions, so a later per-profile unit choice is a one-place change.
  `setup.csv` stores the value with its unit column (`psi`), so files stay
  unambiguous if units become selectable.
- **Serialization:** `kotlinx.serialization` (JSON) for the car profile,
  `CoachPack`, model output parsing, the coach cache, and chat history. It is
  JVM-testable, unlike `org.json`, which is stubbed in plain unit tests here.
  Model output is decoded with `Json { ignoreUnknownKeys = true;
  isLenient = true }` into `@Serializable` classes, and any decode failure
  counts as a validation failure. CSV stays the format for append-style
  session data (`setup.csv`, `models/benchmarks.csv`) to match the existing
  session files.

### 11. Prompts

The prompts live in `CoachPrompts.kt` as Kotlin raw-string constants with a
`PROMPT_VERSION` (e.g. `report-v1`, `chat-v1`) that is part of the coach cache
key. Golden tests snapshot the assembled prompt text and its token count,
so every prompt change is deliberate and reviewed. The texts below are v1.

#### 11.1 Generation settings

| Setting | Report | Chat |
|---|---|---|
| Conversation | New conversation per report | New conversation per question; last 2 Q/A pairs replayed as history |
| Temperature / top-k / top-p | 0.2 / 40 / 0.9 | 0.4 / 40 / 0.9 |
| Max output tokens | 400 (tier C: 300) | 160 |
| Max cards (`maxCards`) | 4 (tier C: 3) | — |
| Input budget | System ~350 + pack <= 2,000 tokens (tier C: 1,400) | System ~250 + facts <= 1,200 + history <= 400 |

- The system text goes in LiteRT-LM's conversation system message, and
  LiteRT-LM applies each model's chat template. Check the exact
  `ConversationConfig` / sampler field names against the pinned
  `litertlm-android` version.
- **Qwen3:** append ` /no_think` to every user message to disable thinking,
  and strip any `<think>…</think>` block from the output before parsing.
- Before decoding, the app trims everything outside the first `{` and the
  last `}` of the reply. Small models sometimes wrap JSON in prose or code
  fences.

#### 11.2 Report: system prompt

```text
You are Citius Coach, a concise motorsport coach for autocross and track days.
After a session you explain measured data to the driver. You never see raw
telemetry. The app gives you FACTS (measured values) and CANDIDATES (tips the
app already computed and checked). Your job is to choose, order, and explain
candidates in plain language.

Rules:
1. Use only the CANDIDATES. Pick up to {maxCards}, the ones that will help the
   driver most, most important first. Candidates are listed by estimated time
   gain, biggest first. Never invent a new tip or a new setup change.
2. Never write measured numbers yourself. To use a value, write its fact id
   in braces, for example {F3}. In a card, use only facts listed on that
   candidate. You may write "run N", "lap N", or "sector N".
3. Speak to the driver as "you". Be direct and practical: what to do
   differently, where, and what to feel for. One idea per card.
4. Slowing is measured by GPS, not a brake sensor. Say "started slowing" or
   "braking zone". Never mention brake pressure or steering angle. Mention
   gears only if a fact mentions gears.
5. Do not add, subtract, or compare numbers yourself. Do not say "most of" or
   "all of" unless a fact says so.
6. For SETUP candidates, describe exactly that one change. Call it something
   to try, and say the next runs will show whether it helped.
7. If a candidate has "conf": "low", use "may" or "try" instead of firm
   statements.
8. title: at most 8 words. body: at most 50 words. summary: one or two
   sentences about the session overall.
9. Reply with JSON only, no other text:
{"summary":"...","cards":[{"c":"<candidate id>","title":"...","body":"..."}]}
```

#### 11.3 Report: user message and pack

The user message is the literal line `DATA:`, the pack JSON, and then
`Write the coaching report.` (Qwen: plus ` /no_think`). `CoachPack` keeps
keys short and values pre-formatted in display units. Example (autocross, 6
runs):

```json
{
 "v": 1,
 "units": "mph, psi, ft, g, °F",
 "car": {"name": "2001 Miata", "drive": "RWD", "trans": "manual 5-speed", "tires": "200TW street"},
 "session": {"type": "autocross", "runs": 6, "best": "run 4", "conditions": "dry, 68°F"},
 "setup_now": [
  {"id": "tp_f", "part": "front tire pressure", "now": "30 psi cold", "range": "24-40 psi", "step": "1 psi"},
  {"id": "tp_r", "part": "rear tire pressure", "now": "28 psi cold", "range": "24-40 psi", "step": "1 psi"},
  {"id": "bar_f", "part": "front swaybar", "now": "position 2 of 3", "step": "1 position"}
 ],
 "changes": ["before run 4: rear tire pressure 30 -> 28 psi"],
 "feedback": ["run 5: understeer mid-corner", "run 6: understeer mid-corner in slow corners"],
 "facts": [
  {"id": "F1", "about": "run 6 total time vs run 4 (best)", "v": "+0.62 s"},
  {"id": "F2", "about": "run 6 sector 3 time vs run 4", "v": "+0.41 s"},
  {"id": "F3", "about": "run 6 sector 3: started slowing earlier than run 4 by", "v": "30 ft"},
  {"id": "F4", "about": "run 6 sector 3 entry speed vs run 4", "v": "-2.1 mph"},
  {"id": "F5", "about": "run 6 sector 3 peak braking vs run 4", "v": "-0.12 g"},
  {"id": "F6", "about": "run 6 sector 5 coasting between slowing and accelerating", "v": "0.6 s"},
  {"id": "F7", "about": "run 4 sector 5 coasting between slowing and accelerating", "v": "0.2 s"},
  {"id": "F8", "about": "run 6 sector 2 exit: gear and rpm", "v": "3rd at 2,900 rpm"},
  {"id": "F9", "about": "rpm in 2nd gear at the same speed", "v": "4,800 rpm"},
  {"id": "F10", "about": "2nd gear limiter speed vs top speed before sector 3 braking", "v": "47 mph vs 44 mph"},
  {"id": "F11", "about": "slow-corner peak lateral grip, runs 5-6 vs runs 1-4", "v": "-4%"},
  {"id": "F12", "about": "recent runs with understeer feedback", "v": "2 of the last 2"}
 ],
 "cands": [
  {"id": "C1", "cat": "DRIVING", "where": "sector 3", "tip": "brake later and harder", "conf": "high", "facts": ["F2", "F3", "F4", "F5"]},
  {"id": "C2", "cat": "DRIVING", "where": "sector 5", "tip": "cut the coast: go from slowing straight to accelerating", "conf": "medium", "facts": ["F6", "F7"]},
  {"id": "C3", "cat": "SHIFTING", "where": "sector 2 exit", "tip": "downshift to 2nd before the corner and hold 2nd to sector 3", "conf": "medium", "facts": ["F8", "F9", "F10"]},
  {"id": "C4", "cat": "SETUP", "adj": "bar_f", "change": "front swaybar one position softer (2 -> 1)", "why": "mid-corner understeer in slow corners", "conf": "medium", "facts": ["F11", "F12"]}
 ],
 "missing": ["No accelerator pedal data: throttle timing is judged from GPS acceleration."]
}
```

The pack builder keeps the top `K` candidates and their facts, adds
run-level facts (F1-type) for context, and drops lower-ranked candidates
until the token estimate fits the tier's budget. Adjustables appear in
`setup_now` only when enabled; parts that can't change don't exist for the
model.

#### 11.4 Report: expected output and rendering

```json
{"summary": "Run 4 is still your best. Your biggest gains are braking into sector 3, and the car is pushing in slow corners.",
 "cards": [
  {"c": "C1", "title": "Brake later into sector 3",
   "body": "In run 6 you started slowing {F3} earlier than run 4 and braked less firmly ({F5}), so you arrived {F4} slower. Use your run 4 braking point and squeeze quickly to full braking."},
  {"c": "C2", "title": "Cut the coast in sector 5",
   "body": "You coasted {F6} between slowing and accelerating, versus {F7} in run 4. Roll onto the throttle as you come off the brake."},
  {"c": "C3", "title": "Use 2nd out of sector 2",
   "body": "You exit in 3rd at {F8}. 2nd puts you at {F9} and reaches the next braking zone below the limiter ({F10}). Downshift before turn-in and hold 2nd."},
  {"c": "C4", "title": "Try the front swaybar one step softer",
   "body": "You felt understeer on 2 of the last 2 runs, and slow-corner grip dropped {F11}. Try the front swaybar one position softer; the next runs will show if it helped."}
 ]}
```

Rendered C1 card: title; body with `30 ft`, `-0.12 g`, `-2.1 mph` filled in;
evidence chips for F2–F5 (tap to open sector 3 on the chart/map with run 6
vs run 4). Rendered C4 card: the same, plus the structured line
"Front swaybar: position 2 → 1 (softer)" and a **MARK APPLIED** button,
which writes the change to `setup.csv` and starts an experiment.

#### 11.5 Report: retry message

Sent once, in the same conversation, when validation fails:

```text
Your reply was not accepted:
- {error 1, e.g. "card C1: number 25 is not in its facts; use {F3}"}
- {error 2, e.g. "card C9: no such candidate"}
Reply again with JSON only, following all rules.
```

#### 11.6 Chat: system prompt

```text
You are Citius Coach. The driver is asking about their own session. Answer
using only the FACTS below and the report SUMMARY.

Rules:
1. At most 80 words, plain text, no JSON, no headings.
2. Never write measured numbers yourself. Write fact ids in braces, for
   example {F3}. You may write "run N", "lap N", or "sector N".
3. Do not add, subtract, or compare numbers yourself, and don't guess causes
   that no fact supports.
4. Slowing is measured by GPS, not a brake sensor. Never mention brake
   pressure or steering angle.
5. Setup: only discuss parts listed under SETUP. Only suggest a change if a
   CANDIDATE lists it.
6. If the facts do not answer the question, reply exactly:
   I can't tell that from this session's data.
```

User message:

```text
SUMMARY: {report summary}
SETUP: {setup_now parts, one per line}
FACTS:
{id} | {about} | {v}            (facts chosen by the question parser)
CANDIDATES: {ids, tips, and facts of matching candidates}
QUESTION: {driver's question}
```

Example: for "Why was run 6 slower than run 4?", the parser matches runs 6
and 4 and pulls F1–F7. Expected answer: "Run 6 was {F1} slower. In sector 3
you started slowing {F3} earlier and lost {F2}. In sector 5 you coasted {F6}
versus {F7} in run 4." Rendered with the values and tappable evidence chips.

#### 11.7 Template fallback

Every candidate type has a template in `CoachTemplates.kt` that uses the same
placeholders. For example, brake-later: "In run {run} you started slowing
{F_shift} earlier than run {ref} in sector {sector}. Try braking at your run
{ref} point." Templates are used on tier D, when the model is unavailable or
busy, and for any card that fails validation. They also serve as the
"expected meaning" in golden tests.

## Implementation milestones

Each milestone ends with `gradlew.bat :app:testDebugUnitTest :app:assembleDebug`
green. New logic lives in JVM-testable files; only the runtime, downloader,
and UI are Android-bound.

### 0. Prove the inputs (hardware gate), largely done

- [x] GPS receiver / phone GNSS rate and quality verification (README).
- [ ] Measure supported PIDs and **actual RPM / pedal rates** on the target
  car with the full set vs. a coaching PID set; record a reference session.
- [ ] Record >= 1 autocross session with >= 6 runs, setup changes and notes,
  to serve as the golden dataset.

### 1. Analysis data model: carry the channels coaching needs

- [ ] Extend `TelemetryPoint` with nullable `rpm`, `throttlePercent`,
  `obdSpeedMps`, `gearRatio`; update `interpolate`, `prepare`, and smoothing.
- [ ] Add per-lap `conditions` summaries (start/end/max) for slow channels:
  coolant, intake air, ambient, oil temp, barometric pressure.
- [ ] `SectorTelemetry.readNative`: map OBD rows to these channels with the
  same priority/time-alignment rules as pedal (interpolate only across gaps
  <= 500 ms; otherwise absent).
- [ ] RaceChrono **format 2** importer: `Time (s)` header, `Lap #`/`Trap name`
  lap boundaries, m/s² -> g, lateral sign normalization, `*OBD`/`*obd`
  suffix, all-empty columns = absent. Fixture test from the sample file.
- [ ] Coaching PID set option in OBD polling.

**Done when:** native and both RaceChrono formats produce laps with
RPM/throttle where recorded, and tests prove absent channels stay null.

### 2. Car profile, adjustables, per-run setup log

- [ ] Add `kotlinx.serialization`: the
  `org.jetbrains.kotlin.plugin.serialization` plugin at the project's Kotlin
  version (2.2.10) and `org.jetbrains.kotlinx:kotlinx-serialization-json`
  pinned to a release compatible with that Kotlin version and published
  >= 7 days earlier.
- [ ] `DisplayUnits` (mph, psi, ft, °F) with round-trip tests.
- [ ] `CarProfile` `@Serializable` model + `CarStore` (JSON files, round-trip
  and corrupt-file tests), built-in adjustable templates, tire-size ->
  circumference.
- [ ] Profile editor (themed Views/Compose consistent with equipment setup);
  "active car" selection stored with the session (`session.txt` `car=`).
- [ ] `SetupLog` read/write for `setup.csv`, effective-setup-per-run
  resolution, baseline snapshot at session start; include in exports.
- [ ] Post-run quick sheet (feedback, annotations, setup change, hot
  pressures), shown only after run finalization and when stationary.

**Done when:** a session folder contains `setup.csv`; effective setup per run
is reproducible in unit tests; editing never blocks recording.

### 3. Cross-run fact engine

- [ ] `CoachFacts`: typed facts with stable IDs (`F<n>`), units, run/sector
  refs, channels used, and confidence. Built from `SectorReport` + extended
  channels + setup log + annotations.
- [ ] Grip envelope, straight-line acceleration bands, coasting, input
  consistency, sector-time variance, `GearModel`.
- [ ] Attribution (`driver`/`car`/`environment`/`unknown`) and the
  difference-in-differences experiment evaluator.
- [ ] Replace free-string `insights` with typed facts. Keep the text rendering
  for the existing UI.

**Done when:** golden-session tests reproduce the expected facts, and
corrupted/missing-channel fixtures yield `unknown` instead of facts.

### 4. Deterministic coach (ships without AI)

- [ ] `CoachRules` for the driving catalog and `SetupKnowledge` setup rules,
  each candidate citing fact IDs; thresholds in one documented config object.
- [ ] Template phrasing for every candidate; ranking by estimated time gain
  (sector delta) and confidence.
- [ ] **Coach** tab on the analysis screen: top cards, evidence view, link to
  sector, helpful/applied buttons; coverage notes for missing channels.

**Done when:** every card's numbers trace to stored samples; known synthetic
differences (e.g. a time-warped lap) produce the expected tips; no setup card
references a disabled adjustable or exceeds a range.

### 5. Local model runtime

- [ ] `CoachModel` interface (`availability`, `generate(pack, schema)`,
  `chat(...)`, cancellation), plus `TemplateCoachModel` and a fake for tests.
- [ ] `LiteRtCoachModel`: one implementation for both Gemma 4 E2B and
  Qwen3-1.7B (model-specific settings: backend, max tokens, Qwen thinking
  off), single-owner executor, background init, close-once.
- [ ] `ModelCatalog`: the pinned Hugging Face repo/commit/file/size/SHA-256
  table from section 2.
- [ ] `ModelDownloader` (section 2b): `DownloadManager` into
  `getExternalFilesDir("models")`, Wi-Fi-only unless mobile data is allowed,
  state in `models/download.json`, cancel, restart on expired-redirect
  failure, stale-state cleanup on launch.
- [ ] `ModelInstaller`: on `ACTION_DOWNLOAD_COMPLETE` or app start, a streamed
  SHA-256 check (deferred while recording), rename into place,
  `models/installed.json`, delete on mismatch.
- [ ] Launch prompt in `MainActivity` (section 2b conditions: capable tier,
  not installed or downloading, not recording, not dismissed forever).
  "Not now" re-offers on the Coach tab. Includes a storage-shortfall variant
  and in-app progress/cancel on the main screen.
- [ ] Coach settings: tier and reason, model status/size, download/cancel/
  delete, mobile-data toggle, "use smaller model", "turn AI off".
- [ ] `DeviceCapability` + `TierSelector` (section 2a): static checks, tier
  A–D, user override; runtime gates for free memory, thermal state,
  battery, and recording. Tier selection is unit-tested with fake
  capabilities.
- [ ] First-load benchmark with a crash marker; results in
  `models/benchmarks.csv`; automatic recommendation to step down a tier.
- [ ] Measure cold load, TTFT, decode tok/s, peak RAM, battery, and
  temperature on a mid-range 8 GB phone and the Pixel 11 Pro; record numbers
  in this doc.

**Done when:** the model loads, generates, and unloads on the target phones
without affecting a concurrent idle recorder, and every failure path lands on
template cards.

### 6. AI coaching report

- [ ] `CoachPack` (section 11.3): `@Serializable`, short keys, display-unit
  values, top-K candidates with their facts, enabled adjustables only, a
  token estimator, and a per-tier hard budget; versioned (`v`).
- [ ] `CoachPrompts.kt` with the v1 report system prompt, user message, and
  retry message (11.2–11.5); `PROMPT_VERSION`; per-model settings (11.1),
  including Qwen `/no_think` and `<think>` stripping; prompt snapshot and
  token-count tests.
- [ ] Output parsing: JSON trimming, lenient decode, `{F#}` placeholder
  expansion.
- [ ] `CoachValidator` (section 8 rules) + one retry + per-card template
  fallback (`CoachTemplates.kt`, 11.7). Adversarial tests using the 11.4
  example mutated with an invented number, a wrong fact, an unknown
  candidate, another adjustable, a banned word, and prose around the JSON.
- [ ] `CoachStore`: cache report per session under `coach/` with model ID,
  prompt version, and facts hash; regenerate only when inputs change.
- [ ] Background generation after session end / run close (not during
  recording); streamed display.

**Done when:** on golden sessions, AI cards are all validator-clean or
replaced, and reviewers rate them no worse than template cards for accuracy
and better for clarity.

### 7. Follow-up chat

- [ ] Deterministic question parser + fact retrieval within budget.
- [ ] Chat system prompt and user message (11.6); detection of the fixed
  "I can't tell that from this session's data." reply.
- [ ] Chat UI under the Coach tab with suggested chips; answers cite facts
  (tap to view); number check + "can't tell" fallback with relevant facts and
  `missing` notes.
- [ ] Conversation trimmed to the last 2–3 turns; persisted per session.

**Done when:** a scripted question set over golden sessions yields grounded
answers or explicit "can't verify", never invented numbers.

### 8. Optional: phone IMU logging (separate gate)

- [ ] Log accelerometer + gyroscope with a mount-orientation calibration step.
  Gyro yaw rate vs. GPS course rate gives a **measured** body-slip /
  oversteer signal and IMU lateral/longitudinal G at a higher rate.
- [ ] Only after validation: add IMU-based balance facts and promote balance
  rules from "feedback-required" to "feedback-or-data".

### 9. Live coaching (unchanged gate)

Recorded-session playback with timed prompts first; explicit speak / defer /
suppress rules; physical mute; qualified coach review; closed course only.
Use short pre-approved prompts from local rules; a model on the live path
only if measured latency, thermal behavior, and reliability beat the rules.

### 10. Video and richer telemetry (separate gates)

Link synced video clips to accepted cards (camera plan applies). Add verified
brake-pressure/steering channels only through tested adapters, then rerun
validation before enabling brake/steering-specific tips.

## Tests and safety checks

- Unit tests for every fact, rule, threshold, and validator rule, including
  missing-channel, single-run, aborted-run, and corrupted-segment fixtures.
- Importer fixtures: Citius native, RaceChrono v3, and RaceChrono format 2
  (units, sign, empty OBD columns).
- Golden sessions with human-annotated expectations; track useful-tip rate
  and false-positive rate separately from fluency.
- Validator adversarial tests: invented numbers, unknown fact IDs, disabled
  adjustables, out-of-range steps, banned claims, malformed JSON.
- Offline evaluation harness on PC with `litertlm-jvm` and the same model
  file, to catch prompt regressions before shipping.
- Failure drills: no model, download interrupted, Wi-Fi lost mid-download,
  app swiped away during download, expired CDN redirect, hash mismatch, low
  storage, low RAM, model timeout, invalid JSON, app backgrounded
  mid-generation, launch prompt while a session is armed (must not show).
- Never generate during an active recording; driver safety and event rules
  take priority over lap-time gains.

## Decisions

Made (2026-12-12):

1. **JSON:** `kotlinx.serialization`.
2. **Model hosting:** direct download from Hugging Face, with pinned commit
   and SHA-256. Only ungated, Apache-2.0 repos, so no account or token.
3. **Model per phone:** automatic tiering by total RAM, plus runtime and
   benchmark gates (section 2a): Gemma 4 E2B on GPU or CPU, Qwen3-1.7B, or
   templates.
4. **Units:** mph and psi (plus ft and °F) for now, through one
   `DisplayUnits` object.

Still open:

5. Whether to add the Gemini Nano adapter for supported flagships (e.g. Pixel
   11 Pro) after the Gemma path is proven, which requires a second prompt
   evaluation.
6. Whether to use the Tensor G5/G6-specific E2B builds on Pixel 10/11.

## Sources

- [Google Developers Blog: Bridging the Domain Gap][article] (case study).
- [Google codelab: Building Trustable AI at 100 MPH][codelab].
- [LiteRT-LM on Android][litertlm] and [Gemma 4 LiteRT-LM performance][gemma4]
  (E2B 2.58 GB; S26 Ultra CPU 47 tok/s decode, 1.7 GB peak).
- [litertlm-kmp mid-range benchmarks][kmpbench] (Snapdragon 7 Gen 1, 8 GB:
  Gemma 4 E2B CPU ~7 tok/s, ~2 GB peak RAM).
- [ML Kit GenAI device support][mlkit] (Gemini Nano: flagship devices only).
- Hugging Face: [Gemma 4 E2B LiteRT-LM][hf-gemma] (Apache-2.0, ungated) and
  [Qwen3-1.7B LiteRT-LM][hf-qwen] (Apache-2.0, ungated); [Gemma 3 1B][hf-gemma3]
  is gated behind the Gemma licence.
- [`README.md`](../README.md), [sector analysis](sector-analysis.md),
  [file formats](file-formats.md), [motorsport plan](motorsport-app-plan.md).

[article]: https://developers.googleblog.com/bridging-the-domain-gap-ai-race-coach-built-with-antigravity-and-gemini/
[codelab]: https://codelabs.developers.google.com/codelabs/trustable-at-100-mph
[litertlm]: https://developers.google.com/edge/litert-lm/android
[gemma4]: https://developers.google.com/edge/litert-lm/models/gemma-4
[kmpbench]: https://github.com/sagar-develop/litertlm-kmp/blob/main/BENCHMARKS.md
[mlkit]: https://developers.google.com/ml-kit/genai
[hf-gemma]: https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm
[hf-qwen]: https://huggingface.co/litert-community/Qwen3-1.7B
[hf-gemma3]: https://huggingface.co/litert-community/Gemma3-1B-IT

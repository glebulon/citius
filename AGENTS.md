# Project notes

## Build and conventions

- Build/test from `cmd`: set `JAVA_HOME=C:\Program Files\Android\Android Studio\jbr` and
  `ANDROID_HOME=%LOCALAPPDATA%\Android\Sdk`, then `gradlew.bat :app:testDebugUnitTest :app:assembleDebug`.
- adb is at `%LOCALAPPDATA%/Android/Sdk/platform-tools/adb.exe` (not on PATH). When calling adb from git-bash, write remote paths as `//sdcard/...` — MSYS rewrites `/sdcard/...` into a bogus Windows path otherwise.
- Single native Kotlin app (`com.citius`), Compose Material 3 for the recorder dashboard
  and recorded-session analysis, with themed Views for equipment, dialogs, and map picking.
  Keep protocol logic
  (NMEA, ELM327 session, PID decoding, session CSV) free of Android/Bluetooth types so it stays
  JVM-testable.
- Never commit Insta360 Maven credentials; they come from Gradle properties or environment variables.
- Missing vehicle channels stay absent; never estimate or fabricate them.

## Insta360 `.insgps` GPS record format

Observed `.insgps` files are a sequence of fixed 53-byte, little-endian GPS records with no header. This matches the SDK's `GpsData` binary layout.

Each record:

| Offset | Size | Type | Meaning |
|---:|---:|---|---|
| 0 | 8 | `uint64` | UTC time, whole Unix seconds |
| 8 | 2 | `uint16` | milliseconds within that second |
| 10 | 1 | `byte` | validity flag; observed ASCII `A` (`0x41`) |
| 11 | 8 | `double` | absolute latitude |
| 19 | 1 | `char` | hemisphere, `N` or `S` |
| 20 | 8 | `double` | absolute longitude |
| 28 | 1 | `char` | hemisphere, `E` or `W` |
| 29 | 8 | `double` | ground speed |
| 37 | 8 | `double` | ground course/heading |
| 45 | 8 | `double` | geoid undulation / altitude-related field |

Python decoder:

```python
import struct
from datetime import datetime, timezone

path = r"1792967004070.insgps"
data = open(path, "rb").read()
record_size = 53
fmt = "<QHBdBdBddd"  # UTC sec, ms, valid, lat, N/S, lon, E/W, speed, course, geoid

assert len(data) % record_size == 0
for i in range(len(data) // record_size):
    utc, ms, valid, lat_abs, ns, lon_abs, ew, speed, course, geoid = (
        struct.unpack_from(fmt, data, i * record_size)
    )
    lat = lat_abs if ns == ord("N") else -lat_abs
    lon = lon_abs if ew == ord("E") else -lon_abs
    timestamp = utc * 1000 + ms
    print(
        i,
        datetime.fromtimestamp(timestamp / 1000, timezone.utc).isoformat(),
        valid,
        lat,
        lon,
        speed,
        course,
        geoid,
    )
```

Observed example `1792967004070.insgps`:

- File size: 2544 bytes = 48 records.
- First sample: `2026-10-25T22:23:24.141Z`.
- Last sample: `2026-10-25T22:23:47.729Z`.
- Samples are approximately 0.502 s apart.
- The numeric filename is epoch milliseconds: `1792967004070` = `2026-10-25T22:23:24.070Z`, 71 ms before the first record.
- Coordinates decode as a plausible Boston-area track.
- Raw positions form discrete plateaus; a generated GPX may interpolate/smooth between those raw positions while retaining timestamps for every other raw sample.

Do not confuse the last decoded field with a reliable altitude without validating it on real recordings: the SDK calls it `geoidUndulation`, while generated GPX `<ele>` values may be derived or smoothed differently.

## AI race coach (implemented)

The on-device coach lives in `app/src/main/java/com/citius/`, JVM-testable except the thin
Android glue. Pipeline: `CoachFacts` (cross-run fact engine) -> `CoachRules` (candidates) ->
`CoachPack` (token-budgeted pack, values pre-formatted in display units) -> model picks and
phrases -> `CoachValidator` (rejects invented numbers/parts; per-card template fallback) ->
`CoachOrchestrator` (one retry, cache signature) -> `CoachStore` (`coach-report.json` /
`coach-chat.json` in the session folder).

Key invariants:

- The model never types measured numbers; it writes `{F#}` placeholders expanded by the
  validator. Keep this rule in any prompt edit; `CoachPromptsTest` snapshots the rules.
- Missing channels stay missing: gear/ pedal/brake facts exist only when OBD data supports them.
- `CarStore.list(root)` takes the *parent* root (it appends `cars/` itself). Same for
  `ModelStore` with `models/`.
- LiteRT-LM (`com.google.ai.edge.litertlm:litertlm-android`) requires Kotlin 2.4.x metadata;
  the project is on Kotlin 2.4.20 because of it. kotlinx.serialization is pinned to 1.9.0
  (1.12 needs a newer Kotlin than AGP's embedded compiler supports — verify before bumping).
- Model downloads pin `/resolve/<commit>/` URLs with SHA-256 in `ModelCatalog`; never `main`.
- JUnit 4 only in tests (`org.junit.Test`), no kotlin.test on the classpath.
- Windows shell note: heredoc-in-shell corrupts backslashes in generated Kotlin; write
  generator scripts to a file and use `chr(92)` when a literal backslash is needed.

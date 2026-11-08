# GPS app comparison — investigation ledger

November 7, 2026. The user reports smooth 10 Hz updates in SkyPro and RaceChrono. Treat this as an important working comparison, not evidence of a defective receiver. Citius's recorded stream is sparse; the loss stage is not yet established.

## Artifacts and tooling

- SkyPro XAPK `com.namsung.xgps160_3.8.7.xapk`: SHA-256 `1E7AB744642252E333566B88603CABC8610D87E820ED0371A4F50279AF147918`; manifest identifies version 3.8.7 / 104.
- RaceChrono `racechrono-10-3-0.apk`: SHA-256 `1832CB085A0BA51F74731BB765D9AA241E8FFF0725FF0820134BB8291A93004C`.
- Pulled installed Citius APK matches the local debug APK byte-for-byte: SHA-256 `FCA03DB4F4E57AC38CE42C86236106009E48CD7A03E04877C7741782E040E8B0`. Its decompiled Bluetooth client confirms the buffered byte-at-a-time read path.
- REA MCP tools were unavailable. REA doctor reported missing providers and stale registration. No REA configuration was changed. Used portable [JADX 1.5.6](https://github.com/skylot/jadx/releases/tag/v1.5.6) directly. It reported 4 SkyPro and 37 RaceChrono decompilation errors, so complex control flow must be checked before implementing it.
- Generated material is under `output/gps-app-comparison/`. Evidence IDs below are local ledger IDs, not REA-generated IDs. No claim that static decompilation observed runtime behavior.

## Findings

### GPS-APP-01: SkyPro connection and read path (observed in decompiled code)

`skypro/sources/H1/e.java`: insecure RFCOMM, standard SPP UUID, matching Citius. `com/namsung/skypro/gpsmanager/BluetoothGpsProviderService.java:549`: schedules firmware command 27 after 1500 ms on connection. Citius already sends command 27, retrying until bytes arrive.

`H1/h.java:61,209`: 8192-byte buffered input, reads into 4096-byte blocks. `J1/b.java:1365`: sends input through binary and text parsers, with an early return for chunks beginning with the binary header. `J1/a.java` handles binary frames; `J1/c.java` frames text through LF, accepting `$` and `XC` prefixes. Citius instead applies its combined framer byte-by-byte. These are differences worth testing, not proof of a loss mechanism.

### GPS-APP-02: Correct the prior checksum interpretation

`skypro/sources/J1/b.java:1252–1288`: one checksum method XORs the whole body; another initializes the accumulator to `'G'` and loops from index 1. For GP sentences this also includes the leading G. The previous claim that SkyPro verifies GP checksums with G omitted was incorrect.

Rechecked the live external baseline: all **593 sentences pass standard NMEA XOR**, zero require Citius's legacy G-omission exception. Keep checksum policy changes separate from cadence diagnosis; no evidence supports weakening validation to restore rate.

### GPS-APP-03: RaceChrono transport and configuration

Sources below are under `racechrono/sources/defpackage/`.

- `c82.java:10`, `b82.java:124`: same SPP UUID; insecure RFCOMM path plus other socket options.
- `zj1.java:45–55`, `b82.java:38,164`: dedicated high-priority reader, 4096-byte bulk reads, semaphore handoff.
- `u90.java:233–245`: Dual XGPS selects native parser type 3. Visible special initialization string applies only to names starting `XGPS150-`, not XGPS160. This is a bounded Java finding, not proof that the native parser sends no other commands.
- `u90.java:140–149`: `otherExpertRfcommUpdateRateWorkaround` configures a 1000 ms interval automatically for specified GPS device types on Samsung, or when explicitly enabled. `c82.java:24` passes it into the Bluetooth worker. `b82.java:237` contains a timed ASCII-space write. Complex surrounding control flow has decompiler warnings; verify bytecode before copying it. The Pixel's actual RaceChrono setting is unknown, so the workaround cannot yet explain the user's successful rate.

### GPS-APP-04: Known-good raw-stream capture path

`defpackage/th0.java:70` exposes `otherExpertSaveDeviceOutput`; `vu2.java:618–628` creates `device_output_<id>.nmea` for native parser type 3. `s90.java:270` logs input before parser dispatch; its non-OBD write branch preserves raw incoming bytes. This is a useful differential-test route.

### GPS-APP-05: Native parser boundary (investigation in progress)

`com/racechrono/lib/nativeapi/impl/JavaNativeParser.java` forwards to `JniApiB.c(Object,Object)`. Constructor `JniApiB.a` receives parser type/configuration. The APK supplies `libRaceChronoEngine.so`; Java inspection alone cannot establish native sentence framing, checksum policy, fix selection, or every command sent to the receiver.

The user supplied Ghidra 12.2 at `C:/Users/Gleb/Downloads/ghidra_12.2_PUBLIC`. Continue with focused native analysis of parser type 3 and its incoming/outgoing buffers.

Ghidra follow-up: imported the APK's ARM64 `libRaceChronoEngine.so` (1,849,456 bytes) into local project `ghidra-project/RaceChronoGPS`. Autoanalysis completed and the project was saved. Script loading initially failed/stalled when mixed with the decompiled tree; the isolated `ghidra-scripts/GpsNative.java` runs successfully. Results: `native-initial.txt` and `native-nmea.txt`. No target code was executed.

At Ghidra image base `0x00100000`, `FUN_0021a724` dispatches recognized `$GPRMC`, `$GNRMC`, `$GPGGA`, `$GNGGA` and other sentence tags after calling `FUN_0021a5a0`. The latter checks `$`, handles the trailing `*hh`, and XORs body characters against a parsed checksum. Return types and names are recovered/incomplete; do not treat the pseudocode as original source. The binary also contains `CoreNmeaParser` RTTI. PMTK command strings exist, but their presence alone does not establish they are sent to XGPS160. Complete constructor/configuration and outgoing-command tracing remains unresolved.

The subsequent external retry captured malformed/mixed sentences in Citius (13 checksum failures), making pre-framing raw capture particularly important. See the live follow-up in `run-001-investigation.md`.

## Next discriminating tests

1. Native analysis: trace parser creation, incoming byte handling, outgoing initialization, and NMEA sentence dispatch. Mark opaque branches explicitly.
2. Capture RaceChrono raw device output while it reports 10 Hz; replay those exact bytes through Citius's framer/parser and compare unique GNSS timestamps.
3. Capture Citius raw bytes before framing under the same receiver/phone conditions, using one Bluetooth owner at a time.
4. Only then test focused changes (reader architecture, framing, or connection/workaround settings). Do not hide missing samples with smoothing or inject unverified receiver commands.

# Dual XGPS160 protocol notes (from SkyPro 3.8.7 decompilation)

Source: `SkyPro+GPS+Status+Tool_3.8.7_APKPure.xapk` → `com.namsung.xgps160.apk`
(version 3.8.7 / 104), decompiled with jadx 1.5.6 into `../skypro-decompiled/`.

## Transport

- Bluetooth Classic SPP (RFCOMM), UUID `00001101-0000-1000-8000-00805F9B34FB`.
- The vendor app uses `createInsecureRfcommSocketToServiceRecord` on the MAC
  address of a *bonded* device. Device picker filters bonded devices by name
  regex `.*XGPS[15][05679]0.*` (XGPS150/160/170/190/500).
- Reconnect: retry every 5 s on a single-thread scheduled executor; 1 s delayed
  retry after a disconnect event.
- The device emits `FF 55 02 00 EE 10` when it is about to drop the link.
- One SPP connection at a time — the vendor app steals the channel from citius
  (and vice versa).

## Post-connect handshake (the important part)

The XGPS160 does **not** stream NMEA until the host writes to the socket.
SkyPro sends one binary command 1.5 s after every connect
(`BluetoothGpsProviderService.connected` → `postDelayed(1500)` →
`sendCommandToDevice(27)`):

    88 EE 01 1B 92        (cmd 27 = firmware version query)

A frame written in the first ~1.5 s can be dropped while the device's SPP
side is still coming up, so Citius sends the same query immediately (works
on a warm link) and then re-sends every ~2 s until bytes actually arrive
(`BluetoothGpsClient`). Citius also retries `connect()` every 5 s like
SkyPro does — the first attempt after a cold start often fails.

## Binary command framing (both directions)

    0x88 0xEE | len = payload.size + 1 | cmd | payload... | checksum

`checksum` = 8-bit sum of all preceding bytes (frame[0..end-1]).
Max payload 246 bytes. Responses from the device use identical framing and are
interleaved with NMEA text on the same stream; readers must demux on
`0x88 0xEE` vs `$`/`XC` line starts.

Selected command IDs (`XGPSCommand.java`):

| cmd | name                     | cmd | name                    |
|----:|--------------------------|----:|--------------------------|
|   0 | ack                      |  27 | firmware version         |
|   1 | nack                     |  44 | GPS force cold start     |
|   2 | response                 |  71 | set refresh rate (150)   |
|  10 | stream stop              |  72 | set power GPS            |
|  11 | stream resume            |  73 | set power BT             |
|  12 | log disable              |  80 | file list                |
|  13 | log enable               |  81 | file delete              |
|  17 | log interval             |  82-87 | file open/read/write/dump/close |
|  20 | get settings             |  90/91 | compass calib          |
|  21 | log read bulk            | 100/101 | set/get stream mode   |
|  22 | log list                 | 202 | get product name         |
|  23-25 | log list item/read/del block | |                          |
|   4-7 | firmware update data    |     |                          |

Settings response (cmd 20 reply, fwRsp with sub-cmd 20):
`payload[0]` bit7 = log overwrite, bit6 = record enable; `payload[1]` = log
interval (tenths of a second). Refresh-rate byte for cmd 71 is `0` or `5`
(XGPS150 path only; the app never changes the 160's 10 Hz rate).

## Text commands (sent as raw ASCII, same socket)

    $XGPS,VER*00\r\n          firmware/version info  →  $XGPS,VER,FW=...*cs
    $XGPS,DUID*00\r\n         device unique ID       →  $XGPS,DUID,<id>*cs
    $XGPS,PECFG,3[,<n>]*00\r\n  driving mode query/set → $XGPS,PECFG,3,<n> (1/2)
    $XGPS,LOG,DUMP,STOP*00\r\n  abort bulk log read

The `*00` checksum placeholder is accepted as-is; replies carry real XOR
checksums.

## NMEA stream (XGPS160, parser mode 2)

Talker IDs are `GP`/`GL` style: `GPGGA`, `GPRMC`, `GPGSA`, `GNGSA`, `GLGSA`,
`GPGSV`, `GLGSV`, `GPVTG`, `GPGLL`, plus proprietary `$GPPWR` (battery ADC,
charging flag, refresh-rate field, fw version) and `$XGPS,...` replies.
Correction from the November 7 package reinspection: the alternate checksum
method initializes its accumulator to `'G'` before looping from index 1.
For GP sentences this is standard XOR including the leading G, not a
G-omission checksum. All 593 sentences in the new stationary external-GPS
baseline pass standard XOR. See `gps-app-comparison.md` for evidence.

The app derives: lat/lon/speed/course from RMC; fix type + sats + DOP from
GSA; satellite az/el/SNR from GSV; altitude + fix quality from GGA; battery
from GPPWR. It can also register a **mock "gps" test provider**
(`addTestProvider`/`setTestProviderLocation`) so other apps use the external
fix — accuracy is set to `VDOP * 10`, speed knots→m/s ×0.514444.

## NTRIP

`NtripControlDelegate`/`NtripCoreDelegate` + `I1.a` implement an NTRIP client:
TCP caster connection, forwards RTCM to the device over SPP, and uploads the
phone's GGA back to the caster (`writeGGA`). Relevant to XGPS170/190 RTK
units, not needed for the 160.

## Firmware update

`p074y1/k.java` implements the fw-update flow on binary cmds 4-7 with
ack-required writes (`sendCommandToDevice(..., true)` → waits up to ~2 s for a
response flag set by the parser). Firmware downloads come from
`https://www.dualav.com/gps-firmware/` (staging: `ruby.namsung.com`).

## Files of interest in `skypro-decompiled/sources/`

- `H1/e.java` — socket factory (insecure RFCOMM, SPP UUID)
- `H1/d.java` — connection lifecycle, 5 s reconnect loop
- `H1/h.java` — read thread + command frame writer + `FF 55 02 00 EE 10`
  disconnect detection
- `J1/a.java`, `J1/c.java` — stream demuxers (binary frames vs NMEA lines)
- `J1/b.java` — full NMEA/binary parser incl. log-record decoding
- `com/namsung/xgpsmanager/api/*` — command IDs, manager façade
- `com/namsung/skypro/gpsmanager/BluetoothGpsProviderService.java` —
  foreground service + mock-location provider

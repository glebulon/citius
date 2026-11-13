# November 11 field test

Evidence: `../../testfiles/race-test-20261111-152608/` and
`../../testfiles/Screenshot_20261111-180559.png`. Input files are unchanged.

## Missed finish

The saved finish centre is 42.594591446268005, -71.08730781813988,
heading 67.01085798984161 degrees, width 15 m. Projecting the GPS samples
onto the same local tangent plane as `AutocrossTiming` gives a forward
crossing of the extended finish axis between GPS UTC 20:28:24.600 and
20:28:24.700, about 16.07 m laterally from the centre. The permitted
half-width is 7.5 m, so the trajectory misses the gate by about 8.57 m.
The log records a timing start and an aborted run, with no timing finish.

The screenshot shows the trail displaced from the road imagery, but neither
the image nor the logs provide surveyed ground truth. NMEA coordinates use
degrees plus minutes divided by 60; map tiles and overlays use the same
Web Mercator projection. There is no established coordinate correction to
apply. A hardcoded offset or silently expanded gate would change which
physical crossings count.

For a repeat test, stand at the physical start/finish and use USE GPS POSITION
with the same receiver, check travel direction, and choose a width spanning
the observed trail. Setup now explains this. The original saved track still
needs its gate positions checked; this change does not rewrite tracks.

### Coordinate-path follow-up

Compared all 823 structurally valid RMC sentences with matching GPS CSV
arrival timestamps: independently decoding degrees/minutes gives exactly
the saved latitude/longitude (maximum discrepancy 0 m). The initial staged
fix predates the NMEA log and is excluded.

Executed the actual map JavaScript in a Node VM with a stub canvas. GPS
coordinates survive map selection unchanged across five headings and four
pixel densities. Projection/inverse pan round trips agree within 1e-11
degrees, and tile placement agrees with independently computed slippy-map
coordinates within 1e-6 CSS pixels. This checks arithmetic, not an Android
WebView screenshot or the geographic accuracy of the map imagery.

Both GPS placement and map placement store double-precision GeoPoints;
neither changes incoming GPS fixes. Selecting a gate on a road depicted
apart from the GPS trail can therefore make a gate miss the trail, but
cannot cause the trail's displacement. No demonstrated coordinate conversion
bug was found. The screenshot alone cannot identify whether the receiver
positions or the depicted road are displaced from ground truth.

## External camera restart

At run elapsed 25.485 s the camera state changes to idle and the reconciler
immediately requests another start. `run-001-camera.csv` confirms a second
`startCapture`, with no preceding app-issued `stopCapture`. The subsequently
supplied videos confirm a real interruption of about 2.06 seconds; see
[the camera follow-up](2026-11-11-camera-investigation.md).
Phone video logs show one start and one stop throughout the run.

An unexpected idle report now waits 3 seconds before recovery. Recording
reported during that interval cancels recovery; persistent idle still allows
a restart. Session end cancels any delayed restart.

## Manual end

At 84.102 s the run is aborted and external Stop is requested. `stopCapture`
fails with `Unexpected end group` at 84.111 s; no read-back or retry followed
in the original capture. Phone capture stops successfully at 84.374 s.
The user subsequently stopped the camera physically. The supplied second
video extends about 7.55 seconds past End Session. The later Idle event must
not be interpreted as eventual success of Citius's stop attempt.

Stop now verifies recording state after a 1.5-second settling interval even
when the SDK stop call fails. If still recording, the reconciler allows up to
three delayed retries. Preview shutdown follows confirmed idle. Polling,
GPS pushes and capture tasks share a mutex so these SDK commands cannot
overlap. Existing UI retry remains available after retries are exhausted.

Unit tests cover transient/persistent idle, cancelling recovery at session
end, bounded stop retries and a late stop acknowledgement. SDK reply handling
and uninterrupted recording still require an Ace Pro field retest.

# Telemetry alignment project

The user explicitly ended gauge development. Keep this project focused on
video/telemetry alignment and corrected-log exports. Do not reintroduce gauge
presets, canvas rendering, or MP4 burn-in.

## Build and verify

- `npm test`: TypeScript parsing, clock and export regression tests.
- `npm run dev`: web app at http://127.0.0.1:5173/.
- `npm run build`: TypeScript checks and static site in `output/web/`.
- `npm run test:browser`: local browser integration suite; needs the dev server,
  Chrome/Edge and the local sample files listed in README.md.
- `node src/cli.ts inspect ...` / `sync ...`: reference alignment CLI.
- `src/alignment/`: reusable conversion core; `web/src/`: UI and worker.
- The Rust client is retired. FFprobe is needed only by the reference Node CLI.
- Video uses object URLs and browser decoding. Never read or upload the entire
  video; metadata reads must be bounded. Parse/export telemetry in a worker.
- Hosting is a future goal, not permission to publish or upload users' files.
- Generated artifacts belong in `output/`, not the workspace root.

## Data rules

- Never invent, hold or zero-fill missing measurements. Preserve gap boundaries.
- Derived channels must be labeled `derived.` and not silently exported as raw.
- Store channels in canonical units; convert only for display or target formats.
- One offset convention: telemetry time = video time + offset. Increasing the
  offset shows later telemetry at the same video frame.
- Export UTC = video-start UTC + telemetry time - offset. Preserve fractional
  timestamps and each asynchronous sensor's recorded sample time.
- Preserve distinct measurements sharing timestamps. Do not fabricate fractions;
  exports retain timestamp/ordinal pairs.
- Clearly distinguish embedded alignment, timestamp estimates and custom offsets.
- Preserve saved custom offsets when opening existing projects.
- Keep parsing and conversion free of GUI/video/network dependencies; the future
  service adapter should use the same in-memory core.
- Verify output formats with independent decoders where possible. Do not claim
  universal editor compatibility based only on successful serialization.

## Garmin Personal API heart rate

- `src/alignment/garmin.ts`: pure conversion/blending logic plus an
  injectable-fetch client. `web/src/main.ts` orchestrates network + status;
  the worker owns the log and applies `addHeartRateToLog` (action
  `add-heart-rate`) so exports see the channel.
- The API has no CORS support (verified from a real browser); requests go
  through the `/garmin-api` dev/preview proxy in `vite.config.ts`. Never log
  or persist keys/tokens; they live in memory only.
- Per-second heart rate exists only inside recorded activities (downloaded
  FITs); `dailyHeartRate` continuous wrist data is sparse and fills the rest.
  Activity samples win in overlap; never merge, interpolate, or fill.
- Garmin `date` parameters are user-local calendar dates; widen UTC windows
  by ±1 day and filter samples to the exact window.
- `output/fetch-garmin-spec.mjs` re-extracts the OpenAPI spec from Garmin's
  Swagger page bundle into `output/` when endpoints need re-checking.

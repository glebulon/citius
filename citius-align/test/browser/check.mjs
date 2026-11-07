// Run against `npm run dev` or `npm run preview`. Override ALIGN_URL or ALIGN_BROWSER as needed.
import assert from "node:assert/strict";
import { access, mkdir, readFile, writeFile } from "node:fs/promises";
import { resolve } from "node:path";
import { chromium } from "playwright-core";
import { Decoder, Stream } from "@garmin/fitsdk";

const root = resolve(import.meta.dirname, "../.."),
  out = resolve(root, "output/web-qa");
await mkdir(out, { recursive: true });
let executable = process.env.ALIGN_BROWSER;
if (!executable)
  for (const candidate of [
    "C:/Program Files/Google/Chrome/Application/chrome.exe",
    "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
  ]) {
    try {
      await access(candidate);
      executable = candidate;
      break;
    } catch {}
  }
if (!executable) throw new Error("Set ALIGN_BROWSER to a Chromium executable.");
const browser = await chromium.launch({
  executablePath: executable,
  headless: true,
});
const page = await browser.newPage({
  viewport: { width: 1440, height: 1100 },
  acceptDownloads: true,
});
const errors = [],
  unexpectedRequests = [];
page.on("pageerror", (e) => errors.push(e.message));
page.on("request", (r) => {
  if (
    r.method() !== "GET" ||
    !/^(http:\/\/(127\.0\.0\.1|localhost)|blob:|data:)/.test(r.url())
  )
    unexpectedRequests.push(`${r.method()} ${r.url()}`);
});
const data = resolve(root, "../../testfiles-fit/11-5-2026");
async function loadLog(name) {
  await page.locator("#log-file").setInputFiles(resolve(data, name));
  await page.waitForFunction(
    () =>
      !document.querySelector("#log-summary").hidden &&
      document.querySelector("#log-progress").textContent.startsWith("Parsed"),
  );
  assert.equal(await page.locator("#sample-count").textContent(), "761");
}
async function download(button, name) {
  const waiting = page.waitForEvent("download");
  await page.locator(button).click();
  const result = await waiting;
  await result.saveAs(resolve(out, name));
  assert.equal(await result.failure(), null);
  return readFile(resolve(out, name));
}
const result = {};
try {
  await page.goto(process.env.ALIGN_URL ?? "http://127.0.0.1:5173/");
  await page.locator("#offset").waitFor();
  assert.ok(await page.locator("#download").isDisabled());
  await page.screenshot({
    path: resolve(out, "empty-desktop.png"),
    fullPage: true,
  });
  // The 3.6 GB camera video must be inspected through bounded local reads.
  await page
    .locator("#video-file")
    .setInputFiles(resolve(data, "VID_20261105_111123_110.mp4"));
  await page.waitForFunction(
    () =>
      document.querySelector("#export-clock").value ===
      "2026-11-05T15:11:23.000Z",
  );
  await loadLog("20261105-101117-gpx.gpx");
  await page.waitForFunction(()=>!document.querySelector('#download').disabled);
  const initialOffset=Number(await page.locator('#offset').inputValue());
  assert.ok(Number.isFinite(initialOffset));
  assert.match(
    await page.locator("#alignment-badge").textContent(),
    /ESTIMATE|MOTION MATCH/,
  );
  await page.locator("#ahead").click();
  assert.ok(
    Math.abs(Number(await page.locator("#offset").inputValue()) - (initialOffset+.1)) <
      0.001,
  );
  await page.locator("#behind").click();
  assert.ok(
    Math.abs(Number(await page.locator("#offset").inputValue()) - initialOffset) <
      0.001,
  );
  await page.locator("#offset").fill("");
  assert.ok(await page.locator("#download").isDisabled());
  await page.locator("#offset").fill("-2.875");
  const saved = await download("#save-project", "alignment.json");
  assert.equal(JSON.parse(saved).offset, -2.875);
  await page.locator("#reset-offset").click();
  assert.equal(Number(await page.locator("#offset").inputValue()), 0);
  await page
    .locator("#project-file")
    .setInputFiles(resolve(out, "alignment.json"));
  await page.waitForFunction(
    () => Number(document.querySelector("#offset").value) === -2.875,
  );
  assert.match(await page.locator("#alignment-badge").textContent(), /SAVED/);
  await page.locator("#format").selectOption("fit");
  const fit = await download("#download", "aligned.fit");
  const decoder = new Decoder(Stream.fromByteArray(fit));
  assert.ok(decoder.checkIntegrity());
  const decoded = decoder.read();
  assert.deepEqual(decoded.errors, []);
  assert.equal(decoded.messages.gpsMetadataMesgs.length, 761);
  assert.equal(
    decoded.messages.recordMesgs[0].timestamp.getTime(),
    Date.parse("2026-11-05T15:11:25Z"),
  );
  assert.equal(decoded.messages.gpsMetadataMesgs[0].timestampMs, 875);
  const report = JSON.parse(
    await download("#download-report", "sync-report.json"),
  );
  assert.equal(report.appliedOffsetSeconds, -2.875);
  result.gpx = {
    samples: 761,
    offset: initialOffset,
    custom: -2.875,
    exportFirstUtc: "2026-11-05T15:11:25.875Z",
  };
  // Changing a source cannot apply the prior saved offset to a different log.
  await loadLog("20261105-101117-fit-2.fit");
  assert.ok(await page.locator("#download").isDisabled());
  await page.locator("#use-suggestion").click();
  assert.ok(
    Math.abs(Number(await page.locator("#offset").inputValue()) - 3.27503555) <
      0.002,
  );
  assert.match(
    await page.locator("#alignment-badge").textContent(),
    /RECORDED/,
  );
  await page.screenshot({
    path: resolve(out, "loaded-desktop.png"),
    fullPage: true,
  });
  await page.locator("#format").selectOption("gpx");
  const gpx = await download("#download", "aligned.gpx");
  assert.equal((gpx.toString().match(/<trkpt /g) ?? []).length, 761);
  await loadLog("20261105-101117.fit");
  assert.match(
    await page.locator("#diagnostics").textContent(),
    /share a timestamp/,
  );
  assert.ok(
    Math.abs(Number(await page.locator("#offset").inputValue()) - 5.181) <
      0.001,
  );
  await loadLog("20261105-101117.csv");
  assert.ok(await page.locator("#download").isEnabled());
  result.csvSuggestion = await page.locator("#offset").inputValue();
  // Playback uses native browser decoding with a known supported H.264 fixture.
  await page
    .locator("#video-file")
    .setInputFiles(resolve(root, "test/fixtures/source.mp4"));
  await page.waitForFunction(() => !document.querySelector("#play").disabled);
  await page.locator("#play").click();
  await page.waitForFunction(
    () => document.querySelector("#video").currentTime > 0.1,
  );
  await page.waitForFunction(
    () =>
      Number(document.querySelector("#video-time").textContent.split(":")[1]) >
      0,
  );
  await page.locator("#video").evaluate((v) => v.pause());
  // Keyboard/text control also works without a UTC metadata clock.
  await page.locator("#export-clock").fill("not a timestamp");
  await page.locator("#format").selectOption("gpx");
  assert.ok(await page.locator("#download").isDisabled());
  await page.locator("#format").selectOption("csv");
  assert.ok(await page.locator("#download").isEnabled());
  await download("#download", "aligned.csv");
  for (const width of [375, 768, 1440]) {
    await page.setViewportSize({ width, height: 900 });
    assert.ok(
      await page.evaluate(
        () => document.documentElement.scrollWidth <= window.innerWidth,
      ),
      `overflow at ${width}`,
    );
    await page.screenshot({
      path: resolve(out, `responsive-${width}.png`),
      fullPage: true,
    });
  }
  await page
    .locator("#log-file")
    .setInputFiles({
      name: "bad.gpx",
      mimeType: "application/gpx+xml",
      buffer: Buffer.from("<gpx>"),
    });
  await page.locator("#error").waitFor({ state: "visible" });
  assert.match(await page.locator("#error-text").textContent(), /Invalid GPX/);
  assert.ok(await page.locator("#download").isDisabled());
  await loadLog("20261105-101117-gpx.gpx");
  assert.ok(await page.locator("#error").isHidden());
  assert.deepEqual(errors, []);
  assert.deepEqual(unexpectedRequests, []);
  result.browserErrors = errors;
  result.unexpectedNetworkRequests = unexpectedRequests;
  result.responsiveWidths = [375, 768, 1440];
  await writeFile(
    resolve(out, "results.json"),
    JSON.stringify(result, null, 2),
  );
  console.log(JSON.stringify(result, null, 2));
} finally {
  await browser.close();
}

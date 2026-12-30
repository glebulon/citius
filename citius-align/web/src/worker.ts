import { parseLog } from "../../src/alignment/import.ts";
import { exportLog, report } from "../../src/alignment/export.ts";
import { readVideoMotion, type Trailer } from "../../src/alignment/video.ts";
import { alignMotion } from "../../src/alignment/motion.ts";
import {
  addHeartRateToLog,
  type HeartRateSample,
} from "../../src/alignment/garmin.ts";
import type {
  Log,
  ExportSettings,
  ExportFormat,
} from "../../src/alignment/model.ts";

// Retain telemetry in this worker so conversion never blocks video playback.
let log: Log | null = null,
  token = 0;
self.addEventListener(
  "message",
  async (
    event: MessageEvent<{
      id: number;
      action: string;
      name?: string;
      bytes?: ArrayBuffer;
      settings: ExportSettings;
      format: ExportFormat;
      token?: number;
      video?: Blob;
      trailer?: Trailer;
      heartRate?: HeartRateSample[];
    }>,
  ) => {
    const message = event.data;
    try {
      let value: unknown;
      if (message.action === "parse") {
        log = null;
        log = parseLog(message.name!, new Uint8Array(message.bytes!));
        token = message.id;
        value = { log, token };
      } else {
        if (!log || message.token !== token)
          throw new Error(
            "The telemetry source changed. Wait for parsing to finish, then download again.",
          );
        const input = log;
        if (message.action === "motion")
          value = alignMotion(input, await readVideoMotion(message.video!, message.trailer!));
        else if (message.action === "add-heart-rate") {
          const result = addHeartRateToLog(input, message.heartRate ?? []);
          if (!result.channel) throw new Error(result.reason ?? "No heart rate was added.");
          value = { channel: result.channel };
        } else
          value = message.action === "export"
            ? exportLog(log, message.settings, message.format)
            : report(log, message.settings, message.format);
      }
      self.postMessage({ id: message.id, value });
    } catch (error) {
      self.postMessage({
        id: message.id,
        error: error instanceof Error ? error.message : String(error),
      });
    }
  },
);

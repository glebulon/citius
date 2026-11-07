import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { alignMotion, type MotionSample } from "../src/alignment/motion.ts";
import { channel, type Log } from "../src/alignment/model.ts";

const pulses = [[25, 14, 1.8], [42, -25, 3], [68, 17, 2], [91, -12, 1], [116, 35, 2.8], [142, -22, 1.8], [173, 27, 4]];
const turn = (t: number) => pulses.reduce((v, [center, strength, width]) => v + strength * Math.exp(-(((t - center) / width) ** 2) / 2), 0);
function fixture(offset = 6.75, periodic = false): {log: Log; motion: MotionSample[]} {
  const yaw = periodic ? (t: number) => 20 * Math.sin(t * Math.PI * 2 / 15) : turn;
  let angle = 0;
  const points: Array<[number, number]> = [], speeds: Array<[number, number]> = [];
  for (let i = 0; i <= 2000; i++) {
    const t = i / 10;
    angle += yaw(t - 0.05) / 10;
    points.push([t, ((angle % 360) + 360) % 360]);
    speeds.push([t, 12]);
  }
  const motion: MotionSample[] = [];
  const gravity = [0.1, 0.93, -0.35], norm = Math.hypot(...gravity);
  for (let i = 0; i <= 900; i++) {
    const t = i / 5, rate = yaw(t + offset);
    motion.push({t, ax: gravity[0], ay: gravity[1], az: gravity[2], gx: rate * gravity[0] / norm, gy: rate * gravity[1] / norm, gz: rate * gravity[2] / norm});
  }
  return {motion, log: {
    name: "test", format: "test", startUtcMs: null, duration: 200, channels: [channel("gps.heading", "deg", points), channel("gps.speed", "m/s", speeds)], samples: points.length,
    warnings: [], precision: "test", embeddedOffset: null, cameraProbes: [], originElapsedNs: 0, events: [],
  }};
}

describe("automatic camera motion alignment", () => {
  it("finds the correct sign and offset from turns with an angled camera mount", () => {
    for (const offset of [6.75, -4.25]) {
      const {log, motion} = fixture(offset);
      const match = alignMotion(log, motion);
      assert.ok(match);
      assert.ok(Math.abs(match.offset - offset) < 0.1, String(match.offset));
      assert.ok(match.correlation > 0.99);
      assert.equal(match.windows.length, 3);
      assert.ok(match.uncertaintyMs >= 100);
    }
  });
  it("does not claim alignment from stationary, empty, or repetitive motion", () => {
    const {log, motion} = fixture();
    assert.equal(alignMotion(log, []), null);
    assert.equal(alignMotion(log, motion.map(s => ({...s, gx: 0, gy: 0, gz: 0}))), null);
    assert.equal(alignMotion({...log, channels: log.channels.filter(c => c.id !== "gps.heading")}, motion), null);
    const repetitive = fixture(6.75, true);
    assert.equal(alignMotion(repetitive.log, repetitive.motion), null);
  });
  it("does not bridge GPS gaps and still uses two independent moving sections", () => {
    const {log, motion} = fixture();
    log.channels = log.channels.map(c => channel(c.id, c.unit, c.times.flatMap((t, i) => t > 65 && t < 125 ? [] : [[t, c.values[i]] as [number, number]])));
    const match = alignMotion(log, motion);
    assert.ok(match);
    assert.ok(Math.abs(match.offset - 6.75) < 0.1);
    assert.ok(match.samples < 650);
    assert.equal(match.windows.length, 2);
  });
});

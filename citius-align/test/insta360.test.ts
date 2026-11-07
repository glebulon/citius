import assert from 'node:assert/strict';
import { access } from 'node:fs/promises';
import { describe, it } from 'node:test';
import { INSTA360_MAGIC, parseInsta360Trailer, readInsta360Trailer } from '../src/data/insta360.ts';
import {parseTrailer, readVideoClock} from '../src/alignment/video.ts';

function varint(value: number): number[] {
  const bytes: number[] = [];
  let v = value;
  while (v >= 0x80) {
    bytes.push((v & 0x7f) | 0x80);
    v = Math.floor(v / 128);
  }
  bytes.push(v);
  return bytes;
}

function field(fieldNo: number, wire: number, body: number[]): number[] {
  return [...varint(fieldNo * 8 + wire), ...body];
}

function stringField(fieldNo: number, text: string): number[] {
  const bytes = [...Buffer.from(text, 'utf8')];
  return field(fieldNo, 2, [...varint(bytes.length), ...bytes]);
}

function varintField(fieldNo: number, value: number): number[] {
  return field(fieldNo, 0, varint(value));
}

/** Forward layout: [meta data][meta hdr][zero data][zero hdr][footer]. */
function buildMp4Tail(meta: Buffer): Buffer {
  const zero = Buffer.alloc(200, 7);
  const record = (id: number, data: Buffer) =>
    Buffer.concat([data, Buffer.from([id & 0xff, id >> 8, data.length & 0xff, (data.length >> 8) & 0xff, (data.length >> 16) & 0xff, data.length >>> 24])]);
  const records = Buffer.concat([record(0x0101, meta), record(0x0000, zero)]);
  const numbers = Buffer.alloc(8);
  numbers.writeUInt32LE(records.length + 72, 0);
  numbers.writeUInt32LE(3, 4);
  const footer = Buffer.concat([
    Buffer.alloc(32),
    numbers,
    Buffer.from(INSTA360_MAGIC, 'latin1'),
  ]);
  return Buffer.concat([Buffer.alloc(500, 0xaa), records, footer]);
}

const META = Buffer.from([
  ...stringField(1, 'ISABC123'),
  ...stringField(2, 'Insta360 Ace Pro'),
  ...stringField(3, 'v1.2.3'),
  ...varintField(24, 77974259),
  ...varintField(36, 1793891483406),
]);

describe('Insta360 trailer parser', () => {
  it('does not confuse first GPS time with frame-zero UTC or FlowState with the raw gyro flag', async()=>{
    const offset=Buffer.alloc(8); offset.writeDoubleLE(1.6);
    const meta=Buffer.concat([META,Buffer.from([
      ...varintField(42,1), ...varintField(62,0),
      ...field(28,1,[...offset]), ...varintField(29,1),
    ])]);
    const tail=buildMp4Tail(meta), parsed=parseTrailer(tail,tail.length)!;
    assert.equal(parsed.firstGpsUtcMs,1793891483406);
    assert.equal(parsed.rawGyro,false);
    assert.equal(parsed.gyroTimestamp,1.6);
    assert.equal(parsed.hasGyroTimestamp,true);
    assert.equal((await readVideoClock(new Blob([tail]))).utcMs,null);
    const rawTail=buildMp4Tail(Buffer.concat([META,Buffer.from([...varintField(42,0),...varintField(62,1)])]));
    assert.equal(parseTrailer(rawTail,rawTail.length)?.rawGyro,true);
  });
  it('walks records backwards and decodes the metadata protobuf', () => {
    const tail = buildMp4Tail(META);
    const trailer = parseInsta360Trailer(tail, tail.length);
    assert.ok(trailer);
    assert.equal(trailer.firstFrameUs, 77974259);
    assert.equal(trailer.cameraModel, 'Insta360 Ace Pro');
    assert.equal(trailer.serial, 'ISABC123');
    assert.equal(trailer.firmware, 'v1.2.3');
    assert.equal(trailer.firstGpsUtcMs, 1793891483406);
  });

  it('returns null without the magic footer', () => {
    const tail = buildMp4Tail(META);
    tail[tail.length - 1] = 0x21;
    assert.equal(parseInsta360Trailer(tail, tail.length), null);
    assert.equal(parseInsta360Trailer(Buffer.alloc(10), 10), null);
  });

  it('returns null when no metadata record exists', () => {
    const tail = buildMp4Tail(Buffer.from([8, 1])); // tiny 0x0101 without field 24
    assert.equal(parseInsta360Trailer(tail, tail.length), null);
  });

  it('reads the real test MP4 when present', async (t) => {
    const path = 'C:\\Storage\\my_documents\\citius\\testfiles-fit\\11-5-2026\\VID_20261105_111123_110.mp4';
    try {
      await access(path);
    } catch {
      t.skip('test MP4 not available');
      return;
    }
    const trailer = await readInsta360Trailer(path);
    assert.ok(trailer);
    assert.equal(trailer.firstFrameUs, 77974259);
    assert.equal(trailer.cameraModel, 'Insta360 Ace Pro');
  });
});

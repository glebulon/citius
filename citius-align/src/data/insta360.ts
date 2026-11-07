/**
 * Reader for the Insta360 trailer appended to the end of Ace Pro MP4 files.
 *
 * The last 72 bytes are a footer: 32 zero bytes, a u32 total trailer size, a
 * u32 version (=3), and a 32-byte ASCII magic. Before the footer the trailer
 * holds a sequence of records, each headed by a u16 id and a u32 size; they
 * are walked backwards from the footer. Record 0x0101 is a metadata protobuf
 * whose field 24 is the first frame's timestamp in microseconds on the
 * camera's media clock. Relating it to telemetry also requires a measured
 * camera-to-phone clock mapping; this field alone cannot establish sync.
 *
 * Only the tail of the file is ever read; the multi-GB body is untouched.
 */

import { open, stat } from 'node:fs/promises';

export const INSTA360_MAGIC = '8db42d694ccc418790edff439fe026bf';
const FOOTER_SIZE = 72;
const RECORD_METADATA = 0x0101;
const MAX_RECORDS_WALKED = 10;
/** How many tail bytes to fetch: comfortably covers a large trailer. */
const TAIL_READ_SIZE = 4 * 1024 * 1024;

export interface Insta360Trailer {
  /** First video frame timestamp in microseconds on the camera media clock. */
  firstFrameUs: number;
  cameraModel?: string;
  serial?: string;
  firmware?: string;
  /** GPS timestamp from field 36; not a first-frame UTC clock anchor. */
  firstGpsUtcMs?: number;
}

/**
 * Parse the trailer from the tail of a file. `tail` must contain at least the
 * last FOOTER_SIZE bytes of the file, and `fileSize` is the full file length.
 * Returns null when the file has no Insta360 trailer.
 */
export function parseInsta360Trailer(tail: Buffer, fileSize: number): Insta360Trailer | null {
  const tailStart = fileSize - tail.length;
  if (tail.length < FOOTER_SIZE || tailStart < 0) return null;
  const magicOffset = tail.length - INSTA360_MAGIC.length;
  if (tail.toString('latin1', magicOffset) !== INSTA360_MAGIC) return null;
  const totalSize = tail.readUInt32LE(tail.length - 40);
  const version = tail.readUInt32LE(tail.length - 36);
  if (version !== 3 || totalSize < FOOTER_SIZE) return null;

  const trailerFloor = Math.max(tailStart, fileSize - totalSize);
  let pos = fileSize - FOOTER_SIZE;
  for (let i = 0; i < MAX_RECORDS_WALKED; i += 1) {
    const headerPos = pos - 6;
    if (headerPos < tailStart + 0 || headerPos - trailerFloor <= 0) break;
    const id = tail.readUInt16LE(headerPos - tailStart);
    const size = tail.readUInt32LE(headerPos + 2 - tailStart);
    const dataStart = headerPos - size;
    if (size <= 0 || dataStart < tailStart || dataStart < trailerFloor) break;
    if (id === RECORD_METADATA) {
      const meta = parseMetadataProtobuf(tail.subarray(dataStart - tailStart, headerPos - tailStart));
      if (meta.firstFrameUs == null) return null;
      return meta;
    }
    pos = dataStart;
  }
  return null;
}

/** Read the trailer from an MP4 on disk, or null when absent/unreadable. */
export async function readInsta360Trailer(path: string): Promise<Insta360Trailer | null> {
  const info = await stat(path);
  if (!info.isFile() || info.size < FOOTER_SIZE) return null;
  const handle = await open(path, 'r');
  try {
    const length = Math.min(info.size, TAIL_READ_SIZE);
    const tail = Buffer.allocUnsafe(length);
    const { bytesRead } = await handle.read(tail, 0, length, info.size - length);
    if (bytesRead !== length) return null;
    return parseInsta360Trailer(tail, info.size);
  } finally {
    await handle.close();
  }
}

interface MetadataFields {
  firstFrameUs?: number;
  cameraModel?: string;
  serial?: string;
  firmware?: string;
  firstGpsUtcMs?: number;
}

/** Minimal protobuf reader: wire types 0 (varint), 1, 2 (length-delimited), 5. */
function parseMetadataProtobuf(data: Buffer): MetadataFields {
  const out: MetadataFields = {};
  let pos = 0;
  const varint = (): number | null => {
    let value = 0;
    let shift = 0;
    while (pos < data.length && shift < 70) {
      const byte = data[pos++];
      value += (byte & 0x7f) * 2 ** shift;
      if ((byte & 0x80) === 0) return value;
      shift += 7;
    }
    return null;
  };
  while (pos < data.length) {
    const key = varint();
    if (key == null) break;
    const field = Math.floor(key / 8);
    const wire = key & 7;
    switch (wire) {
      case 0: {
        const value = varint();
        if (value == null) return out;
        if (field === 24) out.firstFrameUs = value;
        else if (field === 36) out.firstGpsUtcMs = value;
        break;
      }
      case 1:
        pos += 8;
        break;
      case 2: {
        const length = varint();
        if (length == null || pos + length > data.length) return out;
        if (field === 1) out.serial = data.toString('utf8', pos, pos + length);
        else if (field === 2) out.cameraModel = data.toString('utf8', pos, pos + length);
        else if (field === 3) out.firmware = data.toString('utf8', pos, pos + length);
        pos += length;
        break;
      }
      case 5:
        pos += 4;
        break;
      default:
        return out;
    }
  }
  return out;
}

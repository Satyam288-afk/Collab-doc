import type { ReplicaId } from './operation.ts';
import { Replica, type Element } from './replica.ts';

/** The format is described in `SnapshotCodec.java`. Equal states always give equal bytes. */
const HEADER = [0x52, 0x47, 0x41, 1]; // "RGA", version 1
const CRC_BYTES = 4;
const UUID_BYTES = 16;

export class SnapshotFormatError extends Error {
  override readonly name = 'SnapshotFormatError';
}

interface Run {
  readonly start: Element;
  length: number;
}

export function encodeSnapshot(replica: Replica): Uint8Array<ArrayBuffer> {
  if (replica.pendingCount > 0) {
    throw new Error(`${replica.pendingCount} operations are waiting for missing characters`);
  }
  const replicaIndex = new Map<ReplicaId, number>();
  const runs: Run[] = [];
  const text: string[] = [];
  for (const element of replica.elements()) {
    text.push(element.char);
    const run = runs.at(-1);
    if (run && continues(run, element)) {
      run.length++;
    } else {
      runs.push({ start: element, length: 1 });
      if (!replicaIndex.has(element.replica)) {
        replicaIndex.set(element.replica, replicaIndex.size);
      }
    }
  }

  const out = [...HEADER];
  writeVarint(out, replicaIndex.size);
  for (const id of replicaIndex.keys()) {
    out.push(...id.replaceAll('-', '').match(/../g)!.map((byte) => parseInt(byte, 16)));
  }
  writeVarint(out, runs.length);
  for (const { start, length } of runs) {
    writeVarint(out, replicaIndex.get(start.replica)! * 2 + (start.char === '' ? 1 : 0));
    writeVarint(out, start.counter);
    writeVarint(out, length);
  }
  const utf8 = new TextEncoder().encode(text.join(''));
  writeVarint(out, utf8.length);

  const bytes = new Uint8Array(out.length + utf8.length + CRC_BYTES);
  bytes.set(out);
  bytes.set(utf8, out.length);
  const end = bytes.length - CRC_BYTES;
  new DataView(bytes.buffer).setUint32(end, crc32(bytes.subarray(0, end)));
  return bytes;
}

function continues(run: Run, element: Element): boolean {
  return (
    element.replica === run.start.replica &&
    element.counter === run.start.counter + run.length &&
    (element.char === '') === (run.start.char === '')
  );
}

/**
 * Restores the state under `id`, which must be a fresh ID if the replica will write.
 *
 * @param maxPending as for `new Replica`
 */
export function decodeSnapshot(bytes: Uint8Array, id: ReplicaId, maxPending?: number): Replica {
  const end = bytes.length - CRC_BYTES;
  check(end >= HEADER.length, 'too short');
  check(HEADER.every((byte, i) => bytes[i] === byte), 'not a version 1 snapshot');
  const stored = new DataView(bytes.buffer, bytes.byteOffset).getUint32(end);
  check(stored === crc32(bytes.subarray(0, end)), 'checksum mismatch');
  try {
    const elements = readElements(new Reader(bytes.subarray(0, end), HEADER.length));
    return Replica.restore(id, elements, maxPending);
  } catch (error) {
    if (error instanceof RangeError || error instanceof TypeError) {
      throw new SnapshotFormatError(error.message, { cause: error });
    }
    throw error;
  }
}

function readElements(input: Reader): Element[] {
  const replicas = Array.from({ length: input.count(UUID_BYTES) }, () => input.replicaId());
  const runs = Array.from({ length: input.count(3) }, () => {
    const header = input.varint();
    const replica = replicas[Math.floor(header / 2)];
    const run = { replica, deleted: header % 2 === 1, start: input.varint(), length: input.varint() };
    check(replica !== undefined, 'unknown replica index');
    check(run.start >= 1 && run.length >= 1, 'empty run or reserved counter');
    check(Number.isSafeInteger(run.start + (run.length - 1)), 'counter out of range');
    return { ...run, replica };
  });
  const chars = [...input.text()];
  check(input.remaining === 0, 'unexpected trailing bytes');

  const elements: Element[] = [];
  let used = 0;
  for (const { replica, deleted, start, length } of runs) {
    check(deleted || length <= chars.length - used, 'text is shorter than its runs');
    for (let i = 0; i < length; i++) {
      elements.push({ counter: start + i, replica, char: deleted ? '' : chars[used++]! });
    }
  }
  check(used === chars.length, 'text is longer than its runs');
  return elements;
}

class Reader {
  private readonly bytes: Uint8Array;
  private position: number;

  constructor(bytes: Uint8Array, position: number) {
    this.bytes = bytes;
    this.position = position;
  }

  get remaining(): number {
    return this.bytes.length - this.position;
  }

  /** Uses arithmetic, because bitwise operators would cut counters down to 32 bits. */
  varint(): number {
    let value = 0;
    for (let scale = 1; scale < 2 ** 56; scale *= 128) {
      const next = this.take(1)[0]!;
      value += (next % 128) * scale;
      if (next < 128) {
        check(Number.isSafeInteger(value), 'number out of range');
        return value;
      }
    }
    throw new SnapshotFormatError('number too long');
  }

  /** Bounding the count by the bytes left stops a bad value from allocating a huge array. */
  count(minimumBytesEach: number): number {
    const count = this.varint();
    check(count <= this.remaining / minimumBytesEach, 'count exceeds the data');
    return count;
  }

  replicaId(): ReplicaId {
    const hex = Array.from(this.take(UUID_BYTES), (byte) => byte.toString(16).padStart(2, '0'));
    return hex.join('').replace(/^(.{8})(.{4})(.{4})(.{4})/, '$1-$2-$3-$4-');
  }

  text(): string {
    const utf8 = this.take(this.count(1));
    return new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(utf8);
  }

  private take(length: number): Uint8Array {
    check(length <= this.remaining, 'unexpected end');
    this.position += length;
    return this.bytes.subarray(this.position - length, this.position);
  }
}

function writeVarint(out: number[], value: number): void {
  let rest = value;
  while (rest > 127) {
    out.push((rest % 128) + 128);
    rest = Math.floor(rest / 128);
  }
  out.push(rest);
}

const CRC_TABLE = Uint32Array.from({ length: 256 }, (_, byte) => {
  let value = byte;
  for (let bit = 0; bit < 8; bit++) {
    value = value & 1 ? (value >>> 1) ^ 0xedb88320 : value >>> 1;
  }
  return value;
});

function crc32(bytes: Uint8Array): number {
  let crc = 0xffffffff;
  for (const byte of bytes) {
    crc = (crc >>> 8) ^ CRC_TABLE[(crc ^ byte) & 0xff]!;
  }
  return (crc ^ 0xffffffff) >>> 0;
}

function check(condition: boolean, message: string): asserts condition {
  if (!condition) {
    throw new SnapshotFormatError(message);
  }
}

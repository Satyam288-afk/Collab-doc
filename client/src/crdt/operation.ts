/** Canonical lowercase UUID text. Comparing these as strings gives the same order as the server. */
export type ReplicaId = string;

/** The permanent name of one character. Counter 0 is reserved for the start of the document. */
export interface ElementId {
  readonly counter: number;
  readonly replica: ReplicaId;
}

/** Inserts a run of text. Each code point after the first follows the one before it. */
export interface Insert {
  readonly type: 'insert';
  readonly start: ElementId;
  /** Null at the start of the document. */
  readonly origin: ElementId | null;
  readonly text: string;
}

/** `length` consecutive counters of one replica. */
export interface IdRange {
  readonly start: ElementId;
  readonly length: number;
}

export interface Delete {
  readonly type: 'delete';
  readonly ranges: readonly IdRange[];
}

export type Operation = Insert | Delete;

const REPLICA_ID = /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;

export function isReplicaId(text: unknown): text is ReplicaId {
  return typeof text === 'string' && REPLICA_ID.test(text);
}

export function compareIds(a: ElementId, b: ElementId): number {
  if (a.counter !== b.counter) {
    return a.counter - b.counter;
  }
  return a.replica < b.replica ? -1 : a.replica > b.replica ? 1 : 0;
}

export function plus(id: ElementId, offset: number): ElementId {
  return { counter: id.counter + offset, replica: id.replica };
}

export function codePointCount(text: string): number {
  let count = 0;
  for (const _ of text) {
    count++;
  }
  return count;
}

/**
 * Rejects anything the server would also refuse, so that both sides agree on what is valid.
 * Last counters are computed as `first + (length - 1)`, since `first + length` can round past 2^53.
 */
export function checkOperation(operation: Operation): void {
  if (operation.type === 'insert') {
    const { start, origin, text } = operation;
    require(text !== '', 'text must not be empty');
    require(text.isWellFormed(), 'text contains an unpaired surrogate');
    require(start.counter > (origin?.counter ?? 0), "counter must exceed the origin's");
    require(origin === null || origin.counter >= 1, 'origin must be a character');
    require(
      Number.isSafeInteger(start.counter + (codePointCount(text) - 1)),
      'counter out of range',
    );
  } else {
    require(operation.ranges.length > 0, 'ranges must not be empty');
    for (const { start, length } of operation.ranges) {
      require(start.counter >= 1 && length >= 1, 'range must contain characters');
      require(Number.isSafeInteger(start.counter + (length - 1)), 'counter out of range');
    }
  }
}

/**
 * Splits an operation into smaller ones that together mean exactly the same. A message has a size
 * limit, so a large paste or deletion cannot travel as one operation.
 *
 * @param maxUnits most UTF-16 units of text in one insert; at least 2, to fit any character
 * @param maxRanges most ranges in one delete
 */
export function split(operation: Operation, maxUnits: number, maxRanges: number): Operation[] {
  return operation.type === 'insert'
    ? splitInsert(operation, maxUnits)
    : splitDelete(operation, maxRanges);
}

function splitInsert(insert: Insert, maxUnits: number): Insert[] {
  const parts: Insert[] = [];
  let { start, origin } = insert;
  let from = 0;
  while (from < insert.text.length) {
    let to = Math.min(from + maxUnits, insert.text.length);
    if (isInsidePair(insert.text, to)) {
      to--;
    }
    const text = insert.text.slice(from, to);
    parts.push({ type: 'insert', start, origin, text });
    const length = codePointCount(text);
    origin = plus(start, length - 1);
    start = plus(start, length);
    from = to;
  }
  return parts;
}

function splitDelete({ ranges }: Delete, maxRanges: number): Delete[] {
  const parts: Delete[] = [];
  for (let from = 0; from < ranges.length; from += maxRanges) {
    parts.push({ type: 'delete', ranges: ranges.slice(from, from + maxRanges) });
  }
  return parts;
}

/** Whether `offset` falls between the two halves of one character. */
export function isInsidePair(text: string, offset: number): boolean {
  return offset > 0 && offset < text.length && text.codePointAt(offset - 1)! > 0xffff;
}

function require(condition: boolean, message: string): void {
  if (!condition) {
    throw new RangeError(message);
  }
}

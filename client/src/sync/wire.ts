import {
  checkOperation,
  isReplicaId,
  type ElementId,
  type Operation,
  type ReplicaId,
} from '../crdt/operation.ts';

/** An operation with its author and the author's own operation number: 1, 2, 3 and so on. */
export interface ClientOperation {
  readonly replica: ReplicaId;
  readonly seq: number;
  readonly operation: Operation;
}

export type ServerMessage =
  | { readonly type: 'ops'; readonly from: number; readonly operations: ClientOperation[] }
  | { readonly type: 'ready'; readonly seq: number; readonly epoch: number }
  /** The first `seq` operations of the log, in the format of `encodeSnapshot`. */
  | { readonly type: 'snapshot'; readonly seq: number; readonly state: Uint8Array }
  | { readonly type: 'progress'; readonly replica: ReplicaId; readonly clientSeq: number }
  | { readonly type: 'pong' }
  | ({ readonly type: 'presence'; readonly session: string } & (
      | { readonly gone: true }
      | ({ readonly gone?: undefined } & Presence)
    ));

/** Where someone's selection is. Each end is named by the character to its left, or null. */
export interface Presence {
  readonly name: string;
  /** The author's current replica, whose edits also move this selection. */
  readonly replica: ReplicaId;
  readonly anchor: ElementId | null;
  readonly head: ElementId | null;
}

/** A character ID as `[counter, index into the message's replica list]`. */
type WireId = [number, number];

export type WireOperation =
  | { type: 'insert'; id: WireId; origin: WireId | null; text: string }
  | { type: 'delete'; ranges: [number, number, number][] };

/** The server's limit is 65,536 UTF-16 units. */
const MAX_MESSAGE_LENGTH = 60_000;
const MAX_OPERATIONS = 1_000;
/** With these limits, one operation always fits: JSON escaping makes text at most 6 times longer. */
export const MAX_INSERT_UNITS = 8_000;
export const MAX_DELETE_RANGES = 800;

/** A UUID with its quotes and comma. */
const REPLICA_LENGTH = 39;

const PING = JSON.stringify({ type: 'ping' });

export function encodeHello(token: string, cursor: number, epoch: number): string {
  return JSON.stringify({ type: 'hello', protocol: 1, token, cursor, epoch });
}

export function encodePresence({ name, replica, anchor, head }: Presence): string {
  const position = (id: ElementId | null) => id && [id.counter, id.replica];
  return JSON.stringify({
    type: 'presence',
    name,
    replica,
    anchor: position(anchor),
    head: position(head),
  });
}

export function encodePing(): string {
  return PING;
}

/** Encodes as many leading operations as fit into one message, and says how many that was. */
export function encodeOperations(operations: readonly ClientOperation[]): {
  message: string;
  count: number;
} {
  const indexes = new Map<ReplicaId, number>();
  const encoded: string[] = [];
  let length = 0;
  for (const { replica, seq, operation } of operations.slice(0, MAX_OPERATIONS)) {
    const replicasBefore = indexes.size;
    const text = JSON.stringify({
      by: indexOf(replica, indexes),
      seq,
      ...encodeOperation(operation, indexes),
    });
    length += text.length + 1 + (indexes.size - replicasBefore) * REPLICA_LENGTH;
    if (length > MAX_MESSAGE_LENGTH && encoded.length > 0) {
      const replicas = [...indexes.keys()].slice(0, replicasBefore);
      return { message: assemble(replicas, encoded), count: encoded.length };
    }
    encoded.push(text);
  }
  return { message: assemble([...indexes.keys()], encoded), count: encoded.length };
}

function assemble(replicas: ReplicaId[], encoded: string[]): string {
  return `{"type":"ops","replicas":${JSON.stringify(replicas)},"ops":[${encoded.join()}]}`;
}

function encodeOperation(operation: Operation, indexes: Map<ReplicaId, number>): WireOperation {
  const id = ({ counter, replica }: ElementId): WireId => [counter, indexOf(replica, indexes)];
  return operation.type === 'insert'
    ? {
        type: 'insert',
        id: id(operation.start),
        origin: operation.origin && id(operation.origin),
        text: operation.text,
      }
    : {
        type: 'delete',
        ranges: operation.ranges.map(({ start, length }) => [...id(start), length]),
      };
}

function indexOf(replica: ReplicaId, indexes: Map<ReplicaId, number>): number {
  const known = indexes.get(replica);
  if (known !== undefined) {
    return known;
  }
  indexes.set(replica, indexes.size);
  return indexes.size - 1;
}

/** @throws {Error} if the message does not follow the protocol */
export function decodeServerMessage(text: string): ServerMessage {
  const message = JSON.parse(text);
  switch (message.type) {
    case 'ops': {
      const replicas: unknown[] = message.replicas;
      if (!replicas.every(isReplicaId)) {
        throw new Error('malformed replica ID');
      }
      const operations = message.ops.map(
        (op: WireOperation & { by: number; seq: number }): ClientOperation => ({
          replica: lookUp(op.by, replicas),
          seq: whole(op.seq),
          operation: decodeOperation(op, replicas),
        }),
      );
      return { type: 'ops', from: whole(message.from), operations };
    }
    case 'ready':
      return { type: 'ready', seq: whole(message.seq), epoch: whole(message.epoch) };
    case 'snapshot':
      return { type: 'snapshot', seq: whole(message.seq), state: fromBase64(message.data) };
    case 'progress':
      return {
        type: 'progress',
        replica: lookUp(0, [message.replica]),
        clientSeq: whole(message.clientSeq),
      };
    case 'pong':
      return { type: 'pong' };
    case 'presence': {
      if (typeof message.session !== 'string') {
        throw new Error('presence without a session');
      }
      if (message.gone === true) {
        return { type: 'presence', session: message.session, gone: true };
      }
      if (typeof message.name !== 'string') {
        throw new Error('presence without a name');
      }
      return {
        type: 'presence',
        session: message.session,
        name: message.name,
        replica: lookUp(0, [message.replica]),
        anchor: position(message.anchor),
        head: position(message.head),
      };
    }
    default:
      throw new Error(`unknown message type ${message.type}`);
  }
}

export function decodeOperation(
  wire: WireOperation,
  replicas: readonly ReplicaId[],
): Operation {
  const id = ([counter, index]: readonly number[]): ElementId => ({
    counter: whole(counter),
    replica: lookUp(index, replicas),
  });
  const operation: Operation =
    wire.type === 'insert'
      ? { type: 'insert', start: id(wire.id), origin: wire.origin && id(wire.origin), text: wire.text }
      : {
          type: 'delete',
          ranges: wire.ranges.map((range) => ({ start: id(range), length: whole(range[2]) })),
        };
  checkOperation(operation);
  return operation;
}

function fromBase64(text: unknown): Uint8Array {
  if (typeof text !== 'string') {
    throw new Error('snapshot data must be a string');
  }
  return Uint8Array.from(atob(text), (char) => char.charCodeAt(0));
}

function position(value: unknown): ElementId | null {
  if (value === null) {
    return null;
  }
  if (!Array.isArray(value) || value.length !== 2) {
    throw new Error('a selection end must be [counter, replica] or null');
  }
  return { counter: whole(value[0]), replica: lookUp(0, [value[1]]) };
}

function whole(value: unknown): number {
  if (!Number.isSafeInteger(value) || (value as number) < 0) {
    throw new Error(`expected a non-negative whole number, got ${value}`);
  }
  return value as number;
}

function lookUp(index: unknown, replicas: readonly ReplicaId[]): ReplicaId {
  const replica = replicas[whole(index)];
  if (!isReplicaId(replica)) {
    throw new Error(`unknown replica index ${index}`);
  }
  return replica;
}

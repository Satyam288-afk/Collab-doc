import type { ReplicaId } from '../src/crdt/operation.ts';
import { Replica } from '../src/crdt/replica.ts';
import { encodeSnapshot } from '../src/crdt/snapshot.ts';
import type { Socket } from '../src/sync/client.ts';
import type { CopyStore, LocalCopy, OutboxStore } from '../src/sync/outbox.ts';
import {
  decodeServerMessage,
  encodeOperations,
  type ClientOperation,
} from '../src/sync/wire.ts';

export const SERVER_REPLICA = 'ffffffff-0000-4000-8000-000000000000';

/** One end of a connection whose messages move only when the test delivers them. */
export class FakeSocket implements Socket {
  onopen: (() => void) | null = null;
  onmessage: ((event: { data: string }) => void) | null = null;
  onclose: ((event: { code: number }) => void) | null = null;

  readonly toServer: string[] = [];
  readonly toClient: (string | { close: number })[] = [];
  /** Every message the client ever sent here. */
  readonly sent: string[] = [];
  open = true;
  opened = false;
  ready = false;

  send(data: string): void {
    if (!this.opened) {
      throw new Error('sent before the connection opened');
    }
    if (data.length > 65_536) {
      throw new Error(`message too long: ${data.length}`);
    }
    this.sent.push(data);
    this.toServer.push(data);
  }

  close(): void {
    this.open = false;
  }

  /**
   * The connection breaks without warning. What the client sent last is lost, or, with
   * `arrivesLate`, still reaches the server at some point after the client has reconnected.
   */
  drop(code = 1006, arrivesLate = false): void {
    this.open = false;
    this.toClient.length = 0;
    if (!arrivesLate) {
      this.toServer.length = 0;
    }
    this.onclose?.({ code });
  }
}

/** Follows docs/PROTOCOL.md, with the log in memory and strict checks on what clients send. */
export class FakeServer {
  readonly sockets: FakeSocket[] = [];
  readonly progress = new Map<ReplicaId, number>();
  log: ClientOperation[] = [];
  epoch = 1;
  duplicates = 0;
  snapshotsSent = 0;
  /** Every presence message received, in order. */
  readonly presences: { name: string; anchor: unknown; head: unknown }[] = [];
  /** Operations up to here are gone; clients behind it receive the newest snapshot. */
  floor = 0;
  snapshot: { seq: number; state: Uint8Array } | null = null;
  replica = new Replica(SERVER_REPLICA);

  readonly connect = (): FakeSocket => {
    const socket = new FakeSocket();
    this.sockets.push(socket);
    return socket;
  };

  get current(): FakeSocket {
    return this.sockets.at(-1)!;
  }

  /** Snapshots the whole log and forgets what the previous snapshot covered, as the server does. */
  compact(): void {
    this.floor = this.snapshot?.seq ?? 0;
    this.snapshot = { seq: this.log.length, state: encodeSnapshot(this.replica) };
  }

  /** Loses everything after the first `kept` operations, like a restored backup. */
  restoreBackup(kept: number): void {
    const operations = this.log.slice(0, kept);
    this.log = [];
    this.floor = 0;
    this.snapshot = null;
    this.progress.clear();
    this.replica = new Replica(SERVER_REPLICA);
    this.epoch++;
    this.append(operations);
  }

  /**
   * Stores each entry that is next in line for its replica, and returns the others. All are
   * applied together, since applying one at a time walks the document once each.
   */
  append(entries: readonly ClientOperation[]): ClientOperation[] {
    const skipped: ClientOperation[] = [];
    const accepted: ClientOperation[] = [];
    for (const entry of entries) {
      if (entry.seq === (this.progress.get(entry.replica) ?? 0) + 1) {
        this.progress.set(entry.replica, entry.seq);
        accepted.push(entry);
      } else {
        skipped.push(entry);
      }
    }
    const { results } = this.replica.receive(accepted.map((entry) => entry.operation));
    if (results.includes('buffered')) {
      throw new Error('a client referred to a character that the log does not have');
    }
    this.log.push(...accepted);
    return skipped;
  }

  /** Moves one thing on this connection. Returns false if there was nothing to move. */
  step(socket: FakeSocket, towards: 'server' | 'client'): boolean {
    if (!socket.open && (towards === 'client' || !socket.opened)) {
      return false;
    }
    if (!socket.opened) {
      socket.opened = true;
      socket.onopen?.();
      return true;
    }
    if (towards === 'client') {
      const message = socket.toClient.shift();
      if (typeof message === 'string') {
        socket.onmessage?.({ data: message });
      } else if (message) {
        socket.drop(message.close);
      }
      return message !== undefined;
    }
    const message = socket.toServer.shift();
    if (message !== undefined) {
      this.receive(socket, message);
    }
    return message !== undefined;
  }

  /** Delivers everything until no connection has anything left. */
  settle(): void {
    while (
      this.sockets.some((socket) => this.step(socket, 'server') || this.step(socket, 'client'))
    ) {
      // Delivering a message can create more.
    }
  }

  private receive(socket: FakeSocket, data: string): void {
    const message = JSON.parse(data);
    if (message.type === 'hello') {
      const { cursor, epoch } = message;
      if (cursor > 0 && (epoch !== this.epoch || cursor > this.log.length)) {
        socket.toClient.push({ close: 4409 });
        return;
      }
      let from = cursor;
      if (from < this.floor) {
        const { seq, state } = this.snapshot!;
        this.send(socket, { type: 'snapshot', seq, data: Buffer.from(state).toString('base64') });
        this.snapshotsSent++;
        from = seq;
      }
      for (; from < this.log.length; from += 3) {
        this.sendOperations(socket, from, this.log.slice(from, from + 3));
      }
      this.send(socket, { type: 'ready', seq: this.log.length, epoch: this.epoch });
      socket.ready = true;
    } else if (message.type === 'ping') {
      this.send(socket, { type: 'pong' });
    } else if (message.type === 'presence') {
      const session = `s${this.sockets.indexOf(socket)}`;
      this.presences.push(message);
      this.sockets
        .filter((each) => each !== socket && each.open && each.ready)
        .forEach((each) => this.send(each, { ...message, session }));
    } else {
      this.store(socket, data);
    }
  }

  private store(socket: FakeSocket, data: string): void {
    if (!socket.ready) {
      throw new Error('operations sent before ready');
    }
    const message = decodeServerMessage(JSON.stringify({ ...JSON.parse(data), from: 1 }));
    const entries = message.type === 'ops' ? message.operations : [];
    const before = this.log.length;
    const skipped = this.append(entries);
    this.duplicates += skipped.length;
    const stored = this.log.slice(before);
    if (stored.length > 0) {
      this.sockets
        .filter((each) => each.open && each.ready)
        .forEach((each) => this.sendOperations(each, before, stored));
    }
    new Set(skipped.map((entry) => entry.replica)).forEach((replica) =>
      this.send(socket, {
        type: 'progress',
        replica,
        clientSeq: this.progress.get(replica) ?? 0,
      }),
    );
  }

  private sendOperations(socket: FakeSocket, after: number, entries: ClientOperation[]): void {
    for (let done = 0; done < entries.length; ) {
      const { message, count } = encodeOperations(entries.slice(done));
      this.send(socket, { ...JSON.parse(message), from: after + done + 1 });
      done += count;
    }
  }

  send(socket: FakeSocket, message: object): void {
    socket.toClient.push(JSON.stringify(message));
  }
}

export class MemoryCopy implements CopyStore {
  copy: LocalCopy | null = null;
  saves = 0;

  async load(): Promise<LocalCopy | null> {
    return this.copy;
  }

  async save(copy: LocalCopy): Promise<void> {
    this.copy = copy;
    this.saves++;
  }
}

export class MemoryOutbox implements OutboxStore {
  entries: ClientOperation[] = [];
  failing = false;

  async load(): Promise<ClientOperation[]> {
    this.check();
    return [...this.entries];
  }

  async add(operations: readonly ClientOperation[]): Promise<void> {
    this.check();
    this.entries.push(...operations);
  }

  async remove(replica: ReplicaId, seq: number): Promise<void> {
    this.check();
    this.entries = this.entries.filter((e) => e.replica !== replica || e.seq > seq);
  }

  async clear(): Promise<void> {
    this.entries = [];
  }

  private check(): void {
    if (this.failing) {
      throw new Error('storage is unavailable');
    }
  }
}

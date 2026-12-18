import { split, type ReplicaId } from '../crdt/operation.ts';
import { Replica, type TextChange } from '../crdt/replica.ts';
import type { OutboxStore } from './outbox.ts';
import {
  decodeServerMessage,
  encodeHello,
  encodeOperations,
  encodePing,
  MAX_DELETE_RANGES,
  MAX_INSERT_UNITS,
  type ClientOperation,
} from './wire.ts';

/**
 * - `link-invalid`: the token is wrong or has expired
 * - `refused`: the server can never accept one of our operations
 * - `bug`: one side broke the protocol
 */
export type Problem = 'link-invalid' | 'refused' | 'bug';

export interface SyncStatus {
  readonly connection: 'connecting' | 'live' | 'offline' | 'stopped';
  /** Whether the document is loaded and edits are accepted. */
  readonly editable: boolean;
  /** Local operations that the server has not confirmed. */
  readonly pending: number;
  /** Whether pending operations survive closing the page. */
  readonly storedHere: boolean;
  readonly problem: Problem | null;
}

export interface SyncListener {
  /** The whole document. Comes before the first edit, and again if the server lost history. */
  onLoad(text: string): void;
  /** Offsets refer to the text before the call. */
  onRemoteChanges(changes: readonly TextChange[]): void;
  onStatus(status: SyncStatus): void;
}

/** The part of `WebSocket` that is used here. */
export interface Socket {
  onopen: (() => void) | null;
  onmessage: ((event: { data: string }) => void) | null;
  onclose: ((event: { code: number }) => void) | null;
  send(data: string): void;
  close(): void;
}

export interface SyncOptions {
  readonly token: string;
  readonly outbox: OutboxStore;
  readonly listener: SyncListener;
  readonly connect: () => Socket;
}

const PING_INTERVAL_MS = 15_000;
const SILENCE_LIMIT_MS = 10_000;
const STALL_LIMIT_MS = 30_000;
const STABLE_AFTER_MS = 5_000;
const FIRST_RETRY_MS = 500;
const MAX_RETRY_MS = 30_000;
/** Keeps a long offline session from exceeding what the server is willing to queue. */
const MAX_IN_FLIGHT = 2_000;

/**
 * Keeps one document in step with the server, following docs/PROTOCOL.md.
 *
 * Local edits are applied at once and stay in the outbox until the server sends them back. After
 * any interruption the client reconnects and resends the outbox, which is always safe.
 */
export class SyncClient {
  private readonly options: SyncOptions;
  /** Never reused after a page load: two writers with one ID would corrupt the document. */
  private replica = new Replica(crypto.randomUUID());
  private nextSeq = 1;
  /** Everything up to this position of the server's log has been applied. */
  private cursor = 0;
  private epoch = 0;
  private loaded = false;

  private outbox: ClientOperation[] = [];
  /** How many leading outbox entries were sent over the current connection. */
  private sent = 0;
  private lastConfirmation = 0;

  private socket: Socket | null = null;
  private connection: SyncStatus['connection'] = 'connecting';
  private problem: Problem | null = null;
  private storedHere = true;

  private failures = 0;
  private liveSince = 0;
  private retryTimer: ReturnType<typeof setTimeout> | undefined;
  private pingTimer: ReturnType<typeof setInterval> | undefined;
  private silenceTimer: ReturnType<typeof setTimeout> | undefined;

  constructor(options: SyncOptions) {
    this.options = options;
  }

  async start(): Promise<void> {
    try {
      this.outbox = await this.options.outbox.load();
    } catch {
      this.storedHere = false;
    }
    if (this.connection !== 'stopped') {
      this.connect();
    }
  }

  stop(): void {
    this.connection = 'stopped';
    this.disconnect();
    clearTimeout(this.retryTimer);
  }

  get status(): SyncStatus {
    return {
      connection: this.connection,
      editable: this.loaded && this.connection !== 'stopped',
      pending: this.outbox.length,
      storedHere: this.storedHere,
      problem: this.problem,
    };
  }

  /** Length of the document in UTF-16 units. */
  get length(): number {
    return this.replica.length;
  }

  text(): string {
    return this.replica.text();
  }

  /** Records a local edit. Offsets refer to the text before it, and changes must not overlap. */
  edit(changes: readonly TextChange[]): void {
    if (!this.status.editable) {
      throw new Error('the document is not editable now');
    }
    const entries: ClientOperation[] = [];
    // From the end, so that the offsets of the remaining changes stay valid.
    for (const { from, to, insert } of changes.toReversed()) {
      const operations = [
        ...(from < to ? [this.replica.deleteLocal(from, to)] : []),
        ...(insert !== '' ? [this.replica.insertLocal(from, insert)] : []),
      ];
      for (const operation of operations) {
        for (const part of split(operation, MAX_INSERT_UNITS, MAX_DELETE_RANGES)) {
          entries.push({ replica: this.replica.id, seq: this.nextSeq++, operation: part });
        }
      }
    }
    this.outbox.push(...entries);
    this.store(this.options.outbox.add(entries));
    this.sendWaiting();
    this.notify();
  }

  /** Call when the network or the page becomes active again, to avoid waiting for a timer. */
  wake(): void {
    if (this.retryTimer !== undefined) {
      this.connect();
    } else if (this.connection === 'live') {
      this.ping();
    }
  }

  private connect(): void {
    clearTimeout(this.retryTimer);
    this.retryTimer = undefined;
    const socket = this.options.connect();
    this.socket = socket;
    this.expectMessage();
    socket.onopen = () => {
      socket.send(encodeHello(this.options.token, this.cursor, this.epoch));
      this.pingTimer = setInterval(() => this.onPingTimer(), PING_INTERVAL_MS);
    };
    socket.onmessage = ({ data }) => this.onMessage(data);
    socket.onclose = ({ code }) => this.onClose(code);
  }

  /** Stops listening first, because a dead connection can take minutes to report that it closed. */
  private disconnect(): void {
    clearInterval(this.pingTimer);
    clearTimeout(this.silenceTimer);
    this.silenceTimer = undefined;
    this.sent = 0;
    if (this.socket) {
      this.socket.onopen = this.socket.onmessage = this.socket.onclose = null;
      this.socket.close();
      this.socket = null;
    }
  }

  private onMessage(data: string): void {
    clearTimeout(this.silenceTimer);
    this.silenceTimer = undefined;
    try {
      const message = decodeServerMessage(data);
      if (message.type === 'ops') {
        this.onOperations(message.from, message.operations);
      } else if (message.type === 'ready') {
        this.onReady(message.seq, message.epoch);
      } else if (message.type === 'progress') {
        this.onProgress(message.replica, message.clientSeq);
      }
    } catch (error) {
      // The document may be half updated, so continuing could show or send something wrong.
      console.error('Synchronisation stopped', error);
      this.fail('bug');
    }
  }

  private onOperations(from: number, entries: ClientOperation[]): void {
    if (from !== this.cursor + 1) {
      throw new Error(`received operation ${from} after ${this.cursor}`);
    }
    const changes = this.apply(entries);
    if (!changes) {
      throw new Error('an operation refers to a character that was never sent');
    }
    this.cursor += entries.length;
    // Our own operations come back in order, so the last one confirms all before it.
    this.confirm(new Map(entries.map(({ replica, seq }) => [replica, seq])));
    if (this.loaded && changes.length > 0) {
      this.options.listener.onRemoteChanges(changes);
    }
    this.sendWaiting();
    this.notify();
  }

  /** Returns null if an operation refers to an unknown character. */
  private apply(entries: readonly ClientOperation[]): TextChange[] | null {
    const { results, changes } = this.replica.receive(entries.map((entry) => entry.operation));
    const complete = results.every((result) => result === 'applied' || result === 'duplicate');
    return complete ? changes : null;
  }

  private onReady(seq: number, epoch: number): void {
    if (seq !== this.cursor) {
      throw new Error(`ready at ${seq}, but received operations up to ${this.cursor}`);
    }
    this.epoch = epoch;
    this.connection = 'live';
    this.liveSince = Date.now();
    if (!this.loaded) {
      // Left over from earlier page loads. The log now contains everything they depend on.
      const complete = this.apply(this.outbox);
      this.loaded = true;
      this.options.listener.onLoad(this.replica.text());
      if (!complete) {
        this.fail('refused');
        return;
      }
    }
    this.sendWaiting();
    this.notify();
  }

  private onProgress(replica: ReplicaId, clientSeq: number): void {
    this.confirm(new Map([[replica, clientSeq]]));
    // Later operations are still on their way, unless the server lost some that we already removed.
    const next = this.outbox.find((entry) => entry.replica === replica);
    if (next && next.seq > clientSeq + 1) {
      this.fail('refused');
      return;
    }
    this.sendWaiting();
    this.notify();
  }

  /** @param confirmed the last stored operation number of each replica */
  private confirm(confirmed: ReadonlyMap<ReplicaId, number>): void {
    const removed = new Map<ReplicaId, number>();
    let sent = this.sent;
    const remaining = this.outbox.filter(({ replica, seq }, i) => {
      if (seq > (confirmed.get(replica) ?? 0)) {
        return true;
      }
      removed.set(replica, seq);
      if (i < this.sent) {
        sent--;
      }
      return false;
    });
    if (removed.size > 0) {
      this.outbox = remaining;
      this.sent = sent;
      this.lastConfirmation = Date.now();
      removed.forEach((seq, replica) => this.store(this.options.outbox.remove(replica, seq)));
    }
  }

  private sendWaiting(): void {
    if (this.connection !== 'live' || !this.socket) {
      return;
    }
    if (this.sent === 0) {
      this.lastConfirmation = Date.now();
    }
    while (this.sent < Math.min(this.outbox.length, MAX_IN_FLIGHT)) {
      const { message, count } = encodeOperations(this.outbox.slice(this.sent, MAX_IN_FLIGHT));
      this.socket.send(message);
      this.sent += count;
    }
  }

  private onPingTimer(): void {
    if (this.sent > 0 && Date.now() - this.lastConfirmation > STALL_LIMIT_MS) {
      this.onClose(1006);
      return;
    }
    this.ping();
  }

  private ping(): void {
    this.socket?.send(encodePing());
    this.expectMessage();
  }

  /** Any message counts, since a pong can be queued behind a long catch-up. */
  private expectMessage(): void {
    this.silenceTimer ??= setTimeout(() => this.onClose(1006), SILENCE_LIMIT_MS);
  }

  private onClose(code: number): void {
    this.disconnect();
    switch (code) {
      case 4401:
        return this.fail('link-invalid');
      case 4422:
        return this.fail('refused');
      case 4400:
      case 1009: // Message too big
        return this.fail('bug');
      case 4409:
        this.forgetServerState();
        break;
    }
    if (this.connection === 'live' && Date.now() - this.liveSince > STABLE_AFTER_MS) {
      this.failures = 0;
    }
    // Random, so that clients of a restarted server do not all return at the same moment.
    const delay = Math.min(FIRST_RETRY_MS * 2 ** this.failures++, MAX_RETRY_MS);
    this.retryTimer = setTimeout(() => this.connect(), delay * (0.5 + Math.random() / 2));
    this.connection = 'offline';
    this.notify();
  }

  /** The new replica ID matters: the server may have forgotten numbers the old one already used. */
  private forgetServerState(): void {
    this.replica = new Replica(crypto.randomUUID());
    this.nextSeq = 1;
    this.cursor = 0;
    this.epoch = 0;
    this.loaded = false;
  }

  private fail(problem: Problem): void {
    this.problem = problem;
    this.stop();
    this.notify();
  }

  private store(written: Promise<void>): void {
    written.catch(() => {
      this.storedHere = false;
      this.notify();
    });
  }

  private notify(): void {
    this.options.listener.onStatus(this.status);
  }
}

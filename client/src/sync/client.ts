import { isInsidePair, split, type ReplicaId } from '../crdt/operation.ts';
import { DEFAULT_MAX_PENDING, Replica, type TextChange } from '../crdt/replica.ts';
import { decodeSnapshot, encodeSnapshot } from '../crdt/snapshot.ts';
import type { CopyStore, LocalCopy, OutboxStore } from './outbox.ts';
import { PresenceBoard, type RemoteSelection } from './presence.ts';
import {
  decodeServerMessage,
  encodeHello,
  encodeOperations,
  encodePing,
  encodePresence,
  MAX_DELETE_RANGES,
  MAX_INSERT_UNITS,
  type ClientOperation,
  type Presence,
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
  /** Someone else's selection appeared, moved or went away. */
  onPresence?(): void;
  /** The whole document. Comes before the first edit, and again if the server lost history. */
  onLoad(text: string): void;
  /**
   * Offsets refer to the text before the call. Without this method, as in the load test, they
   * are not computed at all.
   */
  onRemoteChanges?(changes: readonly TextChange[]): void;
  /** Operations from the server's log, ours included, right after they were applied. */
  onApplied?(entries: readonly ClientOperation[]): void;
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
  readonly copy: CopyStore;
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
/** How often the local copy may be rewritten. Each time encodes the whole document. */
const COPY_INTERVAL_MS = 2_000;
/** Presence is sent at most this often, and repeated this often while nothing changes. */
const PRESENCE_INTERVAL_MS = 200;
const PRESENCE_HEARTBEAT_MS = 10_000;

/**
 * Keeps one document in step with the server, following docs/PROTOCOL.md.
 *
 * Local edits are applied at once and stay in the outbox until the server sends them back. After
 * any interruption the client reconnects and resends the outbox, which is always safe.
 */
/** At most one change that turns `before` into `after`, never splitting a character. */
export function difference(before: string, after: string): TextChange[] {
  const shorter = Math.min(before.length, after.length);
  let start = 0;
  while (start < shorter && before[start] === after[start]) {
    start++;
  }
  if (isInsidePair(before, start) || isInsidePair(after, start)) {
    start--;
  }
  let end = 0;
  while (end < shorter - start && before.at(-1 - end) === after.at(-1 - end)) {
    end++;
  }
  if (isInsidePair(before, before.length - end) || isInsidePair(after, after.length - end)) {
    end--;
  }
  const to = before.length - end;
  const insert = after.slice(start, after.length - end);
  return start === to && insert === '' ? [] : [{ from: start, to, insert }];
}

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
  private copiedAt = 0;
  private copyTimer: ReturnType<typeof setTimeout> | undefined;

  private readonly board = new PresenceBoard();
  private ownPresence: Presence | null = null;
  private presenceSentAt = 0;
  private presenceTimer: ReturnType<typeof setTimeout> | undefined;
  private heartbeatTimer: ReturnType<typeof setInterval> | undefined;

  private failures = 0;
  private liveSince = 0;
  private retryTimer: ReturnType<typeof setTimeout> | undefined;
  private pingTimer: ReturnType<typeof setInterval> | undefined;
  private silenceTimer: ReturnType<typeof setTimeout> | undefined;

  constructor(options: SyncOptions) {
    this.options = options;
  }

  async start(): Promise<void> {
    const [outbox, copy] = await Promise.all([
      this.options.outbox.load().catch(() => {
        this.storedHere = false;
        return [];
      }),
      this.options.copy.load().catch(() => null),
    ]);
    this.outbox = outbox;
    if (copy && this.connection !== 'stopped') {
      this.openCopy(copy);
    }
    if (this.connection !== 'stopped') {
      this.connect();
    }
  }

  /**
   * Shows the document at once, even if the server cannot be reached. The copy can be older than
   * some outbox entries, so those may have to wait for the characters that the catch-up brings.
   */
  private openCopy({ state, cursor, epoch }: LocalCopy): void {
    try {
      this.replica = this.restore(state);
    } catch (error) {
      console.warn('Ignoring an unreadable local copy', error);
      return;
    }
    this.cursor = this.copiedAt = cursor;
    this.epoch = epoch;
    this.apply(this.outbox, true);
    this.loaded = true;
    this.options.listener.onLoad(this.replica.text());
  }

  /** Our own outbox entries may all have to wait, so they must never fill the buffer. */
  private restore(state: Uint8Array): Replica {
    return decodeSnapshot(state, this.replica.id, DEFAULT_MAX_PENDING + this.outbox.length);
  }

  stop(): void {
    this.connection = 'stopped';
    this.disconnect();
    clearTimeout(this.retryTimer);
    clearTimeout(this.copyTimer);
    clearTimeout(this.presenceTimer);
    clearInterval(this.heartbeatTimer);
  }

  /**
   * Tells others where this user's selection is. Offsets refer to the current text. Not needed
   * after typing with an empty selection, since others move the cursor along with the edit.
   */
  setPresence(name: string, anchor: number, head: number): void {
    if (!this.loaded) {
      return;
    }
    this.ownPresence = {
      name,
      replica: this.replica.id,
      anchor: this.replica.positionAt(anchor),
      head: this.replica.positionAt(head),
    };
    this.sendPresenceSoon();
  }

  /** Everyone else's selection that can be shown now. */
  remoteSelections(): RemoteSelection[] {
    return this.board.resolve(this.replica);
  }

  private sendPresenceSoon(): void {
    if (this.presenceTimer !== undefined) {
      return;
    }
    const wait = Math.max(0, this.presenceSentAt + PRESENCE_INTERVAL_MS - Date.now());
    this.presenceTimer = setTimeout(() => {
      this.presenceTimer = undefined;
      this.sendPresence();
    }, wait);
  }

  private sendPresence(): void {
    if (this.connection === 'live' && this.socket && this.ownPresence) {
      this.socket.send(encodePresence(this.ownPresence));
      this.presenceSentAt = Date.now();
    }
  }

  private onHeartbeat(): void {
    this.sendPresence();
    if (this.board.expire(Date.now())) {
      this.options.listener.onPresence?.();
    }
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

  get replicaId(): ReplicaId {
    return this.replica.id;
  }

  /**
   * Records a local edit and returns the operations it became. Offsets refer to the text before
   * it, and changes must not overlap.
   */
  edit(changes: readonly TextChange[]): readonly ClientOperation[] {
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
    return entries;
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
      } else if (message.type === 'snapshot') {
        this.onSnapshot(message.seq, message.state);
      } else if (message.type === 'presence') {
        if (message.gone) {
          this.board.remove(message.session);
        } else {
          this.board.update(message.session, message, Date.now());
        }
        this.options.listener.onPresence?.();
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
    const changes = this.apply(entries, false);
    this.cursor += entries.length;
    // Our own operations come back in order, so the last one confirms all before it.
    this.confirm(new Map(entries.map(({ replica, seq }) => [replica, seq])));
    if (this.loaded && changes.length > 0) {
      this.options.listener.onRemoteChanges?.(changes);
    }
    this.options.listener.onApplied?.(entries);
    if (this.board.followEdits(entries)) {
      this.options.listener.onPresence?.();
    }
    this.sendWaiting();
    this.notify();
  }

  /**
   * @param mayWait whether an operation may wait for a character still to come. Never true for
   *     the server's log, which always delivers what an operation refers to before it.
   */
  private apply(entries: readonly ClientOperation[], mayWait: boolean): TextChange[] {
    const describe = this.loaded && this.options.listener.onRemoteChanges !== undefined;
    const { results, changes } = this.replica.receive(
      entries.map((entry) => entry.operation),
      describe,
    );
    if (results.includes('buffer-full') || (!mayWait && results.includes('buffered'))) {
      throw new Error('an operation refers to a character that was never sent');
    }
    return changes;
  }

  /**
   * The server no longer has the operations after our cursor, only their combined effect. Our own
   * unconfirmed operations are applied again on top of it, under the same replica ID.
   */
  private onSnapshot(seq: number, state: Uint8Array): void {
    if (seq <= this.cursor) {
      throw new Error(`snapshot at ${seq}, but received operations up to ${this.cursor}`);
    }
    const before = this.replica.text();
    this.replica = this.restore(state);
    this.cursor = seq;
    this.apply(this.outbox, true);
    if (this.loaded) {
      this.options.listener.onRemoteChanges?.(difference(before, this.replica.text()));
    }
    this.notify();
  }

  private onReady(seq: number, epoch: number): void {
    if (seq !== this.cursor) {
      throw new Error(`ready at ${seq}, but received operations up to ${this.cursor}`);
    }
    this.epoch = epoch;
    this.connection = 'live';
    this.liveSince = Date.now();
    if (!this.loaded) {
      // Left over from earlier page loads.
      this.apply(this.outbox, true);
      this.loaded = true;
      this.options.listener.onLoad(this.replica.text());
    }
    // Everything our operations refer to has been delivered by now, or has been lost by the server.
    if (this.replica.pendingCount > 0) {
      this.fail('refused');
      return;
    }
    this.sendWaiting();
    this.notify();
    this.heartbeatTimer ??= setInterval(() => this.onHeartbeat(), PRESENCE_HEARTBEAT_MS);
    this.sendPresence();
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
    this.board.clear();
    this.ownPresence = null;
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
    this.scheduleCopy();
    this.options.listener.onStatus(this.status);
  }

  /**
   * Only while nothing is pending is the replica exactly the server's state at the cursor. A copy
   * with unconfirmed text in it could show text after a reload that nobody else will ever see.
   */
  private scheduleCopy(): void {
    if (this.copyTimer !== undefined || !this.loaded || this.cursor === this.copiedAt) {
      return;
    }
    this.copyTimer = setTimeout(() => {
      this.copyTimer = undefined;
      const pending = this.outbox.length > 0 || this.replica.pendingCount > 0;
      if (this.connection === 'stopped' || pending || !this.loaded) {
        return;
      }
      const copy = { state: encodeSnapshot(this.replica), cursor: this.cursor, epoch: this.epoch };
      this.copiedAt = copy.cursor;
      this.options.copy.save(copy).catch((error) => console.warn('No local copy saved', error));
    }, COPY_INTERVAL_MS);
  }
}

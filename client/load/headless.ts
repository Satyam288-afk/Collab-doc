import type { ReplicaId } from '../src/crdt/operation.ts';
import type { Socket } from '../src/sync/client.ts';
import type { CopyStore, LocalCopy, OutboxStore } from '../src/sync/outbox.ts';
import type { ClientOperation } from '../src/sync/wire.ts';

/** Virtual editors keep their outbox in memory; there is no page to close. */
export class MemoryOutbox implements OutboxStore {
  private entries: ClientOperation[] = [];

  async load(): Promise<ClientOperation[]> {
    return [...this.entries];
  }

  async add(operations: readonly ClientOperation[]): Promise<void> {
    this.entries.push(...operations);
  }

  async remove(replica: ReplicaId, seq: number): Promise<void> {
    this.entries = this.entries.filter((e) => e.replica !== replica || e.seq > seq);
  }

  async clear(): Promise<void> {
    this.entries = [];
  }
}

export class NoCopy implements CopyStore {
  async load(): Promise<LocalCopy | null> {
    return null;
  }

  async save(): Promise<void> {}
}

/**
 * Holds every message for `delayMs` in each direction, to imitate a network farther away than
 * loopback. It adds latency only: no loss, reordering or bandwidth limit.
 */
export function connect(url: string, delayMs: number): Socket {
  const socket = new WebSocket(url);
  if (delayMs === 0) {
    return socket as unknown as Socket;
  }
  const delayed: Socket = {
    onopen: null,
    onmessage: null,
    onclose: null,
    send: (data) => {
      setTimeout(() => socket.readyState === WebSocket.OPEN && socket.send(data), delayMs);
    },
    close: () => socket.close(),
  };
  socket.onopen = () => setTimeout(() => delayed.onopen?.(), delayMs);
  socket.onmessage = ({ data }) => setTimeout(() => delayed.onmessage?.({ data }), delayMs);
  socket.onclose = ({ code }) => delayed.onclose?.({ code });
  return delayed;
}

/** Milliseconds since 1970 with sub-millisecond precision, the same in every thread. */
export function now(): number {
  return performance.timeOrigin + performance.now();
}

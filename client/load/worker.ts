import { createHash } from 'node:crypto';
import { monitorEventLoopDelay, performance } from 'node:perf_hooks';
import { parentPort, workerData } from 'node:worker_threads';
import { SyncClient } from '../src/sync/client.ts';
import { Histogram } from './histogram.ts';
import { connect, MemoryOutbox, NoCopy, now } from './headless.ts';
import { Writer } from './writer.ts';

/** Sent by run.ts when the worker starts. */
export interface WorkerSetup {
  readonly clients: readonly { readonly index: number; readonly token: string; readonly observer: boolean }[];
  readonly server: string;
  readonly delayMs: number;
  /** Intended send time of each operation in microseconds, by author index and operation number. */
  readonly intended: SharedArrayBuffer;
  readonly maxSeq: number;
}

export interface WorkerStart {
  readonly replicaIndex: Record<string, number>;
  readonly startAt: number;
  readonly rate: number;
  readonly warmupMs: number;
  readonly durationMs: number;
}

/** An observer: the real client, on which latency is measured. */
interface Observer {
  readonly kind: 'observer';
  readonly index: number;
  readonly client: SyncClient;
  position: number;
  nextAt: number;
}

interface Typist {
  readonly kind: 'writer';
  readonly index: number;
  readonly writer: Writer;
  nextAt: number;
}

type Editor = Observer | Typist;

const setup = workerData as WorkerSetup;
const intended = new BigInt64Array(setup.intended);
const delay = monitorEventLoopDelay({ resolution: 2 });
const received = new Histogram();
const acknowledged = new Histogram();
let replicaIndex = new Map<string, number>();
let window = { from: Infinity, to: Infinity };
let messages = 0;
let sent = 0;

function intendedAt(author: number, seq: number): number {
  return Number(Atomics.load(intended, author * setup.maxSeq + seq)) / 1_000;
}

function inWindow(at: number): boolean {
  return at > 0 && at >= window.from && at < window.to;
}

const editors: Editor[] = setup.clients.map(({ index, token, observer }) => {
  if (!observer) {
    const writer = new Writer(setup.server, token, setup.delayMs, (seq) => {
      const at = intendedAt(index, seq);
      if (inWindow(at)) {
        acknowledged.record(now() - at);
      }
    });
    return { kind: 'writer', index, writer, nextAt: 0 };
  }
  const client: SyncClient = new SyncClient({
    token,
    outbox: new MemoryOutbox(),
    copy: new NoCopy(),
    connect: () => connect(`${setup.server.replace(/^http/, 'ws')}/ws`, setup.delayMs),
    listener: {
      onStatus() {},
      onLoad() {},
      onApplied(entries) {
        const arrived = now();
        messages++;
        for (const { replica, seq } of entries) {
          const author = replicaIndex.get(replica);
          const at = author === undefined ? 0 : intendedAt(author, seq);
          if (inWindow(at)) {
            (author === index ? acknowledged : received).record(arrived - at);
          }
        }
      },
    },
  });
  return { kind: 'observer', index, client, position: 0, nextAt: 0 };
});

const observers = editors.filter((editor): editor is Observer => editor.kind === 'observer');

/** One keystroke: mostly a letter, sometimes a backspace. */
function type(editor: Editor, at: number): void {
  if (editor.kind === 'writer') {
    Atomics.store(intended, editor.index * setup.maxSeq + editor.writer.type(), BigInt(Math.round(at * 1_000)));
    sent++;
    return;
  }
  const { client } = editor;
  editor.position = Math.min(editor.position, client.length);
  const backspace = editor.position > 0 && Math.random() < 0.1;
  const change = backspace
    ? { from: editor.position - 1, to: editor.position, insert: '' }
    : { from: editor.position, to: editor.position, insert: String.fromCharCode(97 + Math.floor(Math.random() * 26)) };
  editor.position += backspace ? -1 : 1;
  for (const { seq } of client.edit([change])) {
    Atomics.store(intended, editor.index * setup.maxSeq + seq, BigInt(Math.round(at * 1_000)));
  }
  sent++;
}

/**
 * Keeps to a fixed schedule however late it runs. A late keystroke still counts from when it was
 * due, so a stall shows up as latency instead of hiding (coordinated omission).
 */
function run({ startAt, rate, warmupMs, durationMs }: WorkerStart): Promise<void> {
  const interval = 1_000 / rate;
  const end = startAt + warmupMs + durationMs;
  editors.forEach((editor) => {
    editor.nextAt = startAt + Math.random() * interval;
  });
  observers.forEach((observer) => {
    observer.position = Math.floor(Math.random() * (observer.client.length + 1));
  });
  return new Promise((resolve) => {
    const tick = () => {
      const current = now();
      for (const editor of editors) {
        while (editor.nextAt <= current && editor.nextAt < end) {
          type(editor, editor.nextAt);
          editor.nextAt += interval;
        }
      }
      const next = Math.min(...editors.map((editor) => editor.nextAt));
      if (next >= end) {
        resolve();
      } else {
        setTimeout(tick, Math.max(0, next - now()));
      }
    };
    setTimeout(tick, Math.max(0, startAt - now()));
  });
}

async function waitUntil(condition: () => boolean, timeoutMs: number): Promise<boolean> {
  const deadline = Date.now() + timeoutMs;
  while (!condition()) {
    if (Date.now() > deadline) {
      return false;
    }
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  return true;
}

const synced = () =>
  editors.every((editor) =>
    editor.kind === 'observer'
      ? editor.client.status.connection === 'live' && editor.client.status.pending === 0
      : editor.writer.status.live && editor.writer.status.pending === 0,
  );

const hashOf = (text: string) => createHash('sha256').update(text).digest('hex');

parentPort!.on('message', async (message: ({ type: 'start' } & WorkerStart) | { type: 'check'; hash: string }) => {
  if (message.type === 'check') {
    // Everything is stored by now; each editor only has to receive the last operations.
    const matches = () => observers.filter(({ client }) => hashOf(client.text()) === message.hash).length;
    await waitUntil(() => matches() === observers.length, 60_000);
    parentPort!.postMessage({ type: 'checked', matching: matches(), observers: observers.length });
    editors.forEach((editor) => (editor.kind === 'observer' ? editor.client : editor.writer).stop());
    return;
  }
  replicaIndex = new Map(Object.entries(message.replicaIndex));
  window = { from: message.startAt + message.warmupMs, to: message.startAt + message.warmupMs + message.durationMs };
  delay.enable();
  const busyBefore = performance.eventLoopUtilization();
  await run(message);
  // The share of time this thread was busy. Near 1, it cannot keep up and messages wait unread,
  // which the event loop delay alone does not show.
  const busy = performance.eventLoopUtilization(busyBefore).utilization;
  delay.disable();
  const settled = await waitUntil(synced, 120_000);
  parentPort!.postMessage({
    type: 'done',
    settled,
    sent,
    messages,
    received: { counts: received.counts, max: received.max },
    acknowledged: { counts: acknowledged.counts, max: acknowledged.max },
    loopDelay: { p99: delay.percentile(99) / 1e6, max: delay.max / 1e6 },
    busy,
    problems: [
      ...observers.flatMap(({ client }) => client.status.problem ?? []),
      ...editors.flatMap((editor) => (editor.kind === 'writer' && editor.writer.status.closed ? ['writer disconnected'] : [])),
    ],
  });
});

await Promise.all(observers.map(({ client }) => client.start()));
await waitUntil(
  () =>
    editors.every((editor) =>
      editor.kind === 'observer' ? editor.client.status.connection === 'live' : editor.writer.status.live,
    ),
  60_000,
);
parentPort!.postMessage({
  type: 'ready',
  replicas: editors.map((editor) => [
    editor.kind === 'observer' ? editor.client.replicaId : editor.writer.replica,
    editor.index,
  ]),
});

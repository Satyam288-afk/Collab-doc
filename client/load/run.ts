/**
 * Measures how long an edit takes to reach other editors: from the moment a keystroke was due on
 * one virtual editor to the moment another one has applied it. See section 8.4 of
 * docs/ARCHITECTURE.md for the method.
 *
 *   node load/run.ts --editors 50,100,200 --rate 5 --warmup 10 --duration 30 --delay 0
 */
import { createHash } from 'node:crypto';
import { availableParallelism } from 'node:os';
import { parseArgs } from 'node:util';
import { Worker } from 'node:worker_threads';
import { SyncClient } from '../src/sync/client.ts';
import { Histogram } from './histogram.ts';
import { connect, MemoryOutbox, NoCopy, now } from './headless.ts';
import type { WorkerSetup } from './worker.ts';

const { values: options } = parseArgs({
  options: {
    editors: { type: 'string', default: '50,100,200' },
    rate: { type: 'string', default: '5' },
    warmup: { type: 'string', default: '10' },
    duration: { type: 'string', default: '30' },
    delay: { type: 'string', default: '0' },
    workers: { type: 'string', default: String(Math.max(1, Math.floor(availableParallelism() / 2))) },
    observers: { type: 'string', default: '20' },
    server: { type: 'string', default: 'http://localhost:8080' },
  },
});

const rate = Number(options.rate);
const warmupMs = Number(options.warmup) * 1_000;
const durationMs = Number(options.duration) * 1_000;
const delayMs = Number(options.delay);

async function post(path: string, body: object, token?: string): Promise<{ token: string }> {
  const response = await fetch(`${options.server}${path}`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: JSON.stringify(body),
  });
  if (!response.ok) {
    throw new Error(`${path} answered ${response.status}`);
  }
  return response.json();
}

interface Done {
  settled: boolean;
  sent: number;
  messages: number;
  received: { counts: number[]; max: number };
  acknowledged: { counts: number[]; max: number };
  loopDelay: { p99: number; max: number };
  busy: number;
  problems: string[];
}

/** A fresh reader, which must end up with exactly what every editor shows. */
async function readFinalText(token: string): Promise<string> {
  const client = new SyncClient({
    token,
    outbox: new MemoryOutbox(),
    copy: new NoCopy(),
    connect: () => connect(`${options.server!.replace(/^http/, 'ws')}/ws`, 0),
    listener: { onStatus() {}, onLoad() {} },
  });
  await client.start();
  while (client.status.connection !== 'live') {
    await new Promise((resolve) => setTimeout(resolve, 50));
  }
  const text = client.text();
  client.stop();
  return text;
}

async function measure(editors: number): Promise<object> {
  const owner = (await post('/api/documents', { title: `Load test, ${editors} editors` })).token;
  const tokens: string[] = [];
  for (let i = 0; i < editors; i++) {
    tokens.push((await post(`/api/documents/${owner.split('.')[0]}/tokens`, {}, owner)).token);
  }
  const maxSeq = Math.ceil((rate * (warmupMs + durationMs)) / 1_000) + 100;
  const intended = new SharedArrayBuffer(editors * maxSeq * 8);
  const workerCount = Math.min(Number(options.workers), editors);
  const workers = Array.from({ length: workerCount }, (_, w) => {
    const setup: WorkerSetup = {
      // Observers are spread evenly, so that no worker carries more than its share of them.
      clients: tokens.flatMap((token, index) =>
        index % workerCount === w ? [{ index, token, observer: index < Number(options.observers) }] : [],
      ),
      server: options.server!,
      delayMs,
      intended,
      maxSeq,
    };
    return new Worker(new URL('./worker.ts', import.meta.url), { workerData: setup });
  });
  const next = (worker: Worker) =>
    new Promise<{ type: string } & Record<string, unknown>>((resolve, reject) => {
      worker.once('message', resolve);
      worker.once('error', reject);
    });

  const ready = await Promise.all(workers.map(next));
  const replicaIndex = Object.fromEntries(ready.flatMap((message) => message.replicas as [string, number][]));
  const startAt = now() + 1_000;
  const finished = workers.map(next);
  workers.forEach((worker) =>
    worker.postMessage({ type: 'start', replicaIndex, startAt, rate, warmupMs, durationMs }),
  );
  const done = (await Promise.all(finished)) as unknown as Done[];

  // Every editor's own edits are stored now, so a fresh reader sees the final document.
  const hash = createHash('sha256').update(await readFinalText(owner)).digest('hex');
  const checked = workers.map(next);
  workers.forEach((worker) => worker.postMessage({ type: 'check', hash }));
  const matching = (await Promise.all(checked)).reduce((sum, result) => sum + (result.matching as number), 0);
  await Promise.all(workers.map((worker) => worker.terminate()));

  const received = new Histogram();
  const acknowledged = new Histogram();
  for (const result of done) {
    received.add(new Histogram(result.received.counts, result.received.max));
    acknowledged.add(new Histogram(result.acknowledged.counts, result.acknowledged.max));
  }
  const summary = (histogram: Histogram) => ({
    count: histogram.total,
    p50: round(histogram.percentile(0.5)),
    p95: round(histogram.percentile(0.95)),
    p99: round(histogram.percentile(0.99)),
    max: round(histogram.max),
  });
  return {
    editors,
    rate,
    delayMs,
    seconds: durationMs / 1_000,
    workers: workerCount,
    observers: Math.min(Number(options.observers), editors),
    editsSent: done.reduce((sum, result) => sum + result.sent, 0),
    messagesPerObserverPerSecond: round(
      done.reduce((sum, result) => sum + result.messages, 0) /
        Math.min(Number(options.observers), editors) /
        ((warmupMs + durationMs) / 1_000),
    ),
    toOthers: summary(received),
    ownEcho: summary(acknowledged),
    harnessBusiest: round(Math.max(...done.map((result) => result.busy)) * 100) / 100,
    harnessLoopDelayMs: {
      p99: round(Math.max(...done.map((result) => result.loopDelay.p99))),
      max: round(Math.max(...done.map((result) => result.loopDelay.max))),
    },
    converged: done.every((result) => result.settled) && matching === Math.min(Number(options.observers), editors),
    problems: done.flatMap((result) => result.problems),
  };
}

function round(value: number): number {
  return Math.round(value * 10) / 10;
}

for (const editors of options.editors!.split(',').map(Number)) {
  console.log(JSON.stringify(await measure(editors)));
}

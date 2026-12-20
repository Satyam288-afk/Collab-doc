import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { isInsidePair, type Insert } from '../src/crdt/operation.ts';
import type { TextChange } from '../src/crdt/replica.ts';
import {
  difference,
  SyncClient,
  type SyncListener,
  type SyncStatus,
} from '../src/sync/client.ts';
import { applyChanges, randomOffset } from './editing.ts';
import { FakeServer, MemoryCopy, MemoryOutbox } from './fakeServer.ts';
import { Random, randomSeed } from './random.ts';

/** Stands in for the editor: it knows the document only from what the client reports. */
class Tab implements SyncListener {
  readonly client: SyncClient;
  readonly statuses: SyncStatus[] = [];
  text = '';
  loads = 0;

  constructor(
    server: FakeServer,
    readonly outbox = new MemoryOutbox(),
    readonly copy = new MemoryCopy(),
  ) {
    this.client = new SyncClient({
      token: 'token',
      outbox,
      copy,
      listener: this,
      connect: server.connect,
    });
  }

  onLoad(text: string): void {
    this.text = text;
    this.loads++;
  }

  onRemoteChanges(changes: readonly TextChange[]): void {
    if (!this.client.status.editable) {
      throw new Error('received changes to a document that is not loaded');
    }
    this.text = applyChanges(this.text, changes);
  }

  onPresence(): void {}

  onStatus(status: SyncStatus): void {
    this.statuses.push(status);
  }

  edit(...changes: TextChange[]): void {
    this.text = applyChanges(this.text, changes);
    this.client.edit(changes);
  }

  type(text: string): void {
    this.edit({ from: this.text.length, to: this.text.length, insert: text });
  }
}

let server: FakeServer;

beforeEach(() => {
  vi.useFakeTimers();
  server = new FakeServer();
});

afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
});

async function openTab(outbox?: MemoryOutbox, copy?: MemoryCopy): Promise<Tab> {
  const tab = new Tab(server, outbox, copy);
  await tab.client.start();
  server.settle();
  return tab;
}

async function reconnect(): Promise<void> {
  await vi.advanceTimersByTimeAsync(500);
  server.settle();
}

describe('editing', () => {
  it('reaches other tabs, and is pending until the server returns it', async () => {
    const [a, b] = [await openTab(), await openTab()];
    expect(a.client.status).toEqual({
      connection: 'live',
      editable: true,
      pending: 0,
      storedHere: true,
      problem: null,
    });
    a.type('héllo 👋');
    a.edit({ from: 0, to: 1, insert: 'J' }, { from: 2, to: 4, insert: '' }, { from: 5, to: 5, insert: '!' });
    expect(a.text).toBe('Jéo! 👋');
    expect(a.client.status.pending).toBeGreaterThan(0);
    await Promise.resolve();
    expect(a.outbox.entries).toHaveLength(a.client.status.pending);
    server.settle();
    expect(b.text).toBe(a.text);
    expect(b.client.text()).toBe(a.text);
    expect(a.client.status.pending).toBe(0);
    expect(a.outbox.entries).toEqual([]);
  });

  it('is refused before the document has loaded and after stopping', async () => {
    const tab = new Tab(server);
    await tab.client.start();
    expect(tab.client.status).toMatchObject({ connection: 'connecting', editable: false });
    expect(() => tab.type('x')).toThrow('not editable');
    server.settle();
    tab.client.stop();
    expect(() => tab.type('x')).toThrow('not editable');
  });

  // Deliberately large, and CI machines can be several times slower than a laptop.
  it('splits a huge paste and a fragmented deletion into messages the server accepts', async () => {
    const [a, b] = [await openTab(), await openTab()];
    a.type('\u0001👋"'.repeat(50_000));
    server.settle();
    expect(b.text).toBe(a.text);

    a.edit({ from: 5_000, to: a.text.length, insert: '' });
    server.settle();
    b.edit(...Array.from({ length: 5_000 }, (_, i) => ({ from: i, to: i, insert: 'x' })).filter(
      ({ from }) => !isInsidePair(b.text, from),
    ));
    server.settle();
    a.edit({ from: 0, to: a.text.length, insert: '' });
    server.settle();
    expect([a.text, b.text, server.replica.text()]).toEqual(['', '', '']);
  }, 30_000);

  it('limits how much is in flight', async () => {
    const tab = await openTab();
    server.current.drop();
    for (let i = 0; i < 5_000; i++) {
      tab.type('x');
    }
    await vi.advanceTimersByTimeAsync(500);
    const socket = server.current;
    while (socket.toServer.length === 0 || !socket.ready) {
      server.step(socket, 'server');
      server.step(socket, 'client');
    }
    const inFlight = () =>
      socket.toServer.map((m) => JSON.parse(m).ops.length).reduce((sum, n) => sum + n, 0);
    expect(inFlight()).toBe(2_000);
    server.settle();
    expect(server.replica.text()).toBe('x'.repeat(5_000));
    expect(tab.client.status.pending).toBe(0);
  });
});

describe('after a lost connection', () => {
  it('resends what may have been lost, and merges what others wrote', async () => {
    const [a, b] = [await openTab(), await openTab()];
    const socketOfA = server.sockets[0]!;
    a.type('one ');
    server.settle();
    a.type('two ');
    server.step(socketOfA, 'server'); // Stored, but the confirmation never arrives.
    socketOfA.drop();
    expect(a.client.status).toMatchObject({ connection: 'offline', editable: true, pending: 1 });
    a.type('three ');
    b.type('b');
    await reconnect();
    // Both typed after "one " at once, so their random replica IDs decide who comes first.
    expect(['one two three b', 'one btwo three ']).toContain(a.text);
    expect(b.text).toBe(a.text);
    expect(a.client.status).toMatchObject({ connection: 'live', pending: 0 });
    expect(a.loads).toBe(1);
  });

  it('waits longer after each failure, at random, up to 30 seconds', async () => {
    vi.spyOn(Math, 'random').mockReturnValue(1 - Number.EPSILON);
    await openTab();
    const delays = [];
    for (let i = 0; i < 9; i++) {
      server.current.drop();
      const count = server.sockets.length;
      let waited = 0;
      while (server.sockets.length === count) {
        await vi.advanceTimersByTimeAsync(250);
        waited += 250;
      }
      delays.push(waited);
    }
    expect(delays).toEqual([500, 1_000, 2_000, 4_000, 8_000, 16_000, 30_000, 30_000, 30_000]);

    server.settle();
    await vi.advanceTimersByTimeAsync(6_000);
    server.current.drop();
    const count = server.sockets.length;
    await vi.advanceTimersByTimeAsync(500);
    expect(server.sockets).toHaveLength(count + 1);
  });

  it('also waits longer if the server accepts connections but soon ends them', async () => {
    vi.spyOn(Math, 'random').mockReturnValue(1 - Number.EPSILON);
    await openTab();
    for (const delay of [500, 1_000, 2_000]) {
      const count = server.sockets.length;
      server.current.drop(1013);
      await vi.advanceTimersByTimeAsync(delay - 5);
      expect(server.sockets).toHaveLength(count);
      await vi.advanceTimersByTimeAsync(5);
      expect(server.sockets).toHaveLength(count + 1);
      server.settle();
    }
  });

  it('ignores whatever an abandoned connection still reports', async () => {
    const tab = await openTab();
    const abandoned = server.current;
    await vi.advanceTimersByTimeAsync(26_000);
    await reconnect();
    abandoned.onmessage?.({ data: '{"type":"ready","seq":9,"epoch":1}' });
    abandoned.onclose?.({ code: 4401 });
    expect(tab.client.status).toMatchObject({ connection: 'live', problem: null });
  });

  it('is not kept waiting by repeated checks', async () => {
    const tab = await openTab();
    for (let i = 0; i < 4; i++) {
      tab.client.wake();
      await vi.advanceTimersByTimeAsync(3_000);
    }
    expect(tab.client.status.connection).toBe('offline');
  });

  it('notices a connection that went silent', async () => {
    const tab = await openTab();
    await vi.advanceTimersByTimeAsync(15_000);
    server.settle();
    await vi.advanceTimersByTimeAsync(14_000);
    expect(tab.client.status.connection).toBe('live');
    const dead = server.current;
    await vi.advanceTimersByTimeAsync(11_000);
    expect(tab.client.status.connection).toBe('offline');
    expect(dead.open).toBe(false);
    await reconnect();
    expect(tab.client.status.connection).toBe('live');
  });

  it('reconnects if it answers pings but never confirms an edit', async () => {
    const tab = await openTab();
    const broken = server.current;
    tab.type('x');
    broken.toServer.length = 0;
    for (let i = 0; i < 3; i++) {
      await vi.advanceTimersByTimeAsync(15_000);
      server.settle();
    }
    expect(broken.open).toBe(false);
    await reconnect();
    expect(server.replica.text()).toBe('x');
  });

  it('reconnects at once when woken, and otherwise checks the connection', async () => {
    const tab = await openTab();
    server.current.drop();
    tab.client.wake();
    expect(server.sockets).toHaveLength(2);
    await vi.advanceTimersByTimeAsync(1_000);
    expect(server.sockets).toHaveLength(2);
    server.settle();
    tab.client.wake();
    expect(server.current.toServer).toEqual(['{"type":"ping"}']);
  });

  it('gives up on an attempt that never connects', async () => {
    const tab = new Tab(server);
    await tab.client.start();
    await vi.advanceTimersByTimeAsync(10_500);
    expect(server.sockets).toHaveLength(2);
    expect(tab.client.status.connection).toBe('offline');
  });
});

describe('after closing the page', () => {
  it('sends edits left by several earlier page loads, in order', async () => {
    const outbox = new MemoryOutbox();
    const first = await openTab(outbox);
    server.current.drop();
    first.type('first ');
    first.client.stop();

    // The second load sees the first one's text, builds on it, and is closed unsent as well.
    const second = new Tab(server, outbox);
    await second.client.start();
    const socket = server.current;
    server.step(socket, 'server');
    server.step(socket, 'server');
    server.step(socket, 'client');
    expect(second.text).toBe('first ');
    second.type('second ');
    socket.drop();
    second.client.stop();
    await Promise.resolve();
    expect(new Set(outbox.entries.map((entry) => entry.replica)).size).toBe(2);

    const third = await openTab(outbox);
    expect(third.text).toBe('first second ');
    expect(server.replica.text()).toBe('first second ');
    expect(outbox.entries).toEqual([]);
  });

  it('reports when edits cannot be kept on this device', async () => {
    const outbox = new MemoryOutbox();
    const tab = await openTab(outbox);
    outbox.failing = true;
    tab.type('x');
    await vi.advanceTimersByTimeAsync(0);
    expect(tab.client.status).toMatchObject({ storedHere: false, pending: 1 });
    server.settle();
    expect(server.replica.text()).toBe('x');

    const unreadable = await openTab(outbox);
    expect(unreadable.client.status).toMatchObject({ storedHere: false, connection: 'live' });
  });
});

describe('presence', () => {
  it('is sent at most every 200 ms, on connecting, and every 10 seconds', async () => {
    const [a, b] = [await openTab(), await openTab()];
    a.type('hello');
    server.settle();
    a.client.setPresence('Asha', 1, 3);
    a.client.setPresence('Asha', 2, 2);
    await vi.advanceTimersByTimeAsync(0);
    server.settle();
    a.client.setPresence('Asha', 4, 4);
    await vi.advanceTimersByTimeAsync(199);
    server.settle();
    expect(server.presences).toHaveLength(1);
    await vi.advanceTimersByTimeAsync(1);
    server.settle();
    expect(b.client.remoteSelections()).toEqual([{ session: 's0', name: 'Asha', anchor: 4, head: 4 }]);

    await vi.advanceTimersByTimeAsync(10_000);
    server.settle();
    expect(server.presences).toHaveLength(3);
    server.sockets[0]!.drop();
    await reconnect();
    expect(server.presences).toHaveLength(4);
  });

  it('follows the author\'s typing, tells the page, and lets silent people go', async () => {
    const [a, b] = [await openTab(), await openTab()];
    let updates = 0;
    b.onPresence = () => updates++;
    a.client.setPresence('Asha', 0, 0);
    await vi.advanceTimersByTimeAsync(0);
    server.settle();
    a.type('typed');
    server.settle();
    expect(b.client.remoteSelections()).toEqual([{ session: 's0', name: 'Asha', anchor: 5, head: 5 }]);
    expect(updates).toBe(2);

    a.client.stop();
    for (let i = 0; i < 4; i++) {
      await vi.advanceTimersByTimeAsync(10_000);
      server.settle();
    }
    expect(b.client.remoteSelections()).toEqual([]);
    expect(updates).toBe(3);
  });

  it('is not sent before the document has loaded, and is forgotten after a reset', async () => {
    const tab = new Tab(server);
    await tab.client.start();
    tab.client.setPresence('Early', 0, 0);
    server.settle();
    expect(server.presences).toEqual([]);

    const other = await openTab();
    server.send(server.current, { type: 'presence', session: 'x', gone: true });
    server.send(tab.client === other.client ? server.current : server.sockets[0]!, {
      type: 'presence',
      session: 'x',
      name: 'X',
      replica: 'cccccccc-0000-4000-8000-000000000000',
      anchor: null,
      head: null,
    });
    server.settle();
    expect(tab.client.remoteSelections()).toHaveLength(1);
    server.restoreBackup(0);
    tab.type('!');
    server.settle();
    server.sockets[0]!.drop();
    await reconnect();
    expect(tab.client.remoteSelections()).toEqual([]);
  });
});

describe('after the server compacted its log', () => {
  it('starts from the snapshot, keeping unconfirmed edits and the place of the change', async () => {
    const [a, b] = [await openTab(), await openTab()];
    a.type('one two three');
    server.settle();
    server.sockets[0]!.drop();
    b.edit({ from: 0, to: 3, insert: 'ONE' });
    server.settle();
    server.compact();
    b.type('!');
    server.settle();
    server.compact();
    a.edit({ from: 4, to: 7, insert: 'TWO' });
    const changes: TextChange[][] = [];
    const listen = a.onRemoteChanges.bind(a);
    a.onRemoteChanges = (received) => {
      changes.push([...received]);
      listen(received);
    };
    await reconnect();
    expect([a.text, b.text]).toEqual(['ONE TWO three!', 'ONE TWO three!']);
    // One change around both edits, so that cursors elsewhere stay where they are.
    expect(changes).toEqual([[{ from: 0, to: 13, insert: 'ONE TWO three!' }]]);
    expect(a.client.status).toMatchObject({ connection: 'live', pending: 0 });
  });

  it('refuses a snapshot that is not ahead of what it has', async () => {
    const tab = await openTab();
    tab.type('x');
    server.settle();
    vi.spyOn(console, 'error').mockReturnValue();
    server.send(server.current, { type: 'snapshot', seq: 1, data: '' });
    server.settle();
    expect(tab.client.status).toMatchObject({ problem: 'bug' });
  });
});

describe('the copy on this device', () => {
  it('is saved only while nothing is pending', async () => {
    const [tab, other] = [await openTab(), await openTab()];
    const socket = server.sockets[0]!;
    tab.type('saved');
    server.settle();
    await vi.advanceTimersByTimeAsync(2_000);
    expect(tab.copy.copy).toMatchObject({ cursor: 1, epoch: 1 });

    // Another edit arrives while ours is still on its way.
    tab.type(' pending');
    other.type('!');
    server.step(server.sockets[1]!, 'server');
    while (server.step(socket, 'client')) {
      // Delivers the other edit only.
    }
    expect(tab.client.status.pending).toBe(1);
    await vi.advanceTimersByTimeAsync(5_000);
    expect(tab.copy.copy!.cursor).toBe(1);

    server.settle();
    await vi.advanceTimersByTimeAsync(2_000);
    expect(tab.copy.copy!.cursor).toBe(3);
    expect(tab.copy.saves).toBe(2);
  });

  it('opens with more waiting edits than any buffer limit', async () => {
    const author = await openTab();
    author.type('x');
    server.settle();
    await vi.advanceTimersByTimeAsync(2_000);
    const copy = author.copy.copy!;
    author.type('Y');
    server.settle();
    author.client.stop();

    // Written after "Y" arrived, but the copy on this device is from before it.
    // Each "z" follows the previous one, the first follows "Y". Built directly, because typing
    // them through a replica would walk the whole document for every character.
    const outbox = new MemoryOutbox();
    const replica = 'cccccccc-0000-4000-8000-000000000000';
    let origin = server.log.at(-1)!.operation as Insert;
    for (let seq = 1; seq <= 10_001; seq++) {
      const start = { counter: origin.start.counter + 1, replica };
      const operation: Insert = { type: 'insert', start, origin: origin.start, text: 'z' };
      outbox.entries.push({ replica, seq, operation });
      origin = operation;
    }
    const reopened = await openTab(outbox, Object.assign(new MemoryCopy(), { copy }));
    expect(reopened.client.status).toMatchObject({ connection: 'live', pending: 0 });
    expect(reopened.text).toBe('xY' + 'z'.repeat(10_001));
  });

  it('opens the document without the server, and merges once it is back', async () => {
    const outbox = new MemoryOutbox();
    const copy = new MemoryCopy();
    const first = await openTab(outbox, copy);
    first.type('Hello');
    server.settle();
    await vi.advanceTimersByTimeAsync(2_000);
    first.client.stop();
    const other = await openTab();
    other.type(' world');
    server.settle();

    const reopened = new Tab(server, outbox, copy);
    await reopened.client.start();
    expect(reopened.client.status).toMatchObject({ connection: 'connecting', editable: true });
    expect(reopened.text).toBe('Hello');
    reopened.edit({ from: 0, to: 0, insert: '> ' });
    server.settle();
    expect([reopened.text, other.text]).toEqual(['> Hello world', '> Hello world']);
    expect(reopened.loads).toBe(1);
  });

  it('is ignored if unreadable, and replaced if the server lost its history', async () => {
    const copy = new MemoryCopy();
    copy.copy = { state: new Uint8Array([1, 2, 3]), cursor: 5, epoch: 1 };
    vi.spyOn(console, 'warn').mockReturnValue();
    const unreadable = await openTab(undefined, copy);
    expect(unreadable.client.status).toMatchObject({ connection: 'live', editable: true });

    unreadable.type('a');
    server.settle();
    await vi.advanceTimersByTimeAsync(2_000);
    unreadable.client.stop();
    server.restoreBackup(0);
    const stale = await openTab(undefined, copy);
    expect(stale.text).toBe('a');
    await reconnect();
    expect(stale.text).toBe('');
    expect(stale.loads).toBe(2);
  });
});

describe('difference', () => {
  it('describes any edit as one change between whole characters', () => {
    const random = new Random(randomSeed());
    for (let i = 0; i < 5_000; i++) {
      const before = random.text(8);
      const after = random.next() < 0.1 ? before : random.text(8);
      const changes = difference(before, after);
      expect(applyChanges(before, changes)).toBe(after);
      for (const { from, to, insert } of changes) {
        expect([isInsidePair(before, from), isInsidePair(before, to)]).toEqual([false, false]);
        expect(insert.isWellFormed()).toBe(true);
      }
      expect(changes.length).toBe(before === after ? 0 : 1);
    }
  });
});

describe('when the server restored a backup', () => {
  it('reloads, then resends edits that were not confirmed', async () => {
    const tab = await openTab();
    tab.type('kept ');
    server.settle();
    tab.type('lost ');
    server.settle();
    server.restoreBackup(1);
    server.current.drop();
    tab.edit({ from: 0, to: 0, insert: 'new ' });
    await reconnect();
    expect(tab.client.status).toMatchObject({ connection: 'offline', editable: false });
    // Number 3 of this replica can never be stored, because number 2 is gone everywhere.
    await vi.advanceTimersByTimeAsync(1_000);
    vi.spyOn(console, 'error').mockReturnValue();
    server.settle();
    expect(tab.client.status).toMatchObject({ connection: 'stopped', problem: 'refused', pending: 1 });
    expect(tab.outbox.entries).toHaveLength(1);
  });

  it('continues under a new replica ID if nothing was pending', async () => {
    const tab = await openTab();
    tab.type('kept ');
    server.settle();
    tab.type('lost ');
    server.settle();
    server.restoreBackup(1);
    server.current.drop();
    await reconnect();
    await vi.advanceTimersByTimeAsync(1_000);
    server.settle();
    expect(tab.text).toBe('kept ');
    tab.type('again');
    server.settle();
    expect(server.replica.text()).toBe('kept again');
  });

  it('never sends an edit of a new page load that refers to text the server lost', async () => {
    const outbox = new MemoryOutbox();
    (await openTab(outbox)).type('lost');
    server.settle();
    const reloaded = await openTab(outbox);
    server.current.drop();
    reloaded.edit({ from: 4, to: 4, insert: '!' });
    server.restoreBackup(0);
    await reconnect();
    await vi.advanceTimersByTimeAsync(1_000);
    server.settle();
    expect(reloaded.client.status).toMatchObject({ problem: 'refused', pending: 1 });
    expect(server.log).toEqual([]);
  });

  it('stops if pending edits depend on lost text', async () => {
    const tab = await openTab();
    tab.type('lost');
    server.settle();
    server.restoreBackup(0);
    server.current.drop();
    tab.type('!');
    await reconnect();
    await vi.advanceTimersByTimeAsync(1_000);
    server.settle();
    expect(tab.client.status).toMatchObject({ problem: 'refused', editable: false, pending: 1 });
  });
});

describe('problems that reconnecting cannot solve', () => {
  it.each([
    [4400, 'bug'],
    [1009, 'bug'],
    [4401, 'link-invalid'],
    [4422, 'refused'],
  ])('close code %i stops with "%s" and keeps the outbox', async (code, problem) => {
    const tab = await openTab();
    tab.type('x');
    server.current.drop(code);
    await vi.advanceTimersByTimeAsync(60_000);
    expect(server.sockets).toHaveLength(1);
    expect(tab.client.status).toEqual({
      connection: 'stopped',
      editable: false,
      pending: 1,
      storedHere: true,
      problem,
    });
    expect(tab.outbox.entries).toHaveLength(1);
    tab.client.wake();
    expect(server.sockets).toHaveLength(1);
  });

  it.each([
    ['skipped operations', { type: 'ops', from: 2, replicas: [], ops: [] }],
    ['a wrong position', { type: 'ready', seq: 7, epoch: 1 }],
    ['an unknown type', { type: 'surprise' }],
    [
      'a reference to an unknown character',
      {
        type: 'ops',
        from: 1,
        replicas: ['aaaaaaaa-0000-4000-8000-000000000000'],
        ops: [{ by: 0, seq: 1, type: 'delete', ranges: [[1, 0, 1]] }],
      },
    ],
    ['a bad replica index', { type: 'ops', from: 1, replicas: [], ops: [{ by: 0, seq: 1 }] }],
    ['a bad replica ID', { type: 'ops', from: 1, replicas: ['A'], ops: [] }],
    ['a bad number', { type: 'ready', seq: -1, epoch: 1 }],
  ])('a message with %s stops the client', async (_, message) => {
    const tab = await openTab();
    const logged = vi.spyOn(console, 'error').mockReturnValue();
    server.send(server.current, message);
    server.settle();
    expect(tab.client.status).toMatchObject({ connection: 'stopped', problem: 'bug' });
    expect(logged).toHaveBeenCalledOnce();
  });

  it('does not connect if stopped while loading', async () => {
    const tab = new Tab(server);
    const started = tab.client.start();
    tab.client.stop();
    await started;
    expect(server.sockets).toEqual([]);
  });
});

it('converges in random sessions with lost connections and closed pages', async () => {
  const seed = randomSeed();
  const random = new Random(seed);
  const seen = { drops: 0, reloads: 0, offlineEdits: 0, duplicates: 0, compactions: 0, snapshots: 0 };
  for (let round = 0; round < 300; round++) {
    server = new FakeServer();
    const tabs = await Promise.all([0, 1, 2].map(() => openTab()));
    for (let step = 0; step < 150; step++) {
      const i = random.below(tabs.length);
      const tab = tabs[i]!;
      const action = random.next();
      if (action < 0.3 && tab.client.status.editable) {
        const ends = [randomOffset(tab.text, random), randomOffset(tab.text, random)];
        const [from, to] = ends.sort((x, y) => x - y) as [number, number];
        tab.edit({ from, to: random.next() < 0.5 ? from : to, insert: random.text(3) });
        seen.offlineEdits += tab.client.status.connection === 'offline' ? 1 : 0;
      } else if (action < 0.9) {
        server.step(random.pick(server.sockets), random.next() < 0.5 ? 'server' : 'client');
      } else if (action < 0.94) {
        const open = server.sockets.filter((socket) => socket.open);
        if (open.length > 0) {
          random.pick(open).drop(1006, random.next() < 0.5);
          seen.drops++;
        }
      } else if (action < 0.945) {
        server.compact();
        seen.compactions++;
      } else if (action < 0.95) {
        tab.client.stop();
        tabs[i] = new Tab(server, tab.outbox, tab.copy);
        await tabs[i]!.client.start();
        seen.reloads++;
      } else {
        await vi.advanceTimersByTimeAsync(random.below(2_000));
      }
      for (const { client, text } of tabs) {
        if (client.status.editable) {
          expect(client.text(), `seed ${seed}`).toBe(text);
        }
      }
    }
    for (let wait = 0; wait < 20; wait++) {
      server.settle();
      await vi.advanceTimersByTimeAsync(5_000);
    }
    for (const tab of tabs) {
      expect(tab.client.status, `seed ${seed}`).toMatchObject({ connection: 'live', pending: 0 });
      expect(tab.text, `seed ${seed}`).toBe(server.replica.text());
      expect(tab.outbox.entries, `seed ${seed}`).toEqual([]);
      tab.client.stop();
    }
    seen.duplicates += server.duplicates;
    seen.snapshots += server.snapshotsSent;
  }
  // The test proves little if these situations stop occurring.
  expect(seen.drops).toBeGreaterThan(500);
  expect(seen.reloads).toBeGreaterThan(150);
  expect(seen.offlineEdits).toBeGreaterThan(500);
  expect(seen.duplicates).toBeGreaterThan(100);
  expect(seen.snapshots).toBeGreaterThan(40);
  expect(seen.compactions).toBeGreaterThan(150);
}, 60_000);

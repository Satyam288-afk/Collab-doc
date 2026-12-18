import 'fake-indexeddb/auto';
import { expect, it } from 'vitest';
import { IndexedDbOutbox } from '../src/sync/outbox.ts';
import type { ClientOperation } from '../src/sync/wire.ts';

const A = 'aaaaaaaa-0000-4000-8000-000000000000';
const B = 'bbbbbbbb-0000-4000-8000-000000000000';

function entry(replica: string, seq: number): ClientOperation {
  const start = { counter: seq, replica };
  return { replica, seq, operation: { type: 'insert', start, origin: null, text: '👋' } };
}

it('returns entries in the order they were added, across replicas and reopening', async () => {
  const entries = [entry(B, 1), entry(B, 2), entry(A, 1), entry(B, 10)];
  const outbox = new IndexedDbOutbox('token', 'order');
  // Not awaited one by one: the client does not wait either.
  await Promise.all([outbox.add(entries.slice(0, 2)), outbox.add(entries.slice(2))]);
  expect(await new IndexedDbOutbox('token', 'order').load()).toEqual(entries);
});

it('removes only the confirmed operations of one replica under one token', async () => {
  const outbox = new IndexedDbOutbox('token', 'remove');
  const other = new IndexedDbOutbox('other token', 'remove');
  await other.add([entry(A, 1)]);
  const added = outbox.add([entry(A, 1), entry(B, 1), entry(A, 2), entry(A, 3)]);
  await outbox.remove(A, 2);
  await added;
  expect(await outbox.load()).toEqual([entry(B, 1), entry(A, 3)]);
  expect(await other.load()).toEqual([entry(A, 1)]);
});

it('reports a failed write', async () => {
  const outbox = new IndexedDbOutbox('token', 'failure');
  await outbox.add([entry(A, 1)]);
  await expect(outbox.add([entry(A, 2), entry(A, 1)])).rejects.toThrow();
  expect(await outbox.load()).toEqual([entry(A, 1)]);
});

it('clears the entries of one token', async () => {
  const outbox = new IndexedDbOutbox('token', 'clear');
  const other = new IndexedDbOutbox('other token', 'clear');
  await Promise.all([outbox.add([entry(A, 1), entry(B, 1)]), other.add([entry(A, 1)])]);
  await outbox.clear();
  expect(await outbox.load()).toEqual([]);
  expect(await other.load()).toHaveLength(1);
});

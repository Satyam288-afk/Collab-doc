import { expect, it } from 'vitest';
import { Replica } from '../src/crdt/replica.ts';
import { PresenceBoard } from '../src/sync/presence.ts';

const A = 'aaaaaaaa-0000-4000-8000-000000000000';
const B = 'bbbbbbbb-0000-4000-8000-000000000000';

it('moves an author\'s cursor to the end of each of their edits', () => {
  const author = new Replica(A);
  const reader = new Replica(B);
  const board = new PresenceBoard();
  board.update('s1', { name: 'Asha', replica: A, anchor: null, head: null }, 0);

  const typed = author.insertLocal(0, 'héllo');
  reader.receive([typed]);
  expect(board.followEdits([{ replica: A, seq: 1, operation: typed }])).toBe(true);
  expect(board.resolve(reader)).toEqual([{ session: 's1', name: 'Asha', anchor: 5, head: 5 }]);

  const deleted = author.deleteLocal(1, 3);
  reader.receive([deleted]);
  board.followEdits([{ replica: A, seq: 2, operation: deleted }]);
  expect(board.resolve(reader)).toEqual([{ session: 's1', name: 'Asha', anchor: 1, head: 1 }]);

  const other = new Replica('cccccccc-0000-4000-8000-000000000000').insertLocal(0, 'x');
  expect(board.followEdits([{ replica: other.start.replica, seq: 1, operation: other }])).toBe(false);
});

it('shows a selection only once its characters have arrived, and forgets silent people', () => {
  const reader = new Replica(B);
  const board = new PresenceBoard();
  const ahead = { counter: 1, replica: A };
  board.update('s1', { name: 'Asha', replica: A, anchor: null, head: ahead }, 1_000);
  board.update('s2', { name: 'Ben', replica: B, anchor: null, head: null }, 20_000);
  expect(board.resolve(reader).map((selection) => selection.name)).toEqual(['Ben']);
  reader.receive([{ type: 'insert', start: ahead, origin: null, text: 'a' }]);
  expect(board.resolve(reader)).toHaveLength(2);

  expect(board.expire(31_000)).toBe(false);
  expect(board.expire(31_001)).toBe(true);
  expect(board.resolve(reader).map((selection) => selection.name)).toEqual(['Ben']);
  board.remove('s2');
  expect(board.resolve(reader)).toEqual([]);
});

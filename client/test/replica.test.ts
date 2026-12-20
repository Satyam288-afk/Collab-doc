import { describe, expect, it } from 'vitest';
import { checkOperation, split, type Insert, type Operation } from '../src/crdt/operation.ts';
import { IdConflictError, Replica } from '../src/crdt/replica.ts';
import { decodeSnapshot, encodeSnapshot, SnapshotFormatError } from '../src/crdt/snapshot.ts';
import { applyChanges, randomEdit } from './editing.ts';
import { Random, randomSeed } from './random.ts';

const A = 'aaaaaaaa-0000-4000-8000-000000000000';
const B = 'bbbbbbbb-0000-4000-8000-000000000000';

function insert(counter: number, text: string, origin: number | null = null, replica = A): Insert {
  return {
    type: 'insert',
    start: { counter, replica },
    origin: origin === null ? null : { counter: origin, replica: A },
    text,
  };
}

describe('local edits', () => {
  it('reject positions outside the text', () => {
    const replica = new Replica(A);
    replica.insertLocal(0, 'ab');
    expect(() => replica.insertLocal(3, 'x')).toThrow(RangeError);
    expect(() => replica.insertLocal(-1, 'x')).toThrow(RangeError);
    expect(() => replica.deleteLocal(1, 3)).toThrow(RangeError);
    expect(() => replica.deleteLocal(1, 1)).toThrow(RangeError);
    expect(replica.text()).toBe('ab');
  });

  it('reject text that cannot be encoded, leaving the document unchanged', () => {
    const replica = new Replica(A);
    expect(() => replica.insertLocal(0, 'a\ud83d')).toThrow('unpaired surrogate');
    expect(() => replica.insertLocal(0, '')).toThrow('empty');
    expect(replica.elements()).toEqual([]);
  });
});

describe('received operations', () => {
  it('report one combined change relative to the text before the batch', () => {
    const replica = new Replica(B);
    replica.receive([insert(1, 'hello')]);
    const { results, changes } = replica.receive([
      { type: 'delete', ranges: [{ start: { counter: 1, replica: A }, length: 2 }] },
      insert(6, 'XY', 5),
      { type: 'delete', ranges: [{ start: { counter: 6, replica: A }, length: 1 }] },
      insert(8, 'gone', 4),
      { type: 'delete', ranges: [{ start: { counter: 8, replica: A }, length: 4 }] },
    ]);
    expect(results).toEqual(Array(5).fill('applied'));
    expect(changes).toEqual([
      { from: 0, to: 2, insert: '' },
      { from: 5, to: 5, insert: 'Y' },
    ]);
    expect(replica.text()).toBe('lloY');
  });

  it('wait for missing characters, once each, up to a limit', () => {
    const replica = new Replica(B, 2);
    expect(replica.receive([insert(5, 'c', 4)]).results).toEqual(['buffered']);
    expect(replica.receive([insert(5, 'c', 4)]).results).toEqual(['duplicate']);
    expect(replica.receive([insert(6, 'd', 5)]).results).toEqual(['buffered']);
    expect(replica.receive([insert(7, 'e', 6)]).results).toEqual(['buffer-full']);
    expect(() => encodeSnapshot(replica)).toThrow('2 operations are waiting');
    expect(replica.receive([insert(4, 'b')])).toEqual({
      results: ['applied'],
      changes: [{ from: 0, to: 0, insert: 'bcd' }],
    });
    expect(replica.pendingCount).toBe(0);
  });

  it('may not give one ID two meanings', () => {
    const replica = new Replica(B);
    replica.receive([insert(1, 'ab')]);
    expect(() => replica.receive([insert(1, 'ax')])).toThrow(IdConflictError);
    expect(replica.text()).toBe('ab');
  });

  it.each<[string, Operation]>([
    ['empty insert', insert(1, '')],
    ['reserved counter', insert(0, 'a')],
    ['counter not after its origin', insert(3, 'a', 3)],
    ['counter beyond 2^53 - 1', insert(Number.MAX_SAFE_INTEGER, 'ab')],
    ['empty delete', { type: 'delete', ranges: [] }],
    ['empty range', { type: 'delete', ranges: [{ start: { counter: 1, replica: A }, length: 0 }] }],
  ])('are refused if malformed: %s', (_, operation) => {
    expect(() => new Replica(B).receive([operation])).toThrow(RangeError);
  });
});

/**
 * The vectors fix the algorithm. These check what only the client has: positions in UTF-16 units,
 * combined changes, and splitting.
 */
describe('random sessions', () => {
  // Deliberately large, and CI machines can be several times slower than a laptop.
  it('describe every remote batch so that replaying it gives the new text', () => {
    const seed = randomSeed();
    const random = new Random(seed);
    let concurrentBatches = 0;
    for (let round = 0; round < 2_000; round++) {
      const replicas = [0, 1, 2].map(() => new Replica(random.replicaId()));
      const log: Operation[] = [];
      const read = replicas.map(() => 0);
      const texts = replicas.map(() => '');
      for (let step = 0; step < 25; step++) {
        const i = random.below(3);
        const replica = replicas[i]!;
        if (random.next() < 0.6) {
          const operation = randomEdit(replica, random);
          log.push(...split(operation, 2, 1));
        } else {
          const before = replica.text();
          const { changes } = replica.receive(log.slice(read[i]));
          read[i] = log.length;
          concurrentBatches += changes.length > 1 ? 1 : 0;
          expect(applyChanges(before, changes), `seed ${seed}`).toBe(replica.text());
        }
        texts[i] = replica.text();
        expect(replica.length, `seed ${seed}`).toBe(texts[i]!.length);
      }
      const [first, ...others] = replicas.map((replica, i) => {
        replica.receive(log.slice(read[i]));
        return replica.elements();
      });
      others.forEach((elements) => expect(elements, `seed ${seed}`).toEqual(first));
    }
    expect(concurrentBatches).toBeGreaterThan(1_000);
  }, 30_000);
});

describe('split', () => {
  it('respects the limits, keeps characters whole and means the same', () => {
    const author = new Replica(A);
    const whole = author.insertLocal(0, 'a👋👋bcd');
    const parts = split(whole, 2, 1);
    expect(parts.map((part) => (part as Insert).text)).toEqual(['a', '👋', '👋', 'bc', 'd']);
    parts.forEach(checkOperation);
    const reader = new Replica(B);
    reader.receive(parts);
    expect(reader.elements()).toEqual(author.elements());

    author.insertLocal(1, 'X');
    const deletion = author.deleteLocal(0, author.length);
    const deletions = split(deletion, 2, 1);
    expect(deletions).toHaveLength(3);
    expect(split(deletion, 2, 3)).toEqual([deletion]);
  });
});

describe('snapshots', () => {
  const valid = () => {
    const replica = new Replica(A);
    replica.insertLocal(0, 'héllo 👋');
    replica.deleteLocal(0, 1);
    return encodeSnapshot(replica);
  };

  it('keep a byte order mark at the start, which decoders usually drop', () => {
    const replica = new Replica(A);
    replica.insertLocal(0, '\ufeffa');
    expect(decodeSnapshot(encodeSnapshot(replica), B).elements()).toEqual(replica.elements());
  });

  it('are rejected if a single byte changes or any are missing', () => {
    const bytes = valid();
    expect(decodeSnapshot(bytes, B).text()).toBe('éllo 👋');
    for (let i = 0; i < bytes.length; i++) {
      const damaged = bytes.slice();
      damaged[i]! ^= 1;
      expect(() => decodeSnapshot(damaged, B)).toThrow(SnapshotFormatError);
      expect(() => decodeSnapshot(bytes.slice(0, i), B)).toThrow(SnapshotFormatError);
    }
  });
});

describe('named positions', () => {
  it('stay with their character, fall back left when it is deleted, and wait for unknown ones', () => {
    const replica = new Replica(A);
    replica.insertLocal(0, 'ab👋cd');
    const positions = [0, 1, 4, 6].map((offset) => replica.positionAt(offset));
    expect(positions[0]).toBeNull();
    expect(replica.offsetsOf(positions)).toEqual([0, 1, 4, 6]);

    replica.insertLocal(0, 'XY');
    replica.deleteLocal(4, 6);
    const unknown = { counter: 99, replica: B };
    expect(replica.offsetsOf([...positions, unknown, positions[2]!])).toEqual([0, 3, 4, 6, undefined, 4]);
    expect(replica.text()).toBe('XYabcd');
    expect(() => replica.positionAt(7)).toThrow(RangeError);
  });
});

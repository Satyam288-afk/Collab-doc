import { describe, expect, it } from 'vitest';
import vectors from '../../conformance/rga-v1.json' with { type: 'json' };
import type { Operation } from '../src/crdt/operation.ts';
import { Replica } from '../src/crdt/replica.ts';
import { decodeSnapshot, encodeSnapshot } from '../src/crdt/snapshot.ts';
import { decodeOperation, type WireOperation } from '../src/sync/wire.ts';

const FRESH = 'cccccccc-0000-4000-8000-000000000000';

/** The vectors count code points, and the replica counts UTF-16 units. */
function unitOffset(text: string, codePoints: number): number {
  return [...text].slice(0, codePoints).join('').length;
}

function elementsOf(replica: Replica, replicas: string[]): number[][] {
  return replica
    .elements()
    .map(({ counter, replica: id, char }) => [
      counter,
      replicas.indexOf(id),
      char === '' ? -1 : char.codePointAt(0)!,
    ]);
}

it('has all 208 cases', () => {
  expect(vectors).toHaveLength(208);
});

describe.each(vectors)('$name', (vector) => {
  const operations: Operation[] = vector.operations.map((operation) =>
    decodeOperation(operation as WireOperation, vector.replicas),
  );

  it('produces the same operations from the same local edits', () => {
    const replicas = vector.replicas.map((id) => new Replica(id));
    for (const step of vector.session) {
      const replica = replicas[step.replica]!;
      const expected = operations[step.op]!;
      if (step.do === 'receive') {
        replica.receive([expected]);
        continue;
      }
      const text = replica.text();
      const from = unitOffset(text, step.at!);
      const produced =
        step.do === 'insert'
          ? replica.insertLocal(from, step.text!)
          : replica.deleteLocal(from, unitOffset(text, step.at! + step.count!));
      expect(produced).toEqual(expected);
    }
  });

  it('reaches the same document from every delivery order', () => {
    for (const schedule of vector.schedules) {
      const replica = new Replica(FRESH);
      schedule.forEach((op) => replica.receive([operations[op]!]));
      expect(elementsOf(replica, vector.replicas)).toEqual(vector.elements);
      expect(replica.text()).toBe(vector.text);
      expect(replica.length).toBe(vector.text.length);
      expect(replica.pendingCount).toBe(0);
    }
  });

  it('reads and writes the same snapshot', () => {
    const replica = decodeSnapshot(Buffer.from(vector.snapshot, 'base64'), FRESH);
    expect(elementsOf(replica, vector.replicas)).toEqual(vector.elements);
    expect(Buffer.from(encodeSnapshot(replica)).toString('base64')).toBe(vector.snapshot);
  });
});

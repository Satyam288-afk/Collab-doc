import { isInsidePair, type Operation } from '../src/crdt/operation.ts';
import type { Replica, TextChange } from '../src/crdt/replica.ts';
import type { Random } from './random.ts';

/** A random offset between two whole characters. */
export function randomOffset(text: string, random: Random): number {
  const offset = random.below(text.length + 1);
  return isInsidePair(text, offset) ? offset - 1 : offset;
}

export function randomEdit(replica: Replica, random: Random): Operation {
  const text = replica.text();
  const [from, to] = [randomOffset(text, random), randomOffset(text, random)].sort((a, b) => a - b);
  return from !== to && random.next() < 0.4
    ? replica.deleteLocal(from!, to!)
    : replica.insertLocal(from!, random.text(4));
}

/** Applies changes whose offsets all refer to `text`. */
export function applyChanges(text: string, changes: readonly TextChange[]): string {
  let result = '';
  let position = 0;
  for (const { from, to, insert } of changes) {
    if (from < position || to < from) {
      throw new Error(`changes overlap or are out of order: ${JSON.stringify(changes)}`);
    }
    result += text.slice(position, from) + insert;
    position = to;
  }
  return result + text.slice(position);
}

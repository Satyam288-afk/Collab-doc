import type { ReplicaId } from '../src/crdt/operation.ts';

/** Mulberry32. Tests print the seed, so that a failure can be replayed. */
export class Random {
  private state: number;

  constructor(seed: number) {
    this.state = seed;
  }

  next(): number {
    this.state = (this.state + 0x6d2b79f5) | 0;
    let t = Math.imul(this.state ^ (this.state >>> 15), 1 | this.state);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 2 ** 32;
  }

  below(limit: number): number {
    return Math.floor(this.next() * limit);
  }

  pick<T>(items: readonly T[]): T {
    return items[this.below(items.length)]!;
  }

  /** Covers one to four UTF-8 bytes, surrogate pairs, combining marks and line breaks. */
  text(maxLength: number): string {
    // 👋 and 😀 share their first UTF-16 unit, so an edit can change only the second.
    const alphabet = ['a', 'b', ' ', '\n', 'é', 'न', 'ि', '語', '👋', '😀', '𝒳'];
    return Array.from({ length: 1 + this.below(maxLength) }, () => this.pick(alphabet)).join('');
  }

  replicaId(): ReplicaId {
    const hex = Array.from({ length: 32 }, () => this.below(16).toString(16)).join('');
    return hex.replace(/^(.{8})(.{4})(.{4})(.{4})/, '$1-$2-$3-$4-');
  }
}

/** Set SEED to replay a failure. */
export function randomSeed(): number {
  return process.env.SEED ? Number(process.env.SEED) : Math.floor(Math.random() * 2 ** 32);
}

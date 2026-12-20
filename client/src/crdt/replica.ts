import {
  checkOperation,
  compareIds,
  plus,
  type Delete,
  type ElementId,
  type IdRange,
  type Insert,
  type Operation,
  type ReplicaId,
} from './operation.ts';

/** One character. Deleted ones stay in place, because other replicas may still refer to them. */
export interface Element extends ElementId {
  /** One code point, or empty if deleted. */
  readonly char: string;
}

/** Replaces `from` to `to` with `insert`. */
export interface TextChange {
  readonly from: number;
  readonly to: number;
  readonly insert: string;
}

/**
 * - `applied`: the state changed
 * - `duplicate`: every effect was already present, or the operation is already waiting
 * - `buffered`: held until a missing character arrives
 * - `buffer-full`: dropped, so this replica must be rebuilt
 */
export type ReceiveResult = 'applied' | 'duplicate' | 'buffered' | 'buffer-full';

export class IdConflictError extends Error {
  override readonly name = 'IdConflictError';
}

interface Node {
  readonly counter: number;
  readonly replica: ReplicaId;
  char: string;
  next: Node | null;
}

export const DEFAULT_MAX_PENDING = 10_000;

/**
 * One copy of a document, behaving exactly like `Replica` in crdt-core. It creates operations for
 * local edits and accepts remote ones in any order.
 *
 * Offsets count UTF-16 units of the visible text, as in JavaScript strings and the editor. They
 * must not fall inside a surrogate pair.
 */
export class Replica {
  readonly id: ReplicaId;
  private readonly maxPending: number;
  private readonly root: Node = { counter: 0, replica: '', char: '', next: null };
  private readonly index = new Map<ReplicaId, Map<number, Node>>();
  /** Keyed by the missing character, then by the operation's content to recognise repeats. */
  private readonly waitingFor = new Map<string, Map<string, Operation>>();
  private pending = 0;
  private maxCounter = 0;
  private visibleLength = 0;

  constructor(id: ReplicaId, maxPending = DEFAULT_MAX_PENDING) {
    this.id = id;
    this.maxPending = maxPending;
  }

  /** `elements` must be in document order and include deleted ones. */
  static restore(
    id: ReplicaId,
    elements: Iterable<Element>,
    maxPending = DEFAULT_MAX_PENDING,
  ): Replica {
    const replica = new Replica(id, maxPending);
    let last = replica.root;
    for (const { counter, replica: author, char } of elements) {
      if (replica.find({ counter, replica: author })) {
        throw new RangeError(`ID appears twice: ${counter}@${author}`);
      }
      last = replica.link(last, { counter, replica: author }, char);
    }
    return replica;
  }

  /** Length of the visible text in UTF-16 units. */
  get length(): number {
    return this.visibleLength;
  }

  get pendingCount(): number {
    return this.pending;
  }

  /** Applies the edit here immediately and returns the operation to send. */
  insertLocal(offset: number, text: string): Insert {
    this.checkRange(offset, offset);
    const origin = offset === 0 ? null : this.visibleNodes(offset - 1, offset)[0]!;
    const insert: Insert = {
      type: 'insert',
      start: { counter: this.maxCounter + 1, replica: this.id },
      origin: origin && { counter: origin.counter, replica: origin.replica },
      text,
    };
    checkOperation(insert);
    this.applyInsert(insert);
    return insert;
  }

  /** Applies the edit here immediately and returns the operation to send. */
  deleteLocal(from: number, to: number): Delete {
    this.checkRange(from, to);
    const operation: Delete = { type: 'delete', ranges: toRanges(this.visibleNodes(from, to)) };
    checkOperation(operation);
    this.applyDelete(operation);
    return operation;
  }

  /**
   * Applies remote operations. `changes` describes the combined effect on the visible text, in
   * order and without overlaps, with every offset relative to the text before this call.
   *
   * @param describe false if nobody needs `changes`, which saves a walk over the document
   */
  receive(
    operations: readonly Operation[],
    describe = true,
  ): { results: ReceiveResult[]; changes: TextChange[] } {
    const lengthBefore = new Map<Node, number>();
    const results = operations.map((operation) => this.receiveOne(operation, lengthBefore));
    return { results, changes: describe ? this.describe(lengthBefore) : [] };
  }

  private receiveOne(operation: Operation, lengthBefore: Map<Node, number>): ReceiveResult {
    checkOperation(operation);
    const missing = this.firstMissing(operation);
    if (missing) {
      return this.hold(operation, missing);
    }
    if (!this.apply(operation, lengthBefore)) {
      return 'duplicate';
    }
    this.releaseWaiters(operation, lengthBefore);
    return 'applied';
  }

  /** One walk for the whole batch, since finding each position separately would cost a walk each. */
  private describe(lengthBefore: Map<Node, number>): TextChange[] {
    const changes: TextChange[] = [];
    let open: { from: number; to: number; insert: string } | null = null;
    let offset = 0;
    let remaining = lengthBefore.size;
    for (let node = this.root.next; node && remaining > 0; node = node.next) {
      const before = lengthBefore.get(node);
      if (before === undefined) {
        if (node.char !== '') {
          open = null;
          offset += node.char.length;
        }
        continue;
      }
      remaining--;
      if (before === 0 && node.char === '') {
        continue;
      }
      if (!open) {
        open = { from: offset, to: offset, insert: '' };
        changes.push(open);
      }
      offset += before;
      open.to = offset;
      open.insert += node.char;
    }
    return changes;
  }

  private find(id: ElementId): Node | undefined {
    return this.index.get(id.replica)?.get(id.counter);
  }

  private firstMissing(operation: Operation): ElementId | null {
    if (operation.type === 'insert') {
      return operation.origin && !this.find(operation.origin) ? operation.origin : null;
    }
    for (const { start, length } of operation.ranges) {
      for (let i = 0; i < length; i++) {
        const id = plus(start, i);
        if (!this.find(id)) {
          return id;
        }
      }
    }
    return null;
  }

  private apply(operation: Operation, lengthBefore?: Map<Node, number>): boolean {
    return operation.type === 'insert'
      ? this.applyInsert(operation, lengthBefore)
      : this.applyDelete(operation, lengthBefore);
  }

  private applyInsert(insert: Insert, lengthBefore?: Map<Node, number>): boolean {
    const chars = [...insert.text];
    // Checked for the whole run first, so a conflict leaves no partial insert.
    chars.forEach((char, i) => {
      const existing = this.find(plus(insert.start, i));
      if (existing && existing.char !== '' && existing.char !== char) {
        throw new IdConflictError(`${existing.counter}@${existing.replica} has two meanings`);
      }
    });

    let changed = false;
    let origin = insert.origin ? this.find(insert.origin)! : this.root;
    chars.forEach((char, i) => {
      const id = plus(insert.start, i);
      let node = this.find(id);
      if (!node) {
        // Passing every larger ID is what orders concurrent inserts identically on all replicas.
        let left = origin;
        while (left.next && compareIds(left.next, id) > 0) {
          left = left.next;
        }
        node = this.link(left, id, char);
        lengthBefore?.set(node, 0);
        changed = true;
      }
      origin = node;
    });
    return changed;
  }

  private link(left: Node, id: ElementId, char: string): Node {
    const node: Node = { counter: id.counter, replica: id.replica, char, next: left.next };
    left.next = node;
    let ofReplica = this.index.get(id.replica);
    if (!ofReplica) {
      ofReplica = new Map();
      this.index.set(id.replica, ofReplica);
    }
    ofReplica.set(id.counter, node);
    this.maxCounter = Math.max(this.maxCounter, id.counter);
    this.visibleLength += char.length;
    return node;
  }

  private applyDelete({ ranges }: Delete, lengthBefore?: Map<Node, number>): boolean {
    let changed = false;
    for (const { start, length } of ranges) {
      for (let i = 0; i < length; i++) {
        const node = this.find(plus(start, i))!;
        if (node.char !== '') {
          if (lengthBefore && !lengthBefore.has(node)) {
            lengthBefore.set(node, node.char.length);
          }
          this.visibleLength -= node.char.length;
          node.char = '';
          changed = true;
        }
      }
    }
    return changed;
  }

  private hold(operation: Operation, missing: ElementId): ReceiveResult {
    if (this.waitingFor.get(keyOf(missing))?.has(JSON.stringify(operation))) {
      return 'duplicate';
    }
    if (this.pending >= this.maxPending) {
      return 'buffer-full';
    }
    this.park(operation, missing);
    return 'buffered';
  }

  private park(operation: Operation, missing: ElementId): void {
    const key = keyOf(missing);
    const waiters = this.waitingFor.get(key) ?? new Map<string, Operation>();
    this.waitingFor.set(key, waiters);
    const content = JSON.stringify(operation);
    if (!waiters.has(content)) {
      waiters.set(content, operation);
      this.pending++;
    }
  }

  /** Uses an explicit queue because a long chain of dependants would overflow the call stack. */
  private releaseWaiters(applied: Operation, lengthBefore: Map<Node, number>): void {
    const queue = [applied];
    for (let next = 0; next < queue.length && this.pending > 0; next++) {
      const operation = queue[next]!;
      if (operation.type === 'delete') {
        continue;
      }
      [...operation.text].forEach((_, i) => {
        const key = keyOf(plus(operation.start, i));
        const ready = this.waitingFor.get(key);
        if (!ready) {
          return;
        }
        this.waitingFor.delete(key);
        this.pending -= ready.size;
        for (const waiter of ready.values()) {
          const stillMissing = this.firstMissing(waiter);
          if (stillMissing) {
            this.park(waiter, stillMissing);
          } else if (this.apply(waiter, lengthBefore)) {
            queue.push(waiter);
          }
        }
      });
    }
  }

  /**
   * Names the position at `offset` by the visible character that ends there, or null at the start.
   * The name stays valid while others edit, unlike the offset.
   */
  positionAt(offset: number): ElementId | null {
    this.checkRange(offset, offset);
    const node = offset === 0 ? null : this.visibleNodes(offset - 1, offset)[0]!;
    return node && { counter: node.counter, replica: node.replica };
  }

  /**
   * Where named positions are now, in one walk. A deleted character stands for the nearest visible
   * position before it. Undefined for a character not received yet.
   */
  offsetsOf(positions: readonly (ElementId | null)[]): (number | undefined)[] {
    const offsets: (number | undefined)[] = positions.map((position) =>
      position === null ? 0 : undefined,
    );
    const wanted = new Map<string, number[]>();
    positions.forEach((position, i) => {
      if (position !== null) {
        wanted.set(keyOf(position), [...(wanted.get(keyOf(position)) ?? []), i]);
      }
    });
    let offset = 0;
    for (let node = this.root.next; node && wanted.size > 0; node = node.next) {
      offset += node.char.length;
      const key = keyOf(node);
      wanted.get(key)?.forEach((i) => (offsets[i] = offset));
      wanted.delete(key);
    }
    return offsets;
  }

  private checkRange(from: number, to: number): void {
    if (!(from >= 0 && from <= to && to <= this.visibleLength)) {
      throw new RangeError(`${from} to ${to} is outside the text of length ${this.visibleLength}`);
    }
  }

  /** The visible characters that overlap `from` to `to`. */
  private visibleNodes(from: number, to: number): Node[] {
    const nodes: Node[] = [];
    let offset = 0;
    for (let node = this.root.next; node && offset < to; node = node.next) {
      offset += node.char.length;
      if (node.char !== '' && offset > from) {
        nodes.push(node);
      }
    }
    return nodes;
  }

  text(): string {
    const chars: string[] = [];
    for (let node = this.root.next; node; node = node.next) {
      chars.push(node.char);
    }
    return chars.join('');
  }

  /** Every element in document order, deleted ones included. */
  elements(): Element[] {
    const elements: Element[] = [];
    for (let node = this.root.next; node; node = node.next) {
      elements.push({ counter: node.counter, replica: node.replica, char: node.char });
    }
    return elements;
  }
}

function keyOf(id: ElementId): string {
  return `${id.counter}@${id.replica}`;
}

function toRanges(nodes: readonly ElementId[]): IdRange[] {
  const ranges: { start: ElementId; length: number }[] = [];
  for (const { counter, replica } of nodes) {
    const last = ranges.at(-1);
    if (last && last.start.replica === replica && last.start.counter + last.length === counter) {
      last.length++;
    } else {
      ranges.push({ start: { counter, replica }, length: 1 });
    }
  }
  return ranges;
}

import type { ElementId } from '../crdt/operation.ts';
import type { Replica } from '../crdt/replica.ts';
import type { ClientOperation, Presence } from './wire.ts';

/** Someone else's selection, as offsets in the current text. */
export interface RemoteSelection {
  readonly session: string;
  readonly name: string;
  readonly anchor: number;
  readonly head: number;
}

/** Others send presence at least every 10 seconds, so silence for longer means they are gone. */
const LIFETIME_MS = 30_000;

interface Known extends Presence {
  seenAt: number;
}

/** Where everyone else's selection is. Nothing here is stored or affects the document. */
export class PresenceBoard {
  private readonly others = new Map<string, Known>();

  update(session: string, presence: Presence, now: number): void {
    this.others.set(session, { ...presence, seenAt: now });
  }

  remove(session: string): void {
    this.others.delete(session);
  }

  clear(): void {
    this.others.clear();
  }

  /**
   * An author's edit leaves their cursor at its end, so typing needs no presence messages: after
   * an insert, the cursor follows its last character; after a delete, it stands where the deleted
   * text was. Returns whether anyone's cursor moved.
   */
  followEdits(entries: readonly ClientOperation[]): boolean {
    let moved = false;
    for (const { replica, operation } of entries) {
      for (const known of this.others.values()) {
        if (known.replica !== replica) {
          continue;
        }
        const position: ElementId =
          operation.type === 'insert'
            ? { counter: operation.start.counter + [...operation.text].length - 1, replica }
            : operation.ranges[0]!.start;
        Object.assign(known, { anchor: position, head: position });
        moved = true;
      }
    }
    return moved;
  }

  /** Returns whether anyone was forgotten. */
  expire(now: number): boolean {
    const before = this.others.size;
    for (const [session, known] of this.others) {
      if (now - known.seenAt > LIFETIME_MS) {
        this.others.delete(session);
      }
    }
    return this.others.size < before;
  }

  /** Selections whose characters have not arrived yet are left out until they do. */
  resolve(replica: Replica): RemoteSelection[] {
    const entries = [...this.others];
    const offsets = replica.offsetsOf(entries.flatMap(([, known]) => [known.anchor, known.head]));
    return entries.flatMap(([session, { name }], i) => {
      const [anchor, head] = [offsets[2 * i], offsets[2 * i + 1]];
      return anchor === undefined || head === undefined ? [] : [{ session, name, anchor, head }];
    });
  }
}

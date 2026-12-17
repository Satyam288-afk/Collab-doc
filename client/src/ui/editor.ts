import { defaultKeymap, history, historyKeymap } from '@codemirror/commands';
import {
  Annotation,
  Compartment,
  EditorState,
  StateEffect,
  StateField,
  Transaction,
  type Extension,
} from '@codemirror/state';
import { Decoration, EditorView, keymap, type DecorationSet } from '@codemirror/view';
import type { TextChange } from '../crdt/replica.ts';

/** Marks changes that did not come from this user, so that they are not sent back. */
const remote = Annotation.define<true>();

/**
 * Connects CodeMirror to a document. Offsets are the same on both sides only because a line break
 * is always exactly one "\n" in the editor.
 */
export class CollabEditor {
  readonly view: EditorView;
  private readonly access = new Compartment();
  private readonly onEdit: (changes: TextChange[]) => void;

  constructor(parent: HTMLElement, onEdit: (changes: TextChange[]) => void) {
    this.onEdit = onEdit;
    this.view = new EditorView({ parent, state: this.createState('', false) });
  }

  /** Replaces everything. Undo history is dropped, since it refers to the old document. */
  load(text: string): void {
    this.view.setState(this.createState(text, false));
  }

  applyRemote(changes: readonly TextChange[]): void {
    this.view.dispatch({
      changes: [...changes],
      annotations: [remote.of(true), Transaction.addToHistory.of(false)],
    });
  }

  setEditable(editable: boolean): void {
    if (editable === this.view.state.readOnly) {
      this.view.dispatch({ effects: this.access.reconfigure(accessTo(editable)) });
    }
  }

  /** While on, newly typed text is drawn in fresh ink. It dries when `dryInk` is called. */
  useFreshInk(fresh: boolean): void {
    if (this.view.state.field(freshInk).recording !== fresh) {
      this.view.dispatch({ effects: recordInk.of(fresh) });
    }
  }

  dryInk(): void {
    if (this.view.state.field(freshInk).marks.size > 0) {
      this.view.dispatch({ effects: dryInk.of(null) });
    }
  }

  destroy(): void {
    this.view.destroy();
  }

  private createState(text: string, editable: boolean): EditorState {
    return EditorState.create({
      doc: text,
      extensions: [
        // Without this, CodeMirror would also split at "\r", and "\r\n" would count as one.
        EditorState.lineSeparator.of('\n'),
        EditorView.clipboardInputFilter.of((input) => input.replace(/\r\n?/g, '\n')),
        this.access.of(accessTo(editable)),
        history(),
        keymap.of([...defaultKeymap, ...historyKeymap]),
        EditorView.lineWrapping,
        EditorView.contentAttributes.of({ 'aria-label': 'Document text', spellcheck: 'true' }),
        EditorView.updateListener.of((update) => {
          update.transactions.forEach((transaction) => this.onTransaction(transaction));
        }),
        freshInk,
      ],
    });
  }

  private onTransaction(transaction: Transaction): void {
    if (!transaction.docChanged || transaction.annotation(remote)) {
      return;
    }
    const changes = wholeCharacterChanges(transaction);
    this.onEdit(changes);
    if (changes.some(({ insert }) => insert.includes('�'))) {
      this.replaceBrokenCharacters();
    }
  }

  /** The document now holds U+FFFD wherever the editor has half a character. */
  private replaceBrokenCharacters(): void {
    const text = this.view.state.doc.toString();
    const fixed = text.toWellFormed();
    const changes: TextChange[] = [];
    for (let i = 0; i < text.length; i++) {
      if (text[i] !== fixed[i]) {
        changes.push({ from: i, to: i + 1, insert: fixed[i]! });
      }
    }
    if (changes.length > 0) {
      this.applyRemote(changes);
    }
  }
}

function accessTo(editable: boolean): Extension {
  return [EditorState.readOnly.of(!editable), EditorView.editable.of(editable)];
}

/**
 * An edit may replace half of a surrogate pair, for example when one emoji becomes another that
 * shares its first half. The document only knows whole characters, so such a change is widened.
 */
export function wholeCharacterChanges(transaction: Transaction): TextChange[] {
  const before = transaction.startState.doc;
  const after = transaction.newDoc;
  const splitsPair = (offset: number) =>
    offset > 0 && /^[\ud800-\udbff][\udc00-\udfff]$/.test(before.sliceString(offset - 1, offset + 1));

  const changes: TextChange[] = [];
  transaction.changes.iterChanges((from, to, fromAfter, toAfter) => {
    const left = splitsPair(from) ? 1 : 0;
    const right = splitsPair(to) ? 1 : 0;
    changes.push({
      from: from - left,
      to: to + right,
      insert: after.sliceString(fromAfter - left, toAfter + right).toWellFormed(),
    });
  });
  return changes;
}

const recordInk = StateEffect.define<boolean>();
const dryInk = StateEffect.define<null>();
const fresh = Decoration.mark({ class: 'fresh-ink', inclusive: true });

/** Text typed while offline, which nobody else can see yet. */
const freshInk = StateField.define<{ recording: boolean; marks: DecorationSet }>({
  create: () => ({ recording: false, marks: Decoration.none }),
  update(value, transaction) {
    let { recording } = value;
    let next = value.marks.map(transaction.changes);
    for (const effect of transaction.effects) {
      if (effect.is(recordInk)) {
        recording = effect.value;
      } else if (effect.is(dryInk)) {
        next = Decoration.none;
      }
    }
    if (recording && transaction.docChanged && !transaction.annotation(remote)) {
      transaction.changes.iterChanges((_from, _to, from, to) => {
        let covered = from === to;
        next.between(from, to, (start, end) => {
          covered ||= start <= from && end >= to;
        });
        if (!covered) {
          next = next.update({ add: [fresh.range(from, to)] });
        }
      });
    }
    const unchanged = next === value.marks && recording === value.recording;
    return unchanged ? value : { recording, marks: next };
  },
  provide: (field) => EditorView.decorations.from(field, ({ marks }) => marks),
});

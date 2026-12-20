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
import {
  Decoration,
  EditorView,
  WidgetType,
  keymap,
  type DecorationSet,
} from '@codemirror/view';
import type { TextChange } from '../crdt/replica.ts';
import type { RemoteSelection } from '../sync/presence.ts';

export interface EditorEvents {
  onEdit(changes: TextChange[]): void;
  /** The user moved the selection in a way that others cannot infer from their edits. */
  onSelection(anchor: number, head: number): void;
}

/** Marks changes that did not come from this user, so that they are not sent back. */
const remote = Annotation.define<true>();

/**
 * Connects CodeMirror to a document. Offsets are the same on both sides only because a line break
 * is always exactly one "\n" in the editor.
 */
export class CollabEditor {
  readonly view: EditorView;
  private readonly access = new Compartment();
  private readonly events: EditorEvents;

  constructor(parent: HTMLElement, events: EditorEvents) {
    this.events = events;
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

  /** Offsets refer to the current text; selections beyond its end are clamped. */
  showOthers(selections: readonly RemoteSelection[]): void {
    const length = this.view.state.doc.length;
    const ranges = selections.flatMap(({ session, name, anchor, head }) => {
      const color = colorOf(session);
      const [from, to] = [Math.min(anchor, head, length), Math.min(Math.max(anchor, head), length)];
      const caret = Decoration.widget({ widget: new Caret(name, color), side: 1 });
      const highlight = Decoration.mark({
        class: 'remote-selection',
        attributes: { style: `background-color: ${color}2e` },
      });
      return [
        ...(from < to ? [highlight.range(from, to)] : []),
        caret.range(Math.min(head, length)),
      ];
    });
    this.view.dispatch({ effects: setOthers.of(Decoration.set(ranges, true)) });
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
          this.reportSelection(update.transactions, update.state);
        }),
        freshInk,
        others,
      ],
    });
  }

  /** After typing with an empty selection, others already move the cursor along with the edit. */
  private reportSelection(transactions: readonly Transaction[], state: EditorState): void {
    const local = transactions.filter((transaction) => !transaction.annotation(remote));
    const moved = local.some((transaction) => transaction.selection || transaction.docChanged);
    const typed = local.some((transaction) => transaction.docChanged) && state.selection.main.empty;
    if (moved && !typed && !state.readOnly) {
      this.events.onSelection(state.selection.main.anchor, state.selection.main.head);
    }
  }

  private onTransaction(transaction: Transaction): void {
    if (!transaction.docChanged || transaction.annotation(remote)) {
      return;
    }
    const changes = wholeCharacterChanges(transaction);
    this.events.onEdit(changes);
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

/** Distinct from the ink colours, which mean saved and unsaved text. */
const COLORS = ['#c2410c', '#0f766e', '#7e22ce', '#be185d', '#4d7c0f', '#a16207'];

function colorOf(session: string): string {
  let hash = 0;
  for (const char of session) {
    hash = (hash * 31 + char.charCodeAt(0)) | 0;
  }
  return COLORS[Math.abs(hash) % COLORS.length]!;
}

class Caret extends WidgetType {
  constructor(
    private readonly name: string,
    private readonly color: string,
  ) {
    super();
  }

  override eq(other: Caret): boolean {
    return other.name === this.name && other.color === this.color;
  }

  toDOM(): HTMLElement {
    const caret = document.createElement('span');
    caret.className = 'remote-caret';
    caret.style.borderColor = this.color;
    const label = caret.appendChild(document.createElement('span'));
    label.className = 'remote-name';
    label.style.backgroundColor = this.color;
    label.textContent = this.name || 'Someone';
    return caret;
  }

  override ignoreEvent(): boolean {
    return true;
  }
}

const setOthers = StateEffect.define<DecorationSet>();

/** Mapped through every change, so that carets stay put between updates of their positions. */
const others = StateField.define<DecorationSet>({
  create: () => Decoration.none,
  update(value, transaction) {
    let next = value.map(transaction.changes);
    for (const effect of transaction.effects) {
      if (effect.is(setOthers)) {
        next = effect.value;
      }
    }
    return next;
  },
  provide: (field) => EditorView.decorations.from(field),
});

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

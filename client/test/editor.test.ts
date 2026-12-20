// @vitest-environment jsdom
import { redo, undo } from '@codemirror/commands';
import { afterEach, beforeEach, expect, it } from 'vitest';
import { Replica, type TextChange } from '../src/crdt/replica.ts';
import { CollabEditor } from '../src/ui/editor.ts';
import { randomEdit } from './editing.ts';
import { Random, randomSeed } from './random.ts';

const A = 'aaaaaaaa-0000-4000-8000-000000000000';
const B = 'bbbbbbbb-0000-4000-8000-000000000000';

let replica: Replica;
let editor: CollabEditor;
let edits: TextChange[][];
let selections: [number, number][];

beforeEach(() => {
  replica = new Replica(A);
  edits = [];
  selections = [];
  editor = new CollabEditor(document.body, {
    onSelection: (anchor, head) => selections.push([anchor, head]),
    onEdit: (changes) => {
      edits.push(changes);
      for (const { from, to, insert } of changes.toReversed()) {
        if (from < to) {
          replica.deleteLocal(from, to);
        }
        if (insert !== '') {
          replica.insertLocal(from, insert);
        }
      }
    },
  });
  editor.setEditable(true);
});

afterEach(() => editor.destroy());

function shown(): string {
  return editor.view.state.doc.toString();
}

/** As a browser does, this leaves the cursor after the typed text. */
function type(from: number, to: number, insert: string): void {
  editor.view.dispatch({
    changes: { from, to, insert },
    selection: { anchor: from + insert.length },
    userEvent: 'input.type',
  });
}

function freshText(): string {
  return [...editor.view.dom.querySelectorAll('.fresh-ink')].map((e) => e.textContent).join('|');
}

it('reports moves of the selection that typing does not explain', () => {
  type(0, 0, 'hello');
  editor.applyRemote([{ from: 0, to: 0, insert: '> ' }]);
  expect(selections).toEqual([]);
  editor.view.dispatch({ selection: { anchor: 2, head: 4 } });
  type(2, 4, 'X');
  editor.view.dispatch({ selection: { anchor: 0, head: 3 } });
  type(0, 3, '');
  expect(selections).toEqual([[2, 4], [0, 3]]);
});

it('draws others\' carets and selections and keeps them in place as text changes', () => {
  type(0, 0, 'hello world');
  editor.showOthers([
    { session: 'a', name: 'Asha', anchor: 6, head: 11 },
    { session: 'b', name: '', anchor: 50, head: 50 },
  ]);
  const names = [...document.querySelectorAll('.remote-name')].map((label) => label.textContent);
  expect(names).toEqual(['Asha', 'Someone']);
  expect(document.querySelector('.remote-selection')!.textContent).toBe('world');
  editor.applyRemote([{ from: 0, to: 0, insert: 'Oh, ' }]);
  expect(document.querySelector('.remote-selection')!.textContent).toBe('world');
  editor.showOthers([]);
  expect(document.querySelectorAll('.remote-caret')).toHaveLength(0);
});

it('reports local edits and does not report remote ones', () => {
  type(0, 0, 'ab');
  editor.applyRemote([{ from: 1, to: 1, insert: 'X' }, { from: 2, to: 2, insert: 'Y' }]);
  expect(shown()).toBe('aXbY');
  expect(edits).toEqual([[{ from: 0, to: 0, insert: 'ab' }]]);
});

it('counts a line break as one character, however it was written', () => {
  editor.load('a\r\nb');
  expect(editor.view.state.doc.length).toBe(4);
  editor.applyRemote([{ from: 4, to: 4, insert: '\r\n!' }]);
  expect(editor.view.state.doc.length).toBe(7);
  expect(shown()).toBe('a\r\nb\r\n!');
});

it('widens an edit that replaces half of an emoji', () => {
  type(0, 0, 'a👋b');
  const half = '👍'.slice(1);
  type(2, 3, half);
  expect(edits.at(-1)).toEqual([{ from: 1, to: 3, insert: '👍' }]);
  expect([shown(), replica.text()]).toEqual(['a👍b', 'a👍b']);
});

it('replaces half characters, which the document cannot hold', () => {
  type(0, 0, 'a\ud83db\udc4b');
  expect([shown(), replica.text()]).toEqual(['a�b�', 'a�b�']);
  type(0, 4, '👋');
  type(1, 2, '');
  expect([shown(), replica.text()]).toEqual(['�', '�']);
});

it('undoes only local edits, around remote ones', () => {
  type(0, 0, 'mine');
  editor.applyRemote([{ from: 0, to: 0, insert: 'theirs ' }]);
  replica = new Replica(A);
  replica.insertLocal(0, 'theirs mine');
  undo(editor.view);
  expect([shown(), replica.text()]).toEqual(['theirs ', 'theirs ']);
  undo(editor.view);
  expect(shown()).toBe('theirs ');
  redo(editor.view);
  expect([shown(), replica.text()]).toEqual(['theirs mine', 'theirs mine']);
});

it('is read-only until allowed, and forgets undo history on loading', () => {
  type(0, 0, 'old');
  editor.load('new');
  expect(editor.view.state.readOnly).toBe(true);
  expect(editor.view.contentDOM.getAttribute('contenteditable')).toBe('false');
  editor.setEditable(true);
  expect(editor.view.state.readOnly).toBe(false);
  undo(editor.view);
  expect(shown()).toBe('new');
});

it('shows text typed offline in fresh ink until it is saved', () => {
  type(0, 0, 'saved ');
  editor.useFreshInk(true);
  type(6, 6, 'on');
  type(8, 8, 'e');
  type(0, 0, 'two ');
  editor.applyRemote([{ from: 4, to: 4, insert: 'their ' }]);
  expect(freshText()).toContain('one');
  expect(freshText()).not.toContain('saved');
  editor.useFreshInk(false);
  expect(freshText()).toContain('one');
  editor.dryInk();
  expect(freshText()).toBe('');
});

it('stays equal to the replica through random local edits, undo and remote edits', () => {
  const seed = randomSeed();
  const random = new Random(seed);
  const other = new Replica(B);
  for (let step = 0; step < 3_000; step++) {
    const length = editor.view.state.doc.length;
    const action = random.next();
    if (action < 0.4) {
      const at = random.below(length + 1);
      // Deliberately ignores character boundaries, as a browser's own text diff does.
      type(at, Math.min(length, at + random.below(3)), random.text(2));
    } else if (action < 0.55) {
      (random.next() < 0.6 ? undo : redo)(editor.view);
    } else {
      // The other side writes concurrently: it never sees local edits.
      const { changes } = replica.receive([randomEdit(other, random)]);
      if (changes.length > 0) {
        editor.applyRemote(changes);
      }
    }
    expect(shown(), `seed ${seed}, step ${step}`).toBe(replica.text());
  }
});

import { expect, it } from 'vitest';
import type { SyncStatus } from '../src/sync/client.ts';
import { looksSame, problemText, statusText } from '../src/ui/statusText.ts';

const saved: SyncStatus = {
  connection: 'live',
  editable: true,
  pending: 0,
  storedHere: true,
  problem: null,
};

it('says "Saved" only when connected with nothing pending', () => {
  const connections = ['connecting', 'live', 'offline', 'stopped'] as const;
  for (const connection of connections) {
    for (const editable of [true, false]) {
      for (const pending of [0, 1]) {
        for (const storedHere of [true, false]) {
          const status = { connection, editable, pending, storedHere, problem: null };
          const isSaved = connection === 'live' && editable && pending === 0;
          expect(statusText(status) === 'Saved').toBe(isSaved);
        }
      }
    }
  }
});

it('says what happens to offline changes', () => {
  const offline = { ...saved, connection: 'offline', pending: 2 } as const;
  expect(statusText(offline)).toBe('Offline. 2 changes kept on this device');
  expect(statusText({ ...offline, pending: 1, storedHere: false })).toBe(
    'Offline. Keep this page open, or 1 change will be lost',
  );
});

it('treats further typing as no visible change while connected', () => {
  expect(looksSame({ ...saved, pending: 1 }, { ...saved, pending: 2 })).toBe(true);
  expect(looksSame(saved, { ...saved, pending: 1 })).toBe(false);
});

it('explains every problem', () => {
  expect(problemText(saved)).toBeNull();
  for (const problem of ['link-invalid', 'refused', 'bug'] as const) {
    expect(problemText({ ...saved, problem })).toMatch(/\.$/);
    expect(problemText({ ...saved, problem, pending: 3 })).toMatch(/3 changes|again after/);
  }
});

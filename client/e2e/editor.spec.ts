import { expect, test, type Browser, type Page } from '@playwright/test';
import { SyncClient, type Socket } from '../src/sync/client.ts';
import { randomOffset } from '../test/editing.ts';
import { MemoryCopy, MemoryOutbox } from '../test/fakeServer.ts';
import { Random, randomSeed } from '../test/random.ts';
import { Backend, SECOND_EDITOR_URL, SECOND_SERVER_URL, SERVER_URL } from './backend.ts';

const backend = new Backend();
const secondBackend = new Backend(SECOND_SERVER_URL);

test.beforeAll(() => Promise.all([backend.start(), secondBackend.start()]));
test.afterAll(() => Promise.all([backend.kill(), secondBackend.kill()]));

const editorOf = (page: Page) => page.getByRole('textbox', { name: 'Document text' });
const statusOf = (page: Page) => page.locator('header .status');

/** The document as a user would copy it, including parts scrolled out of view. */
function textOf(page: Page): Promise<string> {
  return page.evaluate(() => {
    const content = document.querySelector('.cm-content') as unknown as {
      cmTile: { view: { state: { doc: { toString(): string } } } };
    };
    return content.cmTile.view.state.doc.toString();
  });
}

/**
 * Each user has a separate browser profile, so nothing is shared except through the server.
 *
 * @param editor where the editor is served; each address talks to a different server instance
 */
async function openAs(browser: Browser, token: string, editor?: string): Promise<Page> {
  const context = await browser.newContext({ permissions: ['clipboard-read', 'clipboard-write'] });
  const page = await context.newPage();
  page.on('pageerror', (error) => {
    throw error;
  });
  await page.goto(editor ? `${editor}/#${token}` : `/#${token}`);
  await expect(statusOf(page)).toHaveText('Saved');
  return page;
}

async function openTwo(browser: Browser): Promise<[Page, Page]> {
  const token = await backend.createDocument();
  return [await openAs(browser, token), await openAs(browser, await backend.invite(token))];
}

async function expectSame(...pages: Page[]): Promise<string> {
  for (const page of pages) {
    await expect(statusOf(page)).toHaveText('Saved');
  }
  await expect
    .poll(async () => new Set(await Promise.all(pages.map(textOf))).size, 'all pages agree')
    .toBe(1);
  return textOf(pages[0]!);
}

test('two people create, share and write a document at the same time', async ({ browser, page }) => {
  await page.context().grantPermissions(['clipboard-read', 'clipboard-write']);
  await page.goto('/');
  await page.getByLabel('What are you writing?').fill('Été 👋');
  await page.getByRole('button', { name: 'Create document' }).click();
  await expect(page.getByRole('heading', { name: 'Été 👋' })).toBeVisible();

  await page.getByRole('button', { name: 'Share' }).click();
  const link = await page.getByLabel(/Anyone with this link/).inputValue();
  expect(link).not.toBe(page.url());
  await page.getByRole('button', { name: 'Copy link' }).click();
  await expect(page.getByText('Copied')).toBeVisible();
  expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(link);
  await page.keyboard.press('Escape');
  await expect(page.locator('.share-panel')).toHaveCount(0);
  const other = await openAs(browser, new URL(link).hash.slice(1));
  await expect(other.getByRole('heading', { name: 'Été 👋' })).toBeVisible();

  await Promise.all([
    editorOf(page).pressSequentially('The quick brown fox 👋\n', { delay: 10 }),
    editorOf(other).pressSequentially('jumps over 語 नि\n', { delay: 10 }),
  ]);
  const text = await expectSame(page, other);
  expect([...text].toSorted()).toEqual(
    [...'The quick brown fox 👋\njumps over 語 नि\n'].toSorted(),
  );

  await page.reload();
  expect(await expectSame(page, other)).toBe(text);
});

test('people on different server instances see each other type at once', async ({ browser }) => {
  const token = await backend.createDocument();
  const a = await openAs(browser, token);
  const b = await openAs(browser, await backend.invite(token), SECOND_EDITOR_URL);
  await editorOf(a).pressSequentially('Typed on one instance. ');
  await expect.poll(() => textOf(b), { timeout: 2_000 }).toBe('Typed on one instance. ');
  await editorOf(b).click();
  await b.keyboard.press('ControlOrMeta+End');
  await b.keyboard.type('Read on the other.');
  expect(await expectSame(a, b)).toBe('Typed on one instance. Read on the other.');

  await secondBackend.kill();
  await a.keyboard.type(' Then one instance crashed.');
  await secondBackend.start();
  expect(await expectSame(a, b)).toContain('Then one instance crashed.');
});

test('someone offline while the log was compacted catches up from a snapshot', async ({ browser }) => {
  const token = await backend.createDocument();
  const away = await openAs(browser, token);
  const present = await openAs(browser, await backend.invite(token), SECOND_EDITOR_URL);
  const received: string[] = [];
  away.on('websocket', (socket) => socket.on('framereceived', ({ payload }) => {
    received.push(String(payload));
  }));
  await editorOf(away).pressSequentially('Before. ');
  await expectSame(away, present);

  await backend.kill();
  await away.keyboard.type('Offline. ');
  await editorOf(present).click();
  await present.keyboard.press('ControlOrMeta+End');
  // Rows are deleted only once a second snapshot exists, so the typing comes in two bursts, each
  // followed by several compaction rounds (every 200 ms).
  for (let burst = 0; burst < 2; burst++) {
    for (let i = 0; i < 2; i++) {
      await present.keyboard.type('Forty characters typed one by one here. ');
    }
    await expect(statusOf(present)).toHaveText('Saved');
    await present.waitForTimeout(1_000);
  }
  await backend.start();

  const text = await expectSame(away, present);
  expect(text).toContain('Offline. ');
  expect(text.match(/Forty/g)).toHaveLength(4);
  expect(received.some((frame) => frame.startsWith('{"type":"snapshot"'))).toBe(true);
});

/** The text before the caret of `name` in its line, as another user's page draws it. */
function textBeforeCaret(page: Page, name: string): Promise<string | null> {
  return page.evaluate((wanted) => {
    const label = [...document.querySelectorAll('.remote-name')].find((each) => each.textContent === wanted);
    const caret = label?.parentElement;
    const line = caret?.closest('.cm-line');
    if (!caret || !line) {
      return null;
    }
    const range = document.createRange();
    range.setStart(line, 0);
    range.setEndBefore(caret);
    return range.toString();
  }, name);
}

test('people see where the others are, also on another instance', async ({ browser }) => {
  const token = await backend.createDocument();
  const asha = await openAs(browser, token);
  const ben = await openAs(browser, await backend.invite(token), SECOND_EDITOR_URL);
  await asha.getByPlaceholder('Your name').fill('Asha');
  await editorOf(asha).pressSequentially('Hello there');
  await expectSame(asha, ben);

  await editorOf(asha).click();
  await asha.keyboard.press('ControlOrMeta+Home');
  await asha.keyboard.press('ArrowRight');
  await expect.poll(() => textBeforeCaret(ben, 'Asha')).toBe('H');

  // Typing sends no presence; Ben's page moves Asha's caret along with her edit.
  await asha.keyboard.type('ey');
  await expect.poll(() => textBeforeCaret(ben, 'Asha')).toBe('Hey');
  await asha.keyboard.down('Shift');
  await asha.keyboard.press('ArrowRight');
  await asha.keyboard.press('ArrowRight');
  await asha.keyboard.up('Shift');
  await expect(ben.locator('.remote-selection')).toHaveText('el');

  await asha.close();
  await expect(ben.locator('.remote-caret')).toHaveCount(0);
});

test('the cursor stays with its text while someone else writes before it', async ({ browser }) => {
  const [a, b] = await openTwo(browser);
  await editorOf(a).pressSequentially('end');
  await expectSame(a, b);
  await editorOf(b).pressSequentially('start ');
  await expectSame(a, b);
  await a.keyboard.type('!');
  expect(await expectSame(a, b)).toBe('start end!');
  await a.keyboard.press('ControlOrMeta+z');
  await a.keyboard.press('ControlOrMeta+z');
  expect(await expectSame(a, b)).toBe('start ');
});

test('writing continues while the server is down, even across a reload', async ({ browser }) => {
  const [a, b] = await openTwo(browser);
  await editorOf(a).pressSequentially('Together. ');
  await expectSame(a, b);
  // The copy on this device is written at most every 2 seconds.
  await a.waitForTimeout(2_500);

  await backend.kill();
  await expect(statusOf(a)).toHaveText('Offline. You can keep writing');
  await a.keyboard.type('From A. ');
  await b.keyboard.press('Tab');
  await editorOf(b).click();
  await b.keyboard.press('ControlOrMeta+End');
  await b.keyboard.type('From B. ');
  await expect(statusOf(a)).toHaveText('Offline. 8 changes kept on this device');
  await expect(a.locator('.cm-content .fresh-ink')).toHaveText('From A. ');

  await a.reload();
  await expect(statusOf(a)).toHaveText('Offline. 8 changes kept on this device');
  expect(await textOf(a)).toBe('Together. From A. ');
  await editorOf(a).click();
  await a.keyboard.press('ControlOrMeta+End');
  await a.keyboard.type('Reloaded. ');

  await backend.start();
  const text = await expectSame(a, b);
  expect(['Together. From A. Reloaded. From B. ', 'Together. From B. From A. Reloaded. ']).toContain(
    text,
  );
  await expect(b.locator('.cm-content .fresh-ink')).toHaveCount(0);
});

test('a large paste with every kind of line break arrives intact', async ({ browser }) => {
  const [a, b] = await openTwo(browser);
  const pasted = 'one\r\ntwo\rthree\n👋 "quoted" \\ \u0001\n'.repeat(5_000);
  await a.evaluate((text) => navigator.clipboard.writeText(text), pasted);
  await editorOf(a).click();
  await a.keyboard.press('ControlOrMeta+v');
  const text = await expectSame(a, b);
  expect(text).toBe(pasted.replace(/\r\n?/g, '\n'));

  await editorOf(b).click();
  await b.keyboard.press('ControlOrMeta+a');
  await b.keyboard.press('Delete');
  expect(await expectSame(a, b)).toBe('');
});

for (const where of ['in the same line', 'in another line']) {
  test(`an input method is not interrupted by writing ${where}`, async ({ browser }) => {
    const [a, b] = await openTwo(browser);
    await editorOf(a).pressSequentially('first\nsecond ');
    await expectSame(a, b);
    const input = await a.context().newCDPSession(a);
    const compose = (text: string) =>
      input.send('Input.imeSetComposition', {
        text,
        selectionStart: text.length,
        selectionEnd: text.length,
      });
    await compose('に');
    await compose('にほ');
    await editorOf(b).click();
    await b.keyboard.press('ControlOrMeta+Home');
    if (where === 'in the same line') {
      await b.keyboard.press('ArrowDown');
    }
    await b.keyboard.type('XY');
    await expect.poll(() => textOf(a)).toContain('XY');
    await compose('にほん');
    await input.send('Input.insertText', { text: '日本' });
    await a.keyboard.type('!');
    expect(await expectSame(a, b)).toBe(
      where === 'in the same line' ? 'first\nXYsecond 日本!' : 'XYfirst\nsecond 日本!',
    );
  });
}

test('the share panel fits on a phone', async ({ browser }) => {
  const page = await openAs(browser, await backend.createDocument('A title that is too long for it'));
  await page.setViewportSize({ width: 360, height: 640 });
  await page.getByRole('button', { name: 'Share' }).click();
  const box = await page.locator('.share-panel').boundingBox();
  expect(box!.x).toBeGreaterThanOrEqual(0);
  expect(box!.x + box!.width).toBeLessThanOrEqual(360);
});

test('an invalid link is explained', async ({ page }) => {
  await page.goto('/#00000000-0000-4000-8000-000000000000.x.1.x');
  await expect(page.getByRole('alert')).toContainText('This link is not valid, or it has expired');
  await expect(editorOf(page)).toHaveAttribute('contenteditable', 'false');
});

test('20 writers on two instances, with lost connections and a crash, converge', async ({ browser }) => {
  test.setTimeout(120_000);
  const seed = randomSeed();
  const random = new Random(seed);
  const token = await backend.createDocument();
  const watcher = await openAs(browser, token);

  const writers = await Promise.all(
    Array.from({ length: 20 }, async () => {
      let socket: WebSocket;
      const client = new SyncClient({
        token: await backend.invite(token),
        outbox: new MemoryOutbox(),
        copy: new MemoryCopy(),
        listener: { onLoad() {}, onRemoteChanges() {}, onStatus() {} },
        // Like a load balancer that may send each reconnection to either instance.
        connect: () =>
          (socket = new WebSocket(`${random.pick([SERVER_URL, SECOND_SERVER_URL])}/ws`)) as Socket,
      });
      await client.start();
      return { client, drop: () => socket.close() };
    }),
  );
  await expect.poll(() => writers.every(({ client }) => client.status.editable)).toBe(true);

  for (let step = 0; step < 4_000; step++) {
    const { client, drop } = random.pick(writers);
    if (random.next() < 0.01) {
      drop();
    }
    const text = client.text();
    const from = randomOffset(text, random);
    const deleted = random.next() < 0.3 ? [...text.slice(from, from + 20)].slice(0, 10).join('') : '';
    client.edit([{ from, to: from + deleted.length, insert: random.text(5) }]);
    if (step === 2_000) {
      await backend.kill();
      void backend.start();
    }
    if (step % 10 === 0) {
      await new Promise((resolve) => setTimeout(resolve, 5));
    }
  }

  await expect
    .poll(() => writers.every(({ client }) => client.status.connection === 'live' && client.status.pending === 0), {
      message: `all writers are synced, seed ${seed}`,
      timeout: 60_000,
    })
    .toBe(true);
  const reference = await openAs(browser, token);
  const text = await expectSame(watcher, reference);
  await expect
    .poll(() => writers.filter(({ client }) => client.text() !== text).length, `seed ${seed}`)
    .toBe(0);
  expect(text.length).toBeGreaterThan(1_000);
  writers.forEach(({ client }) => client.stop());
});

import { defineConfig } from '@playwright/test';
import { EDITOR_URL, INSTANCES } from './e2e/backend.ts';

/** Needs the packaged server, the built client, and PostgreSQL and Redis from compose.yaml. */
export default defineConfig({
  testDir: 'e2e',
  timeout: 60_000,
  expect: { timeout: 15_000 },
  workers: 1,
  forbidOnly: !!process.env.CI,
  use: { baseURL: EDITOR_URL, channel: 'chrome', trace: 'retain-on-failure' },
  webServer: INSTANCES.map(({ server, editor, editorPort }) => ({
    // Two previews of one project are deliberate here.
    command: `npx vite preview --port ${editorPort} --bypass-lock`,
    url: editor,
    // The proxy reports every attempt to reach a server that a test has killed.
    stderr: 'ignore' as const,
    env: { COLLAB_SERVER: server },
  })),
});

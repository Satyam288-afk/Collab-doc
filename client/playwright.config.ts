import { defineConfig } from '@playwright/test';
import { EDITOR_PORT, EDITOR_URL, SERVER_URL } from './e2e/backend.ts';

/** Needs the packaged server, the built client and the database from compose.yaml. */
export default defineConfig({
  testDir: 'e2e',
  timeout: 60_000,
  expect: { timeout: 15_000 },
  workers: 1,
  forbidOnly: !!process.env.CI,
  use: { baseURL: EDITOR_URL, channel: 'chrome', trace: 'retain-on-failure' },
  webServer: {
    command: `npx vite preview --port ${EDITOR_PORT}`,
    url: EDITOR_URL,
    // The proxy reports every attempt to reach a server that a test has killed.
    stderr: 'ignore',
    env: { COLLAB_SERVER: SERVER_URL },
  },
});

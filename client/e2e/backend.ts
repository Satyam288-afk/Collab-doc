import { spawn, type ChildProcess } from 'node:child_process';
import { once } from 'node:events';
import { fileURLToPath } from 'node:url';

/** Not the usual ports, so that tests can run next to a development server. */
const SERVER_PORT = 18_080;
export const EDITOR_PORT = 15_173;
export const SERVER_URL = `http://localhost:${SERVER_PORT}`;
export const EDITOR_URL = `http://localhost:${EDITOR_PORT}`;

const JAR = fileURLToPath(
  new URL('../../server/target/server-0.1.0-SNAPSHOT.jar', import.meta.url),
);

/** A real server process, which tests can kill and start again. */
export class Backend {
  private process: ChildProcess | null = null;

  async start(): Promise<void> {
    const child = spawn('java', ['-jar', JAR, `--server.port=${SERVER_PORT}`], {
      env: {
        ...process.env,
        COLLAB_TOKEN_SECRET: 'only-for-tests-and-at-least-32-bytes-long',
        COLLAB_ALLOWED_ORIGINS: EDITOR_URL,
      },
      stdio: ['ignore', 'ignore', 'inherit'],
    });
    this.process = child;
    const deadline = Date.now() + 45_000;
    while (!(await this.answers())) {
      if (child.exitCode !== null || Date.now() > deadline) {
        throw new Error('the server did not start; is it packaged, and is the database running?');
      }
      await new Promise((resolve) => setTimeout(resolve, 100));
    }
  }

  private async answers(): Promise<boolean> {
    return fetch(SERVER_URL).then(
      () => true,
      () => false,
    );
  }

  /** Like a crash: the process gets no chance to finish anything. */
  async kill(): Promise<void> {
    const child = this.process;
    this.process = null;
    if (child && child.exitCode === null) {
      child.kill('SIGKILL');
      await once(child, 'exit');
    }
  }

  async createDocument(title = 'Test'): Promise<string> {
    const response = await fetch(`${SERVER_URL}/api/documents`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ title }),
    });
    return (await response.json()).token;
  }

  async invite(token: string): Promise<string> {
    const response = await fetch(`${SERVER_URL}/api/documents/${token.split('.')[0]}/tokens`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${token}` },
    });
    return (await response.json()).token;
  }
}

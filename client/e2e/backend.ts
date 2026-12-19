import { spawn, type ChildProcess } from 'node:child_process';
import { once } from 'node:events';
import { fileURLToPath } from 'node:url';

/**
 * Two server instances, each with its own copy of the editor in front, as behind a load balancer
 * that sends different people to different instances. Not the usual ports, so that tests can run
 * next to a development server.
 */
export const INSTANCES = [
  { server: 'http://localhost:18080', editorPort: 15_173 },
  { server: 'http://localhost:18081', editorPort: 15_174 },
].map(({ server, editorPort }) => ({
  server,
  editorPort,
  editor: `http://localhost:${editorPort}`,
}));
export const [SERVER_URL, SECOND_SERVER_URL] = INSTANCES.map((instance) => instance.server) as [
  string,
  string,
];
export const [EDITOR_URL, SECOND_EDITOR_URL] = INSTANCES.map((instance) => instance.editor) as [
  string,
  string,
];
const REDIS_URL = 'redis://localhost:63799';

const JAR = fileURLToPath(
  new URL('../../server/target/server-0.1.0-SNAPSHOT.jar', import.meta.url),
);

/** A real server process, which tests can kill and start again. */
export class Backend {
  private process: ChildProcess | null = null;
  private readonly url: string;

  constructor(url = SERVER_URL) {
    this.url = url;
  }

  async start(): Promise<void> {
    const port = new URL(this.url).port;
    // Compacts far more often than in production, so that every test also crosses snapshots.
    const settings = [
      `--server.port=${port}`,
      '--collab.snapshot-every=50',
      '--collab.retained-operations=10',
      '--collab.compaction-interval=200ms',
    ];
    const child = spawn('java', ['-jar', JAR, ...settings], {
      env: {
        ...process.env,
        COLLAB_TOKEN_SECRET: 'only-for-tests-and-at-least-32-bytes-long',
        COLLAB_ALLOWED_ORIGINS: INSTANCES.map((instance) => instance.editor).join(','),
        COLLAB_REDIS_URL: REDIS_URL,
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
    return fetch(this.url).then(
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
    const response = await fetch(`${this.url}/api/documents`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ title }),
    });
    return (await response.json()).token;
  }

  async invite(token: string): Promise<string> {
    const response = await fetch(`${this.url}/api/documents/${token.split('.')[0]}/tokens`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${token}` },
    });
    return (await response.json()).token;
  }
}

import { encodeHello } from '../src/sync/wire.ts';
import { connect } from './headless.ts';

/**
 * An editor that types like the others but does not apply what they write. One laptop cannot run
 * 200 full replicas that each apply 1,000 operations per second, but the server cannot tell the
 * difference: it receives the same operations and sends this connection every message.
 *
 * It types at the end of its own text, so its operations are valid without the others'.
 */
export class Writer {
  readonly replica = crypto.randomUUID();
  private readonly socket;
  private seq = 0;
  private counter = 0;
  private last: number | null = null;
  private live = false;
  private closed = false;
  private stored = 0;

  private readonly onStored: (seq: number) => void;

  /** @param onStored called with the operation number each time the server returns one of ours */
  constructor(server: string, token: string, delayMs: number, onStored: (seq: number) => void) {
    this.onStored = onStored;
    this.socket = connect(`${server.replace(/^http/, 'ws')}/ws`, delayMs);
    this.socket.onopen = () => this.socket.send(encodeHello(token, 0, 0));
    this.socket.onclose = () => (this.closed = true);
    this.socket.onmessage = ({ data }) => this.onMessage(data);
  }

  get status(): { live: boolean; closed: boolean; pending: number } {
    return { live: this.live, closed: this.closed, pending: this.seq - this.stored };
  }

  /** Returns the operation number. */
  type(): number {
    const backspace = this.last !== null && Math.random() < 0.1;
    const operation = backspace
      ? { type: 'delete', ranges: [[this.last, 0, 1]] }
      : { type: 'insert', id: [++this.counter, 0], origin: this.last === null ? null : [this.last, 0], text: 'x' };
    if (!backspace) {
      this.last = this.counter;
    }
    this.seq++;
    this.socket.send(JSON.stringify({ type: 'ops', replicas: [this.replica], ops: [{ by: 0, seq: this.seq, ...operation }] }));
    return this.seq;
  }

  /** Reads every message, but parses only those that contain one of its own operations. */
  private onMessage(data: string): void {
    if (data.startsWith('{"type":"ready"')) {
      this.live = true;
      return;
    }
    if (!data.includes(this.replica)) {
      return;
    }
    const message = JSON.parse(data);
    if (message.type !== 'ops') {
      return;
    }
    const own = message.replicas.indexOf(this.replica);
    for (const op of message.ops) {
      if (op.by === own) {
        this.stored = op.seq;
        this.onStored(op.seq);
      }
    }
  }

  stop(): void {
    this.socket.close();
  }
}

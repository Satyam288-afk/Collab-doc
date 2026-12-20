import { useEffect, useRef, useState } from 'react';
import { SyncClient, type Socket, type SyncStatus } from '../sync/client.ts';
import { IndexedDbCopy, IndexedDbOutbox } from '../sync/outbox.ts';
import { readTitle } from './api.ts';
import { CollabEditor } from './editor.ts';
import { ShareButton } from './ShareButton.tsx';
import { looksSame, problemText, statusText } from './statusText.ts';

const OPENING: SyncStatus = {
  connection: 'connecting',
  editable: false,
  pending: 0,
  storedHere: true,
  problem: null,
};

const NAME_KEY = 'collab:name';

export function DocumentPage({ token }: { token: string }) {
  const parent = useRef<HTMLDivElement>(null);
  const opened = useRef<OpenDocument | null>(null);
  const [status, setStatus] = useState(OPENING);
  const [name, setName] = useState(() => localStorage.getItem(NAME_KEY) ?? '');
  const title = useTitle(token);

  useEffect(() => {
    const onStatus = (next: SyncStatus) =>
      setStatus((shown) => (looksSame(shown, next) ? shown : next));
    const savedName = localStorage.getItem(NAME_KEY) ?? '';
    const handle = openDocument(token, parent.current!, savedName, onStatus);
    opened.current = handle;
    return () => {
      opened.current = null;
      handle.close();
    };
  }, [token]);

  function rename(next: string) {
    setName(next);
    localStorage.setItem(NAME_KEY, next);
    opened.current?.rename(next);
  }

  const problem = problemText(status);
  return (
    <div className="document">
      <header>
        <h1>{title ?? ' '}</h1>
        <label className="name">
          <span>Your name</span>
          <input
            value={name}
            onChange={(event) => rename(event.target.value)}
            placeholder="Your name"
            maxLength={40}
            autoComplete="name"
          />
        </label>
        <StatusLine status={status} />
        {status.problem === null && <ShareButton token={token} />}
      </header>
      {problem && (
        <div role="alert" className="problem">
          <p>{problem}</p>
          {status.problem === 'bug' && (
            <button onClick={() => location.reload()}>Reload the page</button>
          )}
          {status.problem === 'refused' && status.pending > 0 && (
            <button onClick={() => discardAndReload(token)}>Discard unsaved changes</button>
          )}
        </div>
      )}
      <main ref={parent} className="sheet" />
    </div>
  );
}

interface OpenDocument {
  rename(name: string): void;
  close(): void;
}

/** Runs one document outside React, so that typing never waits for a render. */
function openDocument(
  token: string,
  parent: HTMLElement,
  initialName: string,
  onStatus: (status: SyncStatus) => void,
): OpenDocument {
  let name = initialName;
  let frame = 0;
  const showOthers = () => {
    frame ||= requestAnimationFrame(() => {
      frame = 0;
      editor.showOthers(client.remoteSelections());
    });
  };
  const editor = new CollabEditor(parent, {
    onEdit: (changes) => client.edit(changes),
    onSelection: (anchor, head) => client.setPresence(name, anchor, head),
  });
  const client = new SyncClient({
    token,
    outbox: new IndexedDbOutbox(token),
    copy: new IndexedDbCopy(token),
    connect: () => new WebSocket(`${location.origin.replace(/^http/, 'ws')}/ws`) as Socket,
    listener: {
      onLoad: (text) => {
        editor.load(text);
        showOthers();
      },
      onPresence: showOthers,
      onRemoteChanges: (changes) => {
        editor.applyRemote(changes);
        if (editor.view.state.doc.length !== client.length) {
          throw new Error('the editor no longer shows the document');
        }
      },
      onStatus: (status) => {
        editor.setEditable(status.editable);
        editor.useFreshInk(status.connection !== 'live');
        if (status.pending === 0) {
          editor.dryInk();
        }
        onStatus(status);
      },
    },
  });
  void client.start();

  const wake = () => {
    if (document.visibilityState === 'visible') {
      client.wake();
    }
  };
  const warnIfLost = (event: BeforeUnloadEvent) => {
    const { pending, storedHere } = client.status;
    if (pending > 0 && !storedHere) {
      event.preventDefault();
    }
  };
  window.addEventListener('online', wake);
  document.addEventListener('visibilitychange', wake);
  window.addEventListener('beforeunload', warnIfLost);
  return {
    rename(next) {
      name = next;
      const { anchor, head } = editor.view.state.selection.main;
      client.setPresence(name, anchor, head);
    },
    close() {
      cancelAnimationFrame(frame);
      window.removeEventListener('online', wake);
      document.removeEventListener('visibilitychange', wake);
      window.removeEventListener('beforeunload', warnIfLost);
      client.stop();
      editor.destroy();
    },
  };
}

async function discardAndReload(token: string): Promise<void> {
  await new IndexedDbOutbox(token).clear();
  location.reload();
}

function useTitle(token: string): string | null {
  const [title, setTitle] = useState<string | null>(null);
  useEffect(() => {
    let current = true;
    readTitle(token)
      .catch(() => 'Document')
      .then((read) => {
        if (current) {
          setTitle(read);
          document.title = read;
        }
      });
    return () => {
      current = false;
    };
  }, [token]);
  return title;
}

const SETTLE_MS = 400;

/** "Saving…" shows at once, but "Saved" waits a moment, so that it does not flicker while typing. */
function StatusLine({ status }: { status: SyncStatus }) {
  const saving = status.connection === 'live' && status.pending > 0;
  const [settled, setSettled] = useState(true);
  useEffect(() => {
    if (saving) {
      setSettled(false);
      return undefined;
    }
    const timer = setTimeout(() => setSettled(true), SETTLE_MS);
    return () => clearTimeout(timer);
  }, [saving]);

  const text = statusText(status);
  return (
    <p role="status" className="status" data-connection={status.connection}>
      {text === 'Saved' && !settled ? 'Saving…' : text}
    </p>
  );
}

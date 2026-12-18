import { useEffect, useState, type SubmitEvent } from 'react';
import { createDocument } from './api.ts';

export function HomePage() {
  const [title, setTitle] = useState('');
  const [state, setState] = useState<'idle' | 'creating' | 'failed'>('idle');

  useEffect(() => {
    document.title = 'New document';
  }, []);

  async function submit(event: SubmitEvent) {
    event.preventDefault();
    setState('creating');
    try {
      const { token } = await createDocument(title.trim());
      location.hash = token;
    } catch {
      setState('failed');
    }
  }

  return (
    <main className="home">
      <form onSubmit={submit}>
        <label htmlFor="title">What are you writing?</label>
        <input
          id="title"
          value={title}
          onChange={(event) => setTitle(event.target.value)}
          placeholder="Minutes, 17 December"
          maxLength={200}
          pattern=".*\S.*"
          required
          autoFocus
          autoComplete="off"
        />
        <button disabled={state === 'creating'}>Create document</button>
        {state === 'failed' && (
          <p role="alert" className="error">
            The document was not created, because the server did not answer. Try again.
          </p>
        )}
      </form>
      <p className="explanation">
        Share the link, and everyone who has it can write at the same time. If your connection
        drops, keep going: <span className="fresh-ink">blue text</span> is still only on your
        device, and it turns black once it is saved.
      </p>
    </main>
  );
}

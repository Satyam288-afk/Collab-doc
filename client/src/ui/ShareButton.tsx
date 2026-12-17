import { useState } from 'react';
import { invite, linkTo } from './api.ts';

/** Copying is a second click, because browsers allow it only right after one. */
export function ShareButton({ token }: { token: string }) {
  const [link, setLink] = useState<string | null>(null);
  const [message, setMessage] = useState('');

  async function open() {
    setMessage('');
    try {
      setLink(linkTo((await invite(token)).token));
    } catch {
      setMessage('No link was created, because the server did not answer. Try again.');
    }
  }

  function close() {
    setLink(null);
    setMessage('');
  }

  async function copy(text: string) {
    try {
      await navigator.clipboard.writeText(text);
      setMessage('Copied');
    } catch {
      setMessage('Your browser did not allow copying. Select the link and copy it yourself.');
    }
  }

  return (
    <div className="share" onKeyDown={(event) => event.key === 'Escape' && close()}>
      <button onClick={() => (link ? close() : open())} aria-expanded={link !== null}>
        Share
      </button>
      {(link || message) && (
        <div className="share-panel">
          {link && (
            <>
              <label htmlFor="link">Anyone with this link can read and edit</label>
              <input
                id="link"
                readOnly
                autoFocus
                value={link}
                onFocus={(event) => event.target.select()}
              />
              <button onClick={() => copy(link)}>Copy link</button>
            </>
          )}
          <p role="status">{message}</p>
        </div>
      )}
    </div>
  );
}

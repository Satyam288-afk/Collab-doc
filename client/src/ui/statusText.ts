import type { SyncStatus } from '../sync/client.ts';

const count = (n: number) => (n === 1 ? '1 change' : `${n} changes`);

/** "Saved" may appear only if the server has confirmed everything and is still connected. */
export function statusText(status: SyncStatus): string {
  const { connection, editable, pending, storedHere } = status;
  if (connection === 'stopped') {
    return 'Editing has stopped';
  }
  if (!editable) {
    if (connection === 'connecting') {
      return 'Opening…';
    }
    const kept = pending > 0 && storedHere ? ` ${count(pending)} kept on this device.` : '';
    return `Cannot reach the server.${kept} Trying again…`;
  }
  if (connection === 'live') {
    return pending === 0 ? 'Saved' : 'Saving…';
  }
  if (connection === 'connecting') {
    // Opened from this device's copy, and not yet in touch with the server.
    return pending === 0 ? 'Connecting…' : `Connecting. ${count(pending)} kept on this device`;
  }
  if (pending === 0) {
    return 'Offline. You can keep writing';
  }
  return storedHere
    ? `Offline. ${count(pending)} kept on this device`
    : `Offline. Keep this page open, or ${count(pending)} will be lost`;
}

/** Whether both read the same on screen, so that typing does not render anything. */
export function looksSame(a: SyncStatus, b: SyncStatus): boolean {
  return statusText(a) === statusText(b) && a.problem === b.problem && a.editable === b.editable;
}

export function problemText({ problem, pending }: SyncStatus): string | null {
  const unsaved = pending === 0 ? '' : ` ${count(pending)} made here ${pending === 1 ? 'was' : 'were'} not saved.`;
  switch (problem) {
    case 'link-invalid':
      return `This link is not valid, or it has expired. Ask someone who has the document for a new one.${unsaved}`;
    case 'refused':
      return `The server cannot accept the latest changes from this device.${unsaved} Copy any text you need before you discard them.`;
    case 'bug':
      return `This page and the server disagree, so editing has stopped. Reload the page to continue.${unsaved && ' Changes made here are sent again after you reload.'}`;
    case null:
      return null;
  }
}

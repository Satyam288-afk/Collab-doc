export interface Access {
  readonly documentId: string;
  readonly token: string;
}

export function createDocument(title: string): Promise<Access> {
  return request('/api/documents', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ title }),
  });
}

/** Creates access for one more person. Each person needs a token of their own. */
export function invite(token: string): Promise<Access> {
  return request(`/api/documents/${documentIdOf(token)}/tokens`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${token}` },
  });
}

export async function readTitle(token: string): Promise<string> {
  const { title } = await request<{ title: string }>(`/api/documents/${documentIdOf(token)}`, {
    headers: { Authorization: `Bearer ${token}` },
  });
  return title;
}

/** The token goes after "#", which browsers never send to a server. */
export function linkTo(token: string): string {
  return `${location.origin}/#${token}`;
}

function documentIdOf(token: string): string {
  return encodeURIComponent(token.split('.')[0]!);
}

async function request<T>(path: string, options: RequestInit): Promise<T> {
  const response = await fetch(path, options);
  if (!response.ok) {
    throw new Error(`${path} answered ${response.status}`);
  }
  return response.json();
}

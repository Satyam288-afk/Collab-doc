import '@fontsource-variable/literata/wght.css';
import './styles.css';
import { StrictMode, useSyncExternalStore } from 'react';
import { createRoot } from 'react-dom/client';
import { DocumentPage } from './DocumentPage.tsx';
import { HomePage } from './HomePage.tsx';

function subscribeToHash(onChange: () => void): () => void {
  window.addEventListener('hashchange', onChange);
  return () => window.removeEventListener('hashchange', onChange);
}

function App() {
  const token = useSyncExternalStore(subscribeToHash, () => location.hash.slice(1));
  return token === '' ? <HomePage /> : <DocumentPage key={token} token={token} />;
}

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <App />
  </StrictMode>,
);

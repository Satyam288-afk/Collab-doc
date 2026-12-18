import react from '@vitejs/plugin-react';
import { defineConfig } from 'vitest/config';

const server = process.env.COLLAB_SERVER ?? 'http://localhost:8080';
const proxy = {
  '/api': server,
  '/ws': { target: server, ws: true },
};

export default defineConfig({
  plugins: [react()],
  server: { port: 5173, strictPort: true, proxy },
  preview: { port: 5173, strictPort: true, proxy },
  build: { chunkSizeWarningLimit: 600 },
  test: {
    include: ['test/**/*.test.ts'],
    coverage: {
      include: ['src/crdt/**', 'src/sync/**'],
      thresholds: { lines: 90, branches: 90 },
    },
  },
});

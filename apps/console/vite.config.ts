import react from '@vitejs/plugin-react';
import { defineConfig } from 'vitest/config';

// Served by the appliance's Caddy at /console/ under `default-src 'self'` (deploy/caddy-routes.caddy):
// no inline scripts or styles, no data: fonts, nothing from another origin.
export default defineConfig({
  base: '/console/',
  plugins: [react()],
  build: { target: 'es2022', assetsInlineLimit: 0, modulePreload: { polyfill: false }, chunkSizeWarningLimit: 1200 },
  worker: { format: 'es' },
  server: {
    port: 5180,
    // `npm run dev` against a running stack or `npm run demo`: RSCRIBE_SERVER=http://localhost:8088
    proxy: Object.fromEntries(['/api', '/auth'].map((p) => [p, { target: process.env.RSCRIBE_SERVER ?? 'http://localhost:5190', changeOrigin: false }])),
  },
  test: { environment: 'jsdom', include: ['test/**/*.test.{ts,tsx}'] },
});

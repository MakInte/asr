// A real Chromium against the demo server. CHROMIUM names the binary; Playwright downloads nothing.
import { existsSync } from 'node:fs';
import { chromium } from 'playwright-core';
import { start } from '../demo/serve.mjs';

const BINARY = process.env.CHROMIUM ?? ['/Applications/Chromium.app/Contents/MacOS/Chromium', '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', '/usr/bin/google-chrome', '/usr/bin/chromium'].find(existsSync);

/** A clean browser that notes page errors, CSP violations and any request that leaves `origin`. */
export async function launch(origin, viewport = { width: 1440, height: 900 }) {
  const browser = await chromium.launch({ executablePath: BINARY, args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader', '--ignore-gpu-blocklist'] });
  const context = await browser.newContext({ viewport, timezoneId: 'America/Los_Angeles', locale: 'en-US' });
  const page = await context.newPage();
  const trouble = [], foreign = [];
  context.on('request', (r) => { const u = new URL(r.url()); if (!['blob:', 'data:'].includes(u.protocol) && u.origin !== origin) foreign.push(r.url()); });
  page.on('console', (m) => { if (m.type() === 'error') trouble.push(m.text()); });
  page.on('pageerror', (e) => trouble.push(String(e)));
  /** Moves inside the app, so the in-memory sign-in stays. */
  const go = async (path) => { await page.evaluate((p) => { history.pushState(null, '', `/console${p}`); dispatchEvent(new PopStateEvent('popstate')); }, path); };
  return { browser, page, trouble, foreign, go };
}

/** The demo server and a browser signed in to it. Requests that match `hold` wait until release(). */
export async function open({ role, viewport, refused, prepare, hold } = {}) {
  const demo = await start({ role });
  prepare?.(demo.world);
  const t = await launch(demo.url, viewport);
  let release = () => {};
  if (hold) { const held = new Promise((r) => { release = r; }); await t.page.route(hold, async (r) => { await held; await r.continue().catch(() => {}); }); }
  await t.page.goto(`${demo.url}/console/`);
  await t.page.getByRole('button', { name: 'Sign in' }).click();
  if (!refused) await t.page.getByRole('heading', { name: 'Ops Map' }).waitFor();
  return { ...t, demo, release, close: async () => { await t.browser.close(); await demo.close(); } };
}

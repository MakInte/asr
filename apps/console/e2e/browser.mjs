// A real browser against the demo server: Chromium, where CHROMIUM names the binary and Playwright downloads nothing.
// BROWSER=firefox or webkit runs the others, after `npx playwright-core install firefox webkit`.
import { existsSync } from 'node:fs';
import { chromium, firefox, webkit } from 'playwright-core';
import { start } from '../demo/serve.mjs';

const BINARY = process.env.CHROMIUM ?? ['/Applications/Chromium.app/Contents/MacOS/Chromium', '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', '/usr/bin/google-chrome', '/usr/bin/chromium'].find(existsSync);

const launchers = {
  chromium: () => chromium.launch({ executablePath: BINARY, args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader', '--ignore-gpu-blocklist'] }),
  firefox: () => firefox.launch({ firefoxUserPrefs: { 'webgl.force-enabled': true } }),
  webkit: () => webkit.launch(),
};

/** A clean browser that notes page errors, CSP violations and any request that leaves `origin`. */
export async function launch(origin, viewport = { width: 1440, height: 900 }) {
  const browser = await launchers[process.env.BROWSER ?? 'chromium']();
  const context = await browser.newContext({ viewport, timezoneId: 'America/Los_Angeles', locale: 'en-US' });
  const page = await context.newPage();
  const trouble = [], foreign = [];
  context.on('request', (r) => { const u = new URL(r.url()); if (!['blob:', 'data:'].includes(u.protocol) && u.origin !== origin) foreign.push(r.url()); });
  // Taking a picture, Playwright adds a style element, and WebKit reports that the CSP refused it.
  let shooting = false;
  if (process.env.BROWSER === 'webkit') { const shoot = page.screenshot.bind(page); page.screenshot = async (o) => { shooting = true; try { return await shoot(o); } finally { shooting = false; } }; }
  page.on('console', (m) => { if (m.type() === 'error' && !(shooting && m.text().startsWith('Refused to apply a stylesheet'))) trouble.push(m.text()); });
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

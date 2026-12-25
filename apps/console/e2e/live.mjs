// The console against a real server: signs in through Keycloak and opens every screen.
//   RSCRIBE_SERVER=http://localhost:8088 RSCRIBE_USER=supervisor RSCRIBE_PASSWORD=… node e2e/live.mjs
// Prints what went wrong (page errors, CSP, failed requests); exits 1 if anything did. Leaves pictures in e2e/shots/live-*.png.
import { mkdirSync } from 'node:fs';
import { launch } from './browser.mjs';

const { RSCRIBE_SERVER: server = 'http://localhost:8088', RSCRIBE_USER: user = 'supervisor', RSCRIBE_PASSWORD: password = '' } = process.env;
const dir = process.env.SHOTS ?? new URL('shots/', import.meta.url).pathname;
mkdirSync(dir, { recursive: true });
const { browser, page, trouble, foreign, go } = await launch(server);
const failed = [];
// Part of signing in: the first call learns the server's DPoP nonce, and a new browser is not registered yet.
const EXPECTED = /"code":"(use_dpop_nonce|device_key_unknown)"/;
page.on('response', async (r) => { if (r.status() < 400) return; const body = await r.text().catch(() => ''); if (!EXPECTED.test(body)) failed.push(`${r.status()} ${r.request().method()} ${r.url().replace(server, '')} ${body.slice(0, 300)}`); });
let screens = 0;
const took = {};
try {
  await page.goto(`${server}/console/`);
  await page.getByRole('button', { name: 'Sign in' }).click();
  await page.locator('#username').fill(user);
  if (!(await page.locator('#password').isVisible())) await page.locator('#kc-login').click(); // name first, then password
  await page.locator('#password').fill(password);
  await page.locator('#kc-login').click();
  const ops = page.getByRole('heading', { name: 'Ops Map' }), first = page.getByLabel('Browser name');
  await ops.or(first).waitFor({ timeout: 20_000 });
  if (await first.isVisible()) { await first.fill('Live check'); await page.getByRole('button', { name: 'Continue' }).click(); await ops.waitFor(); }
  for (const path of (process.argv[2] ?? '/,/crews,/kpis,/areas,/patrol,/browsers').split(',')) {
    await go(path);
    await page.waitForTimeout(600);
    // A screen that never finishes loading is trouble; how long each took is printed.
    const since = Date.now(), loading = page.getByText(/^Loading\b/).filter({ visible: true });
    while (await loading.count() && Date.now() - since < 15_000) await page.waitForTimeout(100);
    if (await loading.count()) trouble.push(`${path}: still "${await loading.first().innerText()}" after 15 s`);
    took[path] = 600 + Date.now() - since;
    await page.waitForTimeout(700); // the map's tiles
    await page.screenshot({ path: `${dir}live-${path.replace(/\W+/g, '-').replace(/^-/, '') || 'ops'}.png` });
    screens++;
  }
} catch (e) { trouble.push(`${page.url()}: ${e.message.split('\n')[0]}`); await page.screenshot({ path: `${dir}live-stopped.png` }); }
await browser.close();
const errors = trouble.filter((x) => !x.startsWith('Failed to load resource')); // those are in "failed", with their answer
console.log(JSON.stringify({ screens, slow: Object.fromEntries(Object.entries(took).filter(([, ms]) => ms > 1500)), trouble: errors, foreign, failed }, null, 1));
process.exit(errors.length || foreign.length || failed.length ? 1 : 0);

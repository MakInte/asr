// The ops map's outside layers and its timeline: scouters, aerial pictures with a swipe, public figures, faults over time.
import assert from 'node:assert/strict';
import { it } from 'node:test';
import { button, dir, page, start, t, until } from './flow.mjs';

const region = (name) => page.getByRole('region', { name });
const sw = (name) => page.getByRole('switch', { name });
const ready = async () => { await region('Operations map').locator('canvas').waitFor(); await page.waitForTimeout(1200); };
const shot = (name) => page.screenshot({ path: `${dir}${name}.png`, animations: 'disabled' });
const pin = (name) => region('Operations map').getByRole('button', { name });

it('shows scouters with how old their place is, and goes to and from the roster', async () => {
  await start({ role: 'dispatcher' });
  await t.go('/');
  await ready();
  assert.equal(await sw('Scouters').getAttribute('aria-checked'), 'true', 'on for a dispatcher');
  const pins = pin(/, (live|last report), /);
  await pins.first().waitFor();
  await pin(/^T\. Brooks, .*last report, 4\dm ago/).waitFor();
  await shot('scouters');
  await t.go('/roster');
  await page.getByRole('link', { name: 'Show on map: T. Brooks' }).click();
  await until(() => new URL(page.url()).searchParams.get('scouter'), 'the scouter in the address');
  await ready();
  await pin(/^T\. Brooks, /).click();
  await until(() => new URL(page.url()).pathname === '/console/roster', 'the roster');
  await page.locator('tr[aria-current=true]').filter({ hasText: 'T. Brooks' }).waitFor();
});

it('puts an aerial picture under the network and swipes between two', async () => {
  await start();
  await t.go('/');
  await ready();
  await page.getByLabel('Aerial imagery').selectOption({ label: 'Summer 2025 (Jun 12, 2025)' });
  await page.getByText('Imagery Jun 12, 2025: USGS The National Map (demo)').waitFor();
  await page.getByLabel('Swipe to compare with').selectOption({ label: 'After the gale (Dec 20, 2026)' });
  const line = page.getByRole('slider', { name: /^Swipe between Summer 2025 and After the gale/ });
  await line.waitFor();
  await page.waitForTimeout(1500);
  await shot('swipe');
  assert.ok(t.demo.log.requests.some((r) => /imagery\/img-20250612/.test(r)) && t.demo.log.requests.some((r) => /imagery\/img-20261220/.test(r)));
  // Moving the line must change the strip it crossed and leave the far left alone.
  const c = await region('Operations map').locator('canvas').boundingBox(), h = 300, y = c.y + c.height - h - 40;
  const clip = async (x, w) => (await page.screenshot({ clip: { x, y, width: w, height: h }, animations: 'disabled' })).toString('base64');
  const mid = c.x + c.width / 2, crossed = [mid + 40, 60], still = [mid - 160, 60];
  const before = [await clip(...crossed), await clip(...still)];
  const b = await line.boundingBox();
  await page.mouse.move(b.x + b.width / 2, b.y + b.height / 2); await page.mouse.down(); await page.mouse.move(mid + 200, b.y + b.height / 2, { steps: 5 }); await page.mouse.up();
  await page.waitForTimeout(400);
  assert.notEqual(await clip(...crossed), before[0], 'the crossed strip shows the other picture');
  assert.equal(await clip(...still), before[1], 'the left stays as it was');
  const v = Number(await line.getAttribute('aria-valuenow'));
  await line.press('ArrowLeft');
  assert.equal(Number(await line.getAttribute('aria-valuenow')), v - 2);
  await page.getByLabel('Aerial imagery').selectOption('');
  await line.waitFor({ state: 'detached' });
});

it('calls public figures estimates and credits them', async () => {
  await start();
  await t.go('/');
  await ready();
  await sw('Customers, public estimate').click();
  await page.getByText(/These are not your customer counts/).waitFor();
  await until(() => t.demo.log.requests.some((r) => r.includes('/tiles/public_customer_estimate/')), 'its tiles');
  await page.getByText(/^Source: U\.S\. Census Bureau; EAGLE-I/).waitFor();
  await page.waitForTimeout(800);
  await shot('public-estimate');
  await sw('Customers, public estimate').click();
  await sw('Outage history').click();
  await until(() => t.demo.log.requests.some((r) => r.includes('/tiles/outage_history/')), 'its tiles');
  await page.getByText(/Hours without power for each customer/).waitFor();
  await page.waitForTimeout(800);
  await shot('outage-history');
});

it('narrows the map and the queue to a stretch of the timeline', async () => {
  await start();
  await t.go('/');
  await ready();
  const faults = pin(/^FLT-|fault/i), all = await faults.count();
  await button('Show the timeline').click();
  const strip = region('Timeline'), chart = strip.getByRole('img', { name: /faults, at most/ });
  await chart.waitFor();
  await shot('timeline-all');
  const b = await chart.boundingBox();
  await page.mouse.move(b.x + b.width * 0.3, b.y + 20); await page.mouse.down(); await page.mouse.move(b.x + b.width * 0.6, b.y + 20, { steps: 6 }); await page.mouse.up();
  await until(() => new URL(page.url()).searchParams.get('time'), 'the time in the address');
  const said = await strip.getByRole('status').textContent(), n = Number(said.match(/has (\d+) faults? and/)[1]), filed = Number(said.match(/(\d+) faults? filed/)[1]);
  const [from, to] = new URL(page.url()).searchParams.get('time').split('~').map(Date.parse);
  const inside = t.demo.world.faults.filter((f) => f.storm_event_id === t.demo.world.storm && Date.parse(f.created_at) >= from && Date.parse(f.created_at) < to);
  assert.equal(filed, inside.length, 'counts every fault filed then');
  const open = inside.filter((f) => !['verified', 'cancelled', 'duplicate'].includes(f.status));
  assert.ok(n > 0 && n <= open.length, `${n} on the map of ${open.length} open`);
  assert.ok(await faults.count() < all, 'fewer pins');
  await shot('timeline');
  await strip.getByRole('slider', { name: /^End/ }).press('ArrowLeft');
  await until(() => Date.parse(new URL(page.url()).searchParams.get('time').split('~')[1]) < to, 'an earlier end');
  const link = new URL(page.url());
  await t.go('/crews');
  await strip.waitFor({ state: 'detached' });
  await t.go(`/${link.search}`);
  await strip.getByRole('status').filter({ hasText: 'from then' }).waitFor();
  await button('Close timeline').click();
  await until(() => !new URL(page.url()).searchParams.get('time'), 'the time gone');
});

it('asks for the storm\'s data once, and shows no zero before it has it', async () => {
  // The queue is held back; everything else answers at once.
  await start({ hold: /\/api\/v1\/queue(\?|$)/ });
  const chip = page.getByText(/^ACTIVE REPORTS/), queue = page.getByRole('region', { name: 'Fault queue' });
  await until(async () => /\d/.test(await chip.innerText()), 'the reports');
  await queue.getByText('Loading the queue…').waitFor();
  assert.equal(await queue.getByText('—', { exact: true }).count(), 1, 'the count is not zero while loading');
  t.release();
  await queue.getByText('Loading the queue…').waitFor({ state: 'detached' });
  for (const path of ['/queue', '/attention', '/work-orders', '/patrol-zones', '/fault-summaries/areas']) {
    assert.equal(t.demo.log.requests.filter((r) => r === `GET ${path}`).length, 1, `${path} was asked for more than once`);
    assert.ok(t.demo.log.queries.find(([p]) => p === path)?.[1].has('storm_event_id'), path);
  }
});

it('says when there are more faults than pins', async () => {
  await start({ prepare: (w) => { const f = w.faults.find((x) => x.status === 'reported'); for (let i = 0; i < 320; i++) w.faults.push({ ...f, id: `flt_${(9000 + i).toString(16).padStart(32, '0')}` }); } });
  await page.getByText(/^Only the 300 most urgent of 3\d\d faults are pinned\./).waitFor();
  await page.getByRole('group', { name: 'Severity' }).getByRole('button', { name: 'Adv' }).click();
  await page.getByText(/faults are pinned/).waitFor({ state: 'detached' });
});

// What people do with the console. Each test starts from a fresh invented storm.
import assert from 'node:assert/strict';
import { afterEach, beforeEach, it } from 'node:test';
import { mkdirSync } from 'node:fs';
import { flt, rpt } from '../demo/world.mjs';
import { open } from './browser.mjs';

const dir = new URL('shots/', import.meta.url).pathname;
mkdirSync(dir, { recursive: true });
let t, page;
const start = async (o) => { t = await open(o); page = t.page; page.setDefaultTimeout(8000); };
const button = (name, within = page) => within.getByRole('button', { name });
const wrote = (method, path) => t.demo.log.writes.filter((w) => w.method === method && path.test(w.path));
const until = async (f, what) => { for (let i = 0; i < 80; i++) { const v = await f(); if (v) return v; await page.waitForTimeout(100); } assert.fail(`never happened: ${what}`); };
const fault = (n) => t.demo.world.faults.find((f) => f.id === flt(n));
beforeEach(() => { t = null; });
afterEach(async () => { const p = t?.demo.log.problems ?? []; await t?.close(); assert.deepEqual(p, [], 'the API contract'); });

it('dispatches a crew to a fault', async () => {
  await start();
  await t.go(`/?fault=${flt(409)}`);
  await button('Dispatch crew').click();
  const box = page.getByRole('dialog');
  await box.getByText('Crew 5').first().click();
  await box.getByLabel('Dispatch note').fill('Bay 2 is energized');
  await page.screenshot({ path: `${dir}dispatch.png` });
  await button(/Confirm Dispatch/, box).click();
  await box.waitFor({ state: 'detached' });
  const [{ body }] = wrote('POST', /^\/work-orders$/);
  assert.equal(t.demo.world.crews.find((c) => c.id === body.crew_id).name, 'Crew 5');
  assert.deepEqual([body.flag_ids, body.note, body.priority, fault(409).status], [[flt(409)], 'Bay 2 is energized', 1, 'assigned']);
});

it('asks before filing a fault that may already be known, and links it', async () => {
  await start();
  await t.go('/');
  const pin = await page.getByRole('button', { name: /^FLT-0409,/ }).boundingBox();
  await button('File fault').click();
  await page.mouse.click(pin.x + pin.width / 2, pin.y + pin.height / 2); // on its pin: pins let the click through while placing
  const box = page.getByRole('dialog');
  await box.getByLabel('What is wrong').selectOption('voltage_sag');
  await button('File fault', box).click();
  await box.getByText(/existing faults? close by/).waitFor();
  await page.screenshot({ path: `${dir}duplicate.png` });
  await button('Link to FLT-0409', box).click();
  await until(() => wrote('POST', /^\/fault-links$/).length === 1, 'the link');
  assert.equal(wrote('POST', /^\/hazard-flags$/).at(-1).body.confirm_new, true);
  assert.equal(wrote('POST', /^\/fault-links$/)[0].body.b, flt(409));
});

it('signs the checklist, then verifies', async () => {
  await start();
  await t.go(`/faults/${flt(405)}/closeout`);
  const verify = button('Verify & Re-energize');
  await verify.waitFor();
  assert.equal(await verify.isDisabled(), true);
  for (const box of await page.getByRole('checkbox').all()) await box.check();
  await page.getByLabel(/Insulation test/).fill('2.4');
  await page.getByLabel(/Clamp torque/).fill('60');
  assert.equal(await verify.isDisabled(), true, 'a torque outside its limits');
  await page.getByLabel(/Clamp torque/).fill('45');
  await verify.click();
  await until(() => fault(405).status === 'verified', 'verified');
  assert.equal(wrote('POST', /^\/sign-offs$/).length, 1);
});

it('verifies without a checklist only when none is set up and the server allows it', async () => {
  await start();
  t.demo.world.checklist = null;
  await t.go(`/faults/${flt(405)}/closeout`);
  await page.getByText(/No safe-to-re-energize checklist is set up/).waitFor();
  await button('Verify & Re-energize').click();
  await page.getByText('The closeout checklist must be signed first.').waitFor();
  assert.equal(fault(405).status, 'remediated');
  t.demo.world.checklistRequired = false;
  await button('Verify & Re-energize').click();
  await until(() => fault(405).status === 'verified', 'verified');
  assert.equal(wrote('POST', /^\/sign-offs$/).length, 0);
});

it('says what needs attention and why, and takes you to it', async () => {
  await start();
  await t.go('/');
  const list = page.getByRole('region', { name: 'Needs attention' }), queue = page.getByRole('region', { name: 'Fault queue' });
  await list.getByText(/^No update from Crew 6 since it got the work order 170 min ago/).waitFor();
  assert.deepEqual(await list.getByRole('listitem').locator('button:first-child').first().allInnerTexts(), ['Fault cluster · CKT-14A']);
  assert.equal(await list.getByRole('listitem').count(), 4);
  // Picking one clears a filter that would hide it.
  await page.getByLabel('Crew', { exact: true }).selectOption('silent');
  await until(async () => (await queue.getByRole('listitem').count()) === 1, 'one fault with a silent crew');
  await list.getByRole('button', { name: 'FLT-0413' }).last().click();
  await page.getByRole('heading', { name: 'Wire down' }).waitFor();
  assert.equal(await page.getByLabel('Crew', { exact: true }).inputValue(), '');
  // Sending a crew takes the fault off the list.
  await button('Dispatch', list).click();
  const box = page.getByRole('dialog');
  await box.getByText('Crew 5').first().click();
  await button(/Confirm Dispatch/, box).click();
  await until(async () => (await list.getByText(/^No crew for/).count()) === 0, 'off the list');
  assert.equal(fault(413).status, 'assigned');
});

it('filters the queue to faults with no crew, and groups it by feeder', async () => {
  await start();
  await t.go('/');
  const queue = page.getByRole('region', { name: 'Fault queue' });
  await page.getByLabel('Crew', { exact: true }).selectOption('none');
  await until(async () => (await queue.getByText('No crew yet').count()) === (await queue.getByRole('listitem').count()) && (await queue.getByRole('listitem').count()) > 0, 'only faults with no crew');
  await page.getByLabel('Group the queue').selectOption('feeder');
  const feeder = queue.getByRole('region', { name: 'CKT-14A' });
  await feeder.waitFor();
  assert.equal(await feeder.getByRole('listitem').count(), 4);
  await page.getByLabel('Crew', { exact: true }).selectOption('');
  await queue.getByRole('region', { name: 'No known feeder' }).waitFor();
  await page.screenshot({ path: `${dir}grouped.png` });
});

it('sums up the storm, and every line leads to its records', async () => {
  await start();
  await t.go('/digest');
  const now = page.getByRole('region', { name: 'Open Now' });
  const before = await now.getByText(/open: /).innerText();
  fault(413).status = 'verified'; t.demo.say('hazard_flag');
  await until(async () => (await now.getByText(/open: /).innerText()) !== before, 'the digest follows the storm');
  await page.getByRole('group', { name: 'Changes in the last' }).getByRole('button', { name: '4 h', exact: true }).click();
  await page.getByText(/in the last 4 h\.$/).first().waitFor();
  await page.getByRole('region', { name: 'Reports to Confirm' }).getByRole('link').first().click();
  await until(async () => /\/reports\/rpt_/.test(page.url()), 'the report');
  await page.goBack();
  await now.getByRole('link').first().click();
  await page.getByRole('region', { name: /^Fault FLT-/ }).waitFor();
});

it('shows an AI draft of the digest as a draft, and says when it is out of date', async () => {
  await start();
  await t.go('/digest');
  const card = page.getByRole('region', { name: 'Draft Summary' });
  await card.getByRole('button', { name: 'Write a draft' }).click();
  await card.getByText('Writing…').waitFor();
  await card.getByText('Check it against the lines below').waitFor();
  assert.equal(await card.getByText('AI draft', { exact: true }).count(), 1);
  assert.equal(await card.getByRole('button').count(), 0); // nothing changed, so there is nothing to write
  await card.getByRole('link', { name: 'Open Now 1' }).click();
  await until(() => page.evaluate(() => document.activeElement?.id === 'line-open.total'), 'the line the sentence is made from');
  await page.screenshot({ path: `${dir}draft.png`, fullPage: true });
  fault(413).status = 'verified'; t.demo.say('hazard_flag');
  await card.getByText('Out of date').waitFor();
  t.demo.world.draftFails = 'busy';
  await card.getByRole('button', { name: 'Write a new draft' }).click();
  await card.getByText('Reports were being processed the whole time').waitFor();
  t.demo.world.draftOff = true; t.demo.say('hazard_flag');
  await card.waitFor({ state: 'detached' });
  await page.getByRole('region', { name: 'Open Now' }).waitFor();
});

it('still dispatches when the attention list cannot be read', async () => {
  await start();
  await page.route('**/api/v1/attention*', (r) => r.fulfill({ status: 500, contentType: 'application/problem+json', body: '{"code":"internal","title":"down"}' }));
  await page.reload(); // the first read came before the route
  await button('Sign in').click();
  await page.getByRole('heading', { name: 'Ops Map' }).waitFor();
  await t.go(`/?fault=${flt(409)}`);
  await page.getByRole('region', { name: 'Needs attention' }).getByRole('alert').waitFor();
  await button('Dispatch crew').click();
  await page.getByRole('dialog').getByText('Crew 5').first().waitFor();
});

it('says so when there are no crews to send', async () => {
  await start({ prepare: (w) => { w.crews.length = 0; } });
  await t.go(`/?fault=${flt(409)}`);
  await button('Dispatch crew').click();
  const box = page.getByRole('dialog');
  await box.getByText(/^No crews/).waitFor();
  assert.equal(await button(/Confirm Dispatch/, box).isDisabled(), true);
});

it('tells a field worker the console is not for them, and signs them out', async () => {
  t = await open({ role: 'worker', refused: true });
  page = t.page;
  await page.getByLabel('Browser name').fill('Desk 4');
  await button('Continue').click();
  await button('Sign out').waitFor();
  assert.ok(!t.demo.log.requests.some((r) => /\/queue|\/reports/.test(r)), 'asked for what it may not read');
});

it('sends a repair back to its crew', async () => {
  await start();
  await t.go(`/faults/${flt(405)}/closeout`);
  await button(/^Reject to/).click();
  await page.getByRole('dialog').getByRole('textbox').fill('Clamp is loose');
  await button('Send back', page.getByRole('dialog')).click();
  await until(() => fault(405).status === 'in_progress', 'sent back');
});

it('assigns a patrol zone, clears an alert, and draws a zone', async () => {
  await start();
  await t.go('/patrol');
  await page.locator('select').filter({ hasText: 'Choose a crew' }).selectOption({ label: 'Crew 5' });
  await page.getByRole('button', { name: 'Assign', exact: true }).click();
  await until(() => t.demo.world.zones[2].status === 'assigned', 'assigned');
  await button('Mark Cleared').first().click();
  await until(() => t.demo.world.alerts.some((a) => a.status === 'cleared'), 'cleared');
  await button('+ Draw Zone').click();
  for (const [x, y] of [[500, 700], [700, 700], [600, 820]]) { await page.mouse.click(x, y); await page.waitForTimeout(400); }
  await page.getByLabel(/name/i).last().fill('Wharf Row');
  await button(/Save|Create/).click();
  await until(() => wrote('POST', /^\/patrol-zones$/).length === 1, 'the zone');
  const ring = wrote('POST', /^\/patrol-zones$/)[0].body.geometry.coordinates[0];
  assert.deepEqual([ring.length, ring[0]], [4, ring.at(-1)]);
});

it('removes another browser', async () => {
  await start();
  await t.go('/browsers');
  await button('Remove').click();
  await until(() => wrote('DELETE', /^\/web-keys\//).length === 1 || t.demo.world.keys.some((k) => k.revoked_at), 'removed');
});

it('shows a dispatcher only what the role allows', async () => {
  await start({ role: 'dispatcher' });
  await t.go(`/?fault=${flt(409)}`);
  await page.getByRole('heading', { name: 'Voltage sag' }).first().waitFor();
  assert.equal(await button('Dispatch crew').count(), 0);
  await t.go(`/reports/${rpt(409)}`);
  await page.getByText('Field Observation').waitFor();
  assert.ok(!t.demo.log.requests.some((r) => /\/kpis|\/audio/.test(r)), 'asked for what it may not read');
});

it('changes on screen when the server says so', async () => {
  await start();
  await t.go('/');
  await page.getByText('Phase B sagging at Pier 4 transformer bay 2.').first().waitFor();
  fault(409).note = 'Bushing B is on fire.';
  t.demo.say('hazard_flag');
  await page.getByText('Bushing B is on fire.').first().waitFor();
});

it('searches, says why each result is there, and opens a fault the queue does not list', async () => {
  await start();
  await t.go('/');
  await page.getByRole('link', { name: 'Search' }).click();
  const box = page.getByRole('searchbox');
  await box.fill('phase');
  await box.press('Enter');
  const results = page.getByRole('region', { name: 'Results' });
  await results.getByText('Matched: The words').first().waitFor();
  assert.ok((await results.locator('mark').allTextContents()).every((x) => /^phase/i.test(x)));
  assert.match(page.url(), /\?q=phase/);
  await page.goBack(); await page.goForward();
  await results.getByRole('listitem').first().waitFor();

  t.demo.world.meaning = false;
  const shut = t.demo.world.faults.find((f) => f.status === 'verified');
  await box.fill(`flt-${shut.id.slice(-4)}`);
  await button('Search').click();
  await results.getByText('Matched: Its number').waitFor();
  await results.getByText(/Searched by words only/).waitFor();
  await results.getByRole('listitem').first().getByRole('heading').getByRole('link').click();
  await page.getByRole('region', { name: `Fault FLT-${shut.id.slice(-4).toUpperCase()}` }).waitFor();
});

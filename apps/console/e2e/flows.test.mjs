// What people do with the console. Each test starts from a fresh invented storm.
import assert from 'node:assert/strict';
import { it } from 'node:test';
import { readFileSync } from 'node:fs';
import { flt, rpt } from '../demo/world.mjs';
import { button, dir, fault, page, start, t, until, wrote } from './flow.mjs';

it('dispatches a crew to a fault', async () => {
  await start();
  await t.go(`/?fault=${flt(409)}`);
  await button('Dispatch crew').click();
  const box = page.getByRole('dialog');
  await box.getByText('Crew 5').first().click();
  await box.getByLabel('Dispatch note').fill('Bay 2 is energized');
  await page.screenshot({ path: `${dir}dispatch.png`, animations: 'disabled' });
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
  await page.screenshot({ path: `${dir}duplicate.png`, animations: 'disabled' });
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
  await page.screenshot({ path: `${dir}grouped.png`, animations: 'disabled' });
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
  await start({ role: 'worker', refused: true });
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
  await page.getByRole('button', { name: 'Remove', exact: true }).click();
  await until(() => wrote('DELETE', /^\/web-keys\//).length === 1 || t.demo.world.keys.some((k) => k.revoked_at), 'removed');
});

it('keeps a key for each person who shares this browser', async () => {
  const key = () => page.evaluate(() => new Promise((done) => { const o = indexedDB.open('rscribe-console'); o.onsuccess = () => { const r = o.result.transaction('keys').objectStore('keys').get('dpop'); r.onsuccess = async () => { const { x } = await crypto.subtle.exportKey('jwk', r.result.publicKey); o.result.close(); done(x); }; }; }));
  const handOver = async (person) => {
    await button(/^Your account|Supervisor/).first().click();
    await button('Sign out').click();
    await button('Sign in').waitFor();
    t.demo.world.signsIn = person;
    await button('Sign in').click();
    await page.getByRole('heading', { name: 'Ops Map' }).waitFor();
    return key();
  };
  await start();
  const me = t.demo.world.signsIn, mine = await key();
  const theirs = await handOver('the-next-shift');
  assert.notEqual(theirs, mine);
  assert.equal(await handOver(me), mine, 'the first person has their own key back');
  assert.equal(await handOver('the-next-shift'), theirs);

  // Leaving a browser for good withdraws the key here too.
  await t.go('/browsers');
  await button('Remove and sign out').click();
  await button('Sign in').waitFor();
  assert.equal(wrote('DELETE', /^\/web-keys\//).length, 1);
  await button('Sign in').click();
  await page.getByRole('heading', { name: 'Ops Map' }).waitFor();
  assert.ok(![mine, theirs].includes(await key()), 'a new key after that');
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

it('shows the feed as it happens, filters it and keeps the filter', async () => {
  await start();
  await t.go('/feed');
  const list = page.getByRole('region', { name: 'Feed items' }), rows = list.getByRole('listitem');
  await list.getByText('Two voltage sags 78 ft apart may be the same fault').waitFor();
  t.demo.world.addFeed('scouter_state', 'S. Kim is on a job', { severity: 'info', user: t.demo.world.scouters[3].user_id });
  await rows.first().getByText('S. Kim is on a job').waitFor();
  await button('Show older').click();
  await until(async () => (await rows.count()) > 51, 'older items');
  await page.getByLabel('Least severity').selectOption('critical');
  await until(async () => (await rows.getByText('critical', { exact: true }).count()) === (await rows.count()) && (await rows.count()) > 0, 'only critical items');
  await button('Save this filter').click();
  const box = page.getByRole('dialog');
  await box.getByLabel('Name').fill('Critical near the pier');
  await button('Save', box).click();
  await box.getByText('You already have a filter with that name.').waitFor();
  await box.getByLabel('Name').fill('Critical only');
  await button('Save', box).click();
  await box.waitFor({ state: 'detached' });
  assert.deepEqual(wrote('POST', /^\/feed-filters$/).at(-1).body, { name: 'Critical only', rule: { min_severity: 'critical' } });
  await button('Edit “Critical only”').click();
  await button('Delete filter', page.getByRole('dialog')).click();
  await until(() => t.demo.world.filters.length === 1, 'deleted');
});

it('makes a work order, changes only what was edited, and moves it on', async () => {
  await start();
  await t.go('/orders');
  await button('New work order').click();
  let box = page.getByRole('dialog');
  await box.getByLabel(/FLT-0413/).check();
  await button('Create', box).click();
  await page.getByText('No crew yet').first().waitFor();
  await button('Change').click();
  box = page.getByRole('dialog');
  await box.getByLabel('Crew').selectOption({ label: 'Crew 5' });
  await button('Save', box).click();
  await box.waitFor({ state: 'detached' });
  assert.deepEqual(wrote('PATCH', /^\/work-orders\//).at(-1).body, { crew_id: t.demo.world.crewId(5) });
  await button('Work started').click();
  await page.getByRole('dialog').getByLabel('Reason (optional)').fill('Crew called in');
  await button('Work started', page.getByRole('dialog')).click();
  await page.getByText('Status: Assigned → In progress').waitFor();
  await page.getByText('Reason: Crew called in').waitFor();
  await page.screenshot({ path: `${dir}order-history.png`, animations: 'disabled' });
  // Someone else changed it in the meantime: nothing is overwritten, and the newer one is shown.
  t.demo.world.orders.at(-1).version += 1;
  await button('Complete').click();
  await button('Complete', page.getByRole('dialog')).click();
  await page.getByRole('dialog').getByRole('alert').waitFor();
  assert.equal(t.demo.world.orders.at(-1).status, 'in_progress');
  await page.waitForTimeout(500);
  await button('Complete', page.getByRole('dialog')).click();
  await until(() => t.demo.world.orders.at(-1).status === 'complete', 'complete');
});

it('opens and closes a storm event', async () => {
  await start();
  await t.go('/storms');
  await button('Open a storm event').click();
  await page.getByRole('dialog').getByLabel('Name').fill('Dec-24 Ice');
  await page.getByRole('dialog').locator('footer, div').getByRole('button', { name: /^Open/ }).last().click();
  const row = page.getByRole('row', { name: /Dec-24 Ice/ });
  await row.waitFor();
  await button('Close event', row).click();
  await page.screenshot({ path: `${dir}storm-close.png`, animations: 'disabled' });
  await page.getByRole('dialog').getByRole('button', { name: /^Close (the )?event/ }).last().click();
  await until(() => t.demo.world.storms.at(-1).status === 'closed', 'closed');
});

it('runs a drill: script, cast, and the end through its storm', async () => {
  await start();
  await t.go('/drills');
  await button('New drill').click();
  const box = page.getByRole('dialog');
  await box.getByLabel('Or paste the script').fill('{"version": 1}');
  await box.getByText('The script needs a "name".').waitFor();
  await box.getByLabel('Script file (JSON)').setInputFiles(new URL('../../../schemas/examples/drill-demo.json', import.meta.url).pathname);
  await box.getByText(/10 calls, 4 parts/).waitFor();
  const go = button('Start the drill', box);
  for (const [part, who] of [['east-1', /K\. Alvarez/], ['east-2', /H\. Lind/], ['west-1', /V\. Marsh/], ['west-2', /Y\. Tan/]]) {
    assert.equal(await go.isDisabled(), true);
    const pick = box.getByRole('combobox', { name: part });
    await pick.selectOption(await pick.locator('option').filter({ hasText: who }).getAttribute('value'));
  }
  await page.screenshot({ path: `${dir}drill-new.png`, animations: 'disabled' });
  await go.click();
  await box.getByText(/K\. Alvarez is on a crew\. Take them off/).waitFor();
  await box.getByRole('combobox', { name: 'east-1' }).selectOption(await box.getByRole('combobox', { name: 'east-1' }).locator('option').filter({ hasText: /N\. Okafor/ }).getAttribute('value'));
  await go.click();
  await page.getByText('0 of 10 calls played').waitFor();
  await button('End the drill').click();
  await page.getByRole('dialog').getByRole('button', { name: /^(Close|End)/ }).last().click();
  await until(() => t.demo.world.storms.at(-1).status === 'closed', 'the drill’s storm is closed');
});

it('answers from the guides, with the quote marked in its guide', async () => {
  await start();
  await t.go('/guides');
  await page.getByLabel('Question').fill('How far do we keep people from a downed line?');
  await button('Ask', page.getByRole('region', { name: 'Ask the guides' })).click();
  await page.getByText('Written by AI from your guides').waitFor();
  await button(/Keep everyone at least 35 feet away/).click();
  const box = page.getByRole('dialog');
  await box.locator('[data-quoted]').getByText('35 feet').waitFor();
  await page.screenshot({ path: `${dir}guide.png`, animations: 'disabled' });
  await button(/^Version 1,/, box).click();
  await box.getByText('30 feet').waitFor();
  await page.keyboard.press('Escape');
  await page.getByLabel('Question').fill('What is for lunch?');
  await button('Ask', page.getByRole('region', { name: 'Ask the guides' })).click();
  await page.getByText('The guides don’t answer this.').waitFor();
  t.demo.world.modelsDown = true;
  await button('Ask', page.getByRole('region', { name: 'Ask the guides' })).click();
  await page.getByText(/the local models are not running/).waitFor();
});

it('adds a guide: who it is for, then its file', async () => {
  await start();
  await t.go('/guides');
  await button('New guide').click();
  let box = page.getByRole('dialog');
  await box.getByLabel('Title').fill('Pole setting');
  await box.getByLabel('Line crews').check();
  await button('Next: choose the file', box).click();
  box = page.getByRole('dialog', { name: /New version of Pole setting/ });
  await box.getByLabel('File').setInputFiles({ name: 'pole.exe', mimeType: 'application/octet-stream', buffer: Buffer.from('x') });
  await box.getByText(/^A guide is a PDF/).waitFor();
  await box.getByLabel('File').setInputFiles({ name: 'pole.md', mimeType: '', buffer: Buffer.from('# Pole\n') });
  await button('Upload', box).click();
  await box.waitFor({ state: 'detached' });
  await page.getByRole('row', { name: /Pole setting.*Version 1, Text/ }).waitFor();
  assert.deepEqual([wrote('POST', /^\/guides$/)[0].body, wrote('PUT', /^\/guides\//)[0].body], [{ title: 'Pole setting', work_functions: ['line'] }, { type: 'text/markdown', size: 7 }]);
  await button('Edit', page.getByRole('row', { name: /Pole setting/ })).click();
  await button('Retire', page.getByRole('dialog')).click();
  await until(() => t.demo.world.guides.at(-1).retired, 'retired');
});

it('exports a layer with only the filters it has, and says what came', async () => {
  await start();
  await t.go('/exports');
  const card = page.getByRole('region', { name: 'Export a layer' });
  await card.getByLabel('From').fill('2026-12-01T00:00');
  await card.getByLabel('Layer').selectOption('assets');
  await card.getByLabel('Format').selectOption('gpx');
  await button('Download', card).click();
  await card.getByText('Saved rscribe-assets.gpx: 16 rows. Columns included: id, name.').waitFor();
  assert.deepEqual(t.demo.world.exports, [{ layer: 'assets', format: 'gpx' }]);
  t.demo.world.exportTooLarge = true;
  await button('Download', card).click();
  await card.getByText(/more than one file holds.*narrow it/).waitFor();
  // A trail is personal: a week at most, and never without saying so.
  const trails = page.getByRole('region', { name: 'Export trails' });
  await trails.getByText('Trails show where people were. This download is recorded.').waitFor();
  await trails.getByLabel('From', { exact: true }).fill('2026-12-01T00:00');
  await trails.getByLabel('To', { exact: true }).fill('2026-12-09T00:00');
  await trails.getByText('Trails cover at most 7 days at a time.').waitFor();
  assert.equal(await button('Download trails', trails).isDisabled(), true);
});

it('shows a new GIS key once, and revokes one', async () => {
  await start();
  await t.go('/exports');
  await button('New key').click();
  const box = page.getByRole('dialog');
  await box.getByLabel('Name').fill('ArcGIS, storm room');
  await button('Make the key', box).click();
  await box.getByText(/^fvk_0+3_demo-notarealkey$/).waitFor();
  await box.getByText(/\/api\/v1\/ogc$/).waitFor();
  await button('I’ve saved it', box).click();
  await box.waitFor({ state: 'detached' });
  assert.equal(await page.getByText('notarealkey').count(), 0);
  await button('Revoke', page.getByRole('row', { name: /ArcGIS, storm room/ })).click();
  await button('Revoke', page.getByRole('dialog')).click();
  await page.getByRole('row', { name: /ArcGIS, storm room.*Revoked/ }).waitFor();
});

it('makes a code for a visiting crew, drawn as a QR code here', async () => {
  await start();
  await t.go('/mutual-aid');
  await button('New code').click();
  const box = page.getByRole('dialog'), make = button('Make the code', box);
  assert.equal(await make.isDisabled(), true);
  await box.getByLabel('Territory').selectOption({ label: 'East Harbor' });
  await box.getByLabel('Line crews').check();
  await box.getByLabel('Who it is for').fill('Mesa Electric');
  await make.click();
  await box.getByText('DEMO-7KQ2-M9XW').waitFor();
  await box.getByRole('img', { name: 'The same code as a QR code' }).waitFor();
  await page.waitForTimeout(400);
  await page.screenshot({ path: `${dir}aid-code.png`, animations: 'disabled' });
  const sent = wrote('POST', /^\/mutual-aid\/codes$/)[0].body;
  assert.deepEqual([sent.work_functions, sent.crew_id, sent.guest_hours, sent.valid_hours, sent.max_uses, sent.note], [['line'], null, null, 24, 20, 'Mesa Electric']);
  await button('I’ve saved it', box).click();
  await button('End access now', page.getByRole('row', { name: /B\. Haines/ })).click();
  await button('End access now', page.getByRole('dialog')).click();
  await page.getByRole('row', { name: /B\. Haines.*Ended/ }).waitFor();
});

it('erases a lost phone only after saying which recordings go with it', async () => {
  await start({ role: 'admin' });
  await t.go('/fleet');
  const row = page.getByRole('region', { name: 'Phone list' }).getByRole('row', { name: /R\. Novak/ });
  await button('Details', row).click();
  await button('Revoke this phone', page.getByRole('dialog')).click();
  const box = page.getByRole('dialog');
  await box.getByLabel('Reason').fill('Left on a truck');
  await box.getByLabel('Also erase the phone').check();
  await button('Revoke and erase', box).click();
  await box.getByText(/2 recordings the server hasn’t received.*Nothing has changed yet/).waitFor();
  await page.screenshot({ path: `${dir}phone-erase.png`, animations: 'disabled' });
  assert.equal(await button('Revoke and erase', box).isDisabled(), true);
  assert.equal(t.demo.world.devices[2].status, 'live');
  await box.getByLabel('Erase it and lose these 2 recordings').check();
  await button('Revoke and erase', box).click();
  await page.getByRole('dialog').getByText('Not yet. The phone erases itself').waitFor();
  assert.deepEqual(wrote('POST', /revoke$/).at(-1).body, { reason: 'Left on a truck', wipe: true, unsent_sessions: 2 });
});

it('uploads a weather layer after checking it here, and sets what the pull asks for', async () => {
  await start();
  await t.go('/weather');
  await button('Upload a layer').click();
  const box = page.getByRole('dialog'), file = (x) => ({ name: 'wx.geojson', mimeType: '', buffer: Buffer.from(JSON.stringify(x)) });
  const at = (...c) => ({ type: 'FeatureCollection', features: [{ type: 'Feature', properties: { gust: 61 }, geometry: { type: 'Polygon', coordinates: [c] } }] });
  await box.getByLabel('GeoJSON file').setInputFiles(file(at([47.6, -122.3], [47.7, -122.3], [47.6, -122.2], [47.6, -122.3])));
  await box.getByText('Feature 1 has a position off the map (it must be longitude, latitude).').waitFor();
  await box.getByLabel('GeoJSON file').setInputFiles(file(at([-122.36, 47.6], [-122.3, 47.6], [-122.3, 47.62], [-122.36, 47.6])));
  await box.getByText('1 shape:').waitFor();
  await box.getByLabel('Name').fill('Gusts, 6 pm run');
  await box.getByLabel('Source').fill('Forecaster');
  await box.getByLabel('Kind').fill('wind');
  await page.waitForTimeout(1500);
  await page.screenshot({ path: `${dir}weather-new.png`, animations: 'disabled' });
  await button('Put it on the map', box).click();
  await page.getByRole('row', { name: /Gusts, 6 pm run/ }).waitFor();
  await button('Change areas and stations').click();
  await page.getByRole('dialog').getByLabel('NWS areas').fill('wa, washington');
  await page.getByRole('dialog').getByText('Not a two-letter area code: WASHINGTON').waitFor();
  await page.getByRole('dialog').getByLabel('NWS areas').fill('wa pz');
  await button('Save', page.getByRole('dialog')).click();
  await until(() => wrote('PUT', /^\/weather-pull$/).length, 'saved');
  assert.deepEqual(wrote('PUT', /^\/weather-pull$/)[0].body, { nws_areas: ['WA', 'PZ'], stations: ['KSEA', 'KBFI'] });
});

it('decides a request for temporary access, but never one’s own', async () => {
  await start({ role: 'admin' });
  await button(/^Views/).getByRole('img', { name: '1 waiting for you' }).waitFor();
  await t.go('/access');
  await button('Approve', page.getByRole('group', { name: 'Request by M. Torres' })).click();
  const box = page.getByRole('dialog');
  await box.getByLabel('Note (optional)').fill('Called back');
  await button('Approve', box).click();
  await page.getByRole('row', { name: /M\. Torres.*Active/ }).waitFor();
  assert.deepEqual(wrote('POST', /decision$/)[0].body, { approve: true, note: 'Called back' });
  await button('End now', page.getByRole('row', { name: /M\. Torres.*Active/ })).click();
  await button('End now', page.getByRole('dialog')).click();
  await page.getByRole('row', { name: /M\. Torres.*Revoked/ }).waitFor();
  await button('Ask for access').click();
  await page.getByRole('dialog').getByLabel('Why').fill('Cover the night desk');
  await button('Send the request', page.getByRole('dialog')).click();
  const own = page.getByRole('group', { name: 'Request by You' });
  await own.getByText('A second person must decide your own request.').waitFor();
  assert.equal(await button('Approve', own).count(), 0);
  assert.equal(await page.getByRole('img', { name: /waiting for you/ }).count(), 0);
});

it('shows temporary access while it lasts, and ends it', async () => {
  await start();
  Object.assign(t.demo.world.grants[1], { state: 'active', role: 'admin', requested_by: t.demo.world.me, expires_at: new Date(Date.now() + 30 * 60_000).toISOString() });
  await t.go('/access');
  await page.getByRole('row', { name: /^You Admin/ }).waitFor();
  assert.equal(await button('Ask for access').isDisabled(), true);
  await button('End now', page.getByRole('row', { name: /^You Admin/ })).click();
  await button('End now', page.getByRole('dialog')).click();
  await until(() => t.demo.world.grants[1].state === 'revoked', 'ended');
});

it('says what a retention rule deletes before setting it, and puts a person on hold', async () => {
  await start({ role: 'admin' });
  await t.go('/retention');
  await page.getByText('Retention is deleting nothing under 1 hold.').waitFor();
  await button('Change', page.getByRole('row', { name: /^Audio 90 days/ })).click();
  const box = page.getByRole('dialog');
  await box.getByLabel('Days').fill('30');
  await box.getByText('Audio older than 30 days will be deleted at the next daily run, unless on legal hold. This can’t be undone.').waitFor();
  await page.screenshot({ path: `${dir}retention-change.png`, animations: 'disabled' });
  await button('Delete after 30 days', box).click();
  await page.getByRole('row', { name: /^Audio 30 days M\. Chen/ }).waitFor();
  await button('New hold').click();
  await box.getByRole('combobox', { name: 'Hold' }).selectOption('user');
  await box.getByRole('combobox', { name: 'Person' }).selectOption({ label: 'M. Torres' });
  await box.getByLabel('Reason').fill('Claim 26-130');
  await button('Put on hold', box).click();
  await page.getByText('Retention is deleting nothing under 2 holds.').waitFor();
  await button('Receipt', page.getByRole('row', { name: /^Audio .*412/ })).click();
  await box.getByText('Receipt fingerprint').first().waitFor();
});

it('exports the whole audit log as one file, page by page', async () => {
  await start({ role: 'auditor' });
  await t.go('/audit');
  const [file] = await Promise.all([page.waitForEvent('download'), button('Export').click()]);
  const lines = readFileSync(await file.path(), 'utf8').trim().split('\n');
  assert.deepEqual([file.suggestedFilename(), lines.length, lines.at(-1)], ['audit-events-1-23412.jsonl', 23_412, '{"seq":23412}']);
  await page.getByText('Saved 23,412 events, up to number 23412.').waitFor();
  assert.equal(await page.getByLabel('After event number').inputValue(), '23412');
  const points = page.getByRole('region', { name: 'Checkpoint list' });
  await points.getByRole('row', { name: /^61 / }).waitFor();
  await button('Older').click();
  await points.getByRole('row', { name: /^36 / }).waitFor();
});

it('saves a new version of a checklist, and refuses a wrong one here', async () => {
  await start({ role: 'admin' });
  await t.go('/setup?tab=templates');
  await button('Edit', page.getByRole('row', { name: /safe_to_reenergize/ })).click();
  const box = page.getByRole('dialog');
  await button('Add an item', box).click();
  const added = box.getByRole('group', { name: 'Item 7' });
  await added.getByLabel('Text').fill('Phase rotation?');
  await added.getByRole('combobox', { name: /^Answer/ }).selectOption('choice');
  await box.getByText('Item 7 needs 2 to 20 choices.').waitFor();
  assert.equal(await button('Save version 4', box).isDisabled(), true);
  await added.getByLabel('Choices').fill('ABC\nCBA');
  await button('Move item 7 up', box).click();
  await page.screenshot({ path: `${dir}template-edit.png`, animations: 'disabled' });
  await button('Save version 4', box).click();
  await box.waitFor({ state: 'detached' });
  const { items } = wrote('POST', /^\/setup\/templates\/safe_to_reenergize$/)[0].body.body;
  assert.deepEqual(items[5], { id: 'phase_rotation', text: 'Phase rotation?', kind: 'choice', choices: ['ABC', 'CBA'] });
  assert.equal(items[6].id, 'notes');
});

it('retires a list entry, and uploads materials with the refused rows shown', async () => {
  await start({ role: 'admin' });
  await t.go('/setup');
  await button('Edit', page.getByRole('row', { name: /^conduit_heat/ })).click();
  const box = page.getByRole('dialog');
  await box.getByLabel(/^In use/).uncheck();
  await button('Save', box).click();
  await page.getByLabel('Show 1 retired').waitFor();
  assert.deepEqual(wrote('PUT', /hazard_type\/conduit_heat$/)[0].body.attrs, { network: 'electrical' });
  await t.go('/setup?tab=materials');
  await button('Upload a spreadsheet').click();
  await box.locator('input[type=file]').setInputFiles({ name: 'm.csv', mimeType: 'text/csv', buffer: Buffer.from('code,name,unit\nBOLT-1,Bolt,each\nX1,,each\n') });
  await button('Upload', box).click();
  await box.getByRole('row', { name: '3 X1 no name' }).waitFor();
});

it('imports a CSV: guesses its columns, sends it signed, and saves the refused rows', async () => {
  await start({ role: 'admin' });
  await t.go('/imports');
  await button('New import').click();
  const box = page.getByRole('dialog');
  await box.locator('input[type=file]').setInputFiles({ name: 'poles.csv', mimeType: 'text/csv', buffer: Buffer.from('asset_id,"Pole, name",latitude,longitude\nP-1,a,47.6,-122.3\nP-2,b,47.6,-122.3\n') });
  await box.getByText('Asset type: choose a column, or give one value for all.').waitFor();
  assert.equal(await box.getByLabel('Column for Latitude').inputValue(), 'latitude');
  await box.getByLabel('Asset type: One type for all').fill('pole');
  await box.getByLabel('Column for Name').selectOption('Pole, name');
  await page.screenshot({ path: `${dir}import-new.png`, animations: 'disabled' });
  await button('Try it', box).click();
  await box.getByText('This was a trial. Nothing was changed.').waitFor();
  assert.deepEqual(wrote('POST', /^\/data-imports$/)[0].body.mapping, { external_id: 'asset_id', asset_type_value: 'pole', name: 'Pole, name', lat: 'latitude', lon: 'longitude' });
  assert.equal(wrote('PUT', /file$/)[0].body.size, 77);
  const [file] = await Promise.all([page.waitForEvent('download'), button('Save these rows (CSV)', box).click()]);
  assert.match(readFileSync(await file.path(), 'utf8'), /\r\n2,'=P-1,no location,no\r\n/);
  assert.deepEqual(t.trouble, []);
});

it('says so when an address leads to a page the role can’t open', async () => {
  await start({ role: 'auditor' });
  assert.equal(await page.getByText('CREWS READY').count(), 0, 'an auditor never sees who is on shift, so no count of ready crews');
  await t.go('/crews');
  await page.getByText('Your role can’t open Crew Roster.').waitFor();
  await t.go('/orders');
  await page.getByText(/^Your role can’t open/).waitFor({ state: 'detached' });
});

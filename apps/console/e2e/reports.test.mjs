// Reports: finding them, correcting them, and the author's own review.
import assert from 'node:assert/strict';
import { it } from 'node:test';
import { rpt } from '../demo/world.mjs';
import { button, dir, page, start, t, until, wrote } from './flow.mjs';

const of = (n) => t.demo.world.reports.find((r) => r.summary.id === rpt(n));

it('edits a report with a reason, sending only what changed', async () => {
  await start();
  await t.go(`/reports/${rpt(409)}`);
  await button('Edit', page).first().click();
  const box = page.getByRole('dialog');
  await box.getByLabel('Road').selectOption('blocked');
  await box.getByRole('textbox', { name: 'Equipment' }).fill('bucket truck, chipper');
  await box.getByLabel('Words, part 1').fill('Pier 4 transformer, bay three. Phase B is sagging about eleven percent');
  await box.getByText('reads the words again').waitFor();
  assert.ok(await button('Save changes', box).isDisabled(), 'a reason is needed');
  await box.getByLabel('Why').fill('Heard “three” on the recording');
  await page.screenshot({ path: `${dir}report-edit.png`, animations: 'disabled' });
  await button('Save changes', box).click();
  await box.waitFor({ state: 'detached' });
  const [{ body }] = wrote('POST', /revisions$/);
  assert.deepEqual(body, { reason: 'Heard “three” on the recording', ops: [{ op: 'set_field', path: '/fields/road_access', value: 'blocked' }, { op: 'set_field', path: '/fields/equipment_needed', value: ['bucket truck', 'chipper'] }, { op: 'fix_words', transcript_id: 'tr_409', segment: 0, from_word: 4, to_word: 5, text: 'three.' }] });
  await page.getByText(/bay three/).first().waitFor();
  const history = page.getByRole('region', { name: 'Audit timeline' });
  await history.getByText('3 changes, version 3').click();
  await history.getByText('The server read the words again after this.').waitFor();
});

it('names the field the server refused, and keeps what was typed', async () => {
  await start();
  await t.go(`/reports/${rpt(409)}`);
  await button('Edit', page).first().click();
  const box = page.getByRole('dialog');
  await box.getByLabel('Asset', { exact: true }).fill('the big one');
  await box.getByLabel('Why').fill('x');
  await button('Save changes', box).click();
  await box.getByText('Asset: an asset id has a number in it').waitFor();
  assert.equal(await box.getByLabel('Asset', { exact: true }).inputValue(), 'the big one');
});

it('does not overwrite what someone else changed meanwhile', async () => {
  await start();
  await t.go(`/reports/${rpt(409)}`);
  await button('Edit', page).first().click();
  const box = page.getByRole('dialog');
  const { report } = of(409).detail;
  report.version = 7; report.fields.road_access = 'flooded';
  await box.getByLabel('Severity').selectOption('high');
  await box.getByLabel('Why').fill('Checked with the crew');
  await button('Save changes', box).click();
  await box.getByText(/Someone changed this/).waitFor();
  await button('Save changes', box).click();
  await box.waitFor({ state: 'detached' });
  assert.deepEqual([report.version, report.severity, report.fields.road_access], [8, 'high', 'flooded']);
});

it('moves the pin on the map', async () => {
  await start();
  await t.go(`/reports/${rpt(421)}`);
  await button('Edit', page).first().click();
  const box = page.getByRole('dialog');
  await box.getByLabel('Move the pin').check();
  const map = box.getByRole('region', { name: 'Map for the pin' });
  await map.locator('canvas').waitFor();
  await until(async () => { await map.click({ position: { x: 200, y: 120 } }); return box.getByText(/The pin goes to/).isVisible(); }, 'a pin');
  await box.getByLabel('Why').fill('The scouter phoned in');
  await button('Save changes', box).click();
  await box.waitFor({ state: 'detached' });
  assert.equal(wrote('POST', /revisions$/)[0].body.ops[0].op, 'move_pin');
  assert.equal(of(421).detail.report.location.verdict, 'pin');
});

it('corrects a transcript without touching the report', async () => {
  await start();
  await t.go(`/reports/${rpt(412)}`);
  await button('Correct the transcript').click();
  const box = page.getByRole('dialog');
  await box.getByLabel('What did they actually say?').fill('Load is drifting on tie line D7, east harbor side.');
  await button('Save correction', box).click();
  await box.getByText('Saved. 1 of 10 words were heard wrong (10.0%).').waitFor();
  assert.equal(of(412).detail.report.version, 3);
  await button('Done', box).click();
  await button('Correct the transcript').click();
  await until(async () => (await box.getByLabel('What did they actually say?').inputValue()).includes('D7'), 'the last correction');
});

it('lets only its author confirm a report', async () => {
  await start();
  await t.go(`/reports/${rpt(409)}`);
  await page.getByRole('heading', { name: 'Pier 4 transformer sag' }).waitFor();
  assert.equal(await page.getByRole('region', { name: 'Your report' }).count(), 0);
  const x = of(420);
  x.summary.user_id = x.detail.session.user_id = t.demo.world.me;
  await t.go(`/reports/${rpt(420)}`);
  const mine = page.getByRole('region', { name: 'Your report' });
  await button('The place is wrong', mine).click();
  await until(() => x.summary.review_reason === 'location_disputed', 'a disputed place');
  await button('Confirm', mine).click();
  await mine.getByText('You confirmed this report.').waitFor();
  await button('Withdraw', mine).click();
  await button('Withdraw', page.getByRole('dialog')).click();
  await mine.waitFor({ state: 'detached' });
  assert.deepEqual(wrote('POST', /confirmations$/).map((w) => w.body.action), ['location_wrong', 'confirm', 'cancel']);
});

it('plays from a word, saying first that it is recorded, and opens the guide quoted', async () => {
  await start();
  await t.go(`/reports/${rpt(409)}`);
  await page.getByText('Playing audio is recorded in the audit log.').waitFor();
  assert.equal(t.demo.log.requests.filter((r) => /\/audio\//.test(r)).length, 0, 'nothing fetched before play');
  await page.getByText('bushing', { exact: true }).click();
  await until(() => t.demo.log.requests.some((r) => /\/audio\/2$/.test(r)), 'the second piece');
  await page.getByText('Playing audio is recorded in the audit log.').waitFor({ state: 'detached' });
  await page.getByText('Left out by the scouter').waitFor();
  await page.getByText('The scouter spoke of this one: “bushing B”').waitFor();
  await button('Open guide').click();
  await page.getByRole('dialog').locator('[data-quoted]').first().waitFor();
});

it('filters the list, pages through it and finds a photo', async () => {
  await start({ role: 'dispatcher' });
  t.demo.world.reportPage = 3;
  await t.go('/reports');
  const rows = page.getByRole('region', { name: 'Report list' }).locator('tbody tr');
  await until(async () => await rows.count() === 3, 'the first page');
  const first = await rows.first().innerText();
  await button('Older reports').click();
  await until(async () => (await rows.first().innerText()) !== first, 'the next page');
  await button('Newer reports').click();
  await until(async () => (await rows.first().innerText()) === first, 'the first page again');
  await page.getByLabel('Review').selectOption('withdrawn');
  await until(async () => await rows.count() === 1, 'one withdrawn report');
  await button('Clear filters').click();
  await button('Photos').click();
  await page.getByLabel('Search photos').fill('bushing -fence');
  await button('Search', page.getByRole('search').last()).click();
  await page.getByRole('link', { name: 'Open RPT-0409' }).click();
  await page.getByRole('heading', { name: 'Pier 4 transformer sag' }).waitFor();
});

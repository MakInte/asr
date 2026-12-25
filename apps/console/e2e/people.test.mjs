// Crews and scouters: making a crew, who is on it, the roster and its statistics.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { it } from 'node:test';
import { button, dir, page, start, t, until, wrote } from './flow.mjs';

it('makes a crew, moves someone onto it and makes them its lead', async () => {
  await start();
  await t.go('/crews');
  await button('New crew').click();
  const box = page.getByRole('dialog');
  await box.getByLabel('Name').fill('Crew 7');
  await box.getByLabel('Work function').selectOption({ label: 'Line crews' });
  await box.getByLabel('Territory').selectOption({ label: 'East Harbor' });
  await page.screenshot({ path: `${dir}new-crew.png`, animations: 'disabled' });
  await button('Create crew', box).click();
  await box.waitFor({ state: 'detached' });
  assert.deepEqual(wrote('POST', /^\/crews$/)[0].body, { name: 'Crew 7', storm_event_id: t.demo.world.storm, work_function: 'line', territory_id: t.demo.world.territories[1][0], mutual_aid: false });
  const crew = t.demo.world.crews.at(-1), on = () => crew.members.map((m) => `${m.display_name}${m.lead ? '*' : ''}`).join();
  await button('Edit members').click();
  await box.getByText('Nobody is on this crew yet.').waitFor();
  await box.getByLabel('Add someone').selectOption({ label: 'N. Okafor (no crew)' });
  await box.getByLabel('As the crew’s lead').check();
  await button('Add to crew', box).click();
  await until(() => on() === 'N. Okafor*', 'added as lead');
  await button('Remove N. Okafor', box).waitFor();
  await box.getByLabel('Add someone').selectOption({ label: 'J. Ortiz (now on Crew 4)' });
  await box.getByText('J. Ortiz is on Crew 4. A person is on one crew at a time').waitFor();
  await page.screenshot({ path: `${dir}members.png`, animations: 'disabled' });
  await button('Move to this crew', box).click();
  await button('Make J. Ortiz the lead', box).click();
  await until(() => on() === 'J. Ortiz*,N. Okafor', 'one lead');
  assert.ok(!t.demo.world.crews[3].members.some((m) => m.display_name === 'J. Ortiz'));
  await button('Remove N. Okafor', box).click();
  await until(() => on() === 'J. Ortiz*', 'removed');
});

it('leaves crews alone for a dispatcher', async () => {
  await start({ role: 'dispatcher' });
  await t.go('/crews');
  await page.getByText('People and phones').waitFor();
  assert.equal(await button('New crew').count() + await button('Edit members').count(), 0);
});

it('narrows the roster to a crew on shift and messages one person', async () => {
  await start();
  await t.go('/roster');
  const list = page.getByRole('region', { name: 'Scouter list' });
  await list.getByText(/No word for 14/).waitFor();
  await page.getByRole('combobox', { name: /^Crew/ }).selectOption({ label: 'Crew 5' });
  await until(async () => (await list.locator('tbody tr').count()) === 2, 'crew 5');
  await page.getByLabel('Show people off shift').uncheck();
  await until(async () => (await list.locator('tbody tr').count()) === 1, 'on shift');
  await button('Message T. Brooks').click();
  const box = page.getByRole('dialog');
  await box.getByLabel('Message').fill('Are you all right?');
  await button('Send message', box).click();
  await box.waitFor({ state: 'detached' });
  assert.equal(wrote('POST', /^\/messages$/)[0].body.to_user_ids.length, 1);
});

it('sorts the statistics, changes the window and saves them as a spreadsheet', async () => {
  await start();
  await t.go('/roster?view=statistics');
  const table = page.getByRole('region', { name: 'Statistics by scouter' }), names = async () => (await table.locator('tbody th').allTextContents()).slice(1);
  await table.getByText('Everyone').waitFor();
  assert.deepEqual(await names(), (await names()).toSorted());
  await button('Reports', table).first().click();
  const reports = async () => (await table.locator('tbody tr td:nth-child(4)').allTextContents()).slice(1).map(Number);
  const day = await reports();
  assert.deepEqual(day, day.toSorted((a, b) => b - a));
  await page.getByLabel('Window').selectOption({ label: 'Last 30 days' });
  await until(async () => (await reports())[0] > day[0] * 4, 'a longer window');
  const [file] = await Promise.all([page.waitForEvent('download'), button('Download CSV').click()]);
  assert.equal((await readFile(await file.path(), 'utf8')).trim().split('\r\n').length, t.demo.world.scouters.length + 1);
  await page.getByLabel('Window').selectOption({ label: 'Dates I choose' });
  await page.getByLabel('From').fill('2020-01-01T00:00');
  await page.getByText('at most 92 days').waitFor();
});

// The desk's own work: messages, linked faults, reports and crews.
import assert from 'node:assert/strict';
import { it } from 'node:test';
import { flt, rpt } from '../demo/world.mjs';
import { button, dir, fault, page, start, t, wrote } from './flow.mjs';

it('writes an urgent message to a crew, asking once more before it goes', async () => {
  await start();
  await t.go('/messages');
  await page.getByText('Answered “Copy, ten minutes out”').waitFor({ state: 'hidden' });
  await button('Each person').first().click();
  await page.getByText(/Acknowledged by voice/).waitFor();
  await button('New message').click();
  const box = page.getByRole('dialog');
  await box.getByLabel('Crew').selectOption({ label: 'Crew 5 (2)' });
  await box.getByLabel('Message').fill('Hold at the staging yard.');
  await button('Urgent', box).click();
  await button('Send message', box).click();
  await box.getByText('can’t be changed or called back').waitFor();
  assert.equal(wrote('POST', /^\/messages$/).length, 0);
  await page.screenshot({ path: `${dir}message.png`, animations: 'disabled' });
  await button('Yes, send it as urgent', box).click();
  await box.waitFor({ state: 'detached' });
  const [{ body }] = wrote('POST', /^\/messages$/);
  assert.deepEqual([body.crew_id, body.priority, body.text], [t.demo.world.crewId(5), 'urgent', 'Hold at the staging yard.']);
  await page.getByText('Hold at the staging yard.').waitFor();
});

it('merges a suggested duplicate, then takes it back out of the group', async () => {
  await start();
  await t.go(`/?fault=${flt(409)}`);
  const panel = page.getByRole('region', { name: 'Fault FLT-0409' });
  await panel.getByText('78 ft apart').waitFor();
  await button('Same fault', panel).click();
  const box = page.getByRole('dialog');
  await box.getByLabel('Note (optional)').fill('Same bay');
  await button('Merge', box).click();
  await box.waitFor({ state: 'detached' });
  assert.deepEqual([fault(404).status, fault(404).duplicate_of], ['duplicate', flt(409)]);
  await panel.getByText('6 duplicates are grouped').waitFor();
  await button('See group', panel).click();
  await box.getByRole('checkbox', { name: /FLT-0404/ }).check();
  await page.screenshot({ path: `${dir}group.png`, animations: 'disabled' });
  await button('Take out 1', box).click();
  await box.waitFor({ state: 'detached' });
  assert.deepEqual(wrote('POST', /split$/)[0].body, { flag_ids: [flt(404)] });
  assert.equal(fault(404).status, 'reported');
});

it('links two faults by hand as related', async () => {
  await start({ role: 'dispatcher' });
  await t.go(`/?fault=${flt(414)}`);
  await button('Link a fault').click();
  const box = page.getByRole('dialog');
  await box.getByRole('radio', { name: /FLT-0413/ }).check();
  await button('Link', box).click();
  await box.waitFor({ state: 'detached' });
  await page.getByText(/Related to/).waitFor();
  const [{ body }] = wrote('POST', /^\/fault-links$/);
  assert.deepEqual([body.b, body.kind, fault(414).status], [flt(413), 'related', 'reported']);
});

it('messages a scouter suggested for a fault', async () => {
  await start();
  await t.go(`/?fault=${flt(413)}`);
  await button('More…').click();
  await button('Message D. Patel').waitFor({ state: 'hidden' }); // on the way somewhere, so not a candidate
  await button('Message K. Alvarez').click();
  const box = page.getByRole('dialog');
  await box.getByLabel('Message').fill('Can you look at this?');
  await button('Send message', box).click();
  await box.waitFor({ state: 'detached' });
  const [{ body }] = wrote('POST', /^\/messages$/);
  assert.match(body.source_recommendation_id, /^rec_/);
  assert.equal(body.refs.flag_id, flt(413));
  await page.getByRole('region', { name: 'Fault FLT-0413' }).getByText('Can you look at this?').waitFor();
});

it('sends what each person should hear, and after a failure only the rest', async () => {
  await start();
  await t.go(`/reports/${rpt(409)}`);
  await button('Who should hear').click();
  const box = page.getByRole('dialog', { name: /Who should hear/ });
  await box.getByText('Drafted by the local model').waitFor();
  await page.screenshot({ path: `${dir}notify.png`, animations: 'disabled' });
  const names = await box.getByRole('checkbox').evaluateAll((all) => all.map((x) => x.closest('label').textContent.trim()));
  assert.equal(names.length, 4);
  await box.getByRole('checkbox').last().uncheck();
  const bad = t.demo.world.users.find((u) => u.display_name === names[1]);
  t.demo.world.refuse = bad.id;
  await button('Send to 3 as urgent', box).click();
  await box.getByText('no longer active').waitFor();
  assert.equal(await box.getByText('Sent', { exact: true }).count(), 1);
  t.demo.world.refuse = null;
  await button('Send to 2 as urgent', box).click();
  await box.waitFor({ state: 'detached' });
  const sent = t.demo.world.messages.slice(3);
  assert.deepEqual(sent.map((m) => m.recipients.length), [1, 2]);
  assert.equal(new Set(sent.map((m) => m.source_recommendation_id)).size, 1);
});

// The ops map's tools: an asset's faults, counting an area, fault density. And the storm's materials and alert credits.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { it } from 'node:test';
import { button, dir, page, start, t, until, wrote } from './flow.mjs';

const region = (name) => page.getByRole('region', { name });

it('shows an asset’s open faults when its line is clicked, and opens one', async () => {
  await start();
  await t.go('/');
  await region('Operations map').locator('canvas').waitFor();
  await page.waitForTimeout(1200);
  const canvas = region('Operations map').locator('canvas'), b = await canvas.boundingBox();
  // The network's lines are teal or red under the pins: the pointer turns into a hand over one.
  let hit = null;
  for (let y = b.y + 150; y < b.y + b.height - 60 && !hit; y += 22) for (let x = b.x + 340; x < b.x + b.width - 380 && !hit; x += 22) {
    if (!(await page.evaluate(([px, py]) => document.elementFromPoint(px, py)?.tagName === 'CANVAS', [x, y]))) continue;
    await page.mouse.move(x, y);
    if (await canvas.evaluate((c) => c.style.cursor === 'pointer')) hit = [x, y];
  }
  assert.ok(hit, 'found the network under the pointer');
  await page.mouse.click(...hit);
  await until(() => new URL(page.url()).searchParams.get('asset'), 'the asset in the address');
  await region('Asset').getByRole('heading', { level: 2 }).waitFor();
  const feeder = t.demo.world.faults.find((f) => f.asset_id);
  await t.go(`/?asset=${feeder.asset_id}`);
  await region('Asset').getByRole('list', { name: 'Open faults here' }).getByRole('button').first().waitFor();
  await page.screenshot({ path: `${dir}asset.png`, animations: 'disabled' });
  await region('Asset').getByRole('list', { name: 'Open faults here' }).getByRole('button').first().click();
  await region(/^Fault FLT-/).waitFor();
  assert.equal(new URL(page.url()).searchParams.get('asset'), null);
});

it('counts the faults inside a drawn area and exports them', async () => {
  await start();
  await t.go('/');
  await region('Operations map').locator('canvas').waitFor();
  await page.waitForTimeout(800);
  await button('Count faults in an area').click();
  assert.ok(await button('Count faults').isDisabled(), 'needs three corners');
  for (const [x, y] of [[340, 200], [1050, 200], [1050, 840], [340, 840]]) { await page.mouse.click(x, y); await page.waitForTimeout(350); }
  await page.getByText(/4 corners so far/).waitFor();
  await page.screenshot({ path: `${dir}area-draw.png`, animations: 'disabled' });
  await button('Count faults').click();
  const box = page.getByRole('dialog', { name: /^\d+ faults in this area/ });
  await box.waitFor();
  const sent = wrote('POST', /^\/fault-summaries\/area$/)[0].body, n = Number((await box.getByRole('heading').first().textContent()).match(/\d+/)[0]);
  assert.equal(sent.area.coordinates[0].length, 5);
  assert.equal(sent.storm_event_id, t.demo.world.storm);
  await page.screenshot({ path: `${dir}area-count.png`, animations: 'disabled' });
  const [file] = await Promise.all([page.waitForEvent('download'), button('Export these', box).click()]);
  assert.equal((await readFile(await file.path(), 'utf8')).trim().split('\r\n').length, n + 1);
  await button('Close', box).first().click();
  await page.getByText(/corners so far/).waitFor({ state: 'detached' });
});

it('draws fault density when it is switched on', async () => {
  await start();
  await t.go('/');
  await page.getByRole('switch', { name: 'Fault density' }).click();
  await until(() => t.demo.log.requests.some((r) => r.includes('/tiles/fault_density/')), 'its tiles');
  await page.getByText(/^Faults nearby/).waitFor();
  await page.waitForTimeout(800);
  await page.screenshot({ path: `${dir}density.png`, animations: 'disabled' });
});

it('adds up a storm’s materials without guessing at prices', async () => {
  await start();
  await t.go('/areas');
  await page.getByRole('tab', { name: 'Materials' }).click();
  const box = region('Materials Named in Reports');
  await box.getByText('9 OF 31 REPORTS').waitFor();
  assert.match(await box.getByRole('row', { name: /sleeve/ }).textContent(), /Not in the catalog.*Not said.*Not priced/);
  await page.getByText(/^At least \$[\d,]+ of materials\. Left out: \d+ with no price in the catalog, and 2 that some reports named without an amount\./).waitFor();
  await page.screenshot({ path: `${dir}materials-rollup.png`, animations: 'disabled', fullPage: true });
  await button('Patrol zone', box).click();
  await box.getByText('Outside every patrol zone').waitFor();
  await page.getByRole('tab', { name: 'Hazard Alerts' }).click();
  await region('Credit for Hazard Alerts').getByText(/CLEARED · \d+ REPORTED/).waitFor();
  await page.screenshot({ path: `${dir}alert-credit.png`, animations: 'disabled' });
});

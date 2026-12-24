// Report analysis: the filters, a stretch dragged over the bars, both maps, what is downloaded and the links list.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { it } from 'node:test';
import { button, dir, page, start, t, until } from './flow.mjs';

const asked = (what) => t.demo.log.queries.flatMap(([path, q]) => (path === `/analysis/${what}` ? [q] : []));
const chart = () => page.getByRole('img', { name: /faults: / });

it('narrows the map and the list to the bars dragged over, and widens them again', async () => {
  await start();
  await t.go('/analysis');
  await chart().waitFor();
  assert.equal(asked('timeline').at(-1).get('bucket'), '1d');
  assert.equal(asked('hotspots').at(-1).get('from'), null, 'the server’s own 30 days');
  await page.getByText(/Getis-Ord Gi\*, 999 permutations over .* significant at p ≤ 0.05/).waitFor();
  const before = await page.getByRole('region', { name: 'Where faults cluster' }).getByText(/^\d+ FAULTS$/).textContent(), b = await chart().boundingBox(), y = b.y + b.height / 2;
  await page.mouse.move(b.x + b.width * 0.8, y); await page.mouse.down(); await page.mouse.move(b.x + b.width * 0.95, y, { steps: 4 }); await page.mouse.up();
  await page.getByText(/^The map and the list below show only/).waitFor();
  await until(() => asked('hotspots').at(-1).get('from'), 'the map asked again');
  const [from, to] = ['from', 'to'].map((k) => asked('hotspots').at(-1).get(k));
  assert.ok((Date.parse(to) - Date.parse(from)) % 86_400_000 === 0, 'whole bars');
  assert.equal(asked('timeline').at(-1).get('from'), null, 'the bars stay');
  await page.screenshot({ path: `${dir}analysis-part.png`, animations: 'disabled', fullPage: true });
  assert.notEqual(await page.getByRole('region', { name: 'Where faults cluster' }).getByText(/^\d+ FAULTS$/).textContent(), before);
  await button('Show the whole window').click();
  await page.getByText(/^Drag across the bars/).waitFor();
});

it('counts one storm by severity, in a table too', async () => {
  await start();
  await t.go('/analysis');
  await page.getByRole('combobox', { name: /^During/ }).selectOption({ label: 'Dec-04 Squall' });
  await until(() => asked('timeline').at(-1).get('storm') === t.demo.world.storms.find((s) => s.name === 'Dec-04 Squall').id && asked('timeline').at(-1).get('bucket') === '15m', 'bars that suit a storm');
  await button('Severity').click();
  await page.getByRole('img', { name: /^48 faults: Info/ }).waitFor();
  await page.screenshot({ path: `${dir}analysis-storm.png`, animations: 'disabled', fullPage: true });
  await button('Table').click();
  await page.getByRole('columnheader', { name: 'Critical' }).waitFor();
  const all = await page.getByRole('region', { name: 'Counts' }).locator('tbody tr td:nth-child(2)').allTextContents();
  assert.equal(all.reduce((s, n) => s + Number(n), 0), 48);
});

it('maps density, and downloads what the server answered', async () => {
  await start();
  await t.go('/analysis');
  await button('Density').click();
  await page.getByText(/faults per square mile, smoothed over 0.5 mi/).waitFor();
  await page.getByRole('combobox', { name: /^Smoothing/ }).selectOption('1000');
  await until(() => asked('density').at(-1).get('bandwidth_m') === '1000', 'the smoothing');
  await page.getByText(/smoothed over 0.6 mi/).waitFor();
  const [file] = await Promise.all([page.waitForEvent('download'), button('Download GeoJSON').click()]);
  const body = JSON.parse(await readFile(await file.path(), 'utf8'));
  assert.equal(file.suggestedFilename(), 'fault-density.geojson');
  assert.equal(body.unit, 'faults/km2');
  assert.equal(body.bandwidth_m, 1000);
  await page.mouse.wheel(0, 500);
  await page.waitForTimeout(500);
  await page.screenshot({ path: `${dir}analysis-density.png`, animations: 'disabled' });
});

it('says what to change when there are too many cells, and shows an empty window as empty', async () => {
  await start();
  t.demo.world.mostCells = 5;
  await t.go('/analysis');
  await page.getByText('Too many cells for this area. Use larger cells or a shorter window.').waitFor();
  await t.go('/analysis?from=2020-01-01T00:00:00.000Z&to=2020-01-02T00:00:00.000Z');
  await page.getByText('No faults were filed in this window.', { exact: true }).waitFor();
  await page.getByText('No faults were filed in this window, so there is nothing to map.').waitFor();
  await page.getByText('No faults here are linked or grouped.').waitFor();
  await t.go('/analysis?from=2020-01-02T00:00:00.000Z&to=2020-01-01T00:00:00.000Z');
  await page.getByText('“From” has to be before “To”.').waitFor();
});

it('puts suggested links first and opens a fault from one', async () => {
  await start();
  await t.go('/analysis');
  const list = page.getByRole('region', { name: 'Links and groups' });
  await list.getByText('Suggested').first().waitFor();
  assert.match(await list.locator('tbody tr').first().textContent(), /^Suggested/);
  await page.getByText(/suggested links? (is|are) waiting for a person to decide/).waitFor();
  await list.getByRole('link').first().click();
  await until(() => new URL(page.url()).searchParams.get('fault'), 'the fault on the map');
});

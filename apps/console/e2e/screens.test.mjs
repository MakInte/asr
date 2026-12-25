// Every screen, in a real browser, under the appliance's own CSP. Build first: npm run build && npm run e2e
import assert from 'node:assert/strict';
import { after, before, describe, it } from 'node:test';
import { AxeBuilder } from '@axe-core/playwright';
import { flt, rpt } from '../demo/world.mjs';
import { open } from './browser.mjs';

const SCREENS = {
  'Ops Map': `/?fault=${flt(409)}`, 'Crew Roster': '/crews', 'Storm KPIs': '/kpis', 'Area & Credit Reports': '/areas', 'Patrol & Hazards': '/patrol', 'Signed-in browsers': '/browsers', 'Digest': '/digest', 'Search': '/search?q=phase',
  'Pier 4 transformer sag': `/reports/${rpt(409)}`, 'Insulator flashover · Closeout': `/faults/${flt(405)}/closeout`,
  'Live feed': '/feed', 'Work orders': '/orders', 'WO-0412': `/orders/wo_${'412'.padStart(32, '0')}`, 'Storm events': '/storms', 'Drills': '/drills', 'Rscribe demo: wind storm on the east side': `/drills/drl_${'1'.padStart(20, '0')}`, 'Guides': '/guides',
  'Reports': '/reports', 'Find a photo': '/reports?view=photos&q=insulator',
  'Messages': '/messages', 'Scouters': '/roster', 'Activity over a window': '/roster?view=statistics', 'Fault Analysis': '/analysis', 'Suggestion': `/recommendations/rec_${'1'.padStart(32, '0')}`,
  'Phones': '/fleet', 'Exports and GIS': '/exports', 'Mutual aid': '/mutual-aid', 'Weather layers': '/weather',
};

const SETUP = { 'Setup': '/setup', 'Materials': '/setup?tab=materials', 'Checklists and briefings': '/setup?tab=templates', 'Words speech recognition favors': '/setup?tab=words', 'Speech recognition accuracy': '/setup?tab=accuracy' };
const OVERSIGHT = { 'Fault Analysis': '/analysis', 'Temporary access': '/access', 'Retention': '/retention', 'Audit': '/audit', 'License and support': '/license' };
const { 'Speech recognition accuracy': _, ...DISPATCH } = SETUP; // needs accuracy.read
const { 'Storm KPIs': _k, 'Area & Credit Reports': _a, 'Mutual aid': _m, ...DISPATCHER } = SCREENS; // supervisors and up
const ROLES = { supervisor: { ...SCREENS, ...SETUP, 'Temporary access': '/access' }, dispatcher: { ...DISPATCHER, ...DISPATCH, 'License and support': '/license' }, admin: { ...SETUP, ...OVERSIGHT, 'Imports': '/imports' }, auditor: { ...SETUP, ...OVERSIGHT } };

// PART=1/2 runs every other screen, so two runs side by side cover them all.
const [part, parts] = (process.env.PART ?? '1/1').split('/').map(Number);
for (const [role, screens] of Object.entries(ROLES)) {
  describe(role, () => {
    let t;
    before(async () => { t = await open({ role }); });
    after(() => t?.close());
    for (const [heading, path] of Object.entries(screens).filter((_, i) => i % parts === part - 1)) {
      it(heading, async () => {
        t.trouble.length = 0; t.demo.log.problems.length = 0;
        await t.go(path);
        await t.page.getByRole('heading', { name: heading }).first().waitFor();
        await t.page.waitForTimeout(1200);
        assert.deepEqual(t.trouble, [], 'console and CSP errors');
        assert.deepEqual(t.foreign, [], 'requests to another origin');
        assert.deepEqual(t.demo.log.problems, [], 'the API contract');
        // The browser is this test's own, so axe may run without a second page.
        const { violations } = await new AxeBuilder({ page: t.page }).setLegacyMode().withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa']).analyze();
        assert.deepEqual(violations.map((v) => `${v.id}: ${v.nodes.slice(0, 4).map((n) => `${n.target} ${n.any[0]?.message ?? ''}`).join(' | ')}`), []);
        assert.ok(await t.page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), 'no sideways scrolling');
      });
    }
  });
}

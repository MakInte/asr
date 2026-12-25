// Pictures of every screen, for looking at: `node e2e/shots.mjs [name…]` writes e2e/shots/.
import { mkdirSync } from 'node:fs';
import { flt, rpt } from '../demo/world.mjs';
import { open } from './browser.mjs';

const SCREENS = { ops: `/?fault=${flt(409)}`, crews: '/crews', kpis: '/kpis', report: `/reports/${rpt(409)}`, closeout: `/faults/${flt(405)}/closeout`, patrol: '/patrol', areas: '/areas', digest: '/digest', search: '/search?q=phase', browsers: '/browsers',
  feed: '/feed', orders: '/orders', order: `/orders/wo_${'412'.padStart(32, '0')}`, storms: '/storms', drills: '/drills', drill: `/drills/drl_${'1'.padStart(20, '0')}`, guides: '/guides', messages: '/messages', roster: '/roster', analysis: '/analysis', statistics: '/roster?view=statistics', reports: '/reports', photos: '/reports?view=photos&q=transformer', suggestion: `/recommendations/rec_${'1'.padStart(32, '0')}`, fleet: '/fleet', exports: '/exports', access: '/access', retention: '/retention', audit: '/audit', setup: '/setup', materials: '/setup?tab=materials', templates: '/setup?tab=templates', words: '/setup?tab=words', accuracy: '/setup?tab=accuracy', imports: '/imports', license: '/license', aid: '/mutual-aid', weather: '/weather' };
const dir = new URL('shots/', import.meta.url).pathname, want = process.argv.slice(2);
mkdirSync(dir, { recursive: true });
const t = await open({ role: process.env.ROLE });
for (const [name, path] of Object.entries(SCREENS)) {
  if (want.length && !want.includes(name)) continue;
  await t.go(path);
  await t.page.waitForTimeout(2500);
  await t.page.screenshot({ path: `${dir}${name}.png`, fullPage: true });
}
console.log(JSON.stringify({ trouble: [...new Set(t.trouble)], foreign: t.foreign, problems: [...new Set(t.demo.log.problems)] }, null, 1).slice(0, 5000));
await t.close();

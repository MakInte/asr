// Demo answers for the screens beside the map: the feed, work orders, storms, drills and guides.
import { analysis } from './analysis.mjs';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { admin } from './admin.mjs';
import { desk } from './desk.mjs';
import { field } from './field.mjs';
import { reports } from './reports.mjs';
import { governance } from './governance.mjs';
import { flt, GALE } from './world.mjs';

const MIN = 60_000, pad = (n, w = 32) => String(n).padStart(w, '0'), uuid = (n) => `00000000-0000-4000-8000-${pad(n, 12)}`;
const sha = (x) => createHash('sha256').update(x).digest('hex');
const LEVELS = ['info', 'low', 'medium', 'high', 'critical'];

const GUIDE = `# Downed conductor

Treat every downed line as energized until it is tested and grounded.

## Keep people back

- Keep everyone at least **35 feet** away.
- On a wet road, or where the line touches a fence, double the distance.
- Do not drive over the conductor.

## Before you touch anything

1. Call the control room and give the pole number.
2. Wait for the switching order.
3. Test, then ground.

| Voltage | Closest approach |
| --- | --- |
| 4 kV | 2 ft 1 in |
| 12 kV | 2 ft 3 in |
`;
const PDF = Buffer.from('%PDF-1.4\n1 0 obj<</Type/Catalog/Pages 2 0 R>>endobj\n2 0 obj<</Type/Pages/Kids[3 0 R]/Count 1>>endobj\n3 0 obj<</Type/Page/Parent 2 0 R/MediaBox[0 0 300 200]>>endobj\ntrailer<</Root 1 0 R>>\n%%EOF\n');
const SCRIPT = JSON.parse(readFileSync(new URL('../../../schemas/examples/drill-demo.json', import.meta.url), 'utf8'));

export function more({ w, counts, role, say, stamp, find, match, order, move, Problem, picture }) {
  const iso = w.iso, now = w.now, ago = (min) => iso(now - min * MIN);
  const allowed = (a) => (w.permissions ?? []).includes(a);
  const none = (what) => { throw new Problem(404, 'not_found', `no such ${what}`); };

  // ---- people
  w.users = [...w.person].map(([id, display_name]) => ({ id, display_name, roles: id === w.me ? [role] : ['field_worker'], status: 'active' }))
    .concat([[31, 'N. Okafor'], [32, 'H. Lind'], [33, 'V. Marsh'], [34, 'Y. Tan'], [35, 'G. Pruitt']].map(([n, display_name]) => ({ id: uuid(n), display_name, roles: ['field_worker'], status: 'active' })))
    .sort((a, b) => a.display_name.localeCompare(b.display_name));
  const users = () => w.users.map((u) => { const c = w.crews.find((x) => x.active && x.members.some((m) => m.user_id === u.id)); return { ...u, crew_id: c?.id ?? null, lead: !!c?.members.find((m) => m.user_id === u.id).lead }; });

  // ---- the feed, from what the world already holds
  const at = (point) => point ?? null, name = (id) => w.person.get(id) ?? null, words = (s) => s.replaceAll('_', ' ');
  const raw = [];
  const put = (when, type, headline, { severity = null, user = null, geometry = null, refs = {}, links = {}, audio = null, body = {} } = {}) => raw.push({ at: when, type, severity, headline, user_id: user, user_name: name(user), geometry, refs, links, audio_session_id: allowed('feed.audio') ? audio : null, body });
  for (const { summary: r, detail } of w.reports) put(r.created_at, 'report_submitted', detail.report.title, { severity: r.severity, user: r.user_id, geometry: at(r.location.point), refs: { report_id: r.id, session_id: r.session_id }, links: { report: `/api/v1/reports/${r.id}` }, audio: r.session_id });
  for (const f of w.faults) f.history.slice(-2).forEach((h) => put(h.at, h.from ? 'fault_changed' : 'fault_filed', `${words(f.hazard_type).replace(/^./, (c) => c.toUpperCase())} ${h.from ? `is now ${words(h.to)}` : 'filed'}`, { severity: f.severity, user: h.actor, geometry: f.point, refs: { flag_id: f.id }, links: { flag: `/api/v1/hazard-flags/${f.id}` } }));
  for (const x of w.photos) put(x.created_at, 'photo_captioned', x.caption.text, { user: x.uploaded_by, geometry: x.point, refs: { photo_id: x.id, flag_id: x.flag_id }, links: { photo: `/api/v1/photos/${x.id}/content` } });
  put(ago(3), 'link_suggested', 'Two voltage sags 78 ft apart may be the same fault', { severity: 'info', refs: { flag_id: flt(409), other_flag_id: flt(404), link_id: `lnk_${pad(90)}` } });
  put(ago(440), 'weather_alert', 'Weather: Gale warning (warning)', { severity: 'medium', refs: { weather_layer_id: GALE, storm_event_id: w.storm } });
  put(ago(6), 'scouter_state', 'D. Patel is on the way to a job', { severity: 'info', user: uuid(12), refs: {} });
  if (['admin', 'auditor'].includes(role)) put(ago(25), 'break_glass', 'M. Torres asked for emergency access', { severity: 'high', user: uuid(16), refs: { break_glass_id: `bg_${pad(1, 20)}` } });
  raw.sort((a, b) => a.at.localeCompare(b.at));
  w.feed = raw.map((x, i) => ({ seq: i + 1, ...x }));
  w.addFeed = (type, headline, o) => { put(stamp(), type, headline, o); w.feed.push({ seq: w.feed.length + 1, ...raw.at(-1) }); say('feed'); return w.feed.at(-1); };
  w.filters = [{ id: `ff_${pad(1)}`, name: 'Critical near the pier', rule: { min_severity: 'critical', bbox: [-122.35, 47.60, -122.33, 47.61] }, created_at: ago(300), updated_at: ago(300) }];
  const inBox = (i, [x0, y0, x1, y1]) => { const p = i.geometry?.coordinates; return !!p && p[0] >= x0 && p[0] <= x1 && p[1] >= y0 && p[1] <= y1; };
  const passes = (i, r) => (!r.types?.length || r.types.includes(i.type)) && (!r.min_severity || (i.severity && LEVELS.indexOf(i.severity) >= LEVELS.indexOf(r.min_severity))) && (!r.bbox || inBox(i, r.bbox)) && (!r.user_ids?.length || r.user_ids.includes(i.user_id)) && (!r.q || i.headline.toLowerCase().includes(r.q.toLowerCase()));

  // ---- work orders
  const revise = (o, changes) => { const c = Object.fromEntries(Object.entries(changes).filter(([, v]) => JSON.stringify(v[0]) !== JSON.stringify(v[1]))); order(o); o.revisions.push({ version: o.version, actor: w.me, changes: c, at: o.updated_at }); return o; };
  const NEXT = { open: ['assigned', 'cancelled'], assigned: ['in_progress', 'open', 'cancelled'], in_progress: ['complete', 'assigned', 'cancelled'], complete: [], cancelled: [] };
  for (const o of w.orders) o.revisions = [{ version: 1, actor: w.me, changes: { status: [null, o.status], crew_id: [null, o.crew_id], priority: [null, o.priority], etr: [null, o.etr] }, at: o.created_at }];

  // ---- drills
  const parts = (s) => [...new Set([...(s.crews ?? []).flatMap((c) => c.members), ...s.calls.map((c) => c.part)])].sort();
  const drill = (n, scenario, cast, storm) => ({ id: `drl_${pad(n, 20)}`, name: scenario.name, storm_event_id: storm.id, scenario_sha256: sha(JSON.stringify(scenario)), cast, calls: scenario.calls.length, created_by: w.me, created_at: storm.started_at, scenario, played: 0 });
  const past = { id: `stm_${pad(1210)}`, version: 2, name: `DRILL: ${SCRIPT.name}`, status: 'closed', exercise: true, started_at: ago(8 * 1440), ended_at: ago(8 * 1440 - 40), created_by: w.me, updated_at: ago(8 * 1440 - 40) };
  w.storms.push(past);
  w.drills = [Object.assign(drill(1, SCRIPT, Object.fromEntries(parts(SCRIPT).map((p, i) => [p, uuid(31 + i)])), past), { played: 9 })];
  const shown = ({ scenario, played, ...d }) => ({ ...d, storm_status: find(w.storms, d.storm_event_id, 'storm').status });
  const result = (d) => {
    const calls = d.scenario.calls.map((c, i) => {
      const expect = c.expect ?? {};
      if (i >= d.played) return { call_id: c.id, part: c.part, got: { session: 'missing' }, expect, checks: {}, ok: false };
      const wrong = i === 2, got = { session: 'processed', outcome: 'report', report: true, hazard: expect.hazard ?? 'wire_down', severity: wrong ? 'high' : expect.severity ?? 'high', asset_id: null, fault: !!expect.fault, ...(expect.fault ? { fault_hazard: expect.hazard ?? 'wire_down', fault_severity: expect.severity ?? 'high', fault_in_drill: true } : {}), candidates: expect.candidates ?? [], notify: expect.notify ?? [] };
      const checks = Object.fromEntries(Object.keys(expect).map((k) => [k, !(wrong && k === 'severity')]));
      return { call_id: c.id, part: c.part, got, expect, checks, ok: Object.values(checks).every(Boolean) };
    });
    const n = (f) => calls.filter(f).length;
    return { drill_id: d.id, storm_status: shown(d).storm_status, scenario_sha256: d.scenario_sha256, result_sha256: sha(JSON.stringify(calls)), calls, totals: { calls: calls.length, played: n((c) => c.got.report), reports: n((c) => c.got.report), faults: n((c) => c.got.fault), ok: n((c) => c.ok), extra_sessions: 0 } };
  };

  // ---- guides
  w.functions = [['line', 'Line crews'], ['gas', 'Gas crews'], ['veg', 'Tree crews']].map(([code, n]) => ({ code, name: n }));
  w.files = new Map();
  const version = (gid, n, content_type, data, index) => { w.files.set(`${gid}/${n}`, { type: content_type, data }); return { version: n, sha256: sha(data), size: data.length, content_type, created_by: w.me, created_at: ago(9000 - n * 10), index }; };
  const read = (chunks, note = null) => ({ at: ago(8900), chunks, note });
  const g = (n, title, work_functions, versions, retired = false) => { const id = `gde_${pad(n)}`, vs = versions(id); return { id, title, work_functions, current_version: vs.at(-1)?.version ?? null, retired, created_at: ago(9100), versions: vs }; };
  w.guides = [
    g(1, 'Downed conductor', ['line'], (id) => [version(id, 1, 'text/markdown', Buffer.from(GUIDE.replace('35 feet', '30 feet')), read(4)), version(id, 2, 'text/markdown', Buffer.from(GUIDE), read(4))]),
    g(2, 'Insulator damage chart', [], (id) => [version(id, 1, 'image/png', picture(), read(0, 'a picture has no text to search'))]),
    g(3, 'Gas odor response', ['gas'], (id) => [version(id, 1, 'application/pdf', PDF, read(12))]),
    g(4, 'Old switching notes', ['line'], (id) => [version(id, 1, 'text/markdown', Buffer.from('# Old notes\n\nReplaced.\n'), read(1))], true),
  ];

  const routes = {
    'GET /users': () => ({ users: users() }),
    'GET /feed': ({ q }) => {
      const saved = q.get('filter_id') && find(w.filters, q.get('filter_id'), 'feed filter').rule;
      const own = { types: q.get('types')?.split(','), min_severity: q.get('severity'), bbox: q.get('bbox')?.split(',').map(Number), user_ids: q.get('user') ? [q.get('user')] : [], q: q.get('q') };
      const limit = Number(q.get('limit') ?? 50), after = q.get('after') && Number(q.get('after')), before = Number(q.get('before') ?? Infinity);
      let list = w.feed.filter((i) => (!saved || passes(i, saved)) && passes(i, own));
      list = after !== null ? list.filter((i) => i.seq > after) : list.filter((i) => i.seq < before).reverse();
      const items = list.slice(0, limit), more = list.length > limit;
      return { items, next: more ? { [after !== null ? 'after' : 'before']: items.at(-1).seq } : null, head: w.feed.at(-1)?.seq ?? 0 };
    },
    'GET /feed-filters': () => ({ filters: w.filters }),
    'POST /feed-filters': ({ body }) => { if (w.filters.some((f) => f.name === body.name)) throw new Problem(409, 'filter_name_taken', 'You already have a filter with this name.'); const f = { id: `ff_${pad(w.filters.length + 10)}`, ...body, created_at: stamp(), updated_at: stamp() }; w.filters.push(f); return [201, f]; },
    'PATCH /feed-filters/{filter_id}': ({ p, body }) => Object.assign(find(w.filters, p.filter_id, 'feed filter'), body, { updated_at: stamp() }),
    'DELETE /feed-filters/{filter_id}': ({ p }) => { find(w.filters, p.filter_id, 'feed filter'); w.filters = w.filters.filter((f) => f.id !== p.filter_id); return [204]; },

    'POST /storm-events': ({ body }) => { const s = { id: `stm_${pad(2000 + w.storms.length)}`, version: 1, name: body.name, status: 'active', exercise: !!body.exercise, started_at: stamp(), ended_at: null, created_by: w.me, updated_at: stamp() }; w.storms.push(s); say('storm_event'); return [201, s]; },
    'POST /storm-events/{storm_id}/closure': ({ p, req }) => { const s = find(w.storms, p.storm_id, 'storm'); match(req, s, 'precondition_failed'); Object.assign(s, { status: 'closed', version: s.version + 1, ended_at: stamp(), updated_at: stamp() }); say('storm_event'); return s; },

    'GET /work-orders': ({ q }) => ({ work_orders: w.orders.filter((o) => (!q.get('flag_id') || o.flags.some((f) => f.id === q.get('flag_id'))) && ['storm_event_id', 'crew_id', 'status'].every((k) => !q.get(k) || o[k] === q.get(k))).map(({ revisions, ...o }) => o) }),
    'GET /work-orders/{wo_id}': ({ p }) => find(w.orders, p.wo_id, 'work order'),
    'PATCH /work-orders/{wo_id}': ({ p, body, req }) => {
      const o = find(w.orders, p.wo_id, 'work order'), was = { ...o };
      match(req, o, 'precondition_failed');
      if (body.status && body.status !== o.status) {
        if (!NEXT[o.status].includes(body.status)) throw new Problem(409, 'invalid_transition', `a ${words(o.status)} work order can’t become ${words(body.status)}`);
        if (['assigned', 'in_progress'].includes(body.status) && !(body.crew_id ?? o.crew_id)) throw new Problem(409, 'invalid_transition', 'assign a crew first');
      }
      for (const k of ['crew_id', 'etr', 'status', 'note', 'priority']) if (body[k] != null) o[k] = body[k];
      if (body.clear_etr) o.etr = null;
      if (body.status === 'open') o.crew_id = null; else if (o.status === 'open' && o.crew_id) o.status = 'assigned';
      for (const id of body.add_flag_ids ?? []) find(w.faults, id, 'fault').work_order = { id: o.id, crew_id: o.crew_id, etr: o.etr };
      return revise(o, { ...Object.fromEntries(['crew_id', 'etr', 'status', 'note', 'priority'].map((k) => [k, [was[k], o[k]]])), flag_ids: [null, body.add_flag_ids?.length ? body.add_flag_ids : null], reason: [null, body.reason ?? null] });
    },

    'GET /drills': () => ({ drills: w.drills.map(shown).reverse() }),
    'GET /drills/{drill_id}': ({ p }) => shown(find(w.drills, p.drill_id, 'drill')),
    'GET /drills/{drill_id}/script': ({ p }) => { const d = find(w.drills, p.drill_id, 'drill'); return { drill_id: d.id, storm_event_id: d.storm_event_id, exercise: true, storm_status: shown(d).storm_status, parts: parts(d.scenario), crew: null, steps: d.scenario.calls.map((c) => ({ call_id: c.id, part: c.part, at_s: c.at_s, point: c.point, say: c.say, clip: c.clip ?? null })) }; },
    'GET /drills/{drill_id}/result': ({ p }) => result(find(w.drills, p.drill_id, 'drill')),
    'POST /drills': ({ body }) => {
      const { scenario, cast } = body, want = parts(scenario), ids = Object.values(cast);
      if (Object.keys(cast).sort().join() !== want.join()) throw new Problem(422, 'cast_mismatch', `cast exactly the scenario's parts: ${want.join(', ')}`);
      const busy = users().filter((u) => ids.includes(u.id) && u.crew_id);
      if (busy.length) throw new Problem(409, 'in_real_crew', `${busy.map((u) => u.display_name).join(', ')} ${busy.length === 1 ? 'is' : 'are'} on a crew`);
      const [, storm] = routes['POST /storm-events']({ body: { name: `DRILL: ${scenario.name}`, exercise: true } }), d = drill(w.drills.length + 1, scenario, cast, storm);
      w.drills.push(d); return [201, shown(d)];
    },

    'GET /work-functions': () => ({ work_functions: w.functions }),
    'GET /guides': () => ({ guides: w.guides }),
    'POST /guides': ({ body }) => { const x = { id: `gde_${pad(w.guides.length + 1)}`, title: body.title, work_functions: body.work_functions ?? [], current_version: null, retired: false, created_at: stamp(), versions: [] }; w.guides.push(x); return [201, x]; },
    'PATCH /guides/{gid}': ({ p, body }) => Object.assign(find(w.guides, p.gid, 'guide'), body),
    'PUT /guides/{gid}/file': ({ p, body }) => {
      const x = find(w.guides, p.gid, 'guide');
      if (!['application/pdf', 'image/png', 'image/jpeg', 'video/mp4', 'text/markdown'].includes(body.type)) throw new Problem(415, 'unsupported_media_type', 'a guide is a PDF, picture, MP4 or Markdown file');
      const n = x.versions.length + 1;
      x.versions.push({ ...version(x.id, n, body.type, body.bytes, { at: stamp(), chunks: body.type.startsWith('image') ? 0 : 3, note: null }), created_at: stamp() }); x.current_version = n;
      return [201, x];
    },
    'POST /protocols/ask': ({ body }) => {
      if (w.modelsDown) throw new Problem(503, 'unavailable', 'the local models are not running');
      const q = body.question, quote = 'Keep everyone at least 35 feet away.', hit = /line|wire|conductor|feet|far/i.test(q);
      return { question: q, answer: hit ? 'Keep everyone at least 35 feet from a downed line, and double that on a wet road.' : null, covered: hit, refused: !hit, dropped: hit ? 1 : 0, citations: hit ? [[quote, 'Downed conductor > Keep people back'], ['On a wet road, or where the line touches a fence, double the distance.', 'Downed conductor > Keep people back']].map(([t, section_path]) => ({ doc_id: w.guides[0].id, version: '2', section_path, quote: t, title: w.guides[0].title, offset: 120, length: t.length })) : [] };
    },
  };
  /** Answers that are files: [path, run(match) → {type, data, name?}]. */
  const files = [
    [/^\/guides\/(\w+)\/versions\/(\d+)\/content$/, (m) => w.files.get(`${m[1]}/${m[2]}`) ?? none('version')],
    [/^\/work-orders\/(\w+)\/evidence-pack$/, (m) => ({ type: 'application/zip', name: `evidence-${find(w.orders, m[1], 'work order').id.slice(-4)}.zip`, data: Buffer.from('PK\x05\x06' + '\0'.repeat(18), 'latin1') })],
  ];
  const rest = admin({ w, role, stamp, find, say, Problem }), rules = governance({ w, stamp, find, say, Problem }), work = desk({ w, stamp, find, say, move, Problem }), filed = reports({ w, stamp, say, Problem }), people = field({ w, stamp, find, say, Problem }), counted = analysis({ w, find, counts, Problem });
  return { routes: { ...routes, ...rest.routes, ...rules.routes, ...work.routes, ...filed.routes, ...people.routes, ...counted.routes }, files: [...files, ...rest.files, ...rules.files, ...work.files] };
}

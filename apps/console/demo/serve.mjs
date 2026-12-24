// The built console with a pretend server behind it: `npm run build && npm run demo`, then http://localhost:5190.
// Invented data only (world.mjs), kept in memory. It answers with the appliance's own headers, so a console that
// needs another origin or an inline script fails here too. It checks its own answers against schemas/openapi.yaml.
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { extname, join, normalize } from 'node:path';
import { fileURLToPath } from 'node:url';
import { deflateSync } from 'node:zlib';
import { GeoJSONVT } from '@maplibre/geojson-vt';
import { fromGeojsonVt } from '@maplibre/vt-pbf';
import Ajv from 'ajv/dist/2020.js';
import formats from 'ajv-formats';
import { parse } from 'yaml';
import { more } from './more.mjs';
import { CIRCUIT, FEEDER, flt, GALE, makeWorld, meters, TILES } from './world.mjs';

const here = fileURLToPath(new URL('.', import.meta.url)), ROOT = join(here, '../../..'), DIST = join(here, '../dist');
const CSP = /header Content-Security-Policy "([^"]+)"/.exec(readFileSync(join(ROOT, 'deploy/caddy-routes.caddy'), 'utf8'))[1];
const TYPES = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript', '.mjs': 'text/javascript', '.css': 'text/css', '.woff2': 'font/woff2', '.woff': 'font/woff', '.svg': 'image/svg+xml', '.json': 'application/json', '.txt': 'text/plain' };
const spec = parse(readFileSync(join(ROOT, 'schemas/openapi.yaml'), 'utf8'));

// ---- the contract
const ajv = new Ajv({ strict: false, allErrors: false, validateFormats: true });
formats(ajv);
ajv.addSchema({ $id: 'https://demo/api', ...spec });
for (const f of readdirSync(join(ROOT, 'schemas')).filter((n) => n.endsWith('.schema.json'))) { const { $id, ...rest } = JSON.parse(readFileSync(join(ROOT, 'schemas', f), 'utf8')); ajv.addSchema({ ...rest, $id: `https://demo/${f}` }); }
const compiled = new Map();
function check(template, method, status, body, side) {
  const key = `${method} ${template} ${status} ${side}`;
  if (!compiled.has(key)) {
    const esc = template.replaceAll('~', '~0').replaceAll('/', '~1').replaceAll('{', '%7B').replaceAll('}', '%7D');
    const op = spec.paths[template]?.[method.toLowerCase()];
    const node = side === 'request' ? op?.requestBody?.content?.['application/json']?.schema : op?.responses?.[status]?.content?.['application/json']?.schema;
    const where = side === 'request' ? 'requestBody' : `responses/${status}`;
    compiled.set(key, !op ? () => { throw new Error('no such operation'); } : node ? ajv.compile({ $ref: `https://demo/api#/paths/${esc}/${method.toLowerCase()}/${where}/content/application~1json/schema` }) : null);
  }
  const v = compiled.get(key);
  return v && !v(body) ? `${key}: ${ajv.errorsText(v.errors)}` : null;
}

// ---- pictures and sound, drawn here so the repo holds none
function png(w, h, at) {
  const raw = Buffer.alloc((w * 3 + 1) * h);
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) raw.set(at(x / w, y / h), y * (w * 3 + 1) + 1 + x * 3);
  const crcT = [...Array(256).keys()].map((n) => { for (let k = 0; k < 8; k++) n = n & 1 ? 0xedb88320 ^ (n >>> 1) : n >>> 1; return n >>> 0; });
  const crc = (b) => { let c = ~0; for (const x of b) c = crcT[(c ^ x) & 255] ^ (c >>> 8); return ~c >>> 0; };
  const chunk = (t, d) => { const b = Buffer.concat([Buffer.from(t), d]), o = Buffer.alloc(b.length + 8); o.writeUInt32BE(d.length); b.copy(o, 4); o.writeUInt32BE(crc(b), b.length + 4); return o; };
  const head = Buffer.alloc(13); head.writeUInt32BE(w); head.writeUInt32BE(h, 4); head.set([8, 2, 0, 0, 0], 8);
  return Buffer.concat([Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]), chunk('IHDR', head), chunk('IDAT', deflateSync(raw)), chunk('IEND', Buffer.alloc(0))]);
}
const insulator = (fixed) => png(640, 480, (x, y) => {
  const skirts = Math.abs(x - 0.5) < 0.075 + 0.055 * Math.abs(Math.sin((y - 0.2) * 32)) && y > 0.2 && y < 0.62;
  if (skirts) { if (!fixed && y > 0.3 && y < 0.42 && Math.abs(x - 0.5 - 0.05 * Math.sin(y * 60)) < 0.035) return [38, 28, 26]; const s = 1 - Math.abs(x - 0.47) * 2.2; return fixed ? [150 * s, 160 * s, 172 * s] : [176 * s, 112 * s, 74 * s]; }
  if (y > 0.62 && y < 0.74) return [112 - 30 * ((x * 23) % 1), 84 - 22 * ((x * 23) % 1), 58]; // crossarm
  if (Math.abs(x - 0.82) < 0.05 && y > 0.1) return [92, 70, 50];
  if (Math.abs(y - 0.19) < 0.012) return [52, 56, 62]; // conductor
  return [150 + 50 * y, 172 + 40 * y, 196 + 24 * y];
});
let pictures;
function tone(seq) {
  const rate = 8000, n = rate * 4, b = Buffer.alloc(44 + n * 2);
  b.write('RIFF'); b.writeUInt32LE(36 + n * 2, 4); b.write('WAVEfmt ', 8); b.writeUInt32LE(16, 16); b.writeUInt16LE(1, 20); b.writeUInt16LE(1, 22); b.writeUInt32LE(rate, 24); b.writeUInt32LE(rate * 2, 28); b.writeUInt16LE(2, 32); b.writeUInt16LE(16, 34); b.write('data', 36); b.writeUInt32LE(n * 2, 40);
  for (let i = 0; i < n; i++) b.writeInt16LE(Math.round(1600 * Math.sin((2 * Math.PI * (220 + 40 * seq) * i) / rate) * Math.sin((Math.PI * i) / n)), 44 + i * 2);
  return b;
}
const indexes = Object.fromEntries(Object.entries(TILES).map(([k, features]) => [k, new GeoJSONVT({ type: 'FeatureCollection', features }, { maxZoom: 14 })]));

class Problem extends Error { constructor(status, code, detail, extra = {}) { super(detail); Object.assign(this, { status, code, extra }); } }
const STATUSES = ['reported', 'assigned', 'in_progress', 'remediated', 'verified', 'cancelled', 'duplicate'], SEVERITIES = ['critical', 'high', 'medium', 'low', 'info'];
const ACTIVE = ['reported', 'assigned', 'in_progress'];
const CLOSED = ['verified', 'cancelled', 'duplicate'];
const MOVES = { reported: ['assigned', 'in_progress', 'cancelled', 'duplicate'], assigned: ['in_progress', 'reported', 'cancelled', 'duplicate'], in_progress: ['remediated', 'assigned', 'cancelled', 'duplicate'], remediated: ['verified', 'in_progress'] };
const tally = (keys, items, of) => Object.fromEntries(keys.map((k) => [k, items.filter((x) => of(x) === k).length]));
const quantile = (v, q) => (v.length ? v.sort((a, b) => a - b)[Math.min(v.length - 1, Math.floor(v.length * q))] : null);

export async function start({ port = 0, role = 'supervisor', basemap = null } = {}) {
  if (!existsSync(join(DIST, 'index.html'))) throw new Error('Build the console first: npm run build');
  const w = makeWorld({ role });
  const log = { problems: [], requests: [], writes: [] };
  const streams = new Set();
  const say = (type) => { for (const s of streams) s.write(`data: ${JSON.stringify({ t: 'sync', type })}\n\n`); };
  const stamp = () => new Date().toISOString();
  const find = (list, id, what) => list.find((x) => x.id === id) ?? (() => { throw new Problem(404, 'not_found', `no such ${what}`); })();
  const match = (req, x, code = 'version_conflict') => { const m = /"?(\d+)"?/.exec(req.headers['if-match'] ?? ''); if (m && Number(m[1]) !== x.version) throw new Problem(412, code, `It is at version ${x.version} now.`, { current_version: x.version }); };
  const flag = (f) => { const { asset_id, storm_event_id, work_order, priority, history, ...rest } = f; return rest; };
  const circuit = (f) => { const id = CIRCUIT[f.asset_id]; return id ? { id, name: TILES.assets.find((a) => a.properties.id === id).properties.name } : null; };
  const crewOf = (o) => w.crews.find((c) => c.id === o?.crew_id) ?? null;
  const word = (f) => { // when the crew got the fault, and its last change to it
    if (!crewOf(f.work_order)) return { assigned_at: null, crew_update_at: null };
    const at = f.history.findLast((h) => h.to === 'assigned')?.at ?? f.created_at, own = new Set(crewOf(f.work_order).members.map((m) => m.user_id));
    return { assigned_at: at, crew_update_at: f.history.findLast((h) => own.has(h.actor) && h.at >= at)?.at ?? null };
  };
  const quiet = (f, t = Date.now()) => !!crewOf(f.work_order) && ACTIVE.includes(f.status) && t - Date.parse(word(f).crew_update_at ?? word(f).assigned_at) >= 120 * 60_000;
  const item = (f) => { const { history, ...rest } = f; return { ...rest, circuit: circuit(f), work_order: f.work_order && { ...f.work_order, ...word(f) } }; };
  const move = (f, to, { note = null, duplicate_of } = {}) => {
    if (!MOVES[f.status]?.includes(to)) throw new Problem(409, 'invalid_transition', `A ${f.status} fault can’t become ${to}.`);
    f.version += 1;
    f.history.push({ version: f.version, from: f.status, to, actor: w.me, at: stamp(), point: f.point, note });
    f.status = to; f.updated_at = stamp();
    if (duplicate_of) f.duplicate_of = duplicate_of;
    if (to === 'verified') f.verified_by = w.me;
    if (to === 'in_progress') f.resolved_by = null;
    w.syncOrders(); say('hazard_flag');
    return { ...flag(f), history: f.history };
  };
  const inStorm = (q) => (!q.get('storm_event_id') || q.get('storm_event_id') === w.storm ? w.faults : []);
  const near = (f) => w.territories.reduce((a, b) => (meters(f.point.coordinates, b[2]) < meters(f.point.coordinates, a[2]) ? b : a))[0];
  const counts = (list) => { const kept = list.filter((f) => f.status !== 'duplicate'); return { total: kept.length, by_status: tally(STATUSES.slice(0, 6), kept, (f) => f.status), by_severity: tally(SEVERITIES, kept, (f) => f.severity) }; };
  const scope = (q) => ({ storm_event_id: q.get('storm_event_id'), exercise: q.get('storm_event_id') ? false : null, from: q.get('from'), to: q.get('to') });
  const order = (o) => { o.version += 1; o.updated_at = stamp(); for (const f of w.faults) if (f.work_order?.id === o.id) f.work_order = { id: o.id, crew_id: o.crew_id, etr: o.etr }; w.syncOrders(); say('work_order'); return o; };

  function kpis(id, asOf) {
    const s = find(w.storms, id, 'storm'), t = asOf ? Date.parse(asOf) : Date.now();
    const at = (id === w.storm ? w.faults : []).map((f) => ({ f, h: f.history.filter((x) => Date.parse(x.at) <= t) })).filter((x) => x.h.length).map((x) => ({ ...x, status: x.h.at(-1).to }));
    const open = at.filter((x) => !CLOSED.includes(x.status)), counted = at.filter((x) => !['cancelled', 'duplicate'].includes(x.status));
    const reach = (k) => counted.filter((x) => x.h.some((h) => h.to === k)).length;
    const time = (k) => { const done = [], now = []; for (const { h } of counted) h.forEach((x, i) => { if (x.to !== k) return; if (h[i + 1]) done.push((Date.parse(h[i + 1].at) - Date.parse(x.at)) / 1000); else now.push((t - Date.parse(x.at)) / 1000); }); return { finished: done.length, median_seconds: quantile(done, 0.5), p90_seconds: quantile(done, 0.9), current: now.length, oldest_current_seconds: now.length ? Math.max(...now) : null }; };
    const reports = w.reports.map((r) => r.summary), feeders = new Set(open.filter((x) => x.f.asset_id).map((x) => x.f.asset_id));
    return {
      storm_event: { id: s.id, name: s.name, status: s.status, exercise: s.exercise, started_at: s.started_at, ended_at: s.ended_at }, as_of: w.iso(t), exercise: false,
      faults: { total: at.length, open: open.length, by_status: tally(STATUSES, at, (x) => x.status), open_by_severity: tally(SEVERITIES, open, (x) => x.f.severity) },
      funnel: STATUSES.slice(0, 5).map((stage) => ({ stage, reached: reach(stage), share: counted.length ? reach(stage) / counted.length : null })),
      time_in_status: Object.fromEntries(STATUSES.slice(0, 4).map((k) => [k, time(k)])),
      work_orders: { total: w.orders.length, by_status: tally(['open', 'assigned', 'in_progress', 'complete', 'cancelled'], w.orders, (o) => o.status) },
      reports: { total: reports.length, urgent: reports.filter((r) => r.urgent).length, by_review_state: tally(['machine_draft', 'pending_review', 'confirmed', 'auto_accepted', 'withdrawn'], reports, (r) => r.review_state) },
      customers_out: { kind: 'estimate', label: 'estimate', value: feeders.size ? 1420 + 900 * Math.min(4, Math.round(open.length / 5)) : null, assets_counted: feeders.size, assets_nested: 0, counts_as_of: { oldest: '2026-12-18', newest: '2026-12-18' }, missing: [{ input: 'fault_asset', count: open.filter((x) => !x.f.asset_id).length, detail: 'open faults not matched to an asset' }].filter((x) => x.count) },
    };
  }

  // Each handler returns [status, body, headers?], or a body for 200.
  const routes = {
    'GET /me': () => ({ org: { id: '00000000-0000-4000-8000-00000000a001', slug: 'harborgrid', name: 'HarborGrid (demo)' }, user: { id: w.me, display_name: 'M. Chen' }, roles: [role], break_glass: [], permissions: w.permissions, break_glass_permissions: [], work_functions: [], territories: [], access_expires_at: null, credential: 'web_key', web_key_id: w.keys[0].id, signed_in_at: Math.floor(Date.now() / 1000) }),
    'GET /licence': () => ({ state: 'valid', locked: false, id: 'lic_demo', licensee: 'HarborGrid (demo)', issued_at: '2026-01-01', expires_at: '2027-12-31', days_left: 373, features: [], users: null, banner: null }),
    'GET /storm-events': () => ({ storm_events: w.storms }),
    'GET /storm-events/{storm_id}/kpis': ({ p, q }) => kpis(p.storm_id, q.get('as_of')),
    'GET /setup/lists/{list_name}': ({ p }) => ({ list: p.list_name, items: p.list_name === 'hazard_type' ? w.hazards.map(([code, name, network], sort) => ({ code, name, attrs: { network }, active: true, sort, updated_at: w.storms[0].started_at })) : [] }),
    'GET /setup/templates/{code}': () => { if (!w.checklist) throw new Problem(404, 'not_found', 'no such template'); return w.checklist; },
    'GET /crews': () => ({ crews: w.crews }),
    'GET /roster': () => ({ as_of: stamp(), stale_after_s: 300, live_positions: true, summary: { scouters: w.scouters.length, on_shift: w.scouters.filter((s) => s.state !== 'off_shift').length, stale: 0, by_state: tally(['off_shift', 'available', 'reporting', 'verifying', 'en_route', 'on_job', 'unavailable'], w.scouters, (s) => s.state) }, scouters: w.scouters }),
    'GET /roster/stats': ({ q }) => {
      const one = (s, i) => ({ time_in_state_s: { off_shift: 0, available: 9000 + i * 300, reporting: 1300, verifying: 400, en_route: 2600, on_job: 7000 - i * 250, unavailable: 0 }, on_shift_s: s ? (4.5 + (i % 6) * 0.6) * 3600 : 0, reports: 3 + (i % 4), reports_per_on_shift_hour: 0.7, shifts: 1, first_report_in_shift: { count: 1, median_s: 1500, p90_s: 2400, shifts_without_report: 0 }, verify_turnaround: { count: 3, median_s: 50, p90_s: 120, timed_out: 0 }, messages: { received: 4, acknowledged: 4, acknowledged_share: 1 }, faults_found: w.faults.filter((f) => f.identified_by === s?.user_id).length, faults_resolved: w.faults.filter((f) => f.resolved_by === s?.user_id).length });
      return { from: q.get('from') ?? w.storms[0].started_at, to: q.get('to') ?? stamp(), storm_event_id: q.get('storm'), totals: { ...one(null, 0), scouters: 12 }, scouters: w.scouters.map((s, i) => ({ user_id: s.user_id, display_name: s.display_name, ...one(s.state === 'off_shift' ? null : s, i) })) };
    },
    'GET /fleet': () => ({ as_of: stamp(), stale_after_min: 30, summary: { devices: 12, stale: 1, low_battery: 0, sessions_receiving: 1, app_versions: [{ app_version: '1.8.0', devices: 12 }] }, devices: w.scouters.map((s, i) => ({ device_id: s.device_id, user_id: s.user_id, display_name: s.display_name, model: 'Demo phone', app_version: '1.8.0', os_sdk: 36, enrolled_at: w.storms[1].started_at, last_upload_at: i === 10 ? w.storms[1].ended_at : stamp(), stale: i === 10, sessions_receiving: i === 11 ? 1 : 0, reported_queue: null, battery: s.battery ? { pct: s.battery, charging: false, at: stamp() } : null })) }),
    // Words only, and only every word: enough to show the screen. The server's search.py does the real matching.
    'GET /search': ({ q }) => {
      const text = q.get('q'), terms = text.toLowerCase().match(/[a-z0-9]+/g) ?? [], storm = !q.get('storm_event_id') || q.get('storm_event_id') === w.storm;
      const parts = (s) => s.split(/([a-z0-9]+)/i).filter(Boolean).map((t) => ({ text: t, hit: terms.some((x) => x.length > 1 && t.toLowerCase().startsWith(x)) }));
      const has = (s) => terms.length > 0 && terms.every((x) => s.toLowerCase().includes(x));
      const items = [];
      const add = (f, r) => {
        const sources = [['note', f?.note], ['transcript', r?.detail.transcript.text], ['report', r?.summary.spoken_summary]].filter((x) => x[1]);
        const id = (f ?? r.summary).id, number = new RegExp(`^${f ? 'flt' : 'rpt'}-?${id.slice(-4)}$`, 'i').test(text.trim()), on = f && circuit(f), asset = on && on.name.toLowerCase() === text.trim().toLowerCase() ? on.name : null;
        const by = [number && 'number', asset && 'asset', sources.some(([, s]) => has(s)) && 'words'].filter(Boolean);
        if (!by.length) return;
        const [where, s] = sources.find(([, x]) => has(x)) ?? sources[0] ?? [null, ''];
        items.push({ kind: f ? 'fault' : 'report', id, report_id: r?.summary.id ?? null, matched: by, asset, title: r?.detail.report.title ?? null, hazard_type: f?.hazard_type ?? r.detail.report.fields.hazard, severity: (f ?? r.summary).severity,
          state: f ? f.status : r.summary.review_state, urgent: !!r?.summary.urgent, created_at: (f ?? r.summary).created_at, point: f?.point ?? null, where, snippet: parts(s) });
      };
      const of = (f) => w.reports.find((r) => r.summary.id === f.report_id);
      if (storm && q.get('kind') !== 'report') for (const f of w.faults) add(f, of(f));
      if (storm && q.get('kind') !== 'fault') for (const r of w.reports) if (q.get('kind') === 'report' || !w.faults.some((f) => f.report_id === r.summary.id)) add(null, r);
      return { query: text, meaning: w.meaning ?? true, count: items.length, items: items.slice(0, Number(q.get('limit') ?? 20)) };
    },
    'GET /queue': ({ q }) => {
      const st = q.getAll('status'), sev = q.getAll('severity');
      let list = inStorm(q).filter((f) => (!q.get('flag_id') || f.id === q.get('flag_id')) && (q.get('flag_id') || (st.length ? st.includes(f.status) : !CLOSED.includes(f.status))) && (!sev.length || sev.includes(f.severity)) && (!q.get('territory_id') || near(f) === q.get('territory_id'))
        && (q.get('crew') !== 'none' || (ACTIVE.includes(f.status) && !f.work_order?.crew_id)) && (q.get('crew') !== 'silent' || quiet(f)));
      list = list.toSorted((a, b) => (q.get('sort') === 'newest' ? Date.parse(b.created_at) - Date.parse(a.created_at) : b.priority.score - a.priority.score)).slice(0, Number(q.get('limit') ?? 100));
      return { flags: list.map(item), count: list.length };
    },
    'GET /attention': ({ q }) => { // the server's rules (attention.py) at their default limits, one fault to a work order
      const t = Date.now(), min = (iso) => Math.floor((t - Date.parse(iso)) / 60_000), items = [];
      const add = (rule, key, reason, since, faults, extra = {}) => { const by = faults.toSorted((a, b) => SEVERITIES.indexOf(a.severity) - SEVERITIES.indexOf(b.severity)); items.push({ id: `${rule}:${key}`, rule, severity: by[0].severity, reason, since, faults: by.map(({ id, hazard_type, severity, status, point }) => ({ id, hazard_type, severity, status, point })), work_order_id: null, crew: null, circuit: null, ...extra }); };
      const open = inStorm(q).filter((f) => ACTIVE.includes(f.status) && (!q.get('territory_id') || near(f) === q.get('territory_id')));
      for (const f of open) {
        const crew = crewOf(f.work_order), on = crew && { work_order_id: f.work_order.id, crew: { id: crew.id, name: crew.name } }, { assigned_at, crew_update_at } = word(f);
        if (!crew && ['critical', 'high'].includes(f.severity) && min(f.created_at) >= 30) add('unassigned', f.id, `No crew for ${min(f.created_at)} min. The limit for critical and high faults is 30 min.`, f.created_at, [f]);
        if (quiet(f, t)) add('crew_silent', on.work_order_id, crew_update_at ? `No update from ${crew.name} for ${min(crew_update_at)} min; their phones are connected.` : `No update from ${crew.name} since it got the work order ${min(assigned_at)} min ago; their phones are connected.`, crew_update_at ?? assigned_at, [f], on);
        if (crew && f.work_order.etr && Date.parse(f.work_order.etr) < t) add('etr_overdue', on.work_order_id, `The restore time passed ${min(f.work_order.etr)} min ago and 1 fault is still open.`, f.work_order.etr, [f], on);
      }
      for (const [id, group] of Map.groupBy(open.filter((f) => circuit(f) && min(f.created_at) <= 60), (f) => circuit(f).id)) if (group.length >= 4) add('fault_cluster', id, `${group.length} faults filed on ${circuit(group[0]).name} in the last 60 min. They may share a cause.`, group.map((f) => f.created_at).sort()[0], group, { circuit: circuit(group[0]) });
      items.sort((a, b) => SEVERITIES.indexOf(a.severity) - SEVERITIES.indexOf(b.severity) || a.since.localeCompare(b.since));
      return { as_of: stamp(), count: items.length, truncated: false, items };
    },
    // Most of the server's lines (situation.py), over the same made-up storm.
    'GET /digest': ({ q }) => {
      const t = Date.now(), hours = Number(q.get('hours') ?? 12), since = t - hours * 3_600_000, ter = q.get('territory_id'), lines = [];
      const span = (ms) => { const m = Math.max(0, Math.floor(ms / 60_000)); return m < 60 ? `${m} min` : `${Math.floor(m / 60)} h${m % 60 ? ` ${m % 60} min` : ''}`; };
      const many = (n, one, more) => `${n} ${n === 1 ? one : more}`, by = (list) => SEVERITIES.map((s) => [list.filter((f) => f.severity === s).length, s]).filter(([n]) => n).map((x) => x.join(' ')).join(', ');
      const add = (key, text, count, kind, list) => lines.push({ key, section: key.split('.')[0], text, count, refs: list.slice(0, 20).map((x) => ({ kind, id: x.id })), more: Math.max(0, list.length - 20) });
      const mine = inStorm(q).filter((f) => !ter || near(f) === ter).toSorted((a, b) => SEVERITIES.indexOf(a.severity) - SEVERITIES.indexOf(b.severity)), open = mine.filter((f) => ACTIVE.includes(f.status));
      add('open.total', open.length ? `${many(open.length, 'fault is', 'faults are')} open: ${by(open)}.` : 'No fault is open.', open.length, 'fault', open);
      const free = open.filter((f) => !crewOf(f.work_order)), fixed = mine.filter((f) => f.status === 'remediated');
      if (free.length) add('open.no_crew', `${many(free.length, 'open fault has', 'open faults have')} no crew: ${by(free)}.`, free.length, 'fault', free);
      if (fixed.length) add('open.to_verify', `${many(fixed.length, 'fixed fault waits', 'fixed faults wait')} for a sign-off.`, fixed.length, 'fault', fixed);
      const items = routes['GET /attention']({ q }).items, rule = (r) => items.filter((i) => i.rule === r), oldest = (g) => span(t - Math.min(...g.map((i) => Date.parse(i.since))));
      const say4 = { unassigned: (g) => `${many(g.length, 'critical or high fault has', 'critical or high faults have')} waited over 30 min for a crew; the longest for ${oldest(g)}.`, crew_silent: (g) => `${many(g.length, 'work order has', 'work orders have')} had no crew update for over 2 h (${g.map((i) => i.crew.name).join(', ')}); the longest for ${oldest(g)}.`,
        etr_overdue: (g) => `${many(g.length, 'restore time has', 'restore times have')} passed with faults still open (${g.map((i) => i.crew.name).join(', ')}); the oldest ${oldest(g)} ago.`, fault_cluster: (g) => `${many(g.length, 'group', 'groups')} of new faults may share a cause: ${g.map((i) => `${i.faults.length} on ${i.circuit.name}`).join(', ')}.` };
      for (const [r, text] of Object.entries(say4)) { const g = rule(r); if (g.length) add(`attention.${r}`, text(g), g.length, 'fault', g.flatMap((i) => i.faults)); }
      const at = (f, to) => { const h = f.history.findLast((x) => x.to === to); return h && Date.parse(h.at) >= since; }, start = lines.length;
      const change = (key, text, list, kind = 'fault') => { if (list.length) add(`changes.${key}`, `${text} in the last ${hours} h.`, list.length, kind, list); };
      const filed = mine.filter((f) => Date.parse(f.created_at) >= since), repaired = mine.filter((f) => ['remediated', 'verified'].includes(f.status) && at(f, 'remediated')), verified = mine.filter((f) => f.status === 'verified' && at(f, 'verified'));
      change('filed', `${many(filed.length, 'fault was', 'faults were')} filed (${by(filed)})`, filed); change('fixed', `${many(repaired.length, 'fault was', 'faults were')} fixed`, repaired); change('verified', `${many(verified.length, 'repair was', 'repairs were')} verified`, verified);
      const reps = inStorm(q).length && !ter ? w.reports.map((r) => r.summary) : [], news = reps.filter((r) => Date.parse(r.created_at) >= since), wait = reps.filter((r) => ['machine_draft', 'pending_review'].includes(r.review_state));
      change('reports', `${many(news.length, 'report was', 'reports were')} received`, news, 'report');
      if (lines.length === start) add('changes.none', `Nothing was filed, fixed, verified or reported in the last ${hours} h.`, 0, 'fault', []);
      const busy = open.filter((f) => crewOf(f.work_order)), due = busy.filter((f) => f.work_order.etr && Date.parse(f.work_order.etr) >= t && Date.parse(f.work_order.etr) <= t + 4 * 3_600_000).toSorted((a, b) => a.work_order.etr.localeCompare(b.work_order.etr)), crews = new Set(busy.map((f) => f.work_order.crew_id)).size;
      if (busy.length) add('crews.working', `${many(crews, 'crew is', 'crews are')} on ${many(busy.length, 'open work order', 'open work orders')}.`, crews, 'fault', busy);
      if (due.length) add('crews.etr_due', `${many(due.length, 'restore time falls', 'restore times fall')} due in the next 4 h; the first in ${span(Date.parse(due[0].work_order.etr) - t)} (${crewOf(due[0].work_order).name}).`, due.length, 'fault', due);
      for (const g of [...Map.groupBy(open.filter(circuit), (f) => circuit(f).id).values()].filter((x) => x.length > 1)) add(`feeders.${circuit(g[0]).id}`, `${circuit(g[0]).name} has ${g.length} open faults: ${by(g)}.`, g.length, 'fault', g);
      if (wait.length) add('reports.unconfirmed', `${many(wait.length, 'report is', 'reports are')} not confirmed by the scouter yet; the oldest came in ${span(t - Math.min(...wait.map((r) => Date.parse(r.created_at))))} ago.`, wait.length, 'report', wait);
      for (const [type, one, more] of [['roadblock', 'roadblock is', 'roadblocks are'], ['flooding', 'flooding alert is', 'flooding alerts are']]) { const a = w.alerts.filter((x) => x.status === 'active' && x.alert_type === type); if (a.length) add(`alerts.${type}`, `${many(a.length, one, more)} in force.`, a.length, 'crew_alert', a); }
      return { as_of: new Date(t).toISOString(), since: new Date(since).toISOString(), storm_event_id: q.get('storm_event_id'), territory_id: ter, hours, truncated: false, lines };
    },
    // The AI draft (digestdraft.py): here the rules' own first lines, ready a moment after it is asked for.
    'GET /digest/draft': ({ q }) => {
      const now = routes['GET /digest']({ q }), said = (d) => JSON.stringify(d.lines.map((l) => [l.key, l.count])), of = `${q.get('storm_event_id')} ${q.get('territory_id')} ${now.hours}`, x = w.draft?.of === of ? w.draft : null;
      if (x?.state === 'waiting' && Date.now() > x.due) x.state = w.draftFails ? 'failed' : 'ready';
      const ready = x?.state === 'ready';
      return { state: w.draftOff ? 'off' : x?.state ?? 'none', reason: x?.state === 'failed' ? w.draftFails : null, as_of: ready ? x.digest.as_of : null, model: ready ? 'demo' : null, current: ready && said(x.digest) === said(now),
        sentences: ready ? x.digest.lines.filter((l, i) => i < 2 || l.section === 'attention').map((l) => ({ text: l.text, lines: [l.key] })) : [] };
    },
    'POST /digest/draft': ({ q }) => { const digest = routes['GET /digest']({ q }); w.draft = { of: `${q.get('storm_event_id')} ${q.get('territory_id')} ${digest.hours}`, state: 'waiting', due: Date.now() + 1500, digest }; return routes['GET /digest/draft']({ q }); },
    'GET /hazard-flags': ({ q }) => { const at = [Number(q.get('lon')), Number(q.get('lat'))]; return { flags: w.faults.filter((f) => !CLOSED.includes(f.status)).map((f) => ({ ...flag(f), distance_m: Math.round(meters(at, f.point.coordinates) * 10) / 10 })).filter((f) => f.distance_m <= Number(q.get('radius_m') ?? 500)).sort((a, b) => a.distance_m - b.distance_m) }; },
    'POST /hazard-flags': ({ body }) => {
      const existing = w.faults.filter((f) => !CLOSED.includes(f.status) && f.hazard_type === body.hazard_type).map((f) => ({ ...flag(f), distance_m: Math.round(meters(body.point.coordinates, f.point.coordinates) * 10) / 10 })).filter((f) => f.distance_m <= 45.72);
      if (existing.length && !body.confirm_new) throw new Problem(409, 'possible_duplicate', 'An open fault of this type is within 150 ft.', { existing });
      const n = 700 + w.faults.length, at = stamp();
      const f = { id: flt(n), version: 1, hazard_type: body.hazard_type, severity: body.severity, status: 'reported', point: body.point, note: body.note ?? null, report_id: null, duplicate_of: null, group_id: null, identified_by: w.me, resolved_by: null, verified_by: null, identified_by_me: true, resolved_by_me: false, created_at: at, updated_at: at, history: [{ version: 1, from: null, to: 'reported', actor: w.me, at, point: body.point, note: body.note ?? null }], asset_id: null, storm_event_id: w.storm, work_order: null, priority: { score: 28, reasons: [{ factor: 'severity', points: 28, detail: `${body.severity} severity` }], missing: ['asset', 'customer_counts'] } };
      w.faults.push(f); say('hazard_flag');
      return [201, { ...flag(f), history: f.history }];
    },
    'GET /hazard-flags/{fid}': ({ p }) => { const f = find(w.faults, p.fid, 'fault'); return { ...flag(f), history: f.history }; },
    'POST /hazard-flags/{fid}/transitions': ({ p, body, req }) => {
      const f = find(w.faults, p.fid, 'fault');
      match(req, f);
      if (body.to === 'verified' && w.checklistRequired !== false && !w.signOffs.some((s) => s.flag_id === f.id)) throw new Problem(409, 'checklist_required', 'Sign the safe-to-re-energize checklist first.');
      return move(f, body.to, body);
    },
    'GET /hazard-flags/{fid}/priority': ({ p }) => { const f = find(w.faults, p.fid, 'fault'); return { ...f.priority, flag_id: f.id }; },
    'GET /hazard-flags/{fid}/candidates': ({ p, q }) => {
      const f = find(w.faults, p.fid, 'fault');
      const list = w.scouters.filter((s) => s.position && ['available', 'reporting', 'verifying', 'on_job'].includes(s.state)).map((s) => { const d = Math.round(meters([s.position.lon, s.position.lat], f.point.coordinates) * 1.35), busy = s.state === 'on_job'; return { user_id: s.user_id, display_name: s.display_name, state: s.state, crews: s.crews, work_functions: s.work_functions, position: s.position, position_source: 'live', eta_s: Math.round(d / 7 + 240), distance_m: d, approximate: true, qualified: true, open_orders: busy ? 1 : 0, shift_left_s: 18_000, stale: false, score: Math.round((100 - d / 60 - (busy ? 40 : 0)) * 10) / 10, score_parts: { near: -d / 60 }, reasons: [`about ${Math.round(d / 7 / 60) + 4} minutes away`, busy ? 'already on a job' : 'free now'] }; }).sort((a, b) => b.score - a.score);
      return { recommendation_id: `rec_${flt(1).slice(-32)}`, created_at: stamp(), kind: 'candidates', flag_id: f.id, hazard_type: f.hazard_type, severity: f.severity, as_of: stamp(), routing: 'estimate', considered: list.length, candidates: list.slice(0, Number(q.get('limit') ?? 5)) };
    },
    'POST /work-orders': ({ body }) => {
      const o = { id: `wo_${String(800 + w.orders.length).padStart(32, '0')}`, version: 0, storm_event_id: w.storm, crew_id: body.crew_id ?? null, status: body.crew_id ? 'assigned' : 'open', priority: body.priority ?? 0, etr: body.etr ?? null, note: body.note ?? null, created_by: w.me, created_at: stamp(), updated_at: stamp(), flags: [], revisions: [] };
      w.orders.push(o);
      for (const id of body.flag_ids) { const f = find(w.faults, id, 'fault'); f.work_order = { id: o.id, crew_id: o.crew_id, etr: o.etr }; if (o.crew_id && f.status === 'reported') move(f, 'assigned', { note: body.note ?? null }); }
      return [201, order(o)];
    },
    'GET /reports': ({ q }) => ({ reports: w.reports.map((r) => r.summary).filter((r) => (!q.get('user_id') || r.user_id === q.get('user_id')) && (!q.get('storm_event_id') || q.get('storm_event_id') === w.storm)), next_cursor: null }),
    'GET /reports/{rid}': ({ p }) => (w.reports.find((r) => r.summary.id === p.rid) ?? (() => { throw new Problem(404, 'not_found', 'no such report'); })()).detail,
    'GET /photos': ({ q }) => ({ photos: w.photos.filter((x) => !q.get('flag_id') || x.flag_id === q.get('flag_id')) }),
    'GET /sign-offs': ({ q }) => ({ sign_offs: w.signOffs.filter((s) => !q.get('flag_id') || s.flag_id === q.get('flag_id')) }),
    'POST /sign-offs': ({ body }) => {
      const errors = w.checklist.body.items.filter((i) => i.required !== false && (body.answers[i.id] == null || body.answers[i.id] === false || body.answers[i.id] < (i.min ?? -Infinity) || body.answers[i.id] > (i.max ?? Infinity))).map((i) => ({ pointer: `/answers/${i.id}`, message: `required: ${i.text}` }));
      if (errors.length) throw new Problem(422, 'checklist_incomplete', 'The checklist is not complete.', { errors });
      const s = { id: `sgn_${String(w.signOffs.length + 1).padStart(32, '0')}`, kind: 'checklist', flag_id: body.flag_id ?? null, work_order_id: null, template_code: body.template_code, template_version: body.template_version ?? 3, answers: body.answers, signer: w.me, signer_name: body.signer_name, point: body.point, supersedes: null, superseded_by: null, signed_at: stamp() };
      w.signOffs.push(s); return [201, s];
    },
    'GET /patrol-zones': ({ q }) => ({ zones: w.zones.filter((z) => !q.get('storm_event_id') || z.storm_event_id === q.get('storm_event_id')) }),
    'POST /patrol-zones': ({ body }) => { const z = { id: `pz_${String(w.zones.length + 1).padStart(32, '0')}`, version: 1, storm_event_id: body.storm_event_id, name: body.name, geometry: { type: 'MultiPolygon', coordinates: [body.geometry.coordinates] }, crew_id: body.crew_id ?? null, status: body.crew_id ? 'assigned' : 'open', created_by: w.me, created_at: stamp(), updated_at: stamp(), revisions: [] }; w.zones.push(z); say('patrol_zone'); return [201, z]; },
    'PATCH /patrol-zones/{zone_id}': ({ p, body, req }) => { const z = find(w.zones, p.zone_id, 'zone'); match(req, z); if (body.crew_id) Object.assign(z, { crew_id: body.crew_id, status: 'assigned' }); if (body.clear_crew) Object.assign(z, { crew_id: null, status: 'open' }); if (body.status) z.status = body.status; z.version += 1; z.updated_at = stamp(); say('patrol_zone'); return z; },
    'GET /patrol-zones/{zone_id}/coverage': ({ p }) => { const z = find(w.zones, p.zone_id, 'zone'), n = { 1: 68, 2: 40 }[Number(p.zone_id.slice(-4))] ?? 0; return { zone_id: z.id, crew_id: z.crew_id, buffer_ft: 100, spans: 100, spans_patrolled: n, trail_points: n * 11, share: n / 100, note: null }; },
    'GET /crew-alerts': ({ q }) => ({ alerts: w.alerts.filter((a) => a.status === 'active' && (!q.get('storm_event_id') || a.storm_event_id === q.get('storm_event_id'))) }),
    'POST /crew-alerts/{aid}/clearance': ({ p, req }) => { const a = find(w.alerts, p.aid, 'alert'); match(req, a); Object.assign(a, { status: 'cleared', version: a.version + 1, cleared_by: w.me, cleared_at: stamp() }); say('crew_alert'); return a; },
    'GET /fault-summaries/areas': ({ q }) => { const list = inStorm(q); return { ...scope(q), ...counts(list), by: q.get('by'), areas: q.get('by') === 'territory' ? w.territories.map(([id, name]) => ({ id, name, ...counts(list.filter((f) => near(f) === id)) })) : [], outside: counts(q.get('by') === 'territory' ? [] : list) }; },
    'GET /fault-summaries/users': ({ q }) => { const list = inStorm(q), n = (k, id) => list.filter((f) => f[k] === id && f.status !== 'duplicate').length; const users = [...w.person].map(([user_id, display_name]) => ({ user_id, display_name, identified: n('identified_by', user_id), resolved: n('resolved_by', user_id), verified: n('verified_by', user_id) })).filter((u) => u.identified + u.resolved + u.verified); return { ...scope(q), users, totals: Object.fromEntries(['identified', 'resolved', 'verified'].map((k) => [k, users.reduce((s, u) => s + u[k], 0)])) }; },
    'GET /layers': () => ({ layers: [{ id: GALE, title: 'Gale warning', group: 'weather', href: '/api/v1/weather/layers/' + GALE, count: 1, sources: [{ source: 'NWS', as_of: stamp(), count: 1 }], kind: 'warning', valid_from: w.storms[0].started_at, valid_to: w.iso(Date.now() + 6 * 3_600_000), storm_event_id: null }, { id: 'critical_loads', title: 'Critical loads', group: 'reference', href: '/api/v1/tiles/critical_loads', count: 3, sources: [{ source: 'GIS', as_of: '2026-12-01T00:00:00Z', count: 3 }], categories: ['hospital', 'water', 'prison'] }] }),
    'GET /tiles': () => ({ layers: Object.keys(TILES).filter((id) => id !== 'customer_counts' || w.permissions.includes('customer_count.read')).map((id) => ({ id, minzoom: 0, maxzoom: 14, tiles: [`/api/v1/tiles/${id}/{z}/{x}/{y}.mvt`], fields: {} })), basemap }),
    'GET /assets/{asset_id}': ({ p }) => { const f = find(TILES.assets.map((x) => ({ ...x, id: x.properties.id })), p.asset_id, 'asset'); return { type: 'Feature', id: f.id, geometry: f.geometry, properties: { source: 'gis', external_id: f.properties.name, asset_type: f.properties.asset_type, name: f.properties.name, parent_id: f.properties.parent_id ?? null, attributes: {}, retired: false, updated_at: w.storms[1].started_at, attribution: null }, customers: { count: 1140, as_of: '2026-12-18', source: 'CIS' }, customers_below: 1140, parent: f.properties.parent_id ? { id: FEEDER, external_id: 'CKT-14A', asset_type: 'feeder', name: 'CKT-14A' } : null, children: 0 }; },
    'POST /messages': ({ body }) => { const ids = body.to_user_ids ?? w.crews.find((c) => c.id === body.crew_id).members.map((m) => m.user_id), crew = w.crews.find((c) => c.id === body.crew_id); const m = { id: `msg_${String(w.messages.length + 1).padStart(32, '0')}`, created_at: stamp(), from_user_id: w.me, from_name: 'M. Chen', crew_id: crew?.id ?? null, crew_name: crew?.name ?? null, text: body.text, priority: body.priority ?? 'normal', refs: body.refs ?? {}, source_recommendation_id: null, expires_at: null, expired: false, counts: { recipients: ids.length, delivered: 0, spoken: 0, acknowledged: 0, replied: 0 }, recipients: ids.map((user_id) => ({ user_id, display_name: w.person.get(user_id) ?? null, device_id: null, delivered_at: null, spoken_at: null, acknowledged_at: null, ack_via: null, reply: null })) }; w.messages.push(m); return [201, m]; },
    'POST /fault-links': ({ body }) => { const dup = find(w.faults, body.a, 'fault'), l = { id: `lnk_${String(w.links.length + 1).padStart(32, '0')}`, ...body, state: 'confirmed', score: null, reasons: [], note: body.note ?? null, created_by: w.me, created_at: stamp(), decided_by: w.me, decided_at: stamp() }; w.links.push(l); if (body.kind === 'duplicate') move(dup, 'duplicate', { duplicate_of: body.b }); return [201, l]; },
    'GET /web-keys': () => ({ keys: w.keys }),
    'DELETE /web-keys/{web_key_id}': ({ p }) => { find(w.keys, p.web_key_id, 'browser').revoked_at = stamp(); return [204]; },
  };
  const extra = more({ w, role, say, stamp, find, match, order, Problem, picture: () => (pictures ??= [insulator(false), insulator(true)])[0] });
  Object.assign(routes, extra.routes);
  // A path that is spelled out wins over one with a parameter.
  const table = Object.entries(routes).sort(([a], [b]) => a.includes('{') - b.includes('{')).map(([k, run]) => { const [method, template] = k.split(' '); return { method, template, run, rx: new RegExp(`^${template.replace(/\{(\w+)\}/g, '(?<$1>[^/]+)')}$`) }; });

  async function api(req, res, url) {
    const path = url.pathname.slice('/api/v1'.length), method = req.method;
    if (!/^DPoP demo-/.test(req.headers.authorization ?? '') || !req.headers.dpop) throw new Problem(401, 'dpop_required', 'Every request is signed.');
    log.requests.push(`${method} ${path}`);
    // The server registers no browser for a field worker.
    if (role === 'worker') throw path === '/web-keys' && method === 'POST' ? new Problem(403, 'forbidden', 'your role can’t register a browser') : new Problem(401, 'device_key_unknown', 'register this key first');
    if (path === '/events/dashboard') {
      res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-store' });
      res.write(`data: ${JSON.stringify({ t: 'ready' })}\n\n`);
      const beat = setInterval(() => res.write(': beat\n\n'), 20_000);
      streams.add(res); req.on('close', () => { clearInterval(beat); streams.delete(res); });
      return;
    }
    const send = (type, body, head = {}) => { res.writeHead(200, { 'Content-Type': type, 'Cache-Control': 'no-store', ...head }); res.end(body); };
    let m;
    if ((m = /^\/tiles\/(\w+)\/(\d+)\/(\d+)\/(\d+)\.mvt$/.exec(path)) && indexes[m[1]]) { const t = indexes[m[1]].getTile(+m[2], +m[3], +m[4]); return send('application/vnd.mapbox-vector-tile', Buffer.from(t ? fromGeojsonVt({ [m[1]]: t }, { version: 2 }) : [])); }
    if ((m = /^\/photos\/(\w{26})\/content$/.exec(path))) { pictures ??= [insulator(false), insulator(true)]; return send('image/png', pictures[m[1].endsWith('1') ? 0 : 1]); }
    if ((m = /^\/sessions\/\w+\/audio\/(\d+)$/.exec(path))) return send('audio/wav', tone(Number(m[1])));
    if ((m = /^\/(storm-events\/\w+\/summary\.pdf|reports\/\w+\/gpx)$/.exec(path))) return send('text/plain', 'demo export\n', { 'Content-Disposition': 'attachment; filename="demo.txt"' });
    const asFile = method === 'GET' && extra.files.map(([rx, run]) => [rx.exec(path), run]).find(([x]) => x);
    if (asFile) { const f = asFile[1](asFile[0], url.searchParams); return send(f.type, f.data, { ...f.head, ...(f.name ? { 'Content-Disposition': `attachment; filename="${f.name}"` } : {}) }); }
    const hit = table.map((r) => ({ r, m: r.method === method && r.rx.exec(path) })).find((x) => x.m);
    if (!hit) { log.problems.push(`no demo answer for ${method} ${path}`); throw new Problem(404, 'not_found', 'The demo server has no answer for this.'); }
    const { template } = hit.r;
    let body;
    if (method !== 'GET') {
      const raw = await new Promise((done) => { const parts = []; req.on('data', (d) => parts.push(d)); req.on('end', () => done(Buffer.concat(parts))); });
      const type = req.headers['content-type'] ?? '', json = /json/.test(type) || !raw.length;
      body = !raw.length ? undefined : json ? JSON.parse(raw.toString()) : { type, bytes: raw };
      log.writes.push({ method, path, body: json ? body : { type, size: raw.length } });
      const bad = json && body && check(template, method, null, body, 'request');
      if (bad) { log.problems.push(bad); throw new Problem(422, 'invalid_request', bad); }
    }
    const answer = await hit.r.run({ p: { ...hit.m.groups }, q: url.searchParams, body, req });
    const [status, out] = Array.isArray(answer) ? answer : [200, answer];
    if (status === 204) { res.writeHead(204); res.end(); return; }
    const bad = check(template, method, status, out, 'response');
    if (bad) log.problems.push(bad);
    res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
    res.end(JSON.stringify(out));
  }

  function auth(req, res, url) {
    const back = (to, params) => { const u = new URL(to); if (u.host !== req.headers.host) { res.writeHead(400).end(); return; } for (const [k, v] of Object.entries(params)) if (v) u.searchParams.set(k, v); res.writeHead(302, { Location: u.href }).end(); };
    const q = url.searchParams;
    if (url.pathname.endsWith('/auth')) return back(q.get('redirect_uri'), { code: 'demo-code', state: q.get('state') });
    if (url.pathname.endsWith('/logout')) return back(q.get('post_logout_redirect_uri'), {});
    res.writeHead(req.headers.dpop ? 200 : 400, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
    res.end(JSON.stringify({ access_token: `demo-${Date.now()}`, refresh_token: 'demo-refresh', id_token: 'demo', expires_in: 300, token_type: 'DPoP' }));
  }

  function file(res, path) {
    const name = normalize(path.replace(/^\/console\/?/, '')).replace(/^(\.\.[/\\])+/, ''), full = join(DIST, name);
    const real = name && name !== '.' && existsSync(full) && extname(full);
    if (!real && name.startsWith('assets/')) { res.writeHead(404, { 'Cache-Control': 'no-store' }).end(); return; }
    res.writeHead(200, { 'Content-Type': TYPES[real ? extname(full) : '.html'] ?? 'application/octet-stream', 'Content-Security-Policy': CSP, 'Cross-Origin-Opener-Policy': 'same-origin', 'X-Content-Type-Options': 'nosniff', 'Cache-Control': 'no-store' });
    res.end(readFileSync(real ? full : join(DIST, 'index.html')));
  }

  const server = createServer((req, res) => {
    const url = new URL(req.url, 'http://demo');
    if (url.pathname.startsWith('/api/v1/')) return void api(req, res, url).catch((e) => {
      if (!(e instanceof Problem)) { log.problems.push(`${req.method} ${url.pathname}: ${e.stack}`); e = new Problem(500, 'internal', String(e)); }
      res.writeHead(e.status, { 'Content-Type': 'application/problem+json' });
      res.end(JSON.stringify({ type: 'about:blank', title: e.message, status: e.status, code: e.code, detail: e.message, ...e.extra }));
    });
    if (url.pathname.startsWith('/auth/')) return auth(req, res, url);
    if (url.pathname.startsWith('/console')) return file(res, url.pathname);
    res.writeHead(302, { Location: '/console/' }).end();
  });
  await new Promise((done) => server.listen(port, '127.0.0.1', done));
  return { url: `http://localhost:${server.address().port}`, world: w, log, say, close: () => { for (const s of streams) s.destroy(); server.closeAllConnections(); return new Promise((done) => server.close(done)); } };
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const s = await start({ port: Number(process.env.PORT ?? 5190), role: process.env.ROLE ?? 'supervisor' });
  console.log(`Demo console with invented data: ${s.url}/console/`);
}

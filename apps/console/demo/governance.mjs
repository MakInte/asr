// Demo answers for setup, imports, temporary access, retention, the audit log and the license.
const MIN = 60_000, HOUR = 60 * MIN, DAY = 24 * HOUR, pad = (n, w = 20) => String(n).padStart(w, '0'), uuid = (n) => `00000000-0000-4000-8000-${pad(n, 12)}`;
const hash = (n) => (n * 2654435761 % 4294967296).toString(16).padStart(8, '0').repeat(8);

export function governance({ w, stamp, find, say, Problem }) {
  const iso = w.iso, ago = (ms) => iso(w.now - ms), ahead = (ms) => iso(w.now + ms), day = (t) => t.slice(0, 10), allowed = (a) => (w.permissions ?? []).includes(a);
  const need = (a) => { if (!allowed(a)) throw new Problem(403, 'forbidden', 'your role can’t do this'); };

  // ---- setup
  const HAZARDS = { wire_down: { spoken: 'a wire down', severity: 'critical', safety: 'yes', repair_hours: '4' }, broken_pole: { severity: 'high', safety: 'yes', repair_hours: '8' }, gas_leak: { severity: 'critical', safety: 'yes', repair_hours: '3' }, vegetation_contact: { spoken: 'a tree on the line', severity: 'high', repair_hours: '2.5' } };
  const item = (code, name, attrs = {}, sort = 0, active = true) => ({ code, name, attrs, active, sort, updated_at: ago(20 * DAY) });
  w.lists = {
    hazard_type: w.hazards.map(([code, name, network], sort) => item(code, name, { network, ...HAZARDS[code] }, sort)),
    damage_code: [item('BRK', 'Broken', { description: 'In two or more pieces' }), item('CRK', 'Cracked'), item('LEAN', 'Leaning', { description: 'More than 10 degrees' }), item('OLD', 'Weathered', {}, 9, false)],
    circuit: [item('HV-409', 'HV-409', { aliases: ['Pier Four feeder', 'four oh nine'], substation: 'Bayview' }), item('HV-411', 'HV-411', { substation: 'Bayview' })],
    asset_id_format: [item('pole', 'Pole tag', { pattern: 'P-\\d{4}', example: 'P-2041' })],
  };
  const mat = (code, name, unit, category, unit_cost, active = true) => ({ code, name, unit, category, active, unit_cost });
  w.materials = [mat('INS-15', '15 kV polymer insulator', 'each', 'Insulators', 38.5), mat('XFMR-50', '50 kVA pole transformer', 'each', 'Transformers', 2150), mat('WIRE-40', '4/0 ACSR conductor', 'ft', 'Conductor', 1.84), mat('POLE-45', '45 ft class 3 pole', 'each', 'Poles', 690), mat('FUSE-T', 'T-link fuse', 'each', null, null, false)];
  w.templates = w.checklist ? [w.checklist, { code: 'storm_briefing', version: 1, kind: 'briefing', name: 'Storm shift briefing', created_at: ago(6 * DAY), body: { items: [{ id: 'weather', text: 'Read the current warnings aloud', kind: 'check' }, { id: 'radio', text: 'Radio channel for this shift', kind: 'choice', choices: ['Channel 2', 'Channel 5'] }] } }] : [];
  const template = (p, version) => { const t = w.templates.find((x) => x.code === p.code), v = Number(version ?? t?.version); if (!t || !w.checklist || v < 1 || v > t.version) throw new Problem(404, 'not_found', 'no such template'); return v === t.version ? t : { ...t, version: v, created_at: ago((60 - v) * DAY), body: { items: t.body.items.slice(0, v + 1) } }; };
  w.terms = [['Bayview', 14, 'correction'], ['crossarm', 9, 'correction'], ['Pier Four', 5, 'manual']].map(([term, weight, source]) => ({ term, weight, source, updated_at: ago(3 * DAY) }));
  const MISSES = [{ word: 'crossarm', count: 7 }, { word: 'recloser', count: 5 }, { word: 'Bayview', count: 3 }];
  const report = (n, engine, wer, weeks) => ({ id: `acc_${pad(n, 32)}`, period_from: ago((weeks + 1) * 7 * DAY), period_until: ago(weeks * 7 * DAY), engine, sessions: 9 + (n % 5) * 3, ref_words: 1000 + n * 70, errors: Math.round((1000 + n * 70) * wer), wer, top_misses: weeks ? [] : MISSES, created_at: ago(weeks * 7 * DAY) });
  w.accuracy = [0.128, 0.121, 0.124, 0.109, 0.101, 0.096, 0.088, 0.091].flatMap((v, i) => [report(i + 1, 'parakeet-tdt-0.6b-v2', v, 7 - i), ...(i > 2 ? [report(i + 21, 'phone on-device', v + 0.05 - i * 0.002, 7 - i)] : [])]);

  // ---- imports
  const imp = (n, o) => ({ id: `imp_${pad(n, 32)}`, kind: 'assets', source: 'gis', format: 'csv', filename: 'poles.csv', mapping: { external_id: 'TAG', asset_type_value: 'pole', lat: 'LAT', lon: 'LON' }, dry_run: false, full: false, status: 'done', sha256: hash(n), size: 48_213, counts: null, rejects: [], error: null, pack: null, created_at: ago(n * HOUR), started_at: ago(n * HOUR), finished_at: ago(n * HOUR), ...o });
  const REJECTS = [{ row: 214, external_id: 'P-7710', reason: 'latitude 476.1 is off the map' }, { row: 380, external_id: null, reason: 'no external id' }, { row: 512, external_id: 'P-2290', reason: 'parent HV-999 is not in this source', warning: true }];
  w.imports = [imp(3, { counts: { read: 1240, inserted: 1180, updated: 58, unchanged: 0, rejected: 2 }, rejects: REJECTS }), imp(30, { kind: 'census_counties', source: 'census', format: 'shapefile', filename: 'tl_2025_us_county.zip', mapping: { external_id: 'GEOID', states: ['WA'] }, counts: { read: 3235, inserted: 39 } }),
    imp(50, { filename: 'transformers.csv', status: 'awaiting_file', sha256: null, size: null, started_at: null, finished_at: null }), imp(70, { filename: 'loads.geojson', format: 'geojson', kind: 'critical_loads', status: 'failed', error: "no column 'NAME'; the file has: FACILITY, KIND" })];

  // ---- temporary access
  const grant = (n, o) => ({ id: `bg_${pad(n)}`, state: 'pending', role: 'supervisor', reason: 'The supervisor on shift can’t be reached and FLT-0409 must be verified', minutes: 60, requested_by: uuid(16), requested_by_name: 'M. Torres', requested_at: ago(25 * MIN), decided_by: null, decided_at: null, decision_note: null, expires_at: null, revoked_by: null, revoked_at: null, ...o });
  w.grants = [grant(1), grant(2, { state: 'expired', requested_at: ago(9 * DAY), decided_by: w.me, decided_at: ago(9 * DAY - 4 * MIN), expires_at: ago(9 * DAY - 64 * MIN), decision_note: 'Checked by phone', reason: 'Night shift had no supervisor' }), grant(3, { state: 'lapsed', role: 'admin', requested_at: ago(12 * DAY), reason: 'Need to change a checklist tonight' })];
  const sees = (g) => allowed('break_glass.read_all') || g.requested_by === w.me;

  // ---- retention
  const rule = (data_type, days, o) => ({ data_type, days, source: 'default', updated_by: null, updated_at: null, ...o });
  w.rules = [rule('audio', 90), rule('transcript', null), rule('photo', 730, { source: 'rule', updated_by: w.me, updated_at: ago(40 * DAY) }), rule('trail', null)];
  const run = (n, data_type, deleted, held, o) => ({ id: `rr_${pad(n)}`, data_type, days: data_type === 'audio' ? 90 : 730, cutoff: ago((90 + n) * DAY), started_at: ago(n * DAY), finished_at: ago(n * DAY - 9000), deleted, held, failed: 0, more: false, items_sha256: hash(n + 900), verified: true, org_hold: false, ...o });
  w.runs = [run(1, 'audio', 412, 18), run(2, 'audio', 398, 18, { more: true }), run(3, 'photo', 0, 1204, { org_hold: true })];
  const hold = (n, o) => ({ id: `lh_${pad(n)}`, scope: 'work_order', subject: w.orders[0].id, reason: 'Claim 26-118, Pier 4', set_by: w.me, set_at: ago(12 * DAY), released_by: null, released_at: null, release_reason: null, active: true, ...o });
  w.holds = [hold(1), hold(2, { scope: 'org', subject: null, reason: 'Regulator’s request', set_at: ago(30 * DAY), active: false, released_by: w.me, released_at: ago(2 * DAY), release_reason: 'The regulator closed it' })];

  // ---- the audit log
  w.events = 23_412;
  const POINTS = 61, point = (seq) => ({ org_id: '00000000-0000-4000-8000-00000000a001', seq, first_seq: (seq - 1) * 380 + 1, last_seq: seq * 380, head_hash: hash(seq), merkle_root: hash(seq + 100), prev_hash: hash(seq - 1), at: ago((POINTS - seq) * 15 * MIN), hash: hash(seq + 200), tst: seq === 58 ? null : Buffer.from(`demo ${seq}`).toString('base64') });

  const routes = {
    'GET /setup/lists/{list_name}': ({ p }) => ({ list: p.list_name, items: w.lists[p.list_name] }),
    'PUT /setup/lists/{list_name}/{code}': ({ p, body }) => { need('setup.manage'); const l = w.lists[p.list_name], it = { ...item(p.code, body.name, body.attrs, body.sort ?? 0, body.active ?? true), updated_at: stamp() }, i = l.findIndex((x) => x.code === p.code); if (i < 0) l.push(it); else l[i] = it; return it; },
    'GET /setup/materials': () => ({ materials: w.materials }),
    'PUT /setup/materials/{code}': ({ p, body }) => { need('setup.manage'); const m = mat(p.code, body.name, body.unit, body.category ?? null, body.unit_cost ?? null, body.active ?? true), i = w.materials.findIndex((x) => x.code === p.code); if (i < 0) w.materials.push(m); else w.materials[i] = m; return m; },
    'POST /setup/materials/upload': ({ body }) => {
      need('setup.manage');
      const [, ...rows] = body.bytes.toString().trim().split('\n').map((l) => l.trim().split(',')), rejects = [], n = { read: rows.length, inserted: 0, updated: 0, unchanged: 0, retired: 0, rejected: 0 };
      rows.forEach(([code, name, unit], i) => { if (!name) { n.rejected++; rejects.push({ row: i + 2, code: code || null, reason: 'no name' }); return; } const old = w.materials.find((m) => m.code === code); if (old) { n.updated++; Object.assign(old, { name, unit }); } else { n.inserted++; w.materials.push(mat(code, name, unit, null, null)); } });
      return { counts: n, rejects };
    },
    'GET /setup/templates': () => ({ templates: w.templates }),
    'GET /setup/templates/{code}': ({ p, q }) => template(p, q.get('version') ?? undefined),
    'POST /setup/templates/{code}': ({ p, body }) => { need('setup.manage'); const old = w.templates.find((t) => t.code === p.code), t = { code: p.code, version: (old?.version ?? 0) + 1, ...body, created_at: stamp() }; if (old) Object.assign(old, t); else w.templates.push(t); return [201, t]; },
    'GET /setup/boost-terms': () => ({ terms: w.terms }),
    'PUT /setup/boost-terms/{term}': ({ p, body }) => { need('setup.manage'); const term = decodeURIComponent(p.term), t = { term, weight: body.weight ?? 1, source: 'manual', updated_at: stamp() }; w.terms = [t, ...w.terms.filter((x) => x.term !== term)]; return t; },
    'DELETE /setup/boost-terms/{term}': ({ p }) => { need('setup.manage'); w.terms = w.terms.filter((x) => x.term !== decodeURIComponent(p.term)); return [204]; },
    'GET /accuracy/reports': () => ({ reports: w.accuracy }),
    'POST /accuracy/reports': () => { need('accuracy.manage'); return { reports: w.accuracy.slice(-1), boost_terms: ['Bayview', 'crossarm'] }; },

    'GET /data-imports': () => { need('data.import'); return { imports: w.imports }; },
    'POST /data-imports': ({ body }) => { need('data.import'); const i = imp(100 + w.imports.length, { ...body, format: body.format ?? 'csv', mapping: body.mapping ?? {}, status: 'awaiting_file', sha256: null, size: null, created_at: stamp(), started_at: null, finished_at: null }); w.imports.unshift(i); return [201, i]; },
    'GET /data-imports/{import_id}': ({ p }) => find(w.imports, p.import_id, 'import'),
    'PUT /data-imports/{import_id}/file': ({ p, body }) => {
      const i = find(w.imports, p.import_id, 'import');
      if (i.status !== 'awaiting_file') throw new Problem(409, 'file_already_sent', 'this import already has its file; start a new import');
      if (!body) throw new Problem(400, 'empty_body', 'send the file as the request body');
      const rows = body.bytes.toString().trim().split('\n').length - 1;
      Object.assign(i, { status: 'queued', size: body.bytes.length, sha256: hash(7) });
      setTimeout(() => Object.assign(i, { status: 'done', started_at: stamp(), finished_at: stamp(), counts: { read: rows, inserted: rows - 1, rejected: 1 }, rejects: [{ row: 2, external_id: '=P-1', reason: 'no location' }] }), 800).unref();
      return [202, { ...i }];
    },
    'GET /assets/coverage': () => ({ assets: 9840, sources: [{ source: 'gis', assets: 9210, by_type: { pole: 7400, transformer: 1650, switch: 160 }, share: 0.936, bbox: [-122.4, 47.55, -122.28, 47.68], updated_at: ago(3 * HOUR), attribution: null }, { source: 'osm', assets: 630, by_type: { substation: 12, pole: 618 }, share: 0.064, bbox: [-122.4, 47.55, -122.28, 47.68], updated_at: ago(60 * DAY), attribution: '© OpenStreetMap contributors' }] }),
    'GET /public-data': () => ({ public_estimate: true, counties: { count: 39, vintage: 2025, states: ['WA'], housing_units: 3_300_000, population: 7_900_000, customers_modeled: null, modeled_counties: 0 }, blocks: { count: 0, vintage: null }, eia: { year: 2024, utilities: [{ utility_number: 99001, name: 'HarborGrid (demo)', state: 'WA', ownership: 'Municipal', customers: 41_200, parts: {}, counties: ['53033'] }] }, outage_history: { counties: 0, from_month: null, to_month: null, customer_hours: null }, attribution: { census: 'U.S. Census Bureau' } }),
    'GET /imagery': () => ({ layers: [] }),

    'GET /break-glass': ({ q }) => ({ grants: w.grants.filter((g) => sees(g) && (!q.get('state') || g.state === q.get('state'))) }),
    'POST /break-glass': ({ body }) => { if (w.grants.some((g) => g.requested_by === w.me && ['pending', 'active'].includes(g.state))) throw new Problem(409, 'already_open', 'you already have a request or grant open'); const g = grant(10 + w.grants.length, { minutes: 60, ...body, requested_by: w.me, requested_by_name: 'M. Chen', requested_at: stamp() }); w.grants.unshift(g); say('break_glass', { id: g.id }); return [201, g]; },
    'POST /break-glass/{grant_id}/decision': ({ p, body }) => { need('break_glass.decide'); const g = find(w.grants, p.grant_id, 'request'); if (g.requested_by === w.me) throw new Problem(403, 'own_request', 'a second person must decide your request'); if (g.state !== 'pending') throw new Problem(409, 'already_decided', 'this request is no longer pending'); Object.assign(g, { state: body.approve ? 'active' : 'denied', decided_by: w.me, decided_at: stamp(), decision_note: body.note ?? null, expires_at: body.approve ? ahead(g.minutes * MIN) : null }); say('break_glass', { id: g.id }); return g; },
    'POST /break-glass/{grant_id}/revocation': ({ p }) => { const g = find(w.grants, p.grant_id, 'grant'); if (g.requested_by !== w.me) need('break_glass.decide'); Object.assign(g, { state: 'revoked', revoked_by: w.me, revoked_at: stamp() }); say('break_glass', { id: g.id }); return g; },

    'GET /retention': () => { need('retention.read'); return { rules: w.rules, runs: w.runs, active_legal_holds: w.holds.filter((h) => h.active).length }; },
    'PUT /retention/{data_type}': ({ p, body }) => { need('retention.manage'); return Object.assign(w.rules.find((r) => r.data_type === p.data_type), { days: body.days, source: 'rule', updated_by: w.me, updated_at: stamp() }); },
    'GET /retention/runs/{run_id}': ({ p }) => { const r = find(w.runs, p.run_id, 'run'); return { ...r, items: Array.from({ length: Math.min(r.deleted, 12) }, (_, i) => ({ subject: `ses_${pad(500 + i, 32)}`, object_key: `audio/${pad(500 + i, 8)}/0001`, sha256: hash(i + 40) })) }; },
    'GET /legal-holds': ({ q }) => { need('retention.read'); return { holds: w.holds.filter((h) => !q.get('active') || String(h.active) === q.get('active')) }; },
    'POST /legal-holds': ({ body }) => { need('retention.manage'); const h = hold(10 + w.holds.length, { ...body, subject: body.subject ?? null, set_at: stamp() }); w.holds.unshift(h); return [201, h]; },
    'POST /legal-holds/{hold_id}/release': ({ p, body }) => { need('retention.manage'); return Object.assign(find(w.holds, p.hold_id, 'hold'), { active: false, released_by: w.me, released_at: stamp(), release_reason: body.reason }); },

    'GET /audit/checkpoints': ({ q }) => { need('audit.read'); const after = Number(q.get('after_seq') ?? 0), before = Number(q.get('before_seq') ?? POINTS + 1), l = Array.from({ length: POINTS }, (_, i) => point(i + 1)).filter((c) => c.seq > after && c.seq < before); if (q.get('order') === 'desc') l.reverse(); return { checkpoints: l.slice(0, Number(q.get('limit') ?? 100)), tsa_certificate: '-----BEGIN CERTIFICATE-----\ndemo\n-----END CERTIFICATE-----\n' }; },
    'GET /audit/anchors': ({ q }) => { need('audit.read'); return { anchors: Array.from({ length: Math.min(45, Number(q.get('limit') ?? 31)) }, (_, i) => ({ day: day(ago((i + 1) * DAY)), checkpoints: 96, made_at: `${day(ago(i * DAY))}T00:05:00Z` })) }; },
    'GET /licence': () => ({ state: 'valid', locked: false, id: 'lic_demo', licensee: 'HarborGrid (demo)', issued_at: '2026-01-01', expires_at: '2027-12-31', days_left: 372, features: [], users: 250, banner: null }),
  };

  const files = [
    [/^\/audit\/anchors\/(\d{4}-\d\d-\d\d)$/, (m) => ({ type: 'application/jose', name: `audit-anchor-${m[1]}.jws`, data: 'demo.anchor.file' })],
    [/^\/audit\/events$/, (_m, q) => { const from = Number(q.get('after_seq') ?? 0), to = Math.min(w.events, from + Number(q.get('limit') ?? 1000)); return { type: 'application/x-ndjson', data: Array.from({ length: Math.max(0, to - from) }, (_, i) => `{"seq":${from + i + 1}}\n`).join(''), head: { 'Fv-Last-Seq': String(Math.max(from, to)) } }; }],
  ];
  return { routes, files };
}

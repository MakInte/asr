// A made-up storm for the console's demo server and its tests. Every person, company, fault and reading here is invented.
import permissions from './permissions.json' with { type: 'json' };

const MIN = 60_000, HOUR = 60 * MIN;
const pad = (n, w) => String(n).padStart(w, '0');
const hex = (prefix, n) => `${prefix}_${pad(n, 32)}`;
const uuid = (n) => `00000000-0000-4000-8000-${pad(n, 12)}`;
export const flt = (n) => `flt_${pad(n, 32)}`;
export const rpt = (n) => `rpt_${pad(n, 32)}`;
const AST = [...Array(9).keys()].map((i) => hex('ast', i + 1)); // transformer, tie line, substation, two feeders, three poles, valve
export const FEEDER = AST[3], CIRCUIT = { [AST[0]]: AST[3], [AST[3]]: AST[3], [AST[1]]: AST[1], [AST[4]]: AST[4] }, GALE = hex('wx', 1);
const pt = (lon, lat) => ({ type: 'Point', coordinates: [lon, lat] });

/** Small seeded generator, so every run draws the same storm. */
function rng(seed) { return () => { seed = (seed + 0x6d2b79f5) | 0; let t = Math.imul(seed ^ (seed >>> 15), 1 | seed); t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t; return ((t ^ (t >>> 14)) >>> 0) / 2 ** 32; }; }

export const M_LAT = 111_320, mLon = (lat) => M_LAT * Math.cos((lat * Math.PI) / 180);
export const meters = (a, b) => Math.hypot((a[0] - b[0]) * mLon(a[1]), (a[1] - b[1]) * M_LAT);
export const circle = ([lon, lat], r, n = 48) => ({ type: 'Polygon', coordinates: [[...Array(n + 1).keys()].map((i) => { const t = ((i % n) / n) * 2 * Math.PI; return [lon + (Math.cos(t) * r) / mLon(lat), lat + (Math.sin(t) * r) / M_LAT]; })] });

const TERRITORIES = [
  [hex('ter', 1), 'Pier 4 Industrial', [-122.3412, 47.6041]], [hex('ter', 2), 'East Harbor', [-122.3205, 47.6012]],
  [hex('ter', 3), 'Bayview Corridor', [-122.3548, 47.6139]], [hex('ter', 4), 'Oak-14 Sector', [-122.3318, 47.6098]],
];
const HAZARDS = [
  ['voltage_sag', 'Voltage sag', 'electrical'], ['transformer_damage', 'Transformer damage', 'electrical'], ['insulator_flashover', 'Insulator flashover', 'electrical'],
  ['vegetation_contact', 'Tree on line', 'electrical'], ['wire_down', 'Wire down', 'electrical'], ['broken_pole', 'Broken pole', 'electrical'], ['conduit_heat', 'Conduit heat', 'electrical'],
  ['gas_leak', 'Gas leak', 'gas'], ['regulator_fault', 'Regulator fault', 'gas'], ['hvac_overload', 'HVAC overload', 'building'],
];
const PEOPLE = [ // [n, name, crew, state, lon, lat, battery]
  [14, 'K. Alvarez', 4, 'available', -122.3398, 47.6072, 81], [12, 'D. Patel', 2, 'en_route', -122.3245, 47.6030, 64], [11, 'R. Novak', 1, 'on_job', -122.3300, 47.6105, 47],
  [13, 'S. Kim', 3, 'available', -122.3580, 47.6165, 90], [15, 'T. Brooks', 5, 'available', -122.3470, 47.5995, 72], [16, 'M. Torres', 6, 'on_job', -122.3530, 47.6118, 55],
  [24, 'J. Ortiz', 4, 'available', -122.3397, 47.6071, 76], [22, 'L. Chen', 2, 'en_route', -122.3246, 47.6031, 68], [21, 'A. Rossi', 1, 'on_job', -122.3301, 47.6104, 39],
  [23, 'P. Singh', 3, 'available', -122.3579, 47.6164, 88], [25, 'E. Wood', 5, 'off_shift', null, null, null], [26, 'C. Diaz', 6, 'reporting', -122.3531, 47.6119, 61],
];
const NOTES = ['Reported by a passing scouter.', 'Conductor hanging low across the lane.', 'Bark smoking where the limb touches.', 'Pole leaning toward the road.', 'Humming heard from the vault.', null];

export function makeWorld({ role = 'supervisor', now = Date.now() } = {}) {
  const iso = (ms) => new Date(ms).toISOString();
  const ago = (min) => iso(now - min * MIN);
  const me = uuid(1), storm = hex('stm', 1218), person = new Map(PEOPLE.map((p) => [uuid(p[0]), p[1]]).concat([[me, 'M. Chen']]));
  const crewId = (n) => hex('crw', n);
  const memberOf = (n) => PEOPLE.filter((p) => p[2] === n).map((p) => uuid(p[0]));

  // ---- faults, each with the changes that led to where it stands
  const PATH = { reported: ['reported'], assigned: ['reported', 'assigned'], in_progress: ['reported', 'assigned', 'in_progress'], remediated: ['reported', 'assigned', 'in_progress', 'remediated'], verified: ['reported', 'assigned', 'in_progress', 'remediated', 'verified'], cancelled: ['reported', 'cancelled'], duplicate: ['reported', 'duplicate'] };
  const faults = [], orders = [];
  const POINTS = { critical: 40, high: 28, medium: 16, low: 8, info: 2 };
  function fault(n, type, severity, status, at, created, { by = uuid(14), crew = null, asset = null, note = null, report = null, duplicate_of = null, eta = 60, notes = {}, step = 22 } = {}) {
    const id = flt(n), path = PATH[status];
    const history = path.map((to, i) => ({ version: i + 1, from: i ? path[i - 1] : null, to, at: iso(Math.min(now - 2 * MIN, now - created * MIN + i * step * MIN)), point: pt(...at), note: notes[to] ?? null,
      actor: to === 'reported' ? by : ['assigned', 'verified', 'cancelled', 'duplicate'].includes(to) ? me : memberOf(crew)[0] ?? by }));
    const pts = [{ factor: 'severity', points: POINTS[severity], detail: `${severity} severity` }];
    if (['gas_leak', 'wire_down'].includes(type)) pts.push({ factor: 'safety', points: 20, detail: 'a safety hazard' });
    if (asset) pts.push({ factor: 'customers', points: severity === 'critical' ? 22 : 12, detail: 'customers served below this asset' });
    if (severity === 'critical') pts.push({ factor: 'critical_loads', points: 20, detail: 'Harbor General Hospital is fed from here' }, { factor: 'repair_time', points: 12, detail: 'usually about 2 hours to fix' });
    const f = {
      id, version: path.length, hazard_type: type, severity, status, point: pt(...at), note, report_id: report, duplicate_of, group_id: null, identified_by: by,
      resolved_by: path.includes('remediated') ? history[3].actor : null, verified_by: status === 'verified' ? me : null, identified_by_me: by === me, resolved_by_me: false,
      created_at: history[0].at, updated_at: history.at(-1).at, history, asset_id: asset, storm_event_id: storm,
      work_order: { id: '', crew_id: null, etr: null }, priority: { score: pts.reduce((s, p) => s + p.points, 0), reasons: pts, missing: asset ? [] : ['asset', 'customer_counts'] },
    };
    f.work_order = null;
    faults.push(f);
    if (crew && !['cancelled', 'duplicate'].includes(status)) {
      const o = { id: hex('wo', n), version: 1, storm_event_id: storm, crew_id: crewId(crew), status: status === 'verified' ? 'complete' : status === 'assigned' ? 'assigned' : 'in_progress', priority: 1, etr: iso(now + eta * MIN), note: null, created_by: me, created_at: history[1]?.at ?? history[0].at, updated_at: history.at(-1).at, flags: [], revisions: [] };
      orders.push(o);
      f.work_order = { id: o.id, crew_id: o.crew_id, etr: o.etr };
    }
    return f;
  }
  fault(409, 'voltage_sag', 'critical', 'reported', [-122.3412, 47.6041], 9, { asset: AST[0], report: rpt(409), note: 'Phase B sagging at Pier 4 transformer bay 2.' });
  fault(412, 'transformer_damage', 'high', 'assigned', [-122.3205, 47.6012], 34, { by: uuid(12), crew: 2, asset: AST[1], report: rpt(412), note: 'Load drifting on Tie-Line B7.', step: 12, notes: { assigned: 'Crew 2 is closest.' }, eta: 75 });
  fault(405, 'insulator_flashover', 'medium', 'remediated', [-122.3318, 47.6098], 118, { by: uuid(11), crew: 1, asset: AST[2], note: 'Tracking across a crossarm insulator.', step: 36, notes: { remediated: 'New polymer insulator fitted and torqued.' }, eta: 5 });
  fault(404, 'voltage_sag', 'medium', 'reported', [-122.34152, 47.6043], 47, { by: uuid(12), asset: AST[3], note: 'Warm conduit at the same bay.' });
  fault(501, 'gas_leak', 'critical', 'in_progress', [-122.3548, 47.6139], 62, { by: uuid(13), crew: 6, note: 'Hissing at Valve G-9.', step: 20, eta: 40 });
  fault(403, 'hvac_overload', 'low', 'reported', [-122.3475, 47.5998], 80, { by: uuid(15), note: 'Warehouse 3 rooftop unit tripping.' });
  // For the attention list: a fault nobody has, a crew gone quiet past its restore time, and with 404 and 409 four on one feeder.
  fault(413, 'wire_down', 'high', 'reported', [-122.3372, 47.6066], 41, { by: uuid(24), asset: AST[3], note: 'Span down behind the cannery.' });
  fault(414, 'vegetation_contact', 'medium', 'reported', [-122.3345, 47.6080], 12, { by: uuid(24), asset: AST[3], note: 'Limb resting on the primary.' });
  fault(410, 'broken_pole', 'high', 'assigned', [-122.3480, 47.6128], 190, { by: uuid(23), crew: 6, note: 'Pole snapped at the base.', step: 20, eta: -18 });
  const r = rng(7), kinds = HAZARDS.map((h) => h[0]), sev = ['critical', 'high', 'high', 'medium', 'medium', 'medium', 'low', 'info'];
  const plan = [...Array(24).fill('verified'), ...Array(5).fill('remediated'), ...Array(3).fill('in_progress'), ...Array(3).fill('assigned'), ...Array(3).fill('reported'), 'cancelled', ...Array(5).fill('duplicate')];
  const free = [[4, 5], [1, 2, 3, 4, 5, 6]];
  plan.forEach((status, i) => {
    const [, , c] = TERRITORIES[i % 4], crew = status === 'verified' ? free[1][i % 6] : status === 'remediated' ? 1 : i % 2 ? 2 : 6;
    const at = [c[0] + (r() - 0.5) * 0.013, c[1] + (r() - 0.5) * 0.007], finder = [14, 12, 11, 13, 14, 12][Math.floor(r() * 6)];
    const active = ['reported', 'assigned', 'in_progress'].includes(status);
    fault(300 + i, kinds[Math.floor(r() * 6)], active ? 'low' : sev[Math.floor(r() * sev.length)], status, at, status === 'verified' ? 150 + Math.floor(r() * 260) : 60 + Math.floor(r() * 80), { by: uuid(finder), crew, note: NOTES[Math.floor(r() * NOTES.length)], step: 14 + Math.floor(r() * 16), duplicate_of: status === 'duplicate' ? flt(409) : null });
  });
  const brief = (f) => ({ id: f.id, hazard_type: f.hazard_type, severity: f.severity, status: f.status, point: f.point });
  const syncOrders = () => { for (const o of orders) o.flags = faults.filter((f) => f.work_order?.id === o.id).map(brief); };
  syncOrders();

  // ---- reports
  const cloud = (at, r68, r95, why) => ({ verdict: 'cloud', point: pt(...at), radius68_m: r68, radius95_m: r95, region68: circle(at, r68), region95: circle(at, r95), explanation: why });
  const LINE = 'Pier 4 transformer, bay two. Phase B is sagging about eleven percent and there’s a loud hum near bushing B. Core’s running hot.';
  const reports = [
    { n: 409, by: 14, min: 9, sev: 'critical', urgent: true, state: 'confirmed', title: 'Pier 4 transformer sag', type: 'utility.equipment_noise@1.0.0', hazard: 'voltage_sag', text: LINE, sum: 'Voltage sagging on phase B at Pier 4 transformer bay 2, loud hum near bushing B. Critical.', loc: cloud([-122.3412, 47.6041], 180, 340, 'You named Pier 4 but not which side of the bay, so this is the area around it.'), geo: 0.68 },
    { n: 412, by: 12, min: 34, sev: 'high', state: 'confirmed', title: 'Tie-Line B7 load drift', type: 'utility.equipment_noise@1.0.0', hazard: 'transformer_damage', text: 'Load is drifting on tie line B7, east harbor side.', sum: 'Load drifting on Tie-Line B7, East Harbor side.', loc: cloud([-122.3205, 47.6012], 240, 460, 'Tie-Line B7 is long and you gave no landmark.'), geo: 0.54 },
    { n: 501, by: 13, min: 62, sev: 'critical', urgent: true, state: 'confirmed', title: 'Gas smell at Valve G-9', type: 'utility.gas_odor@1.0.0', hazard: 'gas_leak', text: 'Strong gas smell and hissing at valve G nine.', sum: 'Strong gas smell and hissing at Valve G-9.', loc: { verdict: 'pin', point: pt(-122.3548, 47.6139), radius68_m: 6, radius95_m: 14, explanation: 'Valve G-9 in your asset list, 20 feet from where you stood.' }, geo: 0.93 },
    { n: 415, by: 14, min: 21, sev: 'medium', state: 'pending_review', reason: 'location_disputed', title: 'Loose crossarm', type: 'utility.hazard@1.0.0', hazard: 'broken_pole', text: 'Crossarm is loose on one of the poles by the cannery.', sum: 'Loose crossarm on a pole by the cannery.', loc: { verdict: 'candidates', candidates: [pt(-122.3365, 47.6018), pt(-122.3352, 47.6024), pt(-122.3341, 47.6012)], explanation: 'Three poles match what you said.' }, geo: 0.45 },
    { n: 418, by: 11, min: 28, sev: 'medium', state: 'pending_review', title: 'Low conductor', type: 'utility.hazard@1.0.0', hazard: 'wire_down', text: 'Low conductor somewhere between Oak fourteen and the ramp.', sum: 'Low conductor somewhere between Oak-14 and the ramp.', loc: { verdict: 'corridor', corridor: { type: 'LineString', coordinates: [[-122.3318, 47.6098], [-122.3290, 47.6112], [-122.3255, 47.6121]] }, explanation: 'Along the line between the two places you named.' }, geo: 0.5 },
    { n: 420, by: 26, min: 4, sev: 'high', urgent: true, state: 'machine_draft', title: 'Sparking near the seawall', type: 'utility.hazard@1.0.0', hazard: 'wire_down', text: 'Something’s sparking near the seawall.', sum: 'Sparking near the seawall.', loc: { verdict: 'pin', point: pt(-122.3440, 47.6015), radius68_m: 25, radius95_m: 60, explanation: 'Where you were standing.' }, geo: 0.6 },
    { n: 421, by: 22, min: 16, sev: 'low', state: 'pending_review', title: 'Buzzing sound', type: 'utility.equipment_noise@1.0.0', hazard: 'transformer_damage', text: 'There’s a buzzing around here somewhere.', sum: 'Buzzing, place unknown.', loc: { verdict: 'unresolved', explanation: 'No place in what you said and no GPS fix at the time.' }, geo: 0 },
    { n: 422, by: 25, min: 55, sev: 'low', state: 'withdrawn', title: 'Flickering streetlight', type: 'utility.hazard@1.0.0', hazard: 'conduit_heat', text: 'Streetlight is flickering. Never mind, it’s fine.', sum: 'Flickering streetlight, withdrawn.', loc: { verdict: 'pin', point: pt(-122.3270, 47.6060), radius68_m: 8, radius95_m: 18, explanation: 'Where you were standing.' }, geo: 0.9 },
  ].map((x) => {
    const id = rpt(x.n), sid = `01JF${pad(x.n, 22)}`, created = ago(x.min), type = HAZARDS.find((h) => h[0] === x.hazard)[1];
    const at = x.loc.point?.coordinates, start = Date.parse(created) - 40_000;
    const trail = at ? [...Array(14).keys()].map((i) => ({ t: iso(start - (14 - i) * 20_000), point: pt(at[0] - (13 - i) * 0.00018, at[1] - 0.0003 + (13 - i) * 0.00006 * Math.sin(i / 2)), accuracy_m: 4, speed_mps: 1.1 })) : [];
    return {
      summary: { id, version: 2, session_id: sid, user_id: uuid(x.by), type: x.type, severity: x.sev, urgent: !!x.urgent, review_state: x.state, review_reason: x.reason ?? null, location: x.loc, flag_count: 0, spoken_summary: x.sum, created_at: created, updated_at: created },
      detail: {
        report: {
          id, version: 2, type: x.type, severity: x.sev, urgent: !!x.urgent, review_state: x.state, auto_accept_eligible: false, title: x.title, fields: { hazard: x.hazard }, transcript_verification: 'verified',
          slots: [{ key: 'hazard', label: 'Hazard', display: type, confidence: 0.93, evidence: { text: x.text.split('.')[0], start_ms: 600, end_ms: 3400 }, editable: true }, { key: 'location', label: 'Location', display: at ? 'On the map' : 'Not pinned down', confidence: x.geo, editable: true }],
          location: x.loc, confidence: { asr_mean: 0.94, low_conf_word_share: 0.03, geo: x.geo, overall: 0.88 }, review_policy: { kind: 'explicit', offer_escalation: true }, spoken_summary: x.sum,
        },
        protocols: null, verification: { ok: true, flags: [] },
        session: { id: sid, user_id: uuid(x.by), device_id: uuid(900 + x.by), purpose: 'report', tz: 'America/Los_Angeles', t0_utc: iso(start), state: 'processed', stage: null, outcome: 'report', completed_at: created },
        transcript: { source: 'server', engine: 'demo', text: x.text, audio_ms: 12_000, body: null }, photos: [],
        audio: [1, 2, 3].map((seq) => ({ seq, bytes: 64_044, codec: 'flac', offset_ms: (seq - 1) * 4000, dur_ms: 4000, encrypted: true })), trail, trail_truncated: false,
        revisions: x.state === 'confirmed' ? [{ version: 2, kind: 'confirmation', actor: uuid(x.by), request: { action: 'confirm', channel: 'screen' }, before: {}, after: {}, rerun: null, at: iso(start + 55_000) }] : [],
      },
    };
  });

  // ---- photos of the repaired insulator
  const photo = (n, kind, min, text) => ({ id: pad(n, 26), flag_id: flt(405), session_id: null, kind, layer: 'photo', pair_of: null, drawing_of: null, sha256: pad(n, 64), size: 30_000, content_type: 'image/png', taken_at: ago(min), point: pt(-122.3318, 47.6098), acc_m: 4, device_id: uuid(911), uploaded_by: uuid(11), trail_check: 'match', trail_distance_m: 3, created_at: ago(min), content_deleted_at: null, caption: { text, equipment: ['insulator', 'crossarm'], damage: [kind === 'before' ? 'damaged_insulator' : 'none_visible'], machine_made: true, model: 'demo', created_at: ago(min) } });
  const photos = [photo(1, 'before', 110, 'Tracking marks across the second skirt of a crossarm insulator.'), photo(2, 'after', 14, 'New polymer insulator, clamp seated.')];

  const checklist = { code: 'safe_to_reenergize', version: 3, kind: 'checklist', name: 'Safe-to-Re-energize Checklist', created_at: ago(60 * 24 * 20), body: { intro: 'Every required item, before a supervisor verifies.', items: [
    { id: 'grounds_removed', text: 'All temporary protective grounds removed from the span', kind: 'check' }, { id: 'crew_clear', text: 'Crew and aerial lift clear of the line', kind: 'check' },
    { id: 'photos_checked', text: 'Before and after photos match the asset tag', kind: 'check' }, { id: 'megger', text: 'Insulation test', kind: 'number', unit: 'GΩ', min: 1 }, { id: 'torque', text: 'Clamp torque', kind: 'number', unit: 'ft-lb', min: 42, max: 48 },
    { id: 'notes', text: 'Anything the next crew should know', kind: 'text', required: false }] } };

  const box = (x0, y0, x1, y1, skew = 0) => ({ type: 'MultiPolygon', coordinates: [[[[x0, y0], [x1, y0 + skew], [x1 - skew, y1], [x0 + skew, y1 - skew / 2], [x0, y0]]]] });
  const zone = (n, name, geometry, crew) => ({ id: hex('pz', n), version: 1, storm_event_id: storm, name, geometry, crew_id: crew && crewId(crew), status: crew ? 'assigned' : 'open', created_by: me, created_at: ago(200), updated_at: ago(200), revisions: [] });
  const zones = [zone(1, 'Pier 4 North', box(-122.3475, 47.6035, -122.3365, 47.6090, 0.0008), 4), zone(2, 'Bayview Corridor', box(-122.3630, 47.6110, -122.3500, 47.6185, 0.001), 3), zone(3, 'East Harbor Tie', box(-122.3270, 47.5985, -122.3140, 47.6050, 0.0009), null)];
  const alert = (n, alert_type, at, note, by, since, ttl) => ({ id: hex('alr', n), version: 1, alert_type, status: 'active', point: pt(...at), note, storm_event_id: storm, created_by: uuid(by), created_at: ago(since), expires_at: iso(now + ttl * MIN), cleared_by: null, cleared_at: null });
  const alerts = [alert(207, 'roadblock', [-122.3385, 47.6000], 'Pier 2 access: oak and primary span down across the eastbound lane.', 14, 320, 400), alert(204, 'flooding', [-122.3490, 47.6070], 'Harbor Blvd underpass: 18 inches of standing water. Reroute bucket trucks.', 12, 348, 1092), alert(209, 'flooding', [-122.3180, 47.6075], 'Wharf 6: surge over the seawall, vault access blocked.', 13, 175, 1265)];

  const crews = [1, 2, 3, 4, 5, 6].map((n) => ({ id: crewId(n), name: `Crew ${n}`, storm_event_id: storm, work_function: n === 3 || n === 6 ? 'gas' : 'line', territory_id: null, mutual_aid: n === 5, active: true, members: PEOPLE.filter((p) => p[2] === n).map((p, i) => ({ user_id: uuid(p[0]), display_name: p[1], lead: i === 0, joined_at: ago(400) })) }));
  const scouters = PEOPLE.map(([n, name, crew, state, lon, lat, battery], i) => ({ user_id: uuid(n), display_name: name, roles: ['field_worker'], work_functions: [crew === 3 || crew === 6 ? 'gas' : 'line'], crews: [{ id: crewId(crew), name: `Crew ${crew}`, lead: i < 6 }], state, since: state === 'off_shift' ? null : ago(30 + i * 17), reason: null, source: 'device', stale: false, position_source: lon ? 'live' : 'none', position: lon ? { lat, lon } : null, last_fix_at: lon ? ago(1) : null, battery, heartbeat_at: lon ? ago(1) : null, session_id: null, work_order_id: null, device_id: uuid(900 + n), app_version: '1.8.0' }));

  return {
    now, me, role, storm, person, permissions: permissions[role], faults, orders, reports, photos, checklist, signOffs: [], zones, alerts, crews, scouters, links: [], messages: [], hazards: HAZARDS, territories: TERRITORIES, iso, syncOrders, crewId,
    storms: [
      { id: storm, version: 1, name: 'Dec-18 Gale', status: 'active', exercise: false, started_at: iso(now - 7.5 * HOUR), ended_at: null, created_by: me, updated_at: iso(now - 7.5 * HOUR) },
      { id: hex('stm', 1204), version: 2, name: 'Dec-04 Squall', status: 'closed', exercise: false, started_at: iso(now - 14 * 24 * HOUR), ended_at: iso(now - 13.5 * 24 * HOUR), created_by: me, updated_at: iso(now - 13.5 * 24 * HOUR) },
    ],
    keys: [{ id: hex('wk', 1), user_id: me, jkt: '1'.repeat(43), label: 'Chromium on desk 4', user_agent: null, created_at: ago(60 * 24 * 12), revoked_at: null, revoked_by: null, last_used_at: ago(1), current: true }, { id: hex('wk', 2), user_id: me, jkt: '2'.repeat(43), label: 'Storm room wall screen', user_agent: null, created_at: ago(60 * 24 * 40), revoked_at: null, revoked_by: null, last_used_at: ago(60 * 26), current: false }],
  };
}

const line = (id, name, coordinates, extra = {}) => ({ type: 'Feature', properties: { id, name, asset_type: 'feeder', ...extra }, geometry: { type: 'LineString', coordinates } });
const spot = (properties, at) => ({ type: 'Feature', properties, geometry: pt(...at) });
/** What the vector tiles hold, by layer. */
export const TILES = {
  assets: [
    line(AST[3], 'CKT-14A', [[-122.3318, 47.6098], [-122.3345, 47.6080], [-122.3372, 47.6066], [-122.3412, 47.6041], [-122.3455, 47.6022]]), line(AST[4], 'CKT-07B', [[-122.3318, 47.6098], [-122.3420, 47.6118], [-122.3548, 47.6139], [-122.3600, 47.6170]]),
    line(AST[1], 'TIE-LINE B7', [[-122.3318, 47.6098], [-122.3262, 47.6052], [-122.3205, 47.6012], [-122.3150, 47.5995]]),
    spot({ id: AST[2], name: 'SUB OAK-14', asset_type: 'substation' }, [-122.3318, 47.6098]), spot({ id: AST[0], name: 'PIER-4 XFMR', asset_type: 'transformer', parent_id: AST[3] }, [-122.3412, 47.6041]),
    spot({ id: AST[5], name: 'P-408', asset_type: 'pole' }, [-122.3365, 47.6070]), spot({ id: AST[6], name: 'P-412', asset_type: 'pole' }, [-122.3390, 47.6054]), spot({ id: AST[7], name: 'P-704', asset_type: 'pole' }, [-122.3480, 47.6128]), spot({ id: AST[8], name: 'VALVE G-9', asset_type: 'valve' }, [-122.3548, 47.6139]),
  ],
  critical_loads: [spot({ id: hex('crl', 1), name: 'Harbor General Hospital', category: 'hospital' }, [-122.3278, 47.6078]), spot({ id: hex('crl', 2), name: 'Pier 4 Pump Station', category: 'water' }, [-122.3450, 47.6060]), spot({ id: hex('crl', 3), name: 'Harbor facility 02', category: 'prison' }, [-122.3165, 47.6100])],
  customer_counts: [spot({ id: AST[3], customers: 1140 }, [-122.3380, 47.6050]), spot({ id: AST[4], customers: 280 }, [-122.3500, 47.6132])],
  weather: [{ type: 'Feature', properties: { id: 'wx_1', event: 'Gale warning', kind: 'warning', layer_id: GALE }, geometry: { type: 'Polygon', coordinates: [[[-122.37, 47.594], [-122.31, 47.594], [-122.31, 47.5985], [-122.37, 47.6005], [-122.37, 47.594]]] } }],
};

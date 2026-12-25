// Demo answers for the desk's own work: messages, linked faults and who should hear about a report.
import { flt, meters, rpt } from './world.mjs';

const MIN = 60_000, pad = (n, w = 32) => String(n).padStart(w, '0'), uuid = (n) => `00000000-0000-4000-8000-${pad(n, 12)}`;
const CLOSED = ['verified', 'cancelled', 'duplicate'];

export function desk({ w, stamp, find, say, move, Problem }) {
  const ago = (min) => w.iso(w.now - min * MIN), name = (id) => w.users.find((u) => u.id === id)?.display_name ?? null;
  const flag = ({ asset_id, storm_event_id, work_order, priority, history, ...f }) => f;

  // ---- messages. A receipt is [person, delivered, read aloud, acknowledged (minutes ago), by, reply].
  const got = ([n, d = null, s = null, a = null, via = null, reply = null]) => ({ user_id: uuid(n), display_name: name(uuid(n)), device_id: d === null ? null : uuid(900 + n), delivered_at: d && ago(d), spoken_at: s && ago(s), acknowledged_at: a && ago(a), ack_via: via, reply });
  const make = (n, min, text, recipients, o = {}) => ({ id: `msg_${pad(n)}`, created_at: ago(min), from_user_id: w.me, from_name: name(w.me), crew_id: null, crew_name: null, text, priority: 'normal', refs: {}, source_recommendation_id: null, expires_at: null, recipients, ...o });
  const shown = (m) => { const n = (k) => m.recipients.filter((r) => r[k]).length; return { ...m, expired: !!m.expires_at && Date.parse(m.expires_at) < Date.now(), counts: { recipients: m.recipients.length, delivered: n('delivered_at'), spoken: n('spoken_at'), acknowledged: n('acknowledged_at'), replied: n('reply') } }; };
  w.messages.push(
    make(1, 300, 'Harbor Boulevard underpass is flooded. Take Bayview instead.', w.crews.flatMap((c) => c.members).map((m) => got([Number(m.user_id.slice(-4)), 299, 298, 297, 'button'])), { expires_at: ago(60) }),
    make(2, 31, 'Tie line B7 is yours. Call in before you open the switch.', [got([12, 31, 30, 30, 'voice', 'Copy, ten minutes out']), got([22, 31, 30])], { crew_id: w.crewId(2), crew_name: 'Crew 2', refs: { flag_id: flt(412) } }),
    make(3, 6, 'Stay clear of bay two at Pier 4 until the line is tested.', [got([14, 6])], { priority: 'urgent', refs: { report_id: rpt(409), flag_id: flt(409) }, source_recommendation_id: `rec_${pad(1)}` }),
  );

  // ---- a group already made around 409, and one suggestion
  const group = { id: `grp_${pad(1)}`, primary_flag_id: flt(409), state: 'confirmed', created_by: w.me, confirmed_by: w.me, confirmed_at: ago(5), created_at: ago(5), dissolved_at: null };
  w.groups = [group];
  for (const f of w.faults) if (f.duplicate_of === flt(409) || f.id === flt(409)) f.group_id = group.id;
  const links = (a, b, kind, state, o = {}) => ({ id: `lnk_${pad(w.links.length + 1)}`, ...(a < b ? { a, b } : { a: b, b: a }), kind, state, score: null, reasons: [], note: null, created_by: null, created_at: stamp(), decided_by: null, decided_at: null, ...o });
  w.links.push(links(flt(404), flt(409), 'duplicate', 'suggested', { id: `lnk_${pad(90)}`, score: 0.74, reasons: ['78 ft apart', 'same hazard type: voltage sag', 'filed 38 min apart'], created_at: ago(3) }));
  const drawn = (g) => ({ ...g, members: w.faults.filter((f) => f.group_id === g.id).sort((a, b) => (b.id === g.primary_flag_id) - (a.id === g.primary_flag_id) || a.created_at.localeCompare(b.created_at)).map(flag) });
  const live = (f) => w.groups.find((g) => g.id === f.group_id && !g.dissolved_at);
  const merge = (x, y, note) => {
    const [early, late] = [find(w.faults, x, 'fault'), find(w.faults, y, 'fault')].sort((a, b) => a.created_at.localeCompare(b.created_at)), g = [early, late].map(live);
    if (g[0] && g[1] && g[0] !== g[1]) throw new Problem(409, 'different_groups', 'the two faults are in different groups; split one first');
    if (g[0] && g[0] === g[1]) return;
    const [primary, member] = g[1] ? [find(w.faults, g[1].primary_flag_id, 'fault'), early] : [g[0] ? find(w.faults, g[0].primary_flag_id, 'fault') : early, late];
    const was = member.status;
    move(member, 'duplicate', { note, duplicate_of: primary.id });
    let to = live(primary);
    if (!to) { to = { ...group, id: `grp_${pad(w.groups.length + 1)}`, primary_flag_id: primary.id, created_at: stamp(), confirmed_at: stamp() }; w.groups.push(to); primary.group_id = to.id; }
    Object.assign(member, { group_id: to.id, before: was });
  };
  const decide = (l, state, note) => Object.assign(l, { state, decided_by: w.me, decided_at: stamp(), note: note ?? l.note });

  // ---- recommendations
  w.recommendations = [];
  const keep = (kind, subject_id, body) => { const r = { recommendation_id: `rec_${pad(w.recommendations.length + 1)}`, created_at: stamp() }, full = { ...r, kind, ...body }; w.recommendations.push({ ...r, kind, subject_id, created_by: w.me, body: full, message_ids: [] }); return full; };
  const candidates = (f, limit) => {
    const list = w.scouters.filter((s) => s.position && ['available', 'reporting', 'verifying', 'on_job'].includes(s.state)).map((s) => {
      const d = Math.round(meters([s.position.lon, s.position.lat], f.point.coordinates) * 1.35), busy = s.state === 'on_job', eta = Math.round(d / 7 + 240), drive = Math.round(eta / 6) / 10;
      return { user_id: s.user_id, display_name: s.display_name, state: s.state, crews: s.crews, work_functions: s.work_functions, position: s.position, position_source: 'live', eta_s: eta, distance_m: d, approximate: true, qualified: true, open_orders: busy ? 1 : 0, shift_left_s: 18_000, stale: false, score: drive + (busy ? 30 : 0), score_parts: { eta: drive, ...(busy ? { busy: 30 } : {}) }, reasons: [`about ${Math.round(eta / 60)} min away`, busy ? 'already on a job' : 'free now'] };
    }).sort((a, b) => a.score - b.score);
    return { flag_id: f.id, hazard_type: f.hazard_type, severity: f.severity, as_of: stamp(), routing: 'estimate', considered: list.length, candidates: list.slice(0, limit) };
  };
  keep('notify', rpt(409), notify(w.reports.find((r) => r.summary.id === rpt(409))));
  Object.assign(w.recommendations[0], { created_at: ago(8), created_by: null, message_ids: [`msg_${pad(3)}`] });
  function notify(r) {
    const at = r.summary.location.point.coordinates, f = w.faults.find((x) => x.report_id === r.summary.id);
    const near = w.scouters.filter((s) => s.position && s.user_id !== r.summary.user_id).map((s) => ({ s, d: Math.round(meters([s.position.lon, s.position.lat], at)) })).sort((a, b) => a.d - b.d).slice(0, 4);
    return { report_id: r.summary.id, flag_id: f?.id ?? null, hazard: f?.hazard_type ?? null, as_of: stamp(), radius_m: 1600, message: { priority: r.summary.urgent ? 'urgent' : 'normal', refs: { report_id: r.summary.id, ...(f ? { flag_id: f.id } : {}) } },
      recipients: near.map(({ s, d }, i) => ({ user_id: s.user_id, display_name: s.display_name, state: s.state, position: s.position, position_source: 'live', distance_m: d, reasons: [i ? 'close to the report' : 'closest to the report', ...(s.state === 'on_job' ? ['on a job nearby'] : [])], text: i ? `${r.detail.report.title}. Keep clear and watch for more damage near you.` : `${r.detail.report.title}. You are the closest: please keep people back.`, drafted_by: i ? 'template' : 'llm:demo' })) };
  }

  const routes = {
    'GET /messages': ({ q }) => {
      const limit = Number(q.get('limit') ?? 50), before = q.get('before');
      const list = w.messages.filter((m) => (!q.get('to') || m.recipients.some((r) => r.user_id === q.get('to'))) && (!q.get('from') || m.from_user_id === q.get('from')) && (!q.get('crew_id') || m.crew_id === q.get('crew_id')) && (!q.get('ref') || Object.values(m.refs).includes(q.get('ref'))) && (!before || m.id < before)).sort((a, b) => b.id.localeCompare(a.id));
      return { messages: list.slice(0, limit).map(shown), next: list.length > limit ? { before: list[limit - 1].id } : null };
    },
    'GET /messages/{message_id}': ({ p }) => shown(find(w.messages, p.message_id, 'message')),
    'POST /messages': ({ body, req }) => {
      const key = req.headers['idempotency-key'], again = w.messages.find((m) => m.key && m.key === key);
      if (again) { const { key: _, ...m } = again; return shown(m); }
      const crew = body.crew_id && find(w.crews, body.crew_id, 'crew'), ids = [...new Set([...(body.to_user_ids ?? []), ...(crew ? crew.members.map((m) => m.user_id) : [])])];
      if (w.refuse && ids.includes(w.refuse)) throw new Problem(422, 'unknown_recipient', 'no such active user');
      if (!ids.length) throw new Problem(422, 'no_recipients', 'the crew has no active members');
      const m = { ...make(w.messages.length + 1, 0, body.text, ids.map((id) => ({ ...got([1]), user_id: id, display_name: name(id) }))), created_at: stamp(), crew_id: crew?.id ?? null, crew_name: crew?.name ?? null, priority: body.priority ?? 'normal', refs: body.refs ?? {}, source_recommendation_id: body.source_recommendation_id ?? null, expires_at: body.expires_at ?? null };
      w.messages.push(m); w.recommendations.find((r) => r.recommendation_id === m.source_recommendation_id)?.message_ids.push(m.id); say('message');
      Object.defineProperty(m, 'key', { value: key, enumerable: false });
      return [201, shown(m)];
    },

    'GET /hazard-flags/{fid}/links': ({ p, q }) => { const f = find(w.faults, p.fid, 'fault'), g = w.groups.find((x) => x.id === f.group_id); return { flag_id: f.id, group: g ? drawn(g) : null, links: w.links.filter((l) => [l.a, l.b].includes(f.id) && (!q.get('state') || l.state === q.get('state'))).map((l) => ({ ...l, other: l.a === f.id ? l.b : l.a })) }; },
    'POST /fault-links': ({ body }) => { const l = links(body.a, body.b, body.kind, 'confirmed', { created_by: w.me }); if (body.kind === 'duplicate') merge(body.a, body.b, body.note ?? null); w.links.push(decide(l, 'confirmed', body.note)); say('hazard_flag'); return [201, l]; },
    'POST /fault-links/{link_id}/confirm': ({ p, body }) => { const l = find(w.links, p.link_id, 'link'); if (l.kind === 'duplicate') merge(l.a, l.b, body?.note ?? null); say('hazard_flag'); return decide(l, 'confirmed', body?.note); },
    'POST /fault-links/{link_id}/reject': ({ p, body }) => { const l = find(w.links, p.link_id, 'link'); if (l.state === 'confirmed' && l.kind === 'duplicate') throw new Problem(409, 'link_merged', 'these faults are merged; split the group'); say('hazard_flag'); return decide(l, 'rejected', body?.note); },
    'GET /fault-groups/{group_id}': ({ p }) => drawn(find(w.groups, p.group_id, 'group')),
    'POST /fault-groups/{group_id}/split': ({ p, body }) => {
      const g = find(w.groups, p.group_id, 'group'), members = w.faults.filter((f) => f.group_id === g.id && f.id !== g.primary_flag_id), out = members.filter((f) => !body?.flag_ids || body.flag_ids.includes(f.id));
      if (g.dissolved_at) throw new Problem(409, 'group_dissolved', 'this group was already split');
      if (body?.flag_ids?.includes(g.primary_flag_id)) throw new Problem(422, 'schema_invalid_fields', 'the primary can’t leave its group');
      for (const f of out) { const { before = 'reported' } = f; f.version += 1; f.history.push({ version: f.version, from: 'duplicate', to: before, actor: w.me, at: stamp(), point: f.point, note: body?.note ?? null }); Object.assign(f, { status: before, duplicate_of: null, group_id: null, updated_at: stamp() }); delete f.before; }
      if (out.length === members.length) { g.dissolved_at = stamp(); find(w.faults, g.primary_flag_id, 'fault').group_id = null; }
      say('hazard_flag'); return drawn(g);
    },

    'GET /hazard-flags/{fid}/candidates': ({ p, q }) => { const f = find(w.faults, p.fid, 'fault'); if (CLOSED.includes(f.status)) throw new Problem(409, 'fault_closed', 'this fault is no longer open'); return keep('candidates', f.id, candidates(f, Number(q.get('limit') ?? 5))); },
    'POST /reports/{rid}/notify-suggestions': ({ p }) => { const r = w.reports.find((x) => x.summary.id === p.rid); if (!r) throw new Problem(404, 'not_found', 'no such report'); if (!r.summary.location.point) throw new Problem(409, 'no_location', 'the report has no place yet'); return keep('notify', p.rid, notify(r)); },
    'GET /recommendations/{rec_id}': ({ p }) => w.recommendations.find((r) => r.recommendation_id === p.rec_id) ?? (() => { throw new Problem(404, 'not_found', 'no such recommendation'); })(),
  };
  return { routes, files: [] };
}

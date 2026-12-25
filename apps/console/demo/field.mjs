// Demo answers for the people in the field: setting up crews, the roster and its statistics.
const pad = (n, w = 32) => String(n).padStart(w, '0');
const STATES = ['off_shift', 'available', 'reporting', 'verifying', 'en_route', 'on_job', 'unavailable'];

export function field({ w, stamp, find, say, Problem }) {
  const name = (id) => w.users.find((u) => u.id === id)?.display_name ?? null, known = (list, id) => id == null || list.some((x) => (x.id ?? x.code ?? x[0]) === id);
  const leadFirst = (c) => c.members.sort((a, b) => b.lead - a.lead || a.joined_at.localeCompare(b.joined_at));
  const crewsOf = (id) => w.crews.filter((c) => c.active && c.members.some((m) => m.user_id === id)).map((c) => ({ id: c.id, name: c.name, lead: c.members.find((m) => m.user_id === id).lead }));

  // One that lost signal, and one waiting on a part, so the roster has something to say.
  Object.assign(w.scouters.find((s) => s.display_name === 'T. Brooks'), { stale: true, heartbeat_at: w.iso(w.now - 14 * 60_000), last_fix_at: w.iso(w.now - 40 * 60_000), position_source: 'last_report' });
  const roster = (q) => {
    const all = w.scouters.map((s) => ({ ...s, crews: crewsOf(s.user_id) })), crew = q.get('crew_id');
    const scouters = all.filter((s) => (!crew || s.crews.some((c) => c.id === crew)) && (q.get('off_shift') !== 'false' || s.state !== 'off_shift'));
    return { as_of: stamp(), stale_after_s: 300, live_positions: true, scouters, summary: { scouters: scouters.length, on_shift: scouters.filter((s) => s.state !== 'off_shift').length, stale: scouters.filter((s) => s.stale).length, by_state: Object.fromEntries(STATES.map((k) => [k, scouters.filter((s) => s.state === k).length])) } };
  };

  // Each number follows from the window's length and the person's place in the list, so a longer window has more of everything.
  const share = (a, b) => (b ? Math.round((a / b) * 1000) / 1000 : null), mid = (l) => l.toSorted((a, b) => a - b)[Math.floor((l.length - 1) / 2)] ?? null;
  const row = (s, i, from, to, storm) => {
    const days = Math.max(0.1, (to - from) / 86_400_000), shifts = s.state === 'off_shift' && days <= 1 ? 0 : Math.max(1, Math.round(days * (0.55 + (i % 4) * 0.08))), on = Math.round(shifts * (6.2 + (i * 7 % 5) * 0.9) * 3600);
    const part = { available: 0.34 + (i % 3) * 0.05, reporting: 0.05 + (i % 4) * 0.01, verifying: 0.02, en_route: 0.17, unavailable: i % 5 === 2 ? 0.08 : 0 }, time = Object.fromEntries(Object.entries(part).map(([k, v]) => [k, Math.round(on * v)]));
    time.on_job = on - Object.values(time).reduce((a, b) => a + b, 0); time.off_shift = Math.max(0, Math.round((to - from) / 1000) - on);
    const reports = shifts * (2 + (i * 5) % 4) + (i % 3), silent = shifts > 2 ? Math.floor(shifts / 6) + (i % 4 === 3 ? 1 : 0) : 0, checks = Math.max(0, reports - (i % 3)), received = shifts * (1 + (i % 3)), acknowledged = received - (i % 4 === 1 ? Math.ceil(received / 5) : 0);
    const of = (k) => w.faults.filter((f) => f[k] === s.user_id && (!storm || f.storm_event_id === storm) && f.status !== 'duplicate' && Date.parse(f.created_at) >= from).length;
    return { user_id: s.user_id, display_name: s.display_name, time_in_state_s: time, on_shift_s: on, shifts, reports: shifts ? reports : 0, reports_per_on_shift_hour: on ? share(reports * 3600, on) : null, faults_found: of('identified_by'), faults_resolved: of('resolved_by'),
      first_report_in_shift: { count: shifts - silent, median_s: shifts - silent ? 900 + (i * 13 % 7) * 260 : null, p90_s: shifts - silent ? 2700 + (i * 5 % 6) * 420 : null, shifts_without_report: silent },
      verify_turnaround: { count: shifts ? checks : 0, median_s: shifts && checks ? 28 + (i * 11 % 8) * 9 : null, p90_s: shifts && checks ? 95 + (i * 3 % 5) * 31 : null, timed_out: i % 4 === 1 ? 1 : 0 },
      messages: { received, acknowledged, acknowledged_share: share(acknowledged, received) } };
  };
  const stats = (q) => {
    const storm = q.get('storm') && find(w.storms, q.get('storm'), 'storm'), to = Math.min(Date.now(), Date.parse(q.get('to') ?? storm?.ended_at ?? '') || Date.now()), from = Date.parse(q.get('from') ?? storm?.started_at ?? '') || to - 86_400_000;
    if (from >= to) throw new Problem(422, 'schema_invalid_fields', '`from` must be before `to`');
    if (to - from > 92 * 86_400_000) throw new Problem(422, 'schema_invalid_fields', 'a window is at most 92 days');
    const scouters = w.scouters.map((s, i) => row(s, i, from, to, storm?.id)), sum = (f) => scouters.reduce((n, r) => n + (f(r) ?? 0), 0), on = sum((r) => r.on_shift_s), reports = sum((r) => r.reports), received = sum((r) => r.messages.received), acknowledged = sum((r) => r.messages.acknowledged);
    const timing = (k, extra) => { const l = scouters.filter((r) => r[k].count); return { count: sum((r) => r[k].count), median_s: mid(l.map((r) => r[k].median_s)), p90_s: l.length ? Math.max(...l.map((r) => r[k].p90_s)) : null, [extra]: sum((r) => r[k][extra]) }; };
    return { from: w.iso(from), to: w.iso(to), storm_event_id: storm?.id ?? null, scouters, totals: { scouters: scouters.length, time_in_state_s: Object.fromEntries(STATES.map((k) => [k, sum((r) => r.time_in_state_s[k])])), on_shift_s: on, shifts: sum((r) => r.shifts), reports, reports_per_on_shift_hour: on ? share(reports * 3600, on) : null, faults_found: sum((r) => r.faults_found), faults_resolved: sum((r) => r.faults_resolved),
      first_report_in_shift: timing('first_report_in_shift', 'shifts_without_report'), verify_turnaround: timing('verify_turnaround', 'timed_out'), messages: { received, acknowledged, acknowledged_share: share(acknowledged, received) } } };
  };

  const routes = {
    'GET /roster': ({ q }) => roster(q),
    'GET /roster/stats': ({ q }) => stats(q),
    'POST /crews': ({ body }) => {
      if (!known(w.storms, body.storm_event_id) || !known(w.functions, body.work_function) || !known(w.territories, body.territory_id)) throw new Problem(422, 'unknown_reference', 'no such storm event, work function or territory');
      const c = { id: `crw_${pad(w.crews.length + 1)}`, storm_event_id: null, work_function: null, territory_id: null, mutual_aid: false, ...body, active: true, members: [] };
      w.crews.push(c); return [201, c];
    },
    'PUT /crews/{crew_id}/members/{user_id}': ({ p, body }) => {
      const c = find(w.crews, p.crew_id, 'crew');
      find(w.users, p.user_id, 'user');
      const was = c.members.find((m) => m.user_id === p.user_id);
      if (was) was.lead = !!body?.lead;
      else { for (const x of w.crews) if (x.active) x.members = x.members.filter((m) => m.user_id !== p.user_id); c.members.push({ user_id: p.user_id, display_name: name(p.user_id), lead: !!body?.lead, joined_at: stamp() }); }
      leadFirst(c); say('scouter_state'); return c;
    },
    'DELETE /crews/{crew_id}/members/{user_id}': ({ p }) => {
      const c = find(w.crews, p.crew_id, 'crew');
      if (!c.members.some((m) => m.user_id === p.user_id)) throw new Problem(404, 'not_found', 'not on this crew');
      c.members = c.members.filter((m) => m.user_id !== p.user_id); say('scouter_state'); return c;
    },
  };
  return { routes };
}

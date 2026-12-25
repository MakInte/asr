// Demo answers for reports: the list with its filters, edits, corrections, the author's own review, and photo search.
import { rpt } from './world.mjs';

const pad = (n, w = 32) => String(n).padStart(w, '0'), pt = (at) => ({ type: 'Point', coordinates: at });

export function reports({ w, stamp, say, Problem }) {
  const get = (rid) => w.reports.find((r) => r.summary.id === rid) ?? (() => { throw new Problem(404, 'not_found', 'no such report'); })();
  const r409 = get(rpt(409)), r = r409.detail, at = r.report.location.point.coordinates, spoke = Date.parse(r.session.t0_utc);

  // ---- 409 says everything a report can: timed words, the wider fields, photos and the guide's own words
  const said = (idx, start, text) => { const list = text.split(' '); return { idx, start_ms: start, end_ms: start + list.length * 330, text, words: list.map((x, i) => ({ w: x, t_ms: start + i * 330, end_ms: start + i * 330 + 300, conf: 0.94 })) }; };
  r.transcript.body = { id: 'tr_409', kind: 'final', engine: 'demo', segments: [said(0, 600, 'Pier 4 transformer, bay two. Phase B is sagging about eleven percent'), said(1, 5200, 'and there’s a loud hum near bushing B. Core’s running hot.')] };
  Object.assign(r.report.fields, { dispatcher_headline: 'Phase B sag at Pier 4 bay 2, loud hum, core hot', road_access: 'clear', crew_type_needed: 'transformer', equipment_needed: ['bucket truck', 'thermal camera'], related_mentions: ['TLB-7'], notes_for_others: 'Stay out of bay two, the core is hot.', location_phrases: ['Pier 4 transformer', 'bay two'], location_confidence: 'approximate', photo_refs: [{ photo: 2, about: 'bushing B' }] });
  const snap = (n, s, text, damage, kept, o = {}) => ({ id: pad(n, 26), flag_id: null, session_id: r.session.id, kind: 'during', layer: 'photo', pair_of: null, drawing_of: null, sha256: pad(n, 64), size: 30_000, content_type: 'image/png', taken_at: w.iso(spoke + s * 1000), point: pt([at[0] + n / 1e5, at[1]]), acc_m: 5, device_id: r.session.device_id, uploaded_by: r.session.user_id, trail_check: 'match', trail_distance_m: 4, created_at: w.iso(spoke + 40_000), content_deleted_at: null, caption: { text, equipment: ['transformer', ...(damage === 'damaged_insulator' ? ['insulator'] : [])], damage: [damage], machine_made: true, model: 'demo', created_at: stamp() }, kept, ...o });
  // Listed out of order on purpose: numbers count by the time each was taken.
  r.photos = [snap(12, 22, 'A transformer bushing with dark streaks at its base.', 'damaged_insulator', true), snap(11, 6, 'A pad transformer behind a chain fence.', 'none_visible', true), snap(13, 30, 'A blurred view of pavement.', 'none_visible', false, { trail_check: 'mismatch', trail_distance_m: 140 })];
  const quote = 'Keep everyone at least 35 feet away.', guide = w.guides[0];
  r.protocols = { refs: [{ guide_id: guide.id, guide_title: guide.title, version: guide.current_version, section: 'Downed conductor > Keep people back', quote, offset: 40, length: quote.length, chunk_id: `gck_${pad(1)}` }], model: 'demo|demo', dropped: 0, updated_at: stamp() };
  get(rpt(501)).detail.protocols = { refs: [], model: 'demo|demo', dropped: 0, updated_at: stamp() };
  // 415's words were never checked, and a supervisor has already corrected 412 once.
  get(rpt(415)).detail.report.transcript_verification = 'unverified';
  const r412 = get(rpt(412)).detail, fixed = structuredClone(r412.report);
  r412.report.version = get(rpt(412)).summary.version = 3;
  r412.revisions.push({ version: 3, kind: 'revision', actor: w.me, request: { reason: 'Heard “bravo seven” on the recording.', ops: [{ op: 'set_field', path: '/title', value: r412.report.title }, { op: 'set_severity', severity: 'high' }] }, before: { ...fixed, severity: 'medium', title: 'Tie-Line D7 load drift' }, after: fixed, rerun: 'validate', at: w.iso(w.now - 20 * 60_000) });

  w.corrections = new Map();
  const bySession = (sid) => w.reports.find((x) => x.summary.session_id === sid) ?? (() => { throw new Problem(404, 'not_found', 'no such session'); })();
  const RANK = ['info', 'low', 'medium', 'high', 'critical'];
  const change = (x, req, kind, body, apply) => {
    const { report } = x.detail, tag = Number(/"(\d+)"/.exec(req.headers['if-match'] ?? '')?.[1]);
    if (!tag) throw new Problem(428, 'precondition_required', 'If-Match is required');
    if (tag !== report.version) throw new Problem(412, 'version_conflict', `the report is at version ${report.version}`, { current_version: report.version, report });
    const next = structuredClone(report), rerun = apply(next) ?? null, before = structuredClone(report);
    next.version += 1;
    Object.assign(report, next);
    Object.assign(x.summary, { version: next.version, severity: next.severity, type: next.type, review_state: next.review_state, location: next.location, updated_at: stamp() });
    x.detail.revisions.push({ version: next.version, kind, actor: w.me, request: body, before, after: structuredClone(next), rerun, at: stamp() });
    say('report');
    return rerun;
  };
  const routes = {
    'GET /reports': ({ q }) => {
      const states = q.getAll('review_state').flatMap((s) => s.split(',')), limit = Number(q.get('limit') ?? 50);
      const all = w.reports.map((x) => x.summary).filter((s) => (!q.get('user_id') || s.user_id === q.get('user_id')) && (!q.get('storm_event_id') || q.get('storm_event_id') === w.storm) && (!states.length || states.includes(s.review_state)) && (!q.get('urgent') || String(s.urgent) === q.get('urgent')) && (!q.get('since') || Date.parse(s.created_at) >= Date.parse(q.get('since'))) && (!q.get('until') || Date.parse(s.created_at) < Date.parse(q.get('until')))).sort((a, b) => b.created_at.localeCompare(a.created_at));
      const from = q.get('cursor') ? Number(atob(q.get('cursor'))) : 0, size = Math.min(limit, w.reportPage ?? limit);
      return { reports: all.slice(from, from + size), next_cursor: from + size < all.length ? btoa(String(from + size)) : null };
    },
    'POST /reports/{rid}/confirmations': ({ p, body, req }) => {
      const x = get(p.rid);
      if (x.summary.user_id !== w.me) throw new Problem(403, 'forbidden', 'only the report’s author confirms it');
      change(x, req, 'confirmation', body, (n) => { if (body.action === 'confirm') n.review_state = 'confirmed'; else if (body.action === 'cancel') n.review_state = 'withdrawn'; else if (body.action === 'location_wrong') { n.review_state = 'pending_review'; x.summary.review_reason = 'location_disputed'; } });
      return x.detail.report;
    },
    'POST /reports/{rid}/revisions': ({ p, body, req }) => {
      const x = get(p.rid);
      const bad = (i, field, message) => { throw new Problem(422, 'schema_invalid_fields', message, { errors: [{ pointer: `/ops/${i}${field}`, message }] }); };
      const rerun = change(x, req, 'revision', body, (n) => {
        let again = null;
        body.ops.forEach((o, i) => {
          if (o.op === 'set_severity') { if (RANK.indexOf(o.severity) < RANK.indexOf(n.severity) && !w.permissions.includes('report.revise_others')) throw new Problem(403, 'forbidden', 'lowering severity needs a supervisor'); n.severity = o.severity; }
          else if (o.op === 'move_pin') { n.location = { verdict: 'pin', point: o.point, radius68_m: 0, explanation: 'Set by you on the map.' }; x.summary.review_reason = null; }
          else if (o.op === 'change_type') { n.type = `${o.report_type}@1.0.0`; again = 'extract'; }
          else if (o.op === 'set_field') { if (o.path === '/fields/asset_id' && !/\d/.test(o.value)) bad(i, '/value', 'an asset id has a number in it'); if (o.path === '/title') n.title = o.value; else n.fields[o.path.slice(8)] = o.value; const slot = n.slots.find((s) => `/fields/${s.key}` === o.path); if (slot) Object.assign(slot, { display: String(o.value), confidence: 1 }); again ??= 'validate'; }
          else { const t = x.detail.transcript.body, s = t?.id === o.transcript_id && t.segments.find((y) => y.idx === o.segment), list = s ? s.text.split(/\s+/) : []; if (!s) bad(i, '/segment', 'no such segment'); if (!(o.from_word < o.to_word && o.to_word <= list.length)) bad(i, '/to_word', `need from_word < to_word <= ${list.length}`); s.text = [...list.slice(0, o.from_word), ...o.text.split(/\s+/).filter(Boolean), ...list.slice(o.to_word)].join(' '); delete s.words; x.detail.transcript.text = t.segments.map((y) => y.text).join(' '); again = 'extract'; }
        });
        return again;
      });
      return [202, { revision_id: `rev_${pad(x.detail.revisions.length)}`, version: x.summary.version, rerun }];
    },
    'GET /reports/{rid}/protocols': ({ p }) => get(p.rid).detail.protocols,
    'GET /sessions/{sid}/transcript-correction': ({ p }) => w.corrections.get(bySession(p.sid).summary.session_id) ?? (() => { throw new Problem(404, 'not_found', 'no correction yet'); })(),
    'PUT /sessions/{sid}/transcript-correction': ({ p, body }) => {
      const x = bySession(p.sid), machine = x.detail.transcript.text, a = machine.toLowerCase().split(/\s+/), b = body.text.toLowerCase().split(/\s+/);
      // Word edit distance, as the server counts it.
      let row = b.map((_, i) => i + 1); row.unshift(0);
      for (let i = 1; i <= a.length; i++) { const next = [i]; for (let k = 1; k <= b.length; k++) next[k] = Math.min(row[k] + 1, next[k - 1] + 1, row[k - 1] + (a[i - 1] !== b[k - 1])); row = next; }
      const c = { session_id: p.sid, engine: 'demo', machine, corrected: body.text, errors: row[b.length], ref_words: b.length, wer: row[b.length] / b.length, corrected_by: w.me, updated_at: stamp() };
      w.corrections.set(p.sid, c);
      return c;
    },
    'GET /photos/search': ({ q }) => {
      const parts = q.get('q').toLowerCase().split(/\s+/), text = (p) => [p.caption?.text, ...(p.caption?.equipment ?? []), ...(p.caption?.damage ?? [])].join(' ').toLowerCase();
      const all = [...w.photos, ...w.reports.flatMap((x) => x.detail.photos.map(({ kept, ...p }) => p))];
      return { photos: all.filter((p) => parts.every((s) => (s.startsWith('-') ? !text(p).includes(s.slice(1)) : text(p).includes(s)))).slice(0, Number(q.get('limit') ?? 20)) };
    },
  };
  return { routes, files: [] };
}

// Demo answers for the oversight and administration screens: phones, exports, GIS keys, mutual aid and weather.
import { GALE } from './world.mjs';

const MIN = 60_000, HOUR = 60 * MIN, DAY = 24 * HOUR, pad = (n, w = 32) => String(n).padStart(w, '0'), uuid = (n) => `00000000-0000-4000-8000-${pad(n, 12)}`;

export function admin({ w, role, stamp, find, say, Problem }) {
  const iso = w.iso, ago = (ms) => iso(w.now - ms), ahead = (ms) => iso(w.now + ms), allowed = (a) => (w.permissions ?? []).includes(a);
  const need = (a) => { if (!allowed(a)) throw new Problem(403, 'forbidden', 'your role can’t do this'); };
  const name = (id) => w.users.find((u) => u.id === id)?.display_name ?? null;

  // ---- phones
  const field = w.scouters, phone = (i) => uuid(700 + i), ses = (n) => `ses_${pad(n)}`;
  w.unsent = { [phone(2)]: [ses(901), ses(902)], [phone(4)]: [ses(903)] };
  w.devices = field.map((s, i) => ({ device_id: phone(i), user_id: s.user_id, display_name: s.display_name, install_id: `demo-install-${i}`, manufacturer: 'samsung', model: i % 3 ? 'SM-G556B' : 'SM-S921U', os_sdk: i % 3 ? 35 : 36, app_version: i % 4 ? '1.4.0' : '1.3.2', enrolled_at: ago((40 + i) * DAY), status: 'live',
    revoked_at: null, revoked_by: null, revoke_reason: null, wipe_requested_at: null, wipe_requested_by: null, wipe_confirmed_at: null, unsent_sessions: w.unsent[phone(i)]?.length ?? 0, sessions_lost_to_wipe: [] }));
  const gone = (i, reason, o) => ({ ...w.devices[i], device_id: phone(20 + i), install_id: `demo-old-${i}`, enrolled_at: ago(200 * DAY), revoked_at: ago(41 * DAY), revoked_by: w.me, revoke_reason: reason, unsent_sessions: 0, ...o });
  w.devices.push(gone(0, 'Replaced with a new phone', { status: 'revoked' }), gone(3, 'Lost at the Bayview yard', { status: 'wipe_pending', wipe_requested_at: ago(41 * DAY), wipe_requested_by: w.me }),
    gone(5, 'Stolen from a truck', { status: 'wiped', wipe_requested_at: ago(41 * DAY), wipe_requested_by: w.me, wipe_confirmed_at: ago(40 * DAY), sessions_lost_to_wipe: [ses(880)] }));
  const last = [1, 2, 14, 3, 190, 6, 4, 9, 22, 1, 2100, 5];
  const fleet = (staleAfter) => {
    const live = w.devices.filter((d) => d.status === 'live'), devices = live.map((d) => {
      const i = w.devices.indexOf(d), s = field[i], minutes = last[i];
      return { device_id: d.device_id, user_id: d.user_id, display_name: d.display_name, model: d.model, app_version: d.app_version, os_sdk: d.os_sdk, enrolled_at: d.enrolled_at, last_upload_at: ago(minutes * MIN), stale: minutes > staleAfter, sessions_receiving: d.unsent_sessions,
        reported_queue: i === 4 ? { sessions_pending: 1, chunks_pending: 12, revisions_pending: 0, metrics_pending: 3, oldest_pending_age_s: 11_400, reported_at: ago(3 * HOUR) } : null,
        battery: s.battery ? { pct: i === 8 ? 14 : s.battery.pct ?? s.battery, charging: i === 3, at: ago(minutes * MIN) } : null };
    });
    const versions = Object.entries(Object.groupBy(live, (d) => d.app_version)).sort().map(([app_version, l]) => ({ app_version, devices: l.length }));
    return { as_of: stamp(), stale_after_min: staleAfter, summary: { devices: live.length, stale: devices.filter((d) => d.stale).length, low_battery: devices.filter((d) => d.battery?.pct < 20 && !d.battery.charging).length, sessions_receiving: devices.reduce((n, d) => n + d.sessions_receiving, 0), app_versions: versions }, devices };
  };
  const device = (id) => w.devices.find((d) => d.device_id === id) ?? (() => { throw new Problem(404, 'not_found', 'no such device'); })();

  // ---- GIS keys
  const key = (n, name, days, o = {}) => ({ id: `gk_${pad(n)}`, user_id: w.me, name, prefix: `fvk_7f3${n}`, created_at: ago(20 * DAY), expires_at: ahead(days * DAY), revoked_at: null, revoked_by: null, last_used_at: null, ...o });
  w.gisKeys = [key(1, 'QGIS on the planning desk', 70, { last_used_at: ago(25 * MIN) }), key(2, 'Old ArcGIS connection', 10, { revoked_at: ago(3 * DAY), revoked_by: w.me })];

  // ---- mutual aid
  const code = (n, o) => ({ id: `enr_${pad(n)}`, storm_event_id: w.storm, territory_id: w.territories[1][0], work_functions: ['line'], crew_id: null, guest_hours: 72, max_uses: 20, uses: 0, expires_at: ahead(18 * HOUR), revoked_at: null, status: 'active', note: null, created_by: w.me, created_at: ago(6 * HOUR), ...o });
  w.codes = [code(1, { note: 'Lakeside Power, 2 line crews', uses: 2 }), code(2, { note: 'Tree crews from Ridge County', work_functions: ['veg'], status: 'expired', expires_at: ago(HOUR), created_at: ago(DAY) })];
  const guest = (n, display_name, o = {}) => ({ user_id: uuid(n), username: `guest-${n}`, display_name, company: 'Lakeside Power', code_id: w.codes[0].id, storm_event_id: w.storm, territory_id: w.territories[1][0], expires_at: ahead(66 * HOUR), active: true, disabled_at: null, created_at: ago(5 * HOUR), ...o });
  w.guests = [guest(61, 'B. Haines'), guest(62, 'C. Lowe'), guest(63, 'P. Marsh', { active: false, expires_at: ago(DAY), disabled_at: ago(DAY), company: 'Ridge County Tree' })];

  // ---- weather
  const wx = (id, o) => ({ id, kind: 'warning', source: 'NWS', issued_at: ago(8 * HOUR), valid_from: ago(8 * HOUR), valid_to: ahead(6 * HOUR), storm_event_id: null, feature_count: 1, created_by: null, created_at: ago(8 * HOUR), retired_at: null, pull: null, href: `/api/v1/weather-layers/${id}/features`, ...o });
  w.weather = [wx(GALE, { name: 'Gale warning', storm_event_id: w.storm, created_by: w.me }), wx(`wx_${pad(2)}`, { name: 'Wind gusts, noon run', kind: 'wind', source: 'Utility forecaster', feature_count: 214, created_by: w.me, valid_to: ago(HOUR) }),
    wx(`wx_${pad(3)}`, { name: 'NWS alerts', kind: 'nws_alert', pull: 'nws_alerts', feature_count: 3, issued_at: ago(4 * MIN), valid_from: null, valid_to: null }), wx(`wx_${pad(4)}`, { name: 'Yesterday’s ice forecast', kind: 'ice', source: 'Utility forecaster', created_by: w.me, retired_at: ago(20 * HOUR) })];
  w.pull = { enabled: true, nws_areas: ['WA', 'PZ'], stations: ['KSEA', 'KBFI'], status: { nws_alerts: { attempt_at: ago(4 * MIN), ok_at: ago(4 * MIN), error: null, features: 3 }, nws_observations: { attempt_at: ago(4 * MIN), ok_at: ago(4 * MIN), error: null, features: 2 }, iem_lsr: { attempt_at: ago(4 * MIN), ok_at: ago(64 * MIN), error: 'mesonet.agron.iastate.edu did not answer in 20 s' } }, updated_by: w.me, updated_at: ago(3 * DAY), hosts: ['api.weather.gov', 'mesonet.agron.iastate.edu'] };

  const routes = {
    'GET /fleet': ({ q }) => fleet(Number(q.get('stale_after_min') ?? 60)),
    'GET /devices': ({ q }) => ({ devices: w.devices.filter((d) => (!q.get('status') || d.status === q.get('status')) && (!q.get('user_id') || d.user_id === q.get('user_id'))) }),
    'GET /devices/{device_id}': ({ p }) => ({ ...device(p.device_id), unsent_session_ids: w.unsent[p.device_id] ?? [] }),
    'POST /devices/{device_id}/revoke': ({ p, body }) => {
      need('device.manage');
      const d = device(p.device_id), lost = w.unsent[d.device_id] ?? [];
      if (body.wipe && !d.wipe_requested_at && lost.length !== (body.unsent_sessions ?? 0)) throw new Problem(409, 'unsent_sessions', `this phone has ${lost.length} sessions the server hasn't received in full`, { unsent_sessions: lost.length, session_ids: lost });
      if (!d.revoked_at) Object.assign(d, { status: 'revoked', revoked_at: stamp(), revoked_by: w.me, revoke_reason: body.reason });
      if (body.wipe && !d.wipe_requested_at) Object.assign(d, { status: 'wipe_pending', wipe_requested_at: stamp(), wipe_requested_by: w.me, sessions_lost_to_wipe: lost });
      return d;
    },

    'GET /gis-keys': () => ({ keys: w.gisKeys }),
    'POST /gis-keys': ({ body }) => {
      if (w.gisKeys.filter((k) => !k.revoked_at).length >= 10) throw new Problem(409, 'too_many_keys', 'you have 10 live GIS keys; revoke one first');
      const k = key(w.gisKeys.length + 1, body.name, body.expires_in_days ?? 90, { created_at: stamp() }); w.gisKeys.unshift(k); return [201, { ...k, key: `fvk_${k.id.slice(3)}_demo-notarealkey` }];
    },
    'DELETE /gis-keys/{key_id}': ({ p }) => { Object.assign(find(w.gisKeys, p.key_id, 'GIS key'), { revoked_at: stamp(), revoked_by: w.me }); return [204]; },

    'GET /mutual-aid/codes': ({ q }) => ({ codes: w.codes.filter((c) => !q.get('storm_event_id') || c.storm_event_id === q.get('storm_event_id')) }),
    'POST /mutual-aid/codes': ({ body }) => { const { valid_hours = 24, guest_hours, max_uses = 20, ...b } = body, c = code(w.codes.length + 1, { ...b, max_uses, guest_hours: Math.min(guest_hours ?? 72, 72), expires_at: iso(Date.now() + valid_hours * HOUR), created_at: stamp() }); w.codes.unshift(c); return [201, { ...c, code: 'DEMO-7KQ2-M9XW' }]; },
    'POST /mutual-aid/codes/{code_id}/revocation': ({ p }) => Object.assign(find(w.codes, p.code_id, 'enrolment code'), { status: 'revoked', revoked_at: stamp() }),
    'GET /mutual-aid/guests': () => ({ guests: w.guests }),
    'POST /mutual-aid/guests/{user_id}/end': ({ p }) => { const g = w.guests.find((x) => x.user_id === p.user_id); if (!g) throw new Problem(404, 'not_found', 'no such guest'); return Object.assign(g, { active: false, expires_at: stamp(), disabled_at: stamp() }); },

    'GET /weather-layers': ({ q }) => ({ layers: w.weather.filter((l) => q.get('include_retired') === 'true' || !l.retired_at) }),
    'POST /weather-layers': ({ body }) => { const { features, ...b } = body, l = wx(`wx_${pad(10 + w.weather.length)}`, { valid_from: null, valid_to: null, ...b, feature_count: features.features.length, created_by: w.me, created_at: stamp() }); w.weather.unshift(l); say('weather_layer'); return [201, l]; },
    'DELETE /weather-layers/{wx_id}': ({ p }) => Object.assign(find(w.weather, p.wx_id, 'weather layer'), { retired_at: stamp() }),
    'GET /weather-pull': () => w.pull,
    'PUT /weather-pull': ({ body }) => Object.assign(w.pull, body, { updated_by: w.me, updated_at: stamp() }),
  };

  // ---- files
  w.exports = [];
  const COLUMNS = { faults: ['id', 'hazard_type', 'severity', 'status', 'created_at'], trails: ['device_id', 't_utc', 'accuracy_m'] };
  const files = [
    [/^\/exports\/(\w+)$/, (m, q) => {
      const layer = m[1], query = Object.fromEntries(q);
      if (['assets', 'critical_loads'].includes(layer) && (q.get('from') || q.get('to') || q.get('storm_event_id'))) throw new Problem(400, 'invalid_request', 'this layer has no time to narrow by `from`/`to`');
      if (w.exportTooLarge) throw new Problem(413, 'export_too_large', 'more than 200000 rows: narrow it with bbox, storm_event_id or from/to');
      w.exports.push({ layer, ...query });
      return { type: 'text/plain', name: `rscribe-${layer}.${q.get('format')}`, data: 'demo export\n', head: { 'X-Export-Rows': '16', 'X-Export-Columns': (COLUMNS[layer] ?? ['id', 'name']).join(',') } };
    }],
  ];
  return { routes, files };
}

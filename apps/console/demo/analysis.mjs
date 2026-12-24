// Demo answers for report analysis: hot spots, density and faults over time, worked out from the made-up faults and a made-up month before them.
import { M_LAT, mLon, TILES } from './world.mjs';

const pad = (n, w = 32) => String(n).padStart(w, '0'), BUCKET = { '15m': 900, '1h': 3600, '1d': 86_400 }, DAY = 86_400_000;
function rng(seed) { return () => { seed = (seed * 1_103_515_245 + 12_345) % 2_147_483_648; return seed / 2_147_483_648; }; }
/** Upper tail of the normal curve, standing in for the server's permutations. */
const tail = (z) => { const t = 1 / (1 + 0.2316419 * Math.abs(z)); return 0.3989423 * Math.exp((-z * z) / 2) * t * (0.3193815 + t * (-0.3565638 + t * (1.781478 + t * (-1.821256 + t * 1.330274)))); };

/** One square grid of how many faults are near each square, as the server's `fault_density` tiles have. */
export function densityTiles(w) {
  const cell = 200, near = cell * 1.5, squares = new Map();
  for (const f of w.faults.filter((x) => ['reported', 'assigned', 'in_progress', 'remediated'].includes(x.status))) {
    const [lon, lat] = f.point.coordinates, x = (lon * mLon(47.606)) / cell, y = (lat * M_LAT) / cell;
    for (let c = Math.floor(x) - 2; c <= Math.floor(x) + 2; c++) for (let r = Math.floor(y) - 2; r <= Math.floor(y) + 2; r++) {
      const far = Math.hypot(c + 0.5 - x, r + 0.5 - y) * cell, was = squares.get(`${c},${r}`) ?? { c, r, n: 0, density: 0 };
      if (far < near) squares.set(`${c},${r}`, { ...was, n: was.n + 1, density: was.density + ((1 - (far / near) ** 2) ** 2 * 3e6) / (Math.PI * near * near) });
    }
  }
  const at = (c, r) => [(c * cell) / mLon(47.606), (r * cell) / M_LAT];
  return [...squares.values()].map(({ c, r, n, density }) => ({ type: 'Feature', properties: { n, density: Math.round(density * 1000) / 1000 }, geometry: { type: 'Polygon', coordinates: [[at(c, r), at(c + 1, r), at(c + 1, r + 1), at(c, r + 1), at(c, r)]] } }));
}

export function analysis({ w, find, counts, Problem }) {
  const r = rng(29), kinds = w.hazards.map((h) => h[0]), old = w.storms.find((s) => s.name === 'Dec-04 Squall') ?? w.storms[1];
  const near = ([lon, lat], spread) => [lon + ((r() + r() - 1) * spread) / mLon(lat), lat + ((r() + r() - 1) * spread) / M_LAT];
  // A month of ordinary days, one squall, and two corners of the network that keep failing.
  w.past = [...Array(150).keys()].map((i) => {
    const squall = i < 48, spot = [[-122.3412, 47.6041], [-122.3548, 47.6139], [-122.3400, 47.6090]][i % 5 < 3 ? 0 : i % 5 === 3 ? 1 : 2], start = Date.parse(old.started_at);
    return { hazard_type: kinds[Math.floor(r() * r() * kinds.length)], severity: ['info', 'low', 'low', 'medium', 'medium', 'medium', 'high', 'high', 'critical'][Math.floor(r() * 9)], status: 'verified', storm_event_id: squall ? old.id : null,
      created_at: w.iso(squall ? start + r() * 12 * 3_600_000 : w.now - (1 + r() * 28.5) * DAY), point: { type: 'Point', coordinates: near(spot, i % 5 === 4 ? 2600 : 520) } };
  });
  const pick = (q) => {
    const storm = q.get('storm') && find(w.storms, q.get('storm'), 'storm').id, hazard = q.get('hazard'), given = q.get('from') || q.get('to'), days = given || storm ? null : 30;
    const from = q.get('from') ? Date.parse(q.get('from')) : days ? Date.now() - days * DAY : null, to = q.get('to') ? Date.parse(q.get('to')) : null;
    const faults = [...w.past, ...w.faults].filter((f) => !['cancelled', 'duplicate'].includes(f.status) && (!storm || f.storm_event_id === storm) && (!hazard || f.hazard_type === hazard)).map((f) => ({ ...f, t: Date.parse(f.created_at) })).filter((f) => (from === null || f.t >= from) && (to === null || f.t < to));
    return { faults, from, to, filters: { from: q.get('from'), to: q.get('to'), days, storm: storm || null, hazard } };
  };
  const grid = (q, cell, ring) => {
    const { faults, filters } = pick(q), base = { type: 'FeatureCollection', crs: faults.length ? 'EPSG:32610' : null, cell_m: cell, faults: faults.length, cells: 0, data_version: pad(w.faults.length + w.past.length, 8), filters };
    if (!faults.length) return { base, faults, cols: 0, rows: 0 };
    const lat0 = 47.606, at = faults.map((f) => [f.point.coordinates[0] * mLon(lat0), f.point.coordinates[1] * M_LAT]), x0 = Math.floor(Math.min(...at.map((p) => p[0])) / cell) - ring, y0 = Math.floor(Math.min(...at.map((p) => p[1])) / cell) - ring;
    const cols = Math.floor(Math.max(...at.map((p) => p[0])) / cell) + ring - x0 + 1, rows = Math.floor(Math.max(...at.map((p) => p[1])) / cell) + ring - y0 + 1;
    if (cols * rows > (w.mostCells ?? 20_000)) throw new Problem(422, 'too_many_cells', `${cols * rows} cells; at most 20000`);
    const corner = (c, y) => [(c + x0) * cell / mLon(lat0), (y + y0) * cell / M_LAT];
    const feature = (col, row, properties) => ({ type: 'Feature', geometry: { type: 'Polygon', coordinates: [[corner(col, row), corner(col + 1, row), corner(col + 1, row + 1), corner(col, row + 1), corner(col, row)]] }, properties: { col, row, ...properties } });
    return { base: { ...base, cells: cols * rows }, faults, cols, rows, feature, at: at.map(([x, y]) => [x / cell - x0, y / cell - y0]) };
  };
  const round = (n, d = 3) => Math.round(n * 10 ** d) / 10 ** d;

  const line = (code, quantity, reports, unquantified = 0) => { const m = w.materials.find((x) => x.code === code); return { code, name: m?.name ?? null, unit: m?.unit ?? null, quantity, reports, unquantified }; };
  const inside = ([x, y], ring) => ring.reduce((odd, [x1, y1], i) => { const [x2, y2] = ring[(i + 1) % ring.length]; return (y1 > y) !== (y2 > y) && x < ((x2 - x1) * (y - y1)) / (y2 - y1) + x1 ? !odd : odd; }, false);
  const routes = {
    'GET /storm-events/{storm_id}/materials': ({ p }) => {
      const s = find(w.storms, p.storm_id, 'storm'), none = { storm_event_id: s.id, exercise: s.exercise, reports: 0, reports_with_materials: 0, totals: [], by_circuit: [], by_zone: [] };
      if (s.id !== w.storm) return none;
      return { ...none, reports: 31, reports_with_materials: 9, totals: [line('WIRE-40', 640, 4), line('INS-15', 11, 5, 2), line('POLE-45', 3, 3), line('XFMR-50', 1, 1), line('sleeve', 0, 1, 1)],
        by_circuit: [{ circuit: 'CKT-14A', materials: [line('WIRE-40', 420, 3), line('INS-15', 8, 3, 1), line('XFMR-50', 1, 1)] }, { circuit: 'CKT-07B', materials: [line('WIRE-40', 220, 1), line('POLE-45', 3, 3)] }, { circuit: null, materials: [line('INS-15', 3, 2, 1), line('sleeve', 0, 1, 1)] }],
        by_zone: [{ zone_id: w.zones[0].id, zone_name: w.zones[0].name, materials: [line('WIRE-40', 420, 3), line('INS-15', 9, 4, 1)] }, { zone_id: null, zone_name: null, materials: [line('WIRE-40', 220, 1), line('INS-15', 2, 1, 1), line('POLE-45', 3, 3), line('XFMR-50', 1, 1), line('sleeve', 0, 1, 1)] }] };
    },
    'GET /crew-alerts/credits': ({ q }) => {
      const list = w.alerts.filter((a) => !q.get('storm_event_id') || a.storm_event_id === q.get('storm_event_id')), n = (k, id) => list.filter((a) => a[k] === id).length;
      return { credits: [...new Set(list.flatMap((a) => [a.created_by, a.cleared_by]).filter(Boolean))].map((user_id) => ({ user_id, reported: n('created_by', user_id), cleared: n('cleared_by', user_id), me: user_id === w.me })).sort((a, b) => b.cleared - a.cleared || b.reported - a.reported) };
    },
    'POST /fault-summaries/area': ({ body }) => {
      const s = body.storm_event_id ?? null, list = w.faults.filter((f) => f.status !== 'duplicate' && (!s || f.storm_event_id === s) && inside(f.point.coordinates, body.area.coordinates[0])).sort((a, b) => b.created_at.localeCompare(a.created_at)), limit = body.limit ?? 200;
      return { storm_event_id: s, exercise: s ? false : null, from: body.from ?? null, to: body.to ?? null, ...counts(list), faults: list.slice(0, limit).map((f) => ({ id: f.id, status: f.status, severity: f.severity, hazard_type: f.hazard_type, created_at: f.created_at, lon: f.point.coordinates[0], lat: f.point.coordinates[1] })), truncated: list.length > limit };
    },
    'GET /assets/{asset_id}/faults': ({ p }) => {
      const below = (id) => TILES.assets.filter((a) => a.properties.parent_id === id).map((a) => a.properties.id), kids = below(p.asset_id);
      return { faults: w.faults.filter((f) => ['reported', 'assigned', 'in_progress', 'remediated'].includes(f.status) && f.asset_id && (f.asset_id === p.asset_id || kids.includes(f.asset_id))).map((f) => ({ id: f.id, hazard_type: f.hazard_type, severity: f.severity, status: f.status, asset_id: f.asset_id, depth: f.asset_id === p.asset_id ? 0 : 1 })).sort((a, b) => a.depth - b.depth) };
    },
    'GET /analysis/hotspots': ({ q }) => {
      const g = grid(q, Number(q.get('cell_m') ?? 500), 1), n = g.cols * g.rows, counts = new Map(), key = (c, y) => c * 100_000 + y, features = [];
      for (const [x, y] of g.at ?? []) { const k = key(Math.floor(x), Math.floor(y)); counts.set(k, (counts.get(k) ?? 0) + 1); }
      const mean = g.faults.length / n, sd = Math.sqrt([...counts.values()].reduce((s, v) => s + v * v, 0) / n - mean * mean);
      for (let c = 0; c < g.cols; c++) for (let y = 0; y < g.rows; y++) {
        let sum = 0, W = 0;
        for (let i = -1; i < 2; i++) for (let j = -1; j < 2; j++) if (c + i >= 0 && c + i < g.cols && y + j >= 0 && y + j < g.rows) { W += 1; sum += counts.get(key(c + i, y + j)) ?? 0; }
        const z = sd ? (sum - mean * W) / (sd * Math.sqrt((n * W - W * W) / (n - 1))) : 0, p = Math.max(0.001, tail(z)), count = counts.get(key(c, y)) ?? 0, cls = p <= 0.05 ? (z > 0 ? 'hot' : 'cold') : 'ns';
        if (count || cls !== 'ns') features.push(g.feature(c, y, { count, z: round(z), p: round(p), class: cls }));
      }
      return { ...g.base, permutations: 999, alpha: 0.05, hot: features.filter((f) => f.properties.class === 'hot').length, cold: features.filter((f) => f.properties.class === 'cold').length, features };
    },
    'GET /analysis/density': ({ q }) => {
      const cell = Number(q.get('cell_m') ?? 250), bandwidth_m = Number(q.get('bandwidth_m') ?? cell * 3), h = bandwidth_m / cell, g = grid(q, cell, Math.ceil(h)), features = [];
      for (let c = 0; c < g.cols; c++) for (let y = 0; y < g.rows; y++) {
        const sum = g.at.reduce((s, [a, b]) => { const u = ((a - c - 0.5) ** 2 + (b - y - 0.5) ** 2) / (h * h); return u < 1 ? s + (1 - u) ** 2 : s; }, 0), density = round((sum * 3e6) / (Math.PI * bandwidth_m ** 2));
        if (density > 0) features.push(g.feature(c, y, { density }));
      }
      return { ...g.base, bandwidth_m, unit: 'faults/km2', max: features.reduce((m, f) => Math.max(m, f.properties.density), 0), features };
    },
    'GET /analysis/timeline': ({ q }) => {
      const bucket = q.get('bucket') ?? '1h', step = BUCKET[bucket] * 1000, { faults, from, to, filters } = pick(q), first = from ?? Math.min(...faults.map((f) => f.t)), buckets = [];
      if (Number.isFinite(first)) {
        const end = to ?? Date.now(), start = Math.floor(first / step) * step;
        if ((end - start) / step > 2000) throw new Problem(422, 'too_many_buckets', 'more than 2000 buckets');
        for (let t = start; t < end; t += step) buckets.push({ from: w.iso(t), to: w.iso(t + step), total: 0, by_type: {}, by_severity: {} });
        for (const f of faults) { const b = buckets[Math.floor((f.t - start) / step)]; if (!b) continue; b.total += 1; b.by_type[f.hazard_type] = (b.by_type[f.hazard_type] ?? 0) + 1; b.by_severity[f.severity] = (b.by_severity[f.severity] ?? 0) + 1; }
      }
      return { bucket, bucket_s: BUCKET[bucket], filters, total: faults.length, types: [...new Set(faults.map((f) => f.hazard_type))].sort(), buckets };
    },
  };
  return { routes };
}

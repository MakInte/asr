// Demo answers for report analysis: hot spots, density and faults over time, worked out from the made-up faults and a made-up month before them.
import { M_LAT, mLon } from './world.mjs';

const pad = (n, w = 32) => String(n).padStart(w, '0'), BUCKET = { '15m': 900, '1h': 3600, '1d': 86_400 }, DAY = 86_400_000;
function rng(seed) { return () => { seed = (seed * 1_103_515_245 + 12_345) % 2_147_483_648; return seed / 2_147_483_648; }; }
/** Upper tail of the normal curve, standing in for the server's permutations. */
const tail = (z) => { const t = 1 / (1 + 0.2316419 * Math.abs(z)); return 0.3989423 * Math.exp((-z * z) / 2) * t * (0.3193815 + t * (-0.3565638 + t * (1.781478 + t * (-1.821256 + t * 1.330274)))); };

export function analysis({ w, find, Problem }) {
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

  const routes = {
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

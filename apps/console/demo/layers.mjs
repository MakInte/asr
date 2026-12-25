// Demo map layers beyond the network: two aerial pictures of the harbor (before and after a washout) and made-up public figures.
import { zxyToTileId } from 'pmtiles';
import { M_LAT, mLon } from './world.mjs';

const BOX = [-122.375, 47.592, -122.305, 47.622], ZOOMS = [11, 15];
export const IMAGERY = [
  { id: 'img-20261220T180000Z', title: 'After the gale', method: 'import', captured: '2026-12-20', captured_from: '2026-12-20', attribution: 'HarborGrid survey flight (demo)' },
  { id: 'img-20250612T170000Z', title: 'Summer 2025', method: 'fetch', captured: '2025-06-12', captured_from: '2025-06-10', attribution: 'USGS The National Map (demo)' },
];

const col = (lon, z) => ((lon + 180) / 360) * 2 ** z, row = (lat, z) => { const s = Math.sin((lat * Math.PI) / 180); return (0.5 - Math.log((1 + s) / (1 - s)) / (4 * Math.PI)) * 2 ** z; };
const varint = (n) => { const out = []; while (n > 127) { out.push((n % 128) | 128); n = Math.floor(n / 128); } return [...out, n]; };
/** Fields, streets, roofs and a shoreline, from the place alone, so neighboring tiles meet. */
function ground(u, v, after) {
  const x = u * 40_000, y = v * 40_000, noise = ((Math.sin(Math.floor(x * 7) * 12.9 + Math.floor(y * 7) * 78.2) * 43_758.5) % 1) * 9;
  const shore = 0.72 + 0.05 * Math.sin(u * 9) + (after ? 0.07 * Math.exp(-(((u - 0.42) * 9) ** 2)) * -1 : 0);
  if (v > shore + 0.012) return after ? [78 + noise, 88 + noise, 84 + noise] : [44 + noise, 78 + noise, 98 + noise];
  if (v > shore) return [178 + noise, 166 + noise, 138 + noise];
  const a = (u * 34) % 1, b = (v * 26) % 1;
  if (a < 0.07 || b < 0.07) return [142 + noise, 140 + noise, 136 + noise];
  const lot = Math.floor(u * 34) * 31 + Math.floor(v * 26) * 17;
  if (lot % 3 && a > 0.25 && a < 0.7 && b > 0.25 && b < 0.68) return lot % 2 ? [170 + noise, 158 + noise, 150 + noise] : [122 + noise, 104 + noise, 98 + noise];
  return after ? [128 + noise, 116 + noise, 82 + noise] : [84 + noise, 122 + noise, 70 + noise];
}

/** A real PMTiles v3 file, so the console reads it exactly as it reads the server's. */
function archive(png, after) {
  const tiles = [];
  for (let z = ZOOMS[0]; z <= ZOOMS[1]; z++) for (let x = Math.floor(col(BOX[0], z)); x <= Math.floor(col(BOX[2], z)); x++) for (let y = Math.floor(row(BOX[3], z)); y <= Math.floor(row(BOX[1], z)); y++) {
    const [x0, x1, y0, y1] = [col(BOX[0], z), col(BOX[2], z), row(BOX[3], z), row(BOX[1], z)];
    tiles.push({ id: zxyToTileId(z, x, y), data: png(256, 256, (px, py) => ground((x + px - x0) / (x1 - x0), (y + py - y0) / (y1 - y0), after)) });
  }
  tiles.sort((a, b) => a.id - b.id);
  const directory = Buffer.from([...varint(tiles.length), ...tiles.flatMap((t, i) => varint(t.id - (tiles[i - 1]?.id ?? 0))), ...tiles.flatMap(() => [1]), ...tiles.flatMap((t) => varint(t.data.length)), ...tiles.flatMap((_, i) => [i ? 0 : 1])]);
  const meta = Buffer.from('{}'), data = Buffer.concat(tiles.map((t) => t.data)), h = Buffer.alloc(127);
  h.write('PMTiles'); h[7] = 3;
  [127, directory.length, 127 + directory.length, meta.length, 0, 0, 127 + directory.length + meta.length, data.length, tiles.length, tiles.length, tiles.length].forEach((n, i) => h.writeBigUInt64LE(BigInt(n), 8 + i * 8));
  h.set([1, 1, 1, 2, ...ZOOMS], 96);
  BOX.forEach((d, i) => h.writeInt32LE(Math.round(d * 1e7), 102 + i * 4));
  h[118] = 13; h.writeInt32LE(Math.round(((BOX[0] + BOX[2]) / 2) * 1e7), 119); h.writeInt32LE(Math.round(((BOX[1] + BOX[3]) / 2) * 1e7), 123);
  return { bytes: Buffer.concat([h, directory, meta, data]), tiles: tiles.length };
}
const files = new Map();
export const imageryFile = (id, png) => { const i = IMAGERY.findIndex((l) => l.id === id); if (i < 0) return null; if (!files.has(id)) files.set(id, archive(png, i === 0)); return files.get(id).bytes; };
export const imageryList = (png) => IMAGERY.map((l) => { const bytes = imageryFile(l.id, png).length; return { ...l, tile_type: 'png', minzoom: ZOOMS[0], maxzoom: ZOOMS[1], bounds: BOX, tiles: files.get(l.id).tiles, bytes, href: `/api/v1/imagery/${l.id}.pmtiles` }; });

const box = ([w, s, e, n], properties) => ({ type: 'Feature', properties, geometry: { type: 'Polygon', coordinates: [[[w, s], [e, s], [e, n], [w, n], [w, s]]] } });
const COUNTIES = [
  ['53033', 'King', [-122.54, 47.08, -121.07, 47.78], 1_050_000, 2_340_000, 1_081_200, 3_892_000, 214_000, 1.9], ['53061', 'Snohomish', [-122.46, 47.78, -120.91, 48.3], 330_000, 860_000, 358_400, 4_516_000, 121_000, 12.6],
  ['53053', 'Pierce', [-122.85, 46.73, -121.45, 47.08], 390_000, 940_000, 402_100, 2_331_000, 64_000, 5.8], ['53035', 'Kitsap', [-123.04, 47.4, -122.54, 47.94], 118_000, 279_000, null, 690_000, 38_000, null],
];
/** What each public layer holds at a zoom: counties far out, census blocks close in. */
export function publicFeatures(id, near) {
  if (id === 'outage_history') return COUNTIES.map(([geoid, name, at, , , , customer_hours, peak_out, hours]) => box(at, { geoid, name, customer_hours, peak_out, peak_at: '2026-11-20T04:15:00Z', outage_hours: 402.5, months: 12, from_month: '2025-12', to_month: '2026-11', ...(hours === null ? {} : { hours_per_customer: hours }) }));
  if (!near) return COUNTIES.map(([geoid, name, at, housing_units, population, modeled]) => box(at, { level: 'county', geoid, name, housing_units, population, ...(modeled ? { customers_modeled: modeled } : {}), estimate: modeled ?? housing_units, basis: modeled ? 'eaglei_modeled' : 'housing_units', public_estimate: true }));
  return [...Array(60).keys()].map((i) => { const homes = 12 + (i * 37) % 190, [x, y] = [((i % 10) - 4.5) * 420 + (i % 3) * 90, (Math.floor(i / 10) - 2) * 380 + (i % 4) * 70];
    return { type: 'Feature', properties: { level: 'block', geoid: `5303300${String(i).padStart(8, '0')}`, housing_units: homes, population: homes * 2, estimate: Math.round(homes * 1.03), basis: 'housing_scaled_to_modeled', public_estimate: true }, geometry: { type: 'Point', coordinates: [-122.338 + x / mLon(47.6075), 47.6075 + y / M_LAT] } }; });
}
export const PUBLIC_LAYERS = [
  { id: 'public_customer_estimate', title: 'Customers, public estimate', group: 'public', kind: 'estimate', href: '/api/v1/tiles/public_customer_estimate/{z}/{x}/{y}.mvt', count: 64, sources: [{ source: 'census_counties', as_of: '2025-01-01', count: 4 }, { source: 'census_blocks', as_of: '2020-04-01', count: 60 }], attribution: 'U.S. Census Bureau; EAGLE-I, Oak Ridge National Laboratory' },
  { id: 'outage_history', title: 'Outage history (EAGLE-I)', group: 'public', kind: 'history', href: '/api/v1/tiles/outage_history/{z}/{x}/{y}.mvt', count: 4, sources: [{ source: 'eaglei_outages', as_of: '2026-11-01', count: 4 }], attribution: 'EAGLE-I, Oak Ridge National Laboratory' },
];
export const PUBLIC_DATA = {
  public_estimate: true, counties: { count: 4, vintage: 2025, states: ['WA'], housing_units: 1_888_000, population: 4_419_000, customers_modeled: 1_841_700, modeled_counties: 3 }, blocks: { count: 60, vintage: 2020 },
  eia: { year: 2024, utilities: [{ utility_number: 99001, name: 'HarborGrid (demo)', state: 'WA', ownership: 'Municipal', customers: 41_200, parts: {}, counties: ['53033'] }] },
  outage_history: { counties: 4, from_month: '2025-12-01', to_month: '2026-11-01', customer_hours: 11_429_000 }, attribution: { census: 'U.S. Census Bureau', eaglei: 'EAGLE-I, Oak Ridge National Laboratory' },
};

// The map's look, in the design system's colors: background, own basemap, reference layers, uncertainty shapes.
// Labels are drawn from the console's bundled fonts, so the style names no glyph server.
import type { ExpressionSpecification, FilterSpecification, LayerSpecification, StyleSpecification } from 'maplibre-gl';

const C = {
  bg: '#F8F9FF', water: '#E6EEFF', shore: '#CCDBF3', land: '#EFF4FF', road: '#DCE9FF', grid: '#E6EEFF', gridMajor: '#CCDBF3', ink: '#0D1C2E', soft: '#59413E',
  red: '#760009', teal: '#006A63', blue: '#003A5C', amber: '#B45309', white: '#FFFFFF',
};
export const FONT = ['Source Code Pro'];

/** What the layer switches turn on and off. */
export type Group = 'feeders' | 'clouds' | 'critical' | 'prisons' | 'customers' | 'weather' | 'zones' | 'density' | 'estimate' | 'history';
export const GEOJSON = ['grid', 'cells', 'regions', 'traces', 'zones', 'trail', 'draw'] as const;
export type DataName = Exclude<(typeof GEOJSON)[number], 'grid'>;

const byTone = (e: Record<string, string>, rest: string): ExpressionSpecification =>
  ['match', ['get', 'tone'], ...Object.entries(e).flat(), rest] as unknown as ExpressionSpecification;
const TONE = byTone({ red: C.red, amber: C.amber, teal: C.teal }, C.blue);
const label = (field: ExpressionSpecification, extra: Record<string, unknown> = {}) => ({ 'text-field': field, 'text-font': FONT, 'text-size': 12, ...extra });
const halo = (color: string | ExpressionSpecification) => ({ 'text-color': color, 'text-halo-color': C.white, 'text-halo-width': 2 });
const type = (g: string): ExpressionSpecification => ['==', ['geometry-type'], g];

type L = LayerSpecification & { metadata?: { group?: Group } };

/** The Protomaps basemap's layers, light. The phone's offline map reads the same file. */
const BASEMAP: L[] = [
  { id: 'b-landuse', type: 'fill', source: 'basemap', 'source-layer': 'landuse', filter: ['in', ['get', 'kind'], ['literal', ['park', 'forest', 'wood', 'nature_reserve', 'cemetery', 'golf_course']]], paint: { 'fill-color': C.land } },
  { id: 'b-water', type: 'fill', source: 'basemap', 'source-layer': 'water', filter: type('Polygon'), paint: { 'fill-color': C.water, 'fill-outline-color': C.shore } },
  { id: 'b-river', type: 'line', source: 'basemap', 'source-layer': 'water', filter: type('LineString'), paint: { 'line-color': C.shore, 'line-width': 1 } },
  { id: 'b-buildings', type: 'fill', source: 'basemap', 'source-layer': 'buildings', minzoom: 14, paint: { 'fill-color': C.land, 'fill-outline-color': C.road } },
  { id: 'b-roads', type: 'line', source: 'basemap', 'source-layer': 'roads', paint: { 'line-color': ['match', ['get', 'kind'], ['highway', 'major_road'], C.shore, C.road], 'line-width': ['interpolate', ['linear'], ['zoom'], 6, 0.4, 12, ['match', ['get', 'kind'], ['highway', 'major_road'], 2, 0.8], 16, ['match', ['get', 'kind'], ['highway', 'major_road'], 6, 3]] } },
  { id: 'b-bounds', type: 'line', source: 'basemap', 'source-layer': 'boundaries', paint: { 'line-color': C.shore, 'line-dasharray': [3, 2] } },
  { id: 'b-road-names', type: 'symbol', source: 'basemap', 'source-layer': 'roads', minzoom: 13, filter: ['has', 'name'], layout: label(['get', 'name'], { 'symbol-placement': 'line', 'text-size': 11 }), paint: { 'text-color': '#5B6B80', 'text-halo-color': C.bg, 'text-halo-width': 1.5 } },
  { id: 'b-places', type: 'symbol', source: 'basemap', 'source-layer': 'places', layout: label(['get', 'name'], { 'text-size': 13 }), paint: { 'text-color': '#45556B', 'text-halo-color': C.bg, 'text-halo-width': 1.5 } },
];

const customers: ExpressionSpecification = ['concat', ['to-string', ['get', 'customers']], ' cust'];
/** How many faults are near a square: a count reads the same at every zoom, where faults per square mile would not. */
export const NEAR: readonly (readonly [number, string])[] = [[1, '#7fb8f4'], [2, '#4a9aef'], [4, '#2370cd'], [8, '#164f9c'], [16, '#0b2f5e']];
/** Hours without power for each customer in a year, from the public outage history. */
export const HOURS: readonly (readonly [number, string])[] = [[0, '#f0a26a'], [2, '#e07a33'], [5, '#b9560f'], [10, '#8a3d08'], [24, '#582503']];
const steps = (field: string, s: readonly (readonly [number, string])[]) => ['step', ['get', field], s[0]![1], ...s.slice(1).flat()] as unknown as ExpressionSpecification;
/** Marked as an estimate on the map itself, so no one takes it for the utility's own count. */
const homes = (more: string): ExpressionSpecification => ['concat', more ? ['concat', ['get', 'name'], ' '] : '', ['number-format', ['get', 'estimate'], { locale: 'en-US' }], ' est.'];
const TILES: Record<string, L[]> = {
  outage_history: [
    { id: 'history-fill', type: 'fill', source: 'outage_history', 'source-layer': 'outage_history', metadata: { group: 'history' }, paint: { 'fill-color': ['case', ['has', 'hours_per_customer'], steps('hours_per_customer', HOURS), '#7c8794'], 'fill-opacity': ['case', ['has', 'hours_per_customer'], 0.4, 0.15] } },
    { id: 'history-line', type: 'line', source: 'outage_history', 'source-layer': 'outage_history', metadata: { group: 'history' }, paint: { 'line-color': C.white, 'line-width': 1.5 } },
    { id: 'history-name', type: 'symbol', source: 'outage_history', 'source-layer': 'outage_history', maxzoom: 11, metadata: { group: 'history' }, layout: label(['case', ['has', 'hours_per_customer'], ['concat', ['get', 'name'], ' ', ['to-string', ['get', 'hours_per_customer']], ' h'], ['concat', ['get', 'name'], ' no rate']]), paint: halo(C.soft) },
  ],
  public_customer_estimate: [
    { id: 'estimate-area', type: 'line', source: 'public_customer_estimate', 'source-layer': 'public_customer_estimate', filter: type('Polygon'), metadata: { group: 'estimate' }, paint: { 'line-color': C.blue, 'line-width': 1.25, 'line-dasharray': [2, 2] } },
    { id: 'estimate-block', type: 'circle', source: 'public_customer_estimate', 'source-layer': 'public_customer_estimate', filter: type('Point'), metadata: { group: 'estimate' }, paint: { 'circle-radius': ['interpolate', ['linear'], ['sqrt', ['get', 'estimate']], 0, 2, 15, 10, 40, 20], 'circle-color': C.blue, 'circle-opacity': 0.12, 'circle-stroke-color': C.blue, 'circle-stroke-width': 1 } },
    { id: 'estimate-area-name', type: 'symbol', source: 'public_customer_estimate', 'source-layer': 'public_customer_estimate', filter: type('Polygon'), metadata: { group: 'estimate' }, layout: label(homes('name'), { 'text-offset': [0, 1.2] }), paint: halo(C.blue) },
    { id: 'estimate-block-name', type: 'symbol', source: 'public_customer_estimate', 'source-layer': 'public_customer_estimate', filter: type('Point'), minzoom: 14, metadata: { group: 'estimate' }, layout: label(homes(''), { 'text-size': 11 }), paint: halo(C.blue) },
  ],
  fault_density: [
    { id: 'density-fill', type: 'fill', source: 'fault_density', 'source-layer': 'fault_density', metadata: { group: 'density' }, paint: { 'fill-color': steps('n', NEAR), 'fill-opacity': 0.55, 'fill-antialias': false } },
  ],
  weather: [
    { id: 'weather-fill', type: 'fill', source: 'weather', 'source-layer': 'weather', filter: type('Polygon'), metadata: { group: 'weather' }, paint: { 'fill-color': C.blue, 'fill-opacity': 0.08 } },
    { id: 'weather-line', type: 'line', source: 'weather', 'source-layer': 'weather', filter: ['!=', ['geometry-type'], 'Point'], metadata: { group: 'weather' }, paint: { 'line-color': C.blue, 'line-width': 1.75, 'line-dasharray': [4, 3] } },
    { id: 'weather-point', type: 'circle', source: 'weather', 'source-layer': 'weather', filter: type('Point'), metadata: { group: 'weather' }, paint: { 'circle-radius': 4, 'circle-color': C.blue, 'circle-stroke-color': C.white, 'circle-stroke-width': 1 } },
    { id: 'weather-name', type: 'symbol', source: 'weather', 'source-layer': 'weather', metadata: { group: 'weather' }, layout: label(['upcase', ['coalesce', ['get', 'event'], ['get', 'name'], ['get', 'layer_name'], ['get', 'kind']]]), paint: halo(C.blue) },
  ],
  assets: [
    { id: 'assets-line', type: 'line', source: 'assets', 'source-layer': 'assets', filter: type('LineString'), metadata: { group: 'feeders' }, paint: { 'line-color': C.teal, 'line-width': 3 } },
    { id: 'assets-point', type: 'circle', source: 'assets', 'source-layer': 'assets', filter: ['all', type('Point'), ['!=', ['get', 'asset_type'], 'substation']], metadata: { group: 'feeders' }, paint: { 'circle-radius': 4, 'circle-color': C.ink, 'circle-stroke-width': 1, 'circle-stroke-color': C.white } },
    { id: 'assets-sub', type: 'symbol', source: 'assets', 'source-layer': 'assets', filter: ['==', ['get', 'asset_type'], 'substation'], metadata: { group: 'feeders' }, layout: label(['literal', '■'] as unknown as ExpressionSpecification, { 'text-size': 26, 'text-allow-overlap': true }), paint: { 'text-color': C.teal } },
    { id: 'assets-line-name', type: 'symbol', source: 'assets', 'source-layer': 'assets', filter: ['all', type('LineString'), ['has', 'name']], metadata: { group: 'feeders' }, layout: label(['get', 'name'], { 'symbol-placement': 'line-center', 'text-offset': [0, 1], 'text-rotation-alignment': 'viewport' }), paint: halo(C.ink) },
    { id: 'assets-point-name', type: 'symbol', source: 'assets', 'source-layer': 'assets', minzoom: 13, filter: ['all', type('Point'), ['has', 'name']], metadata: { group: 'feeders' }, layout: label(['get', 'name'], { 'text-anchor': 'left', 'text-offset': [0.9, 0] }), paint: halo(C.soft) },
  ],
  customer_counts: [
    { id: 'customers', type: 'symbol', source: 'customer_counts', 'source-layer': 'customer_counts', metadata: { group: 'customers' }, layout: label(customers, { 'text-offset': [0, 2.2] }), paint: halo(C.blue) },
  ],
  critical_loads: (['critical', 'prisons'] as const).flatMap((group): L[] => {
    const f: FilterSpecification = [group === 'prisons' ? '==' : '!=', ['get', 'category'], 'prison'];
    return [
      { id: `${group}-dot`, type: 'circle', source: 'critical_loads', 'source-layer': 'critical_loads', filter: f, metadata: { group }, paint: { 'circle-radius': 6, 'circle-color': group === 'prisons' ? C.blue : '#991B1B', 'circle-stroke-color': C.white, 'circle-stroke-width': 1.5 } },
      { id: `${group}-name`, type: 'symbol', source: 'critical_loads', 'source-layer': 'critical_loads', filter: f, minzoom: 11, metadata: { group }, layout: label(['concat', group === 'prisons' ? 'PRISON: ' : 'CRIT: ', ['upcase', ['get', 'name']]], { 'text-anchor': 'left', 'text-offset': [0.9, 0] }), paint: halo(group === 'prisons' ? C.blue : C.red) },
    ];
  }),
};

const DATA_LAYERS: L[] = [
  { id: 'zones-fill', type: 'fill', source: 'zones', metadata: { group: 'zones' }, paint: { 'fill-color': TONE, 'fill-opacity': 0.08 } },
  { id: 'zones-line', type: 'line', source: 'zones', metadata: { group: 'zones' }, paint: { 'line-color': TONE, 'line-width': 2, 'line-dasharray': [4, 2] } },
  { id: 'regions-fill', type: 'fill', source: 'regions', metadata: { group: 'clouds' }, paint: { 'fill-color': TONE, 'fill-opacity': ['match', ['get', 'level'], 68, 0.1, 0.03] } },
  { id: 'regions-hatch', type: 'fill', source: 'regions', filter: ['==', ['get', 'level'], 95], metadata: { group: 'clouds' }, paint: { 'fill-pattern': ['match', ['get', 'tone'], 'red', 'hatch-red', 'hatch-blue'] } },
  { id: 'regions-outer', type: 'line', source: 'regions', filter: ['==', ['get', 'level'], 95], metadata: { group: 'clouds' }, paint: { 'line-color': TONE, 'line-width': 1.75, 'line-dasharray': [4, 3] } },
  { id: 'regions-inner', type: 'line', source: 'regions', filter: ['==', ['get', 'level'], 68], metadata: { group: 'clouds' }, paint: { 'line-color': TONE, 'line-width': 1.25 } },
  { id: 'traces-glow', type: 'line', source: 'traces', filter: ['==', ['get', 'kind'], 'corridor'], metadata: { group: 'clouds' }, layout: { 'line-cap': 'round' }, paint: { 'line-color': C.amber, 'line-opacity': 0.18, 'line-width': 14 } },
  { id: 'traces-line', type: 'line', source: 'traces', filter: type('LineString'), metadata: { group: 'clouds' }, paint: { 'line-color': TONE, 'line-width': 2, 'line-dasharray': [3, 2] } },
  { id: 'traces-point', type: 'circle', source: 'traces', filter: type('Point'), metadata: { group: 'clouds' }, paint: { 'circle-radius': 7, 'circle-color': '#B9CDDD', 'circle-stroke-color': C.blue, 'circle-stroke-width': 1.75 } },
  { id: 'trail-line', type: 'line', source: 'trail', paint: { 'line-color': C.teal, 'line-width': 2, 'line-dasharray': [3, 2] } },
  { id: 'draw-fill', type: 'fill', source: 'draw', filter: type('Polygon'), paint: { 'fill-color': C.teal, 'fill-opacity': 0.12 } },
  { id: 'draw-line', type: 'line', source: 'draw', filter: ['!=', ['geometry-type'], 'Point'], paint: { 'line-color': C.teal, 'line-width': 2 } },
  { id: 'draw-point', type: 'circle', source: 'draw', filter: type('Point'), paint: { 'circle-radius': 5, 'circle-color': C.white, 'circle-stroke-color': C.teal, 'circle-stroke-width': 2 } },
];

export interface TileInfo { id: string; minzoom: number; maxzoom: number }

export function buildStyle(tiles: TileInfo[], basemap: { attribution: string } | null): StyleSpecification {
  const sources: StyleSpecification['sources'] = {};
  for (const id of GEOJSON) sources[id] = { type: 'geojson', data: { type: 'FeatureCollection', features: [] } };
  const layers: L[] = [
    { id: 'background', type: 'background', paint: { 'background-color': C.bg } },
    { id: 'grid', type: 'line', source: 'grid', paint: { 'line-color': ['case', ['get', 'major'], C.gridMajor, C.grid], 'line-width': 1 } },
  ];
  if (basemap) {
    sources.basemap = { type: 'vector', url: 'pmtiles://basemap', attribution: escapeHtml(basemap.attribution) };
    layers.push(...BASEMAP);
  }
  layers.push(
    { id: 'cells-fill', type: 'fill', source: 'cells', paint: { 'fill-color': ['get', 'color'], 'fill-opacity': ['get', 'opacity'], 'fill-antialias': false } },
    { id: 'cells-over', type: 'line', source: 'cells', filter: ['==', ['get', 'over'], true], paint: { 'line-color': C.ink, 'line-width': 2 } },
  );
  for (const id of Object.keys(TILES)) {
    const t = tiles.find((x) => x.id === id);
    if (!t) continue; // this role isn't given the layer
    sources[id] = { type: 'vector', tiles: [`rscribe://${id}/{z}/{x}/{y}`], minzoom: t.minzoom, maxzoom: t.maxzoom };
    layers.push(...TILES[id]!);
  }
  layers.push(...DATA_LAYERS);
  return { version: 8, sources, layers };
}

const escapeHtml = (s: string) => s.replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' })[c]!);

/** Feeders with an open fault on them are drawn red. */
export const faultedColor = (ids: string[], base: string): ExpressionSpecification =>
  ['case', ['any', ['in', ['get', 'id'], ['literal', ids]], ['in', ['coalesce', ['get', 'parent_id'], ''], ['literal', ids]]], C.red, base];

export function hatch(hex: string): { width: number; height: number; data: Uint8ClampedArray } {
  const n = 12, data = new Uint8ClampedArray(n * n * 4);
  const [r, g, b] = [1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16));
  for (let y = 0; y < n; y++) for (let x = 0; x < n; x++) if ((x + y) % n === 0) data.set([r!, g!, b!, 110], (y * n + x) * 4);
  return { width: n, height: n, data };
}
export const COLORS = C;

/** The tile grid under the map, as on the mockups' paper: a line every ~70 px, a stronger one every eighth. */
export function gridLines(b: { west: number; south: number; east: number; north: number }, zoom: number): GeoJSON.FeatureCollection {
  const n = 2 ** (Math.max(0, Math.round(zoom)) + 3);
  const X = (lon: number) => ((lon + 180) / 360) * n;
  const Y = (lat: number) => { const s = Math.sin((Math.max(-85, Math.min(85, lat)) * Math.PI) / 180); return (0.5 - Math.log((1 + s) / (1 - s)) / (4 * Math.PI)) * n; };
  const lon = (x: number) => (x / n) * 360 - 180;
  const lat = (y: number) => (Math.atan(Math.sinh(Math.PI * (1 - (2 * y) / n))) * 180) / Math.PI;
  const features: GeoJSON.Feature[] = [];
  const line = (i: number, coordinates: number[][]) => features.push({ type: 'Feature', properties: { major: i % 8 === 0 }, geometry: { type: 'LineString', coordinates } });
  for (let x = Math.floor(X(b.west)); x <= Math.ceil(X(b.east)) && features.length < 400; x++) line(x, [[lon(x), b.south], [lon(x), b.north]]);
  for (let y = Math.max(0, Math.floor(Y(b.north))); y <= Math.min(n, Math.ceil(Y(b.south))) && features.length < 800; y++) line(y, [[b.west, lat(y)], [b.east, lat(y)]]);
  return { type: 'FeatureCollection', features };
}

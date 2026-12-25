// Reports as the map draws them: a cloud's two regions, a corridor, candidate places.
import type { Schemas } from '../api/client.ts';
import type { LonLat } from './map-view.tsx';

type Location = Schemas['location'];
export type Placed = { id: string; severity: string; location: unknown; urgent?: boolean };
export const locationOf = (r: { location?: unknown }) => (r.location ?? null) as Location | null;
export const toneOf = (severity: string) => (severity === 'critical' ? 'red' : 'blue');
const feature = (geometry: unknown, properties: GeoJSON.GeoJsonProperties): GeoJSON.Feature => ({ type: 'Feature', geometry: geometry as GeoJSON.Geometry, properties });

export function reportShapes(reports: Placed[]): { regions: GeoJSON.Feature[]; traces: GeoJSON.Feature[] } {
  const regions: GeoJSON.Feature[] = [], traces: GeoJSON.Feature[] = [];
  for (const r of reports) {
    const l = locationOf(r);
    if (!l) continue;
    const tone = toneOf(r.severity);
    if (l.verdict === 'cloud') {
      if (l.region95) regions.push(feature(l.region95, { id: r.id, level: 95, tone }));
      if (l.region68) regions.push(feature(l.region68, { id: r.id, level: 68, tone }));
    }
    if (l.verdict === 'corridor' && l.corridor) traces.push(feature(l.corridor, { id: r.id, kind: 'corridor', tone: 'amber' }));
    if (l.verdict === 'candidates' && l.candidates?.length) {
      const pts = l.candidates.map((c) => c.coordinates as LonLat);
      if (pts.length > 1) traces.push(feature({ type: 'LineString', coordinates: pts.length > 2 ? [...pts, pts[0]] : pts }, { id: r.id, kind: 'candidates', tone: 'blue' }));
      for (const c of pts) traces.push(feature({ type: 'Point', coordinates: c }, { id: r.id, tone: 'blue' }));
    }
  }
  return { regions, traces };
}

/** Where a report's label goes: its pin, the top of its cloud, or the middle of its corridor or candidates. */
export function anchorOf(l: Location | null): LonLat | null {
  if (!l || l.verdict === 'unresolved') return null;
  const ring = l.verdict === 'cloud' ? (l.region95 ?? l.region68)?.coordinates[0] : null;
  if (ring?.length) return (ring as LonLat[]).reduce((a, b) => (b[1] > a[1] ? b : a));
  if (l.verdict === 'corridor' && l.corridor) { const c = l.corridor.coordinates as LonLat[]; return c[c.length >> 1] ?? null; }
  if (l.verdict === 'candidates' && l.candidates?.length) return (l.candidates.map((c) => c.coordinates as LonLat)).reduce((a, b) => (b[1] > a[1] ? b : a));
  return (l.point?.coordinates as LonLat | undefined) ?? null;
}

/** Centre of a polygon's outer ring, good enough to put a name on. */
export function centerOf(g: { coordinates?: unknown }): LonLat | null {
  let c = g.coordinates as unknown;
  while (Array.isArray(c) && Array.isArray(c[0]) && Array.isArray(c[0][0])) c = c[0];
  const ring = c as LonLat[] | undefined;
  if (!ring?.length) return null;
  const pts = ring.length > 1 ? ring.slice(0, -1) : ring;
  return [pts.reduce((s, q) => s + q[0], 0) / pts.length, pts.reduce((s, q) => s + q[1], 0) / pts.length];
}
export const ringOf = (g: { coordinates?: unknown }): LonLat[] => { let c = g.coordinates as unknown; while (Array.isArray(c) && Array.isArray(c[0]) && Array.isArray(c[0][0])) c = c[0]; return (c as LonLat[]) ?? []; };

/** The map's `draw` shapes for these corners. */
export const outline = (at: readonly LonLat[]): GeoJSON.Feature[] => [
  ...at.map((c) => ({ type: 'Feature' as const, properties: {}, geometry: { type: 'Point' as const, coordinates: c } })),
  ...(at.length > 1 ? [{ type: 'Feature' as const, properties: {}, geometry: at.length > 2 ? { type: 'Polygon' as const, coordinates: [[...at, at[0]!]] } : { type: 'LineString' as const, coordinates: [...at] } }] : []),
];

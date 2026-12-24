// Report analysis (§7.25): how the answers become colored squares and stacked bars.
import type { Schemas } from '../api/client.ts';

export type Timeline = Schemas['FaultTimeline'];
export type Bucket = Timeline['bucket'];
type Cell = Schemas['AnalysisCell'];
type Hotspots = Schemas['Hotspots'];
type Density = Schemas['FaultDensity'];

/** Hot and cold are the two ends of a scale with nothing in its middle, so cells that aren't significant are gray. */
export const HOT = { hot: '#c0322b', cold: '#2370cd', ns: '#7c8794' } as const;
/** One hue, light to dark. */
export const RAMP = ['#7fb8f4', '#4a9aef', '#2370cd', '#164f9c', '#0b2f5e'];
/** Checked with the dataviz palette validator, in this order. */
const HUES = ['#257de0', '#f47230', '#00b894', '#f2a600', '#ee7fac', '#008a17', '#6a4ce2'];
const OTHER = '#7c8794';
export const SEVERITIES = ['info', 'low', 'medium', 'high', 'critical'] as const;

const DAY = 86_400_000;
/** Bars that are neither hair-thin nor a handful, for a window this long. */
export const bucketFor = (ms: number): Bucket => (ms <= 2 * DAY ? '15m' : ms <= 10 * DAY ? '1h' : '1d');
const SECONDS: Record<Bucket, number> = { '15m': 900, '1h': 3600, '1d': 86_400 };
/** A storm's bars suit the storm, but the server counts them to now, 2,000 at most. */
export function bucketForStorm(started: number, ended: number, now: number): Bucket {
  const fits = (b: Bucket) => (now - started) / 1000 / SECONDS[b] < 1900, best = bucketFor(ended - started);
  return (['15m', '1h', '1d'] as const).find((b) => SECONDS[b] >= SECONDS[best] && fits(b)) ?? '1d';
}
/** Without the empty bars after the last fault: a storm's window runs on to now, long after it ended. */
export const trimmed = (b: Timeline['buckets']) => b.slice(0, b.findLastIndex((x) => x.total > 0) + 1);

export function paintHot(h: Hotspots): GeoJSON.Feature[] {
  return h.features.map((f) => paint(f, HOT[f.properties.class ?? 'ns'], f.properties.class === 'ns' ? 0.18 : 0.6));
}
export const step = (value: number, max: number) => (max > 0 ? Math.min(RAMP.length - 1, Math.floor((value / max) * RAMP.length)) : 0);
export function paintDensity(d: Density): GeoJSON.Feature[] {
  return d.features.map((f) => paint(f, RAMP[step(f.properties.density ?? 0, d.max ?? 0)]!, 0.65));
}
const paint = (f: Cell, color: string, opacity: number): GeoJSON.Feature => ({ type: 'Feature', geometry: f.geometry as unknown as GeoJSON.Geometry, properties: { ...f.properties, color, opacity } });

/** Middle of a cell's square. */
export function middle(f: { geometry: unknown }): [number, number] {
  const ring = (f.geometry as { coordinates: [number, number][][] }).coordinates[0]!.slice(0, 4);
  return [ring.reduce((s, p) => s + p[0], 0) / 4, ring.reduce((s, p) => s + p[1], 0) / 4];
}

export interface Series { key: string; color: string; total: number }
/**
 * The bars' parts, bottom first. A hazard type keeps the color it first got while the page is open (`colors` remembers),
 * so changing a filter never repaints the others. Past seven, the rest are one gray part.
 */
export function seriesOf(t: Timeline, by: 'type' | 'severity', colors: Map<string, string>): Series[] {
  const totals = new Map<string, number>();
  for (const b of t.buckets) for (const [k, n] of Object.entries(by === 'type' ? b.by_type : b.by_severity)) totals.set(k, (totals.get(k) ?? 0) + (n ?? 0));
  if (by === 'severity') return SEVERITIES.flatMap((key, i) => (totals.has(key) ? [{ key, color: RAMP[i]!, total: totals.get(key)! }] : []));
  for (const [k] of [...totals].sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]))) if (!colors.has(k) && colors.size < HUES.length) colors.set(k, HUES[colors.size]!);
  const named = [...colors].flatMap(([key, color]) => (totals.has(key) ? [{ key, color, total: totals.get(key)! }] : []));
  const rest = [...totals].filter(([k]) => !colors.has(k)).reduce((s, [, n]) => s + n, 0);
  return rest ? [...named, { key: 'other', color: OTHER, total: rest }] : named;
}
export function valueOf(b: Timeline['buckets'][number], by: 'type' | 'severity', key: string, series: readonly Series[]): number {
  const of = (by === 'type' ? b.by_type : b.by_severity) as Record<string, number>;
  return key === 'other' ? b.total - series.reduce((s, x) => s + (x.key === 'other' ? 0 : of[x.key] ?? 0), 0) : of[key] ?? 0;
}

/** A round number at or above the tallest bar, with one or two steps between it and zero that are whole faults. */
export function axisTop(max: number): number {
  if (max <= 2) return 2;
  const p = 10 ** Math.floor(Math.log10(max));
  return [1, 2, 4, 6, 8, 10].map((m) => m * p).find((v) => v >= max && v % 2 === 0) ?? 10 * p;
}
export function utc(iso: string, bucket: Bucket): string {
  const d = new Date(iso), day = d.toLocaleDateString('en-US', { month: 'short', day: 'numeric', timeZone: 'UTC' });
  return bucket === '1d' ? day : `${day}, ${iso.slice(11, 16)}`;
}

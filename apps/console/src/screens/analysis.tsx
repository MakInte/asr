// Report analysis (§7.25): where faults cluster, how many at a time, and which reports are of the same thing.
import { useQuery } from '@tanstack/react-query';
import { useMemo, useRef, useState, type PointerEvent } from 'react';
import { apiGet, type Schemas } from '../api/client.ts';
import { save, useGet } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { axisTop, bucketFor, bucketForStorm, HOT, middle, paintDensity, paintHot, RAMP, seriesOf, trimmed, utc, valueOf, type Bucket, type Timeline } from '../lib/analysis.ts';
import { coords, count, distance, faultName, words } from '../lib/format.ts';
import { Link, setQuery, useLocation } from '../lib/router.tsx';
import { boundsOf, MapView } from '../map/map-view.tsx';
import { Field, fromLocal, stampText, Table, toLocal } from '../ui/forms.tsx';
import { Badge, Button, Card, CardHeader, ErrorNote, Input, Loaded, Loading, NoData, Segments, Select } from '../ui/kit.tsx';
import { Page } from '../ui/shell.tsx';

const HOUR = 3_600_000, DAY = 24 * HOUR, SQ_MILE = 2.589988;
const CELLS = [250, 500, 1000, 2000], SMOOTH = [500, 1000, 2000, 5000];
const STATUSES = ['reported', 'assigned', 'in_progress', 'remediated', 'verified'] as const;
interface Filter { from?: string; to?: string; storm?: string; hazard?: string }
const perMile = (d: number) => { const v = d * SQ_MILE; return v >= 10 ? count(Math.round(v)) : v.toFixed(1); };

export default function AnalysisScreen() {
  const { query } = useLocation(), get = (k: string) => query.get(k) ?? undefined;
  const window: Filter = { from: get('from'), to: get('to'), storm: get('storm'), hazard: get('hazard') };
  const bad = !!window.from && !!window.to && window.from >= window.to;
  // A stretch dragged over the bars narrows the map and the list, and leaves the bars as they are.
  const part = get('part')?.split('~'), chosen: [string, string] | null = part?.length === 2 ? [part[0]!, part[1]!] : null;
  const narrowed: Filter = chosen ? { ...window, from: chosen[0], to: chosen[1] } : window;
  return (
    <Page title="Fault Analysis">
      <Filters window={window} bad={bad} />
      {!bad && <>
        <Times window={window} chosen={chosen} />
        <Places filter={narrowed} />
        <Same filter={narrowed} />
      </>}
    </Page>
  );
}

function Filters({ window: w, bad }: { window: Filter; bad: boolean }) {
  const { storms, hazardTypes } = useApp();
  const set = (o: Record<string, string | null>) => setQuery({ ...o, part: null });
  const last = (days: number) => () => set({ from: new Date(Date.now() - days * DAY).toISOString(), to: null, storm: null });
  return (
    <Card label="What to count">
      <div className="flex flex-wrap items-end gap-gutter-md">
        <Field label="During"><Select value={w.storm ?? ''} onChange={(e) => set({ storm: e.target.value || null, from: null, to: null })}><option value="">Any time, storm or not</option>{storms.map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}</Select></Field>
        <Field label="Hazard"><Select value={w.hazard ?? ''} onChange={(e) => set({ hazard: e.target.value || null })}><option value="">Every type</option>{hazardTypes.map((t) => <option key={t.code} value={t.code}>{t.name}</option>)}</Select></Field>
        <Field label="From"><Input type="datetime-local" value={w.from ? toLocal(w.from) : ''} aria-invalid={bad} onChange={(e) => set({ from: e.target.value ? fromLocal(e.target.value) : null })} /></Field>
        <Field label="To"><Input type="datetime-local" value={w.to ? toLocal(w.to) : ''} aria-invalid={bad} onChange={(e) => set({ to: e.target.value ? fromLocal(e.target.value) : null })} /></Field>
        <div className="flex gap-gutter-xs"><Button small onClick={last(1)}>Last 24 hours</Button><Button small onClick={last(7)}>7 days</Button><Button small onClick={last(90)}>90 days</Button>{(w.from || w.to || w.storm || w.hazard) && <Button small kind="plain" onClick={() => set({ from: null, to: null, storm: null, hazard: null })}>Reset</Button>}</div>
      </div>
      {bad && <p role="alert" className="font-body text-body-sm text-light-primary">“From” has to be before “To”.</p>}
      <p className="font-body text-body-sm text-light-on-surface-variant">{w.from || w.to ? 'The dates you chose' : w.storm ? 'The whole storm' : 'The last 30 days'}. Canceled faults and duplicates are never counted, so a group of reports about one fault counts once.</p>
    </Card>
  );
}

function Times({ window: w, chosen }: { window: Filter; chosen: [string, string] | null }) {
  const { storms, hazardName } = useApp(), storm = storms.find((s) => s.id === w.storm);
  const [by, setBy] = useState<'type' | 'severity'>('type'), [wide, setWide] = useState<Bucket | ''>(''), [table, setTable] = useState(false);
  const colors = useRef(new Map<string, string>());
  const now = Date.now(), end = w.to ? Date.parse(w.to) : now;
  const bucket = wide || (w.from ? bucketFor(end - Date.parse(w.from)) : storm ? bucketForStorm(Date.parse(storm.started_at), storm.ended_at ? Date.parse(storm.ended_at) : now, now) : '1d');
  const q = useGet('/analysis/timeline', { query: { ...w, bucket }, keep: true });
  return (
    <Card label="Faults over time">
      <CardHeader title="Faults over time" icon="monitoring" right={q.data && `${count(q.data.total)} ${q.data.total === 1 ? 'FAULT' : 'FAULTS'}`} />
      <div className="flex flex-wrap items-end gap-gutter-md">
        <Segments label="Color by" value={by} onChange={setBy} options={[['type', 'Hazard type'], ['severity', 'Severity']]} />
        <Segments label="Show as" value={table ? 'table' : 'chart'} onChange={(v) => setTable(v === 'table')} options={[['chart', 'Chart'], ['table', 'Table']]} />
        <Field label="Each bar"><Select value={wide} onChange={(e) => setWide(e.target.value as Bucket | '')}><option value="">Automatic ({{ '15m': '15 minutes', '1h': '1 hour', '1d': '1 day' }[bucket]})</option><option value="15m">15 minutes</option><option value="1h">1 hour</option><option value="1d">1 day</option></Select></Field>
      </div>
      {q.error ? <ErrorNote error={q.error} onRetry={() => q.refetch()} /> : <Loaded query={q} what="the counts">{(t) => {
        const bars = w.storm && !w.to ? trimmed(t.buckets) : t.buckets, series = seriesOf(t, by, colors.current), name = (k: string) => (k === 'other' ? 'Other types' : by === 'type' ? hazardName(k) : words(k));
        if (!t.total) return <NoData>No faults were filed in this window.</NoData>;
        return <>
          {table
            ? <div className="max-h-96 overflow-y-auto"><Table label="Counts" head={[`${t.bucket === '1d' ? 'Day' : 'From'} (UTC)`, 'All', ...series.map((s) => name(s.key))]}>{bars.filter((b) => b.total).map((b) => <tr key={b.from} className="tabular-nums"><td className="whitespace-nowrap">{utc(b.from, t.bucket)}</td><td>{b.total}</td>{series.map((s) => <td key={s.key}>{valueOf(b, by, s.key, series) || '–'}</td>)}</tr>)}</Table></div>
            : <Bars t={t} bars={bars} by={by} series={series} name={name} chosen={chosen} />}
          {chosen ? <p className="flex flex-wrap items-center gap-gutter-sm rounded bg-light-surface-container-low border border-light-outline-variant p-gutter-sm font-body text-body-sm" role="status">The map and the list below show only {utc(chosen[0], '1h')} to {utc(chosen[1], '1h')} UTC.<Button small onClick={() => setQuery({ part: null })}>Show the whole window</Button></p>
            : !table && <p className="font-body text-body-sm text-light-on-surface-variant">Drag across the bars to see only that time on the map and in the list below.</p>}
        </>;
      }}</Loaded>}
    </Card>
  );
}

const W = 1360, H = 260, L = 36, R = 8, T = 10, B = 30;
function Bars({ t, bars, by, series, name, chosen }: { t: Timeline; bars: Timeline['buckets']; by: 'type' | 'severity'; series: ReturnType<typeof seriesOf>; name: (k: string) => string; chosen: [string, string] | null }) {
  const [hover, setHover] = useState<number | null>(null), [drag, setDrag] = useState<[number, number] | null>(null);
  const slot = (W - L - R) / bars.length, gap = slot > 6 ? 2 : slot > 3 ? 1 : 0, wide = Math.min(slot - gap, 28), top = axisTop(Math.max(...bars.map((b) => b.total)));
  const x = (i: number) => L + i * slot, y = (v: number) => T + (1 - v / top) * (H - T - B), every = Math.max(1, Math.ceil(bars.length / 8));
  const at = (e: PointerEvent<SVGSVGElement>) => { const b = e.currentTarget.getBoundingClientRect(); return Math.max(0, Math.min(bars.length - 1, Math.floor((((e.clientX - b.left) / b.width) * W - L) / slot))); };
  const done = () => { if (drag) { const [a, b] = [Math.min(...drag), Math.max(...drag)]; setQuery({ part: `${bars[a]!.from}~${bars[b]!.to}` }); } setDrag(null); };
  const lit = drag ? [Math.min(...drag), Math.max(...drag) + 1] : chosen ? [bars.findIndex((b) => b.to > chosen[0]), bars.findLastIndex((b) => b.from < chosen[1]) + 1] : null, here = hover === null ? null : bars[hover];
  return (
    <figure className="relative flex flex-col gap-gutter-xs">
      <figcaption className="flex flex-wrap gap-x-gutter-md gap-y-gutter-xs font-body text-body-sm">{series.map((s) => <span key={s.key} className="flex items-center gap-gutter-xs"><span aria-hidden className="w-3 h-3 rounded-sm" style={{ background: s.color }} />{name(s.key)} <span className="font-mono text-mono-sm text-light-on-surface-variant">{count(s.total)}</span></span>)}</figcaption>
      <svg viewBox={`0 0 ${W} ${H}`} className="w-full touch-none select-none cursor-crosshair" role="img" aria-label={`${count(t.total)} faults: ${series.map((s) => `${name(s.key)} ${s.total}`).join(', ')}. The table has each time.`}
        onPointerMove={(e) => { const i = at(e); setHover(i); if (drag) setDrag([drag[0], i]); }} onPointerLeave={() => setHover(null)} onPointerUp={done} onPointerCancel={() => setDrag(null)}
        onPointerDown={(e) => { if (e.button) return; e.currentTarget.setPointerCapture(e.pointerId); const i = at(e); setDrag([i, i]); }}>
        {lit && lit[1]! > lit[0]! && lit[0]! >= 0 && <rect x={x(lit[0]!)} width={(lit[1]! - lit[0]!) * slot} y={T} height={H - T - B} className="fill-light-surface-container-high" />}
        {[0, top / 2, top].map((v) => <g key={v}><line x1={L} x2={W - R} y1={y(v)} y2={y(v)} stroke="currentColor" className="text-light-outline-variant" /><text x={L - 6} y={y(v) + 4} textAnchor="end" fill="currentColor" className="font-mono text-mono-sm text-light-on-surface-variant">{v}</text></g>)}
        {bars.map((b, i) => { let sum = 0; return b.total > 0 && <g key={b.from} opacity={hover === null || hover === i || drag ? 1 : 0.55}>{series.map((s) => { const n = valueOf(b, by, s.key, series); if (!n) return null; sum += n; const h = y(sum - n) - y(sum); return <rect key={s.key} x={x(i) + (slot - wide) / 2} width={wide} y={y(sum)} height={Math.max(0.5, h - (h > 5 && sum > n ? 1.5 : 0))} fill={s.color} rx={wide > 8 ? 1.5 : 0} />; })}</g>; })}
        {bars.map((b, i) => i % every === 0 && x(i) < W - 60 && <text key={b.from} x={x(i)} y={H - 8} fill="currentColor" className="font-mono text-mono-sm text-light-on-surface-variant">{utc(b.from, t.bucket)}</text>)}
        <text x={W - R} y={H - 8} textAnchor="end" fill="currentColor" className="font-mono text-mono-sm text-light-on-surface-variant">UTC</text>
      </svg>
      {here && <div className="absolute top-gutter-xl pointer-events-none z-10 rounded border border-light-outline-variant bg-light-surface-container-lowest p-gutter-sm font-body text-body-sm shadow" style={{ left: `${((x(hover!) + slot / 2) / W) * 100}%`, transform: hover! > bars.length / 2 ? 'translateX(calc(-100% - 12px))' : 'translateX(12px)' }}>
        <p className="font-label text-label-lg">{utc(here.from, t.bucket)} UTC: {here.total} {here.total === 1 ? 'fault' : 'faults'}</p>
        {series.toReversed().map((s) => { const n = valueOf(here, by, s.key, series); return n > 0 && <p key={s.key} className="flex items-center gap-gutter-xs"><span aria-hidden className="w-2 h-2 rounded-sm" style={{ background: s.color }} />{name(s.key)}: {n}</p>; })}</div>}
    </figure>
  );
}

const CLASS = { hot: 'Hot spot', cold: 'Cold spot', ns: 'Not significant' } as const;
function Places({ filter }: { filter: Filter }) {
  const [mode, setMode] = useState<'hot' | 'density'>('hot'), [cell, setCell] = useState(500), [smooth, setSmooth] = useState(0);
  const [over, setOver] = useState<{ p: Record<string, unknown>; x: number; y: number } | null>(null);
  const hot = useGet('/analysis/hotspots', { query: { ...filter, cell_m: cell }, enabled: mode === 'hot', keep: true });
  const dense = useGet('/analysis/density', { query: { ...filter, cell_m: cell, bandwidth_m: smooth || undefined }, enabled: mode === 'density', keep: true });
  const q = mode === 'hot' ? hot : dense, d = q.error ? undefined : q.data;
  const cells = useMemo(() => (mode === 'hot' ? hot.data && paintHot(hot.data) : dense.data && paintDensity(dense.data)) ?? [], [mode, hot.data, dense.data]);
  const data = useMemo(() => ({ cells: q.error ? [] : cells.map((c) => (over && c.properties!.col === over.p.col && c.properties!.row === over.p.row ? { ...c, properties: { ...c.properties, over: true } } : c)) }), [cells, q.error, over?.p.col, over?.p.row]);
  const bounds = useMemo(() => boundsOf(cells.flatMap((c) => (c.geometry as GeoJSON.Polygon).coordinates[0]!), 0.001), [cells]);
  const pick = (m: 'hot' | 'density') => { setMode(m); setCell(m === 'hot' ? 500 : 250); setOver(null); };
  const top = d ? d.features.toSorted((a, b) => (mode === 'hot' ? Math.abs(b.properties.z ?? 0) - Math.abs(a.properties.z ?? 0) : (b.properties.density ?? 0) - (a.properties.density ?? 0))).filter((f) => mode === 'density' || f.properties.class !== 'ns').slice(0, 25) : [];
  return (
    <Card label="Where faults cluster">
      <CardHeader title="Where faults cluster" icon="map" right={d && `${count(d.faults)} ${d.faults === 1 ? 'FAULT' : 'FAULTS'}`} />
      <div className="flex flex-wrap items-end gap-gutter-md">
        <Segments label="Kind of map" value={mode} onChange={pick} options={[['hot', 'Hot and cold spots'], ['density', 'Density']]} />
        <Field label="Cell size"><Select value={cell} onChange={(e) => setCell(Number(e.target.value))}>{CELLS.map((c) => <option key={c} value={c}>{distance(c)}</option>)}</Select></Field>
        {mode === 'density' && <Field label="Smoothing"><Select value={smooth} onChange={(e) => setSmooth(Number(e.target.value))}><option value={0}>3 cells</option>{SMOOTH.map((c) => <option key={c} value={c}>{distance(c)}</option>)}</Select></Field>}
        <Button small icon="download" disabled={!d?.features.length} onClick={() => save(new Blob([JSON.stringify(d)], { type: 'application/geo+json' }), `fault-${mode === 'hot' ? 'hotspots' : 'density'}.geojson`)}>Download GeoJSON</Button>
      </div>
      {q.error ? <ErrorNote error={q.error} onRetry={() => q.refetch()} /> : !d ? <Loading what="the map" /> : !d.crs ? <NoData>No faults were filed in this window, so there is nothing to map.</NoData> : <>
        <div className="relative">
          <MapView label={mode === 'hot' ? 'Hot and cold spots map' : 'Fault density map'} className="h-[26rem] rounded border border-light-outline-variant" data={data} on={{ feeders: true }} bounds={bounds} fitKey={`${mode} ${cell} ${JSON.stringify(d.filters)}`} onHover={(p, x, y) => setOver(p && { p, x, y })} />
          {over && <div className="absolute pointer-events-none z-10 rounded border border-light-outline-variant bg-light-surface-container-lowest p-gutter-sm font-body text-body-sm shadow whitespace-nowrap" style={{ left: over.x, top: over.y, transform: 'translate(12px, -50%)' }}>
            {mode === 'hot' ? <><p className="font-label text-label-lg">{CLASS[over.p.class as keyof typeof CLASS]}</p><p>{String(over.p.count)} {over.p.count === 1 ? 'fault' : 'faults'} here</p><p className="font-mono text-mono-sm">z {Number(over.p.z).toFixed(2)} · p {Number(over.p.p).toFixed(3)}</p></> : <p className="font-label text-label-lg">{perMile(Number(over.p.density))} per square mile</p>}</div>}
        </div>
        {'alpha' in d ? <>
          <ul aria-label="Colors" className="flex flex-wrap gap-gutter-md font-body text-body-sm">{(['hot', 'cold', 'ns'] as const).map((k) => <li key={k} className="flex items-center gap-gutter-xs"><span aria-hidden className="w-3 h-3 rounded-sm" style={{ background: HOT[k], opacity: k === 'ns' ? 0.4 : 0.8 }} />{k === 'ns' ? 'Not significant' : `${CLASS[k]}s: ${k === 'hot' ? d.hot : d.cold}`}</li>)}</ul>
          <p className="font-body text-body-sm text-light-on-surface-variant">A hot spot has more faults in and around it than chance would put there; a cold spot has fewer. Getis-Ord Gi*, {count(d.permutations)} permutations over {count(d.cells)} cells, significant at p ≤ {d.alpha}.</p>
        </> : 'max' in d && <div className="flex flex-wrap items-center gap-gutter-sm font-body text-body-sm"><span>0</span><span aria-hidden className="flex">{RAMP.map((c) => <span key={c} className="w-10 h-3" style={{ background: c, opacity: 0.8 }} />)}</span><span>{perMile(d.max ?? 0)} faults per square mile, smoothed over {distance(d.bandwidth_m ?? cell * 3)}</span></div>}
        <details><summary className="font-label text-label-lg cursor-pointer">{mode === 'hot' ? 'Significant cells as a table' : 'Densest cells as a table'}</summary>
          <Table label="Cells" head={mode === 'hot' ? ['Kind', 'Middle of the cell', 'Faults', 'z', 'p'] : ['Middle of the cell', 'Per square mile']} empty={!top.length && 'No cell is significant in this window.'}>{top.map((f) => { const p = f.properties, at = coords(...middle(f)); return <tr key={`${p.col},${p.row}`} className="tabular-nums">{mode === 'hot' ? <><td><Badge tone={p.class === 'hot' ? 'error' : 'blue'}>{CLASS[p.class ?? 'ns']}</Badge></td><td>{at}</td><td>{p.count}</td><td>{p.z?.toFixed(2)}</td><td>{p.p?.toFixed(3)}</td></> : <><td>{at}</td><td>{perMile(p.density ?? 0)}</td></>}</tr>; })}</Table>
        </details>
      </>}
    </Card>
  );
}

const MOST = 50;
type Answer = Schemas['FaultLinks'];
/** Links are read a fault at a time, so only for the newest ones, a few at once. */
async function linksOf(ids: readonly string[], signal: AbortSignal): Promise<Answer[]> {
  const out: Answer[] = [], left = [...ids];
  await Promise.all(Array.from({ length: 6 }, async () => { for (let id = left.shift(); id; id = left.shift()) out.push(await apiGet('/hazard-flags/{fid}/links', { fid: id }, undefined, signal)); }));
  return out;
}

function Same({ filter }: { filter: Filter }) {
  const { hazardName } = useApp();
  const queue = useGet('/queue', { query: { storm_event_id: filter.storm, hazard_type: filter.hazard, status: [...STATUSES], sort: 'newest', limit: 500 } });
  const from = filter.from ? Date.parse(filter.from) : filter.storm ? 0 : Date.now() - 30 * DAY, to = filter.to ? Date.parse(filter.to) : Infinity;
  const inside = (queue.data?.flags ?? []).filter((f) => { const t = Date.parse(f.created_at); return t >= from && t < to; }), shown = inside.slice(0, MOST), ids = shown.map((f) => f.id);
  const links = useQuery({ queryKey: ['/hazard-flags/{fid}/links', 'many', ids], queryFn: ({ signal }) => linksOf(ids, signal), enabled: ids.length > 0 });
  const all = [...new Map((links.data ?? []).flatMap((a) => a.links).map((l) => [l.id, l])).values()], waiting = all.filter((l) => l.state === 'suggested').sort((a, b) => (b.score ?? 0) - (a.score ?? 0)), related = all.filter((l) => l.state === 'confirmed' && l.kind === 'related');
  const groups = [...new Map((links.data ?? []).flatMap((a) => (a.group && !a.group.dissolved_at ? [[a.group.id, a.group] as const] : []))).values()];
  const about = (id: string) => { const f = shown.find((x) => x.id === id); return f && <span className="block text-light-on-surface-variant">{hazardName(f.hazard_type)}, {stampText(f.created_at)}</span>; };
  const fault = (id: string) => <Link to={`/?fault=${id}`} className="font-mono text-mono-sm text-light-secondary underline">{faultName(id)}</Link>;
  return (
    <Card label="Reports of the same thing">
      <CardHeader title="Reports of the same thing" icon="link" right={links.data && `${waiting.length} WAITING`} />
      {queue.error || links.error ? <ErrorNote error={queue.error ?? links.error} onRetry={() => { void queue.refetch(); void links.refetch(); }} /> : !queue.data || (ids.length > 0 && !links.data) ? <Loading what="linked faults" /> : <>
        <p className="font-body text-body-md">{waiting.length ? `${waiting.length} suggested ${waiting.length === 1 ? 'link is' : 'links are'} waiting for a person to decide. Open either fault to do it.` : 'No suggested link is waiting for a person.'}</p>
        <Table label="Links and groups" head={['Kind', 'Faults', 'Why']} empty={!waiting.length && !groups.length && !related.length && 'No faults here are linked or grouped.'}>
          {[...waiting, ...related].map((l) => <tr key={l.id}><td>{l.state === 'suggested' ? <Badge tone="warning">Suggested</Badge> : <Badge tone="teal">Related</Badge>}<span className="block mt-gutter-xs">{l.kind === 'duplicate' ? 'Maybe one fault' : l.state === 'suggested' ? 'Maybe related' : ''}</span></td><td><div className="flex flex-wrap gap-gutter-md"><span>{fault(l.a)}{about(l.a)}</span><span>{fault(l.b)}{about(l.b)}</span></div></td><td>{l.score != null && <span className="block">{Math.round(l.score * 100)}% match</span>}{(l.reasons as string[]).join(' · ') || l.note}</td></tr>)}
          {groups.map((g) => <tr key={g.id}><td><Badge tone="blue">Group</Badge></td><td>{fault(g.primary_flag_id)}{about(g.primary_flag_id)}</td><td>{g.members.length} reports counted as one fault{g.state === 'auto' && '. Grouped by a rule; nobody has checked it'}</td></tr>)}
        </Table>
        <p className="font-body text-body-sm text-light-on-surface-variant">{inside.length > shown.length ? `Links of the newest ${MOST} faults of ${inside.length}${queue.data.flags.length >= 500 ? ' or more' : ''}. Choose a shorter time to see older ones.` : `Links of all ${inside.length} faults in this window.`}</p>
      </>}
    </Card>
  );
}

// How often speech recognition gets a word wrong, week by week (§7.15). Only corrected recordings can be measured.
import { useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { useGet, useSend } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { count } from '../lib/format.ts';
import { Confirm, Field, shortDate, Table } from '../ui/forms.tsx';
import { Button, Card, CardHeader, Input, Loaded, NoData, Segments } from '../ui/kit.tsx';

type Report = Schemas['AccuracyReport'];
/** Checked with the dataviz palette validator on white: lightness, chroma, color blindness and contrast all pass. */
const COLORS = ['#c0322b', '#00897b', '#5b4fc4'];
const pct = (n: number) => `${(n * 100).toFixed(1)}%`;
const at = (r: Report) => Date.parse(r.period_until);

/** One line per engine, oldest first, in the order of their names, so an engine keeps its color when the data reloads. */
export function series(reports: readonly Report[]): { engine: string; points: Report[] }[] {
  const by = new Map<string, Report[]>();
  for (const r of reports) if (r.wer !== null) by.set(r.engine, [...(by.get(r.engine) ?? []), r]);
  return [...by].map(([engine, l]) => ({ engine, points: l.sort((a, b) => at(a) - at(b)) })).sort((a, b) => a.engine.localeCompare(b.engine));
}

export default function Accuracy() {
  const { can } = useApp();
  const [view, setView] = useState<'chart' | 'table'>('chart'), [asking, setAsking] = useState(false);
  const q = useGet('/accuracy/reports', { query: { limit: 156 } });
  return (
    <Card label="Speech recognition accuracy">
      <CardHeader title="Speech recognition accuracy" icon="show_chart" right={<span className="flex items-center gap-gutter-sm"><Segments label="View" value={view} onChange={setView} options={[['chart', 'Chart'], ['table', 'Table']]} />{can('accuracy.manage') && <Button small kind="secondary" onClick={() => setAsking(true)}>Measure now</Button>}</span>} />
      <p className="font-body text-body-md">The share of words that were wrong, for each week. Lower is better. It counts only recordings whose transcript someone corrected, so it says little when few were.</p>
      <Loaded query={q} what="the accuracy reports">{({ reports }) => {
        const lines = series(reports);
        if (!lines.length) return <NoData>No week has had a corrected transcript yet.</NoData>;
        const newest = lines.map((l) => l.points.at(-1)!);
        return <>
          {view === 'chart' ? <Chart lines={lines.slice(0, COLORS.length)} /> : <Table label="Accuracy by week" head={['Week ending', 'Engine', 'Words wrong', 'Corrected recordings', 'Words checked']}>{[...reports].sort((a, b) => at(b) - at(a)).map((r) => <tr key={r.id}><td>{shortDate(r.period_until)}</td><td>{r.engine}</td><td>{r.wer === null ? 'Nothing to measure' : pct(r.wer)}</td><td>{count(r.sessions)}</td><td>{count(r.ref_words)}</td></tr>)}</Table>}
          {lines.length > COLORS.length && view === 'chart' && <p className="font-body text-body-sm">The chart shows {COLORS.length} engines. The table has all {lines.length}.</p>}
          {newest.map((r) => <div key={r.id}><h3 className="font-label text-label-lg">Missed most by {r.engine}, week ending {shortDate(r.period_until)}</h3><p className="font-body text-body-md">{r.top_misses.length ? r.top_misses.slice(0, 12).map((m) => `${m.word} (${m.count})`).join(', ') : 'Nothing.'}</p></div>)}
        </>;
      }}</Loaded>
      {asking && <Measure onClose={() => setAsking(false)} />}
    </Card>
  );
}

function Chart({ lines }: { lines: ReturnType<typeof series> }) {
  const [hover, setHover] = useState<number | null>(null);
  const W = 860, H = 260, L = 48, R = 150, T = 14, B = 34, all = lines.flatMap((l) => l.points), times = [...new Set(all.map(at))].sort((a, b) => a - b), t0 = times[0]!, t1 = times.at(-1)!;
  const top = Math.max(0.05, Math.ceil(Math.max(...all.map((r) => r.wer!)) * 20) / 20), x = (t: number) => (t1 === t0 ? (L + W - R) / 2 : L + ((t - t0) / (t1 - t0)) * (W - R - L)), y = (v: number) => T + (1 - v / top) * (H - T - B);
  const step = Math.max(1, Math.ceil(times.length / 6)), here = hover === null ? [] : lines.flatMap((l, i) => { const p = l.points.find((r) => at(r) === hover); return p ? [{ i, p }] : []; });
  // Names at the line ends, pushed apart when the ends are close.
  const ends = lines.map((l, i) => ({ i, name: l.engine, y: y(l.points.at(-1)!.wer!), x: x(at(l.points.at(-1)!)) })).sort((a, b) => a.y - b.y);
  ends.forEach((e, n) => { if (n && e.y - ends[n - 1]!.y < 16) e.y = ends[n - 1]!.y + 16; });
  const near = (e: React.PointerEvent<SVGSVGElement>) => { const b = e.currentTarget.getBoundingClientRect(), px = ((e.clientX - b.left) / b.width) * W; setHover(times.reduce((a, t) => (Math.abs(x(t) - px) < Math.abs(x(a) - px) ? t : a), t0)); };
  return (
    <figure className="relative">
      {lines.length > 1 && <figcaption className="flex flex-wrap gap-gutter-md font-body text-body-sm">{lines.map((l, i) => <span key={l.engine} className="flex items-center gap-gutter-xs"><svg width="16" height="8" aria-hidden><line x1="0" x2="16" y1="4" y2="4" stroke={COLORS[i]} strokeWidth="2" /></svg>{l.engine}</span>)}</figcaption>}
      <svg viewBox={`0 0 ${W} ${H}`} className="w-full" role="img" onPointerMove={near} onPointerLeave={() => setHover(null)} aria-label={lines.map((l) => `${l.engine}: ${l.points.map((r) => `${shortDate(r.period_until)} ${pct(r.wer!)}`).join(', ')}`).join('. ')}>
        {[0, top / 2, top].map((v) => <g key={v}><line x1={L} x2={W - R} y1={y(v)} y2={y(v)} stroke="currentColor" className="text-light-outline-variant" /><text x={L - 8} y={y(v) + 4} textAnchor="end" fill="currentColor" className="font-mono text-mono-sm text-light-on-surface-variant">{+(v * 100).toFixed(1)}%</text></g>)}
        {times.filter((_, i) => (times.length - 1 - i) % step === 0).map((t) => <text key={t} x={x(t)} y={H - 10} textAnchor="middle" fill="currentColor" className="font-mono text-mono-sm text-light-on-surface-variant">{new Date(t).toLocaleDateString('en-US', { month: 'short', day: 'numeric' })}</text>)}
        {hover !== null && <line x1={x(hover)} x2={x(hover)} y1={T} y2={H - B} stroke="currentColor" className="text-light-on-surface-variant" />}
        {lines.map((l, i) => <g key={l.engine}><polyline fill="none" stroke={COLORS[i]} strokeWidth="2" strokeLinejoin="round" points={l.points.map((r) => `${x(at(r))},${y(r.wer!)}`).join(' ')} />{l.points.map((r) => <circle key={r.id} cx={x(at(r))} cy={y(r.wer!)} r={hover === at(r) ? 6 : 4} fill={COLORS[i]} stroke="#fff" strokeWidth="2" />)}</g>)}
        {ends.map((e) => <text key={e.name} x={e.x + 12} y={e.y + 4} fill="currentColor" className="font-label text-label-sm text-light-on-surface">{e.name.length > 20 ? `${e.name.slice(0, 19)}…` : e.name}</text>)}
      </svg>
      {hover !== null && here.length > 0 && <div className="absolute top-0 pointer-events-none rounded border border-light-outline-variant bg-light-surface-container-lowest p-gutter-sm font-body text-body-sm shadow" style={{ left: `${(x(hover) / W) * 100}%`, transform: x(hover) > W / 2 ? 'translateX(calc(-100% - 12px))' : 'translateX(12px)' }}>
        <p className="font-label text-label-lg">Week ending {shortDate(new Date(hover).toISOString())}</p>{here.map(({ i, p }) => <p key={p.id}><span aria-hidden className="inline-block w-2 h-2 rounded-full mr-gutter-xs" style={{ background: COLORS[i] }} />{p.engine}: {pct(p.wer!)} of {count(p.ref_words)} words, {count(p.sessions)} recordings</p>)}</div>}
    </figure>
  );
}

function Measure({ onClose }: { onClose: () => void }) {
  const [days, setDays] = useState('7'), n = Number(days), ok = Number.isInteger(n) && n >= 1 && n <= 366;
  const send = useSend(() => apiSend('POST', '/accuracy/reports', { days: n }), ['/accuracy/reports', '/setup/boost-terms'], onClose);
  return (
    <Confirm title="Measure accuracy now" icon="show_chart" action="Measure" m={send} disabled={!ok} onRun={() => send.mutate(undefined)} onClose={onClose}>
      <p className="font-body text-body-md">The server does this every week. Doing it now also refreshes the words it favors from corrections.</p>
      <Field label="Days to look back" hint="1 to 366."><Input type="number" min={1} max={366} value={days} aria-invalid={!ok} onChange={(e) => setDays(e.target.value)} /></Field>
    </Confirm>
  );
}

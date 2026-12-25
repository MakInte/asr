import { useQueries } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { apiGet, type Schemas } from '../api/client.ts';
import { useCrews } from '../api/crews.ts';
import { download, useGet } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { bandOf, clock, count, duration, faultName, full, OPEN, words } from '../lib/format.ts';
import { Badge, Button, Card, CardHeader, cx, ErrorNote, Icon, Loaded, NoData, Stat, type IconName } from '../ui/kit.tsx';
import { Page } from '../ui/shell.tsx';

type Kpis = Schemas['StormKpis'];

const STAGES = [
  ['reported', 'Reported (unassigned)', 'bg-light-primary', 'text-light-primary'],
  ['assigned', 'Assigned (crew en route)', 'bg-warning', 'text-warning'],
  ['in_progress', 'In progress (on site)', 'bg-light-tertiary', 'text-light-tertiary'],
  ['remediated', 'Remediated (awaiting verify)', 'bg-light-secondary', 'text-light-secondary'],
  ['verified', 'Verified (closed)', 'bg-success', 'text-success'],
] as const;

/** Bars and shares of the faults that count: duplicates and cancelled ones are left out, and said so. */
export function funnel(by: Kpis['faults']['by_status']) {
  const total = STAGES.reduce((n, [k]) => n + by[k], 0);
  return { total, left: by.cancelled + by.duplicate, rows: STAGES.map(([key, label, bar, text]) => ({ key, label, bar, text, n: by[key], share: total ? by[key] / total : 0 })) };
}

/** Up to eight hourly points from the storm's start (or the last eight hours) to now or its end. */
export function samples(started: string, ended: string | null, now: number, max = 8): string[] {
  const hour = 3_600_000;
  const end = ended ? Date.parse(ended) : now;
  const last = Math.floor(end / hour) * hour;
  const out: string[] = [];
  for (let t = last; t >= Date.parse(started) && out.length < max - 1; t -= hour) out.unshift(new Date(t).toISOString());
  return out;
}

export default function KpisScreen() {
  const { storm } = useApp();
  const kpis = useGet('/storm-events/{storm_id}/kpis', { params: { storm_id: storm?.id ?? '' }, enabled: !!storm, refetchMs: 60_000 });
  const [pdfError, setPdfError] = useState<unknown>(null);
  return (
    <Page title="Storm KPIs">
      {!storm ? <NoData>Start a storm event to see its numbers.</NoData> : <Loaded query={kpis} what="the storm’s numbers">{(k) => <Board k={k} onPdf={() => { setPdfError(null); download(`/storm-events/${storm.id}/summary.pdf?tz=${encodeURIComponent(Intl.DateTimeFormat().resolvedOptions().timeZone)}`, 'storm-summary.pdf').catch(setPdfError); }} />}</Loaded>}
      <ErrorNote error={pdfError} />
    </Page>
  );
}

function Board({ k, onPdf }: { k: Kpis; onPdf: () => void }) {
  const { now } = useApp();
  const started = k.storm_event.started_at, ended = k.storm_event.ended_at;
  const hour = Math.floor(now / 3_600_000);
  const times = useMemo(() => samples(started, ended, now), [started, ended, hour]);
  const history = useQueries({ queries: times.map((as_of) => ({
    queryKey: ['/storm-events/{storm_id}/kpis', { storm_id: k.storm_event.id }, { as_of }], staleTime: Infinity,
    queryFn: () => apiGet('/storm-events/{storm_id}/kpis', { storm_id: k.storm_event.id }, { as_of }),
  })) });
  const points = history.flatMap((q) => (q.data && q.data.customers_out.value !== null ? [{ at: q.data.as_of, value: q.data.customers_out.value }] : []));
  if (k.customers_out.value !== null) points.push({ at: k.as_of, value: k.customers_out.value });
  const peak = points.reduce<{ at: string; value: number } | null>((m, p) => (!m || p.value > m.value ? p : m), null);
  const f = funnel(k.faults.by_status);
  const s = k.faults.open_by_severity;
  const out = k.customers_out;
  const missing = out.missing.reduce((n, m) => n + m.count, 0);
  const repair = k.time_in_status.in_progress;
  return (
    <>
      <section aria-label="Storm key performance indicators" className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-gutter-md">
        <Stat label="Customers still out" icon="power_off" tone="text-light-primary" title={`${out.label}. ${out.missing.map((m) => m.detail).join(' ')}`}
          value={out.value === null ? 'No count' : count(out.value)}
          sub={out.value === null ? 'No customer counts for these faults' : <>Estimate{peak && peak.value > out.value ? `, down from ${count(peak.value)} peak (−${Math.round((1 - out.value / peak.value) * 100)}%)` : ''}{missing > 0 && `; ${count(missing)} not counted`}</>} />
        <Stat label="Open faults" icon="warning" iconTone="text-warning" value={count(k.faults.open)} sub={`${s.critical} Crit · ${s.high + s.medium} Elev · ${s.low + s.info} Adv`} />
        <Stat label="Verified closeout" icon="verified" tone="text-light-secondary" value={f.total ? `${Math.round((k.faults.by_status.verified / f.total) * 100)}%` : '—'} sub={`${k.faults.by_status.verified} of ${f.total} storm faults closed`} />
        <Stat label="Median repair time" icon="timer" tone="text-light-tertiary" value={duration(repair.median_seconds)} title="From starting work to remediated, over finished repairs"
          sub={repair.finished ? `${repair.finished} repairs; 90% within ${duration(repair.p90_seconds)}` : 'No repair finished yet'} />
      </section>
      <div className="grid grid-cols-1 lg:grid-cols-12 gap-gutter-md">
        <Card labelledBy="funnel" className="lg:col-span-7 p-gutter-md flex flex-col gap-gutter-sm">
          <CardHeader id="funnel" icon="filter_alt" title="Fault Lifecycle Funnel (Reported → Verified)" right={`${f.total} TOTAL · ${f.left} DUP/CANC`} />
          <svg viewBox="0 0 100 4" preserveAspectRatio="none" className="w-full h-3.5 rounded-sm bg-light-surface-container border border-light-outline-variant" role="img" aria-label={f.rows.map((r) => `${r.label}: ${r.n}`).join('; ')}>
            {f.rows.reduce<{ x: number; els: React.ReactElement[] }>(({ x, els }, r) => ({ x: x + r.share * 100, els: [...els, <rect key={r.key} x={x} y="0" width={r.share * 100} height="4" fill="currentColor" className={r.text}><title>{r.label}: {r.n}</title></rect>] }), { x: 0, els: [] }).els}
          </svg>
          <ul className="space-y-2 mt-1">
            {f.rows.map((r) => (
              <li key={r.key} className={cx('flex items-center justify-between px-gutter-sm py-gutter-xs rounded border border-light-outline-variant', r.key === 'verified' ? 'bg-success-container/40' : 'bg-light-surface-container-low')}>
                <span className="flex items-center gap-gutter-sm font-label text-label-lg"><span className={cx('w-2.5 h-2.5 rounded-full', r.bar)} />{r.label}</span>
                <span className="flex items-center gap-gutter-md tabular-nums"><span className="font-mono text-mono-sm text-light-on-surface-variant">{Math.round(r.share * 100)}%</span><span className={cx('font-mono text-mono-md min-w-4 text-right', r.text)}>{r.n}</span></span>
              </li>
            ))}
          </ul>
        </Card>
        <Card labelledBy="trend" className="lg:col-span-5 p-gutter-md flex flex-col gap-gutter-sm">
          <CardHeader id="trend" icon="show_chart" tone="text-light-secondary" title="Customers Out Trend" right={points.length > 1 ? `${clock(points[0]!.at)} – ${clock(points.at(-1)!.at)}` : undefined} />
          <Trend points={points} pending={history.some((q) => q.isPending)} />
        </Card>
      </div>
      <div className="grid grid-cols-1 lg:grid-cols-12 gap-gutter-md">
        <Territories stormId={k.storm_event.id} />
        <CriticalLoads stormId={k.storm_event.id} />
      </div>
      <div className="flex justify-end"><Button icon="summarize" onClick={onPdf}>Download storm summary (PDF)</Button></div>
    </>
  );
}

function niceTop(v: number) { const p = 10 ** Math.floor(Math.log10(Math.max(v, 1))); return [1, 2, 2.5, 5, 10].map((m) => m * p).find((t) => t >= v) ?? v; }
const axis = (v: number) => (v >= 1000 ? `${v / 1000}k` : String(v));

export function Trend({ points, pending }: { points: { at: string; value: number }[]; pending: boolean }) {
  if (points.length < 2) return <NoData>{pending ? 'Loading the trend…' : 'The trend needs customer counts at two times or more. Import customer counts to see it.'}</NoData>;
  const t0 = Date.parse(points[0]!.at), t1 = Date.parse(points.at(-1)!.at);
  const top = niceTop(Math.max(...points.map((p) => p.value)));
  const x = (at: string) => 46 + ((Date.parse(at) - t0) / Math.max(1, t1 - t0)) * 352;
  const y = (v: number) => 145 - (v / top) * 120;
  const peak = points.reduce((m, p) => (p.value > m.value ? p : m));
  const last = points.at(-1)!;
  const ticks = points.length <= 4 ? points : [0, 1 / 3, 2 / 3, 1].map((s) => points[Math.round(s * (points.length - 1))]!);
  const hours = (Date.parse(last.at) - Date.parse(peak.at)) / 3_600_000;
  const mid = (v: number, w: number) => Math.min(Math.max(v, 40), 405 - w);
  return (
    <div className="flex-1 rounded bg-light-surface-container-low border border-light-outline-variant p-gutter-sm flex flex-col justify-between">
      <svg viewBox="0 0 420 180" className="w-full h-44" role="img" aria-label={`Customers out: ${points.map((p) => `${clock(p.at)} ${count(p.value)}`).join(', ')}`}>
        {[top, top / 2, 0].map((v) => <g key={v}><line x1="36" x2="405" y1={y(v)} y2={y(v)} stroke="currentColor" strokeDasharray={v ? '4 4' : undefined} className="text-light-outline-variant" /><text x="30" y={y(v) + 4} textAnchor="end" fill="currentColor" className="font-mono text-mono-sm text-light-on-surface-variant">{axis(v)}</text></g>)}
        <polyline fill="none" stroke="currentColor" strokeWidth="2.5" className="text-light-primary" points={points.map((p) => `${x(p.at)},${y(p.value)}`).join(' ')} />
        {points.map((p) => <circle key={p.at} cx={x(p.at)} cy={y(p.value)} r="7" fill="transparent"><title>{`${full(p.at)}: ${count(p.value)}`}</title></circle>)}
        <circle cx={x(peak.at)} cy={y(peak.value)} r="4" fill="currentColor" className="text-light-primary" />
        <text x={mid(x(peak.at) - 28, 90)} y={Math.max(12, y(peak.value) - 10)} fill="currentColor" className="font-mono text-mono-sm text-light-primary">PEAK {count(peak.value)}</text>
        {last !== peak && <><circle cx={x(last.at)} cy={y(last.value)} r="4" fill="currentColor" className="text-light-secondary" /><text x="405" y={Math.min(138, y(last.value) + 20)} textAnchor="end" fill="currentColor" className="font-mono text-mono-sm text-light-secondary">NOW {count(last.value)}</text></>}
        {ticks.map((p, i) => <text key={p.at} x={x(p.at)} y="166" textAnchor={i === 0 ? 'start' : i === ticks.length - 1 ? 'end' : 'middle'} fill="currentColor" className="font-mono text-mono-sm text-light-on-surface-variant">{clock(p.at)}</text>)}
      </svg>
      <div className="flex items-center justify-between pt-gutter-xs border-t border-light-outline-variant">
        <span className="font-body text-body-sm text-light-on-surface-variant">{peak.value > last.value ? `${count(peak.value - last.value)} fewer customers out since the ${clock(peak.at)} peak` : 'At its highest now'} (estimate)</span>
        {hours > 0.2 && peak.value > last.value && <span className="font-mono text-mono-sm text-light-secondary tabular-nums whitespace-nowrap">−{count(Math.round((peak.value - last.value) / hours))} / hr</span>}
      </div>
    </div>
  );
}

function Territories({ stormId }: { stormId: string }) {
  const { can } = useApp();
  const [by, setBy] = useState<'territory' | 'circuit'>('territory');
  const areas = useGet('/fault-summaries/areas', { query: { by, storm_event_id: stormId }, enabled: can('summary.read'), keep: true });
  const rows = (areas.data?.areas ?? []).slice().sort((a, b) => b.total - a.total);
  const open = (c: Schemas['FaultCounts']) => OPEN.reduce((n, s) => n + c.by_status[s as 'reported'], 0);
  const th = 'px-gutter-md py-gutter-xs font-label text-label-sm text-light-on-surface-variant uppercase';
  return (
    <Card labelledBy="territories" className="lg:col-span-7 overflow-hidden flex flex-col">
      <header className="px-gutter-md py-gutter-sm bg-light-surface-container-low border-b border-light-outline-variant flex items-center justify-between gap-gutter-sm">
        <h2 id="territories" className="font-headline text-title-md">Outages by Territory &amp; Feeder</h2>
        <div className="flex items-center gap-gutter-xs" role="group" aria-label="Group by">{(['territory', 'circuit'] as const).map((b) => <Button key={b} small kind={b === by ? 'dark' : 'plain'} aria-pressed={b === by} onClick={() => setBy(b)}>{b === 'territory' ? 'Territories' : 'Feeders'}</Button>)}</div>
      </header>
      {areas.error ? <ErrorNote error={areas.error} /> : (
        <div className="overflow-x-auto">
          <table className="w-full text-left border-collapse">
            <thead><tr className="border-b border-light-outline-variant bg-light-surface-container-low"><th className={th}>{by === 'territory' ? 'Territory' : 'Feeder'}</th><th className={cx(th, 'text-right')}>Critical</th><th className={cx(th, 'text-right')}>Open faults</th><th className={cx(th, 'text-right')}>Verified</th></tr></thead>
            <tbody className="divide-y divide-light-outline-variant">
              {rows.map((a) => (
                <tr key={a.id}>
                  <td className="px-gutter-md py-gutter-sm"><div className="font-title text-body-md">{a.name ?? a.id}</div><div className="font-mono text-mono-sm text-light-on-surface-variant">{a.by_status.in_progress} in progress · {a.by_status.remediated} to verify</div></td>
                  <td className={cx('px-gutter-md py-gutter-sm text-right font-mono text-mono-md tabular-nums', a.by_severity.critical ? 'text-light-primary' : 'text-success')}>{a.by_severity.critical}</td>
                  <td className="px-gutter-md py-gutter-sm text-right font-mono text-mono-md tabular-nums">{open(a)}</td>
                  <td className={cx('px-gutter-md py-gutter-sm text-right font-mono text-mono-sm tabular-nums', open(a) ? 'text-light-on-surface-variant' : 'text-success')}>{a.by_status.verified} of {a.total}</td>
                </tr>
              ))}
              {!rows.length && <tr><td colSpan={4} className="p-gutter-md font-body text-body-sm text-light-on-surface-variant">{areas.isPending ? 'Loading…' : by === 'territory' ? 'No territories are set up.' : 'No feeders are set up.'}</td></tr>}
            </tbody>
          </table>
        </div>
      )}
      <p className="px-gutter-md py-gutter-xs font-body text-body-sm text-light-on-surface-variant border-t border-light-outline-variant">Customers out are counted for the whole storm, not per area.</p>
    </Card>
  );
}

/** Open faults the priority score ties to critical loads: that is what the server knows about them. */
function CriticalLoads({ stormId }: { stormId: string }) {
  const { hazardName } = useApp();
  const queue = useGet('/queue', { query: { storm_event_id: stormId, limit: 200 } });
  const { names } = useCrews();
  const hit = (queue.data?.flags ?? []).flatMap((f) => { const r = f.priority.reasons.find((x) => x.factor === 'critical_loads' && x.points > 0); return r ? [{ f, r }] : []; });
  const icons: Record<string, IconName> = { reported: 'warning', assigned: 'local_shipping', in_progress: 'engineering', remediated: 'task_alt' };
  return (
    <Card labelledBy="loads" className="lg:col-span-5 p-gutter-md flex flex-col gap-gutter-sm">
      <CardHeader id="loads" title="Critical Loads Watch" right={queue.data ? `${hit.length} FAULTS` : undefined} />
      <ErrorNote error={queue.error} />
      {queue.data && !hit.length && <NoData>No open fault affects a critical load on record.</NoData>}
      <ul className="space-y-2">
        {hit.slice(0, 6).map(({ f, r }) => (
          <li key={f.id} className={cx('p-gutter-sm rounded bg-light-surface-container-low border flex items-center justify-between gap-gutter-sm', bandOf(f.severity) === 'critical' ? 'border-light-primary' : 'border-light-outline-variant')}>
            <div className="min-w-0"><div className="font-title text-body-md">{r.detail}</div><div className="font-body text-body-sm text-light-on-surface-variant">{hazardName(f.hazard_type)} ({faultName(f.id)}){f.work_order?.crew_id && ` · ${names.get(f.work_order.crew_id) ?? 'Crew assigned'}`}</div></div>
            <Badge tone={f.status === 'remediated' ? 'success' : f.status === 'reported' ? 'error' : 'warning'}><Icon name={icons[f.status] ?? 'warning'} className="mr-gutter-xs" />{words(f.status)}</Badge>
          </li>
        ))}
      </ul>
    </Card>
  );
}

// The ops map's timeline (§7.1): faults filed over time, and a stretch of it that narrows the map and the queue.
import { useState, type PointerEvent } from 'react';
import { useGet } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { bucketForStorm, trimmed, utc, type Bucket, type Timeline } from '../lib/analysis.ts';
import { count } from '../lib/format.ts';
import { covered, type Span } from '../lib/span.ts';
import { stampText } from '../ui/forms.tsx';
import { Button, Loaded, Select } from '../ui/kit.tsx';

type Bar = Timeline['buckets'][number];
const W = 1000, H = 48;

export function TimeStrip({ span, set, shown, onClose }: { span: Span | null; set: (s: Span | null) => void; shown: string; onClose: () => void }) {
  const { storm } = useApp(), [wide, setWide] = useState<Bucket | ''>('');
  const now = Date.now(), bucket = wide || (storm ? bucketForStorm(Date.parse(storm.started_at), storm.ended_at ? Date.parse(storm.ended_at) : now, now) : '1d');
  const q = useGet('/analysis/timeline', { query: { storm: storm?.id, bucket }, keep: true });
  const lit = q.data && covered(q.data.buckets, span), filed = lit ? q.data!.buckets.slice(lit[0], lit[1] + 1).reduce((n, b) => n + b.total, 0) : null;
  return (
    <section aria-label="Timeline" className="mx-gutter-lg mt-gutter-sm px-gutter-md py-gutter-sm rounded border border-light-outline-variant bg-light-surface-container-lowest flex flex-col gap-gutter-xs">
      <div className="flex flex-wrap items-center gap-gutter-sm font-body text-body-sm">
        <p role="status" className="flex-1">{span ? <><b>{when(span[0], bucket)} to {when(span[1], bucket)}</b>: {filed === null ? '' : `${count(filed)} ${filed === 1 ? 'fault' : 'faults'} filed. `}The map has {shown}; closed faults, other networks and anything filtered out are not on it. Crews, scouters and alerts are as they are now.</> : `Faults filed ${storm ? `in ${storm.name}` : 'in the last 30 days'}. Drag across the bars to see only that time on the map and in the queue.`}</p>
        <Select aria-label="Each bar" value={wide} onChange={(e) => setWide(e.target.value as Bucket | '')}><option value="">Automatic bars</option><option value="15m">15 minutes</option><option value="1h">1 hour</option><option value="1d">1 day (UTC)</option></Select>
        {span && <Button small onClick={() => set(null)}>Show all times</Button>}<Button small onClick={onClose}>Close timeline</Button>
      </div>
      <Loaded query={q} what="the counts">{(t) => { const bars = storm ? trimmed(t.buckets) : t.buckets; return t.total ? <Strip bars={bars} total={t.total} bucket={t.bucket} span={span} set={set} /> : <p className="font-body text-body-sm text-light-on-surface-variant">No fault was filed in this time.</p>; }}</Loaded>
    </section>
  );
}
/** A day here is a UTC day, so it is named in UTC; anything shorter reads in the browser's own time. */
const when = (iso: string, bucket: Bucket) => (bucket === '1d' ? `${utc(iso, '1d')} (UTC)` : stampText(iso));

function Strip({ bars, total, bucket, span, set }: { bars: Bar[]; total: number; bucket: Bucket; span: Span | null; set: (s: Span | null) => void }) {
  const [drag, setDrag] = useState<[number, number] | null>(null), [hover, setHover] = useState<number | null>(null);
  const slot = W / bars.length, most = Math.max(...bars.map((b) => b.total)), last = bars.length - 1;
  const lit = drag ? [Math.min(...drag), Math.max(...drag)] as [number, number] : covered(bars, span), [a, b] = lit ?? [0, last];
  const choose = (x: number, y: number) => set(x === 0 && y === last ? null : [bars[x]!.from, bars[y]!.to]);
  const at = (e: PointerEvent<SVGSVGElement>) => { const r = e.currentTarget.getBoundingClientRect(); return Math.max(0, Math.min(last, Math.floor(((e.clientX - r.left) / r.width) * bars.length))); };
  const here = hover === null ? null : bars[hover];
  const slider = (name: string, value: number, min: number, max: number, go: (v: number) => void) => <label className="flex items-center gap-gutter-xs">{name}<input type="range" aria-label={`${name} of the time shown`} aria-valuetext={when(name === 'Start' ? bars[value]!.from : bars[value]!.to, bucket)} min={0} max={last} value={value} onChange={(e) => go(Math.max(min, Math.min(max, Number(e.target.value))))} className="w-28 accent-light-secondary" /></label>;
  return (
    <>
      <svg viewBox={`0 0 ${W} ${H}`} preserveAspectRatio="none" className="w-full h-12 touch-none select-none cursor-crosshair" role="img" aria-label={`${count(total)} faults, at most ${most} in one bar`}
        onPointerDown={(e) => { if (e.button) return; e.currentTarget.setPointerCapture(e.pointerId); const i = at(e); setDrag([i, i]); }}
        onPointerMove={(e) => { const i = at(e); setHover(i); if (drag) setDrag([drag[0], i]); }} onPointerLeave={() => setHover(null)} onPointerCancel={() => setDrag(null)}
        onPointerUp={() => { if (drag) choose(Math.min(...drag), Math.max(...drag)); setDrag(null); }}>
        {lit && <rect x={a * slot} width={(b - a + 1) * slot} height={H} className="fill-light-surface-container-high" />}
        {bars.map((x, i) => x.total > 0 && <rect key={x.from} x={i * slot + slot * 0.1} width={slot * 0.8} y={H - (x.total / most) * (H - 4)} height={(x.total / most) * (H - 4)} className={i >= a && i <= b ? 'fill-light-tertiary' : 'fill-light-outline-variant'} />)}
        <line x1={0} x2={W} y1={H - 0.5} y2={H - 0.5} stroke="currentColor" className="text-light-outline-variant" />
      </svg>
      <div className="flex flex-wrap items-center justify-between gap-gutter-sm font-mono text-mono-sm text-light-on-surface-variant">
        <span>{when(bars[0]!.from, bucket)}</span>
        <span className="flex flex-wrap items-center gap-gutter-md">{here ? <span className="text-light-on-surface">{when(here.from, bucket)}: {here.total} {here.total === 1 ? 'fault' : 'faults'}</span> : null}{slider('Start', a, 0, b, (v) => choose(v, b))}{slider('End', b, a, last, (v) => choose(a, v))}</span>
        <span>{when(bars[last]!.to, bucket)}</span>
      </div>
    </>
  );
}

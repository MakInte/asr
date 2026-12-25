// The ops map's outside layers (§7.1): aerial pictures, and public figures that are never the utility's own counts.
import type { Schemas } from '../api/client.ts';
import { useGet } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { count, words } from '../lib/format.ts';
import { HOURS } from '../map/style.ts';
import { shortDate } from '../ui/forms.tsx';
import { cx, Icon, Select, Toggle } from '../ui/kit.tsx';

export type Layer = Schemas['LayerCatalogue']['layers'][number];
export const captured = (l: Layer) => (l.captured ? shortDate(`${l.captured}T12:00:00`) : 'date not stated');
/** What the map has to say while a picture is on it. */
export const credit = (l: Layer) => `Imagery ${captured(l)}: ${l.attribution ?? 'no credit given'}`;

export function Switch({ label, sub, on, onChange, disabled, locked }: { label: string; sub?: string; on: boolean; onChange: (v: boolean) => void; disabled?: boolean; locked?: boolean }) {
  return (
    <div className={cx('flex items-center justify-between gap-gutter-sm px-gutter-sm py-1.5 rounded border border-light-outline-variant bg-light-surface-container-low', disabled && 'border-dashed')}>
      <div className="min-w-0"><p className="font-body text-body-md flex items-center gap-gutter-xs">{label}{locked && <Icon name="lock" className="text-warning" label="Locked" />}</p>{sub && <p className="font-mono text-mono-sm text-light-on-surface-variant truncate" title={sub}>{sub}</p>}</div>
      <Toggle label={label} on={on} onChange={onChange} disabled={disabled} />
    </div>
  );
}

/** `chosen` is one layer, or two to swipe between, left then right. */
export function ImageryPicker({ layers, chosen, set }: { layers: Layer[]; chosen: string[]; set: (ids: string[]) => void }) {
  if (!layers.length) return <Switch label="Aerial imagery" on={false} disabled sub="None installed on this server" onChange={() => {}} />;
  const [left = '', right = ''] = chosen, name = (l: Layer) => `${l.title} (${captured(l)})`;
  return (
    <div className="flex flex-col gap-gutter-xs px-gutter-sm py-1.5 rounded border border-light-outline-variant bg-light-surface-container-low font-body text-body-md">
      <label className="flex flex-col">Aerial imagery<Select value={left} onChange={(e) => set(e.target.value ? [e.target.value, ...(right && right !== e.target.value ? [right] : [])] : [])}><option value="">Off</option>{layers.map((l) => <option key={l.id} value={l.id}>{name(l)}</option>)}</Select></label>
      {left && layers.length > 1 && <label className="flex flex-col">Swipe to compare with<Select value={right} onChange={(e) => set(e.target.value ? [left, e.target.value] : [left])}><option value="">Nothing</option>{layers.filter((l) => l.id !== left).map((l) => <option key={l.id} value={l.id}>{name(l)}</option>)}</Select></label>}
    </div>
  );
}

type Public = 'estimate' | 'history';
const KEY: Record<string, Public> = { public_customer_estimate: 'estimate', outage_history: 'history' };
const SOURCE: Record<string, string> = { eaglei_outages: 'EAGLE-I to', eaglei_customers: 'EAGLE-I' };
export function PublicSwitches({ layers, on, set }: { layers: Layer[]; on: Record<Public, boolean>; set: (k: Public, v: boolean) => void }) {
  const { can } = useApp(), any = on.estimate || on.history;
  const facts = useGet('/public-data', { enabled: any && layers.length > 0 }), d = facts.data;
  if (!layers.length) return <Switch label="Public customer data" on={false} disabled sub="Nothing imported" onChange={() => {}} />;
  const small = 'font-body text-body-sm text-light-on-surface-variant';
  return (
    <>
      {layers.map((l) => KEY[l.id] && <Switch key={l.id} label={KEY[l.id] === 'estimate' ? 'Customers, public estimate' : 'Outage history'} on={on[KEY[l.id]!]} onChange={(v) => set(KEY[l.id]!, v)} sub={l.sources.map((s) => `${SOURCE[s.source] ?? words(s.source)} ${s.as_of?.slice(0, KEY[l.id] === 'history' ? 7 : 4) ?? ''}`).join(', ')} />)}
      {on.estimate && <p className={small}>Homes and customers estimated from public data, by county, then by census block when zoomed in. These are not your customer counts.{can('customer_count.read') && d?.cis?.customers != null && ` Your own records have ${count(d.cis.customers)}${d.cis.as_of ? ` as of ${d.cis.as_of}` : ''}.`}{d && d.eia.utilities.length > 0 && ` Utilities here (EIA ${d.eia.year}): ${d.eia.utilities.slice(0, 3).map((u) => `${u.name}, ${count(u.customers)}`).join('; ')}${d.eia.utilities.length > 3 ? ` and ${d.eia.utilities.length - 3} more` : ''}.`}</p>}
      {on.history && <div className={small}><p>Hours without power for each customer in a county{d?.outage_history.from_month && d.outage_history.to_month && `, ${d.outage_history.from_month.slice(0, 7)} to ${d.outage_history.to_month.slice(0, 7)}`}. Gray: no rate, because its customers aren’t known.</p>
        <p aria-label="Colors" className="flex items-center gap-gutter-xs font-mono text-mono-sm">{HOURS.map(([n, c], i) => <span key={n} className="flex items-center gap-0.5"><span aria-hidden className="w-3 h-3" style={{ background: c, opacity: 0.6 }} />{n === 0 ? `<${HOURS[1]![0]}` : i === HOURS.length - 1 ? `${n}+` : n}</span>)} h</p></div>}
      {any && <p className={small}>Source: {[...new Set(layers.filter((l) => on[KEY[l.id]!]).flatMap((l) => l.attribution?.split('; ') ?? []))].join('; ')}.</p>}
    </>
  );
}

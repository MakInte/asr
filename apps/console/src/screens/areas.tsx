import { Fragment, useState } from 'react';
import type { Schemas } from '../api/client.ts';
import { download, useGet } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { useCrews } from '../api/crews.ts';
import { usePeople } from '../api/people.ts';
import { count } from '../lib/format.ts';
import { amount, costOf, dollars, sumOf, type Line } from '../lib/materials.ts';
import { Button, Card, cx, ErrorNote, Loaded, NoData, Stat } from '../ui/kit.tsx';
import { Page } from '../ui/shell.tsx';

type Tab = 'area' | 'identified' | 'resolved' | 'alerts' | 'materials';
type Person = Schemas['FaultSummaryByUser']['users'][number];
const TABS: [Tab, string][] = [['area', 'By Area / Territory'], ['identified', 'By Identified By'], ['resolved', 'By Resolved By'], ['alerts', 'Hazard Alerts'], ['materials', 'Materials']];
const TH = 'px-gutter-md py-gutter-sm font-label text-label-sm text-light-on-surface-variant uppercase';
const TD = 'px-gutter-md py-gutter-sm text-right font-mono text-mono-md tabular-nums';
const share = (n: number, of: number) => (of ? `${Math.round((n / of) * 100)}%` : '—');

export default function AreasScreen() {
  const { storm, can } = useApp();
  const [tab, setTab] = useState<Tab>('area');
  const [by, setBy] = useState<'territory' | 'zone' | 'circuit'>('territory');
  const [error, setError] = useState<unknown>(null);
  const [saving, setSaving] = useState('');
  const q = storm ? { storm_event_id: storm.id } : {};
  const areas = useGet('/fault-summaries/areas', { query: { by, ...q }, enabled: !!storm, keep: true });
  const people = useGet('/fault-summaries/users', { query: q, enabled: !!storm });
  const kpis = useGet('/storm-events/{storm_id}/kpis', { params: { storm_id: storm?.id ?? '' }, enabled: !!storm });
  const { views } = useCrews();
  const crewOf = (id: string) => views.find((v) => v.crew.members.some((m) => m.user_id === id))?.crew.name;
  const users = people.data?.users ?? [];
  const top = (k: 'identified' | 'resolved') => users.reduce<Person | null>((m, u) => (u[k] > (m?.[k] ?? 0) ? u : m), null);
  const finder = top('identified'), fixer = top('resolved');
  const by_status = kpis.data?.faults.by_status;
  const save = (name: string, path: string, file: string) => { setError(null); setSaving(name); download(path, file).catch(setError).finally(() => setSaving('')); };
  if (!storm) return <Page title="Area & Credit Reports"><NoData>Start a storm event to see its reports.</NoData></Page>;
  return (
    <Page title="Area & Credit Reports">
      <section aria-label="Totals" className="grid grid-cols-1 lg:grid-cols-3 gap-gutter-md">
        <Stat label="Total logged faults" icon="summarize" iconTone="text-light-primary" value={kpis.data ? count(kpis.data.faults.total) : '—'}
          sub={by_status ? `${kpis.data!.faults.total - by_status.duplicate} unique · ${by_status.duplicate} merged duplicates` : ' '} />
        <Stat label="Top identifier" icon="person_search" tone="text-light-secondary" value={finder ? `${finder.display_name ?? 'Unnamed'} · ${finder.identified}` : '—'} sub={finder ? (crewOf(finder.user_id) ?? 'Not on a crew') : 'No fault identified yet'} />
        <Stat label="Top resolver" icon="engineering" tone="text-light-tertiary" value={fixer ? `${fixer.display_name ?? 'Unnamed'} · ${fixer.resolved}` : '—'} sub={fixer ? (crewOf(fixer.user_id) ?? 'Not on a crew') : 'No fault resolved yet'} />
      </section>
      <Card label="Report" className="px-gutter-md py-gutter-sm flex flex-wrap items-center justify-between gap-gutter-md">
        <div role="tablist" aria-label="Report" className="flex items-center gap-gutter-xs bg-light-surface-container-low p-gutter-xs rounded border border-light-outline-variant">
          {TABS.filter(([id]) => (id !== 'alerts' || can('crew_alert.read')) && (id !== 'materials' || can('kpi.read'))).map(([id, text]) => <button key={id} role="tab" type="button" aria-selected={tab === id} aria-controls="report" onClick={() => setTab(id)}
            className={cx('px-gutter-md py-gutter-xs rounded-sm font-label text-label-lg tr', tab === id ? 'bg-light-tertiary text-light-on-tertiary' : 'bg-light-surface-container-lowest text-light-on-surface')}>{text}</button>)}
        </div>
        <div className="flex items-center gap-gutter-sm flex-wrap">
          <span className="font-label text-label-lg text-light-on-surface-variant uppercase">Generate package</span>
          {(['csv', 'geojson', 'kml'] as const).map((f) => <button key={f} type="button" disabled={!!saving} onClick={() => save(f, `/exports/faults?format=${f}&storm_event_id=${storm.id}`, `faults.${f}`)}
            className="px-gutter-sm py-gutter-xs rounded bg-light-surface-container-low border border-light-outline-variant font-mono text-mono-sm hover:bg-light-surface-container tr disabled:opacity-60">{{ csv: 'CSV', geojson: 'GeoJSON', kml: 'KML' }[f]}</button>)}
          <button type="button" disabled={!!saving} onClick={() => save('pdf', `/storm-events/${storm.id}/summary.pdf?tz=${encodeURIComponent(Intl.DateTimeFormat().resolvedOptions().timeZone)}`, 'storm-summary.pdf')}
            className="px-gutter-sm py-gutter-xs rounded bg-light-primary text-light-on-primary font-mono text-mono-sm hover:bg-light-primary-container tr disabled:opacity-60">{saving === 'pdf' ? 'Preparing…' : 'PDF Summary'}</button>
        </div>
      </Card>
      <ErrorNote error={error} />
      <div id="report" role="tabpanel">
        {tab === 'area' ? <Loaded query={areas} what="areas">{(d) => (
          <Table title="Fault Summary by Territory & Area" right={<span className="flex items-center gap-gutter-md">{d.areas.length} AREAS · {d.total} FAULTS<span role="group" aria-label="Group by" className="flex gap-gutter-xs">{(['territory', 'zone', 'circuit'] as const).map((b) => <Button key={b} small aria-pressed={by === b} kind={by === b ? 'dark' : 'plain'} onClick={() => setBy(b)}>{{ territory: 'Territory', zone: 'Patrol zone', circuit: 'Feeder' }[b]}</Button>)}</span></span>}
            head={['Area / Territory', 'Total faults', 'Critical', 'Remediated / verified', 'Open']}>
            {[...d.areas, ...(d.outside.total ? [{ ...d.outside, id: 'outside', name: 'Outside every area' }] : [])].map((a) => {
              const done = a.by_status.remediated + a.by_status.verified;
              return <tr key={a.id}><Name main={a.name ?? a.id} sub={`${a.by_status.reported} reported · ${a.by_status.assigned + a.by_status.in_progress} with crews`} /><td className={TD}>{a.total}</td>
                <td className={cx(TD, a.by_severity.critical > 2 ? 'text-light-primary' : a.by_severity.critical ? 'text-warning' : 'text-light-on-surface-variant')}>{a.by_severity.critical}</td>
                <td className={cx(TD, 'text-light-secondary')}>{done} ({share(done, a.total)})</td><td className={TD}>{a.total - done - a.by_status.cancelled}</td></tr>;
            })}
            {!d.areas.length && <tr><td colSpan={5} className="p-gutter-md font-body text-body-sm text-light-on-surface-variant">Nothing is set up to group by here.</td></tr>}
          </Table>)}</Loaded>
          : tab === 'alerts' ? <Alerts storm={storm.id} crewOf={crewOf} /> : tab === 'materials' ? <Materials storm={storm.id} />
          : <Loaded query={people} what="people">{(d) => {
            const k = tab, other = tab === 'identified' ? 'resolved' : 'identified';
            const rows = d.users.filter((u) => u[k] > 0).sort((a, b) => b[k] - a[k]);
            return <Table title={tab === 'identified' ? 'Credit by Identifier' : 'Credit by Resolver'} right={`${rows.length} PEOPLE · ${d.totals[k]} FAULTS`} head={['Person', tab === 'identified' ? 'Identified' : 'Resolved', 'Share', tab === 'identified' ? 'Also resolved' : 'Also identified', 'Verified']}>
              {rows.map((u) => <tr key={u.user_id}><Name main={u.display_name ?? 'Unnamed'} sub={crewOf(u.user_id) ?? 'Not on a crew'} /><td className={TD}>{u[k]}</td><td className={cx(TD, 'text-light-secondary')}>{share(u[k], d.totals[k])}</td><td className={TD}>{u[other]}</td><td className={TD}>{u.verified}</td></tr>)}
              {!rows.length && <tr><td colSpan={5} className="p-gutter-md font-body text-body-sm text-light-on-surface-variant">Nobody yet in this storm.</td></tr>}
            </Table>;
          }}</Loaded>}
      </div>
      <p className="font-body text-body-sm text-light-on-surface-variant">Counts are for credit and planning, not performance ratings.</p>
    </Page>
  );
}

/** Who reported roadblocks and flooding, and who cleared them. */
function Alerts({ storm, crewOf }: { storm: string; crewOf: (id: string) => string | undefined }) {
  const person = usePeople(), q = useGet('/crew-alerts/credits', { query: { storm_event_id: storm } });
  return <Loaded query={q} what="alert credits">{({ credits }) => (
    <Table title="Credit for Hazard Alerts" right={`${credits.reduce((s, c) => s + c.cleared, 0)} CLEARED · ${credits.reduce((s, c) => s + c.reported, 0)} REPORTED`} head={['Person', 'Cleared', 'Reported']}>
      {credits.map((c) => <tr key={c.user_id}><Name main={`${person(c.user_id)}${c.me ? ' (you)' : ''}`} sub={crewOf(c.user_id) ?? 'Not on a crew'} /><td className={cx(TD, 'text-light-secondary')}>{c.cleared}</td><td className={TD}>{c.reported}</td></tr>)}
      {!credits.length && <tr><td colSpan={3} className="p-gutter-md font-body text-body-sm text-light-on-surface-variant">Nobody has reported a hazard alert in this storm.</td></tr>}
    </Table>)}</Loaded>;
}

const CUTS = [['all', 'Whole storm'], ['circuit', 'Feeder'], ['zone', 'Patrol zone']] as const;
/** What the storm's reports say was used or is needed, for the yard to load. */
function Materials({ storm }: { storm: string }) {
  const { can } = useApp(), [cut, setCut] = useState<'all' | 'circuit' | 'zone'>('all');
  const q = useGet('/storm-events/{storm_id}/materials', { params: { storm_id: storm } });
  const list = useGet('/setup/materials', { enabled: can('setup.read') });
  const prices = new Map((list.data?.materials ?? []).map((m) => [m.code, m.unit_cost ?? null]));
  return <Loaded query={q} what="materials">{(d) => {
    const parts: [string, string | null, Line[]][] = cut === 'all' ? [['all', null, d.totals]] : cut === 'circuit' ? d.by_circuit.map((c) => [c.circuit ?? '-', c.circuit ?? 'No feeder named', c.materials]) : d.by_zone.map((z) => [z.zone_id ?? '-', z.zone_name ?? 'Outside every patrol zone', z.materials]);
    const sum = sumOf(d.totals, prices);
    return <div className="flex flex-col gap-gutter-sm">
      <Table title="Materials Named in Reports" right={<span className="flex items-center gap-gutter-md">{d.reports_with_materials} OF {d.reports} REPORTS<span role="group" aria-label="Group by" className="flex gap-gutter-xs">{CUTS.map(([k, text]) => <Button key={k} small aria-pressed={cut === k} kind={cut === k ? 'dark' : 'plain'} onClick={() => setCut(k)}>{text}</Button>)}</span></span>}
        head={['Material', 'Amount', 'Reports', 'Price each', 'Cost']}>
        {parts.map(([key, name, lines]) => <Fragment key={key}>
          {name && <tr className="bg-light-surface-container-low"><th scope="rowgroup" colSpan={5} className="px-gutter-md py-gutter-xs font-label text-label-lg">{name}</th></tr>}
          {lines.map((l) => { const cost = costOf(l, prices), each = prices.get(l.code); return <tr key={l.code}><Name main={l.name ?? l.code} sub={l.name ? l.code : 'Not in the catalog'} />
            <td className={TD}>{amount(l)}{l.unquantified > 0 && l.quantity > 0 && <span className="block text-mono-sm text-light-on-surface-variant">+ {l.unquantified} with no amount</span>}</td><td className={TD}>{l.reports}</td>
            <td className={TD}>{each == null ? <Quiet>Not priced</Quiet> : dollars(each)}</td><td className={TD}>{cost === null ? <Quiet>–</Quiet> : l.quantity ? dollars(cost) : <Quiet>–</Quiet>}</td></tr>; })}
        </Fragment>)}
        {!d.totals.length && <tr><td colSpan={5} className="p-gutter-md font-body text-body-sm text-light-on-surface-variant">No report in this storm names a material.</td></tr>}
      </Table>
      {d.totals.length > 0 && <p className="font-body text-body-md">{sum.total > 0 ? `At least ${dollars(sum.total)} of materials.` : 'No cost can be worked out.'}{(sum.unpriced > 0 || sum.vague > 0) && ` Left out: ${[sum.unpriced > 0 && `${sum.unpriced} with no price in the catalog`, sum.vague > 0 && `${sum.vague} that some reports named without an amount`].filter(Boolean).join(', and ')}.`}</p>}
      <p className="font-body text-body-sm text-light-on-surface-variant">Added up from what scouters said, not from stock records.</p>
    </div>;
  }}</Loaded>;
}
const Quiet = ({ children }: { children: string }) => <span className="font-body text-body-sm text-light-on-surface-variant">{children}</span>;

const Name = ({ main, sub }: { main: string; sub: string }) => <td className="px-gutter-md py-gutter-sm"><div className="font-title text-title-md">{main}</div><div className="font-mono text-mono-sm text-light-on-surface-variant">{sub}</div></td>;

function Table({ title, right, head, children }: { title: string; right: React.ReactNode; head: string[]; children: React.ReactNode }) {
  return (
    <Card label={title} className="overflow-hidden">
      <header className="px-gutter-md py-gutter-sm bg-light-surface-container-low border-b border-light-outline-variant flex items-center justify-between gap-gutter-sm">
        <h2 className="font-headline text-title-md">{title}</h2><div className="font-mono text-mono-sm text-light-on-surface-variant tabular-nums">{right}</div>
      </header>
      <div className="overflow-x-auto"><table className="w-full text-left border-collapse">
        <thead><tr className="border-b border-light-outline-variant bg-light-surface-container-low">{head.map((h, i) => <th key={h} className={cx(TH, i > 0 && 'text-right')}>{h}</th>)}</tr></thead>
        <tbody className="divide-y divide-light-outline-variant">{children}</tbody>
      </table></div>
    </Card>
  );
}

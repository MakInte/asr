import { useMemo, useState } from 'react';
import { useCrews } from '../api/crews.ts';
import { useGet } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { ago, clockZone, faultName, words, zoneName } from '../lib/format.ts';
import { CREW_STATUS, isReady, type CrewStatus, type CrewView } from '../lib/crews.ts';
import { Badge, Button, Card, cx, ErrorNote, Icon, Loading, NoData, Segments, Stat } from '../ui/kit.tsx';
import { LiveChip, Page } from '../ui/shell.tsx';
import { EditMembers, NewCrew } from './crew-edit.tsx';
import { DispatchDialog, FaultPicker } from './dispatch.tsx';
import { MessageDialog } from './message.tsx';

type Shift = 'A' | 'B' | 'C';
const SHIFTS: Record<Shift, [number, number]> = { A: [0, 12], B: [6, 18], C: [18, 30] };
const hh = (h: number) => String(h % 24).padStart(2, '0');

/** The shift's latest start and end in local time: it began today, or yesterday if it hasn't begun yet. */
export function shiftWindow(shift: Shift, now: number): { from: Date; to: Date } {
  const [a, b] = SHIFTS[shift];
  const day = new Date(now); day.setHours(0, 0, 0, 0);
  const at = (h: number, d: number) => { const t = new Date(day); t.setDate(t.getDate() + d); t.setHours(h); return t; };
  const d = at(a, 0).getTime() > now ? -1 : 0;
  return { from: at(a, d), to: at(b, d) };
}
const currentShift = (now: number): Shift => { const h = new Date(now).getHours(); return h >= 18 || h < 6 ? 'C' : 'B'; };

export default function CrewsScreen() {
  const { can, now, storm } = useApp();
  const { views, crews, roster, names } = useCrews();
  const [making, setMaking] = useState(false);
  const [shift, setShift] = useState<Shift>(() => currentShift(Date.now()));
  const [filter, setFilter] = useState<'all' | CrewStatus>('all');
  const [picked, pick] = useState<string | null>(null);
  const minute = Math.floor(now / 300_000);
  const win = useMemo(() => { const w = shiftWindow(shift, now); return { from: w.from.toISOString(), to: new Date(Math.min(w.to.getTime(), Math.ceil(now / 300_000) * 300_000)).toISOString() }; }, [shift, minute]);
  const stats = useGet('/roster/stats', { query: win, enabled: can('roster.read'), keep: true });
  const fleet = useGet('/fleet', { enabled: can('kpi.read') });
  const hours = useMemo(() => new Map((stats.data?.scouters ?? []).map((s) => [s.user_id, s.on_shift_s / 3600])), [stats.data]);
  const crewHours = (v: CrewView) => Math.max(0, ...v.crew.members.map((m) => hours.get(m.user_id) ?? 0));
  const length = SHIFTS[shift][1] - SHIFTS[shift][0];
  const rows = views.filter((v) => filter === 'all' || v.status === filter);
  const selected = views.find((v) => v.crew.id === picked) ?? rows[0] ?? null;
  const on = views.filter((v) => v.status !== 'off');
  const busy = views.filter((v) => v.status === 'dispatched' || v.status === 'clearing');
  const idle = views.filter((v) => v.status === 'idle');
  const f = fleet.data?.summary;
  const right = <>
    <span className="px-gutter-sm py-gutter-xs rounded bg-light-surface-container-low border border-light-outline-variant font-mono text-mono-sm"><span className="font-label text-label-sm text-light-on-surface-variant mr-gutter-sm">SHIFT {shift}</span>{hh(SHIFTS[shift][0])}:00–{hh(SHIFTS[shift][1])}:00</span>
    <span className="px-gutter-sm py-gutter-xs rounded bg-light-surface-container-low border border-light-outline-variant font-label text-label-sm text-light-on-surface-variant">CREWS READY <span className="font-mono text-mono-md text-light-secondary ml-gutter-xs tabular-nums">{views.filter(isReady).length} / {views.length}</span></span>
    <LiveChip />
  </>;
  if (crews.isPending || roster.isPending) return <Page title="Crew Roster" right={right}><Loading what="crews" /></Page>;
  return (
    <Page title="Crew Roster" right={right}>
      <ErrorNote error={crews.error ?? roster.error} />
      <section aria-label="Shift readiness" className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-gutter-md">
        <Stat label="On-shift crews" icon="groups" iconTone="text-light-secondary" value={`${on.length} / ${views.length}`} sub={roster.data ? `${roster.data.summary.on_shift} people on shift` : undefined} />
        <Stat label="Active dispatches" icon="local_shipping" tone="text-light-primary" value={busy.length} sub={busy.flatMap((v) => v.order!.flags.slice(0, 1).map((x) => faultName(x.id))).slice(0, 3).join(' · ') || 'None'} />
        <Stat label="Standby / idle" icon="schedule" tone="text-light-secondary" value={idle.length} sub={idle.map((v) => v.crew.name).slice(0, 3).join(' · ') || 'None'} />
        <Stat label="Phones reporting" icon="build" tone="text-light-tertiary" value={f?.devices ? `${Math.round(((f.devices - f.stale) / f.devices) * 100)}%` : '—'} sub={f ? `${f.stale} silent · ${f.low_battery} low battery` : can('kpi.read') ? 'No phones enrolled' : 'Your role can’t see phone health'} title="Phones heard from recently. The server keeps no vehicle records." />
      </section>
      <Card label="Roster filters" className="px-gutter-md py-gutter-sm flex flex-wrap items-center justify-between gap-gutter-md">
        <div className="flex items-center gap-gutter-sm flex-wrap">
          <span className="font-label text-label-sm text-light-on-surface-variant uppercase">Shift window</span>
          <div role="group" aria-label="Shift window" className="flex items-center gap-gutter-xs bg-light-surface-container-low p-gutter-xs rounded border border-light-outline-variant">
            {(Object.keys(SHIFTS) as Shift[]).map((s) => <button key={s} type="button" aria-pressed={s === shift} onClick={() => setShift(s)} className={cx('px-gutter-sm py-gutter-xs rounded-sm font-mono text-mono-sm tabular-nums tr', s === shift ? 'bg-light-tertiary text-light-on-tertiary' : 'bg-light-surface-container-lowest')}>Shift {s} · {hh(SHIFTS[s][0])}–{hh(SHIFTS[s][1])}</button>)}
          </div>
        </div>
        <div className="flex items-center gap-gutter-sm flex-wrap">
          <span className="font-label text-label-sm text-light-on-surface-variant uppercase">Status</span>
          <Segments label="Filter crews by status" value={filter} onChange={setFilter} options={[['all', `All (${views.length})`], ['idle', 'Idle'], ['dispatched', 'Dispatched'], ['patrol', 'Patrol'], ['clearing', 'Clearing']]} />
        </div>
      </Card>
      <div className="grid grid-cols-1 lg:grid-cols-12 gap-gutter-md flex-1">
        <Card labelledBy="roster" className="lg:col-span-8 overflow-hidden flex flex-col">
          <header className="px-gutter-md py-gutter-sm bg-light-surface-container-low border-b border-light-outline-variant flex items-center justify-between gap-gutter-sm">
            <div className="flex items-center gap-gutter-xs"><Icon name="badge" className="text-title-md text-light-tertiary" /><h2 id="roster" className="font-headline text-title-md">Field Crew Roster</h2></div>
            <span className="flex items-center gap-gutter-sm font-mono text-mono-sm text-light-on-surface-variant tabular-nums">{on.length} UNITS ACTIVE{can('crew.manage') && <Button small icon="add" onClick={() => setMaking(true)}>New crew</Button>}</span>
          </header>
          <div className="overflow-x-auto flex-1">
            <table className="w-full text-left border-collapse">
              <thead><tr className="border-b border-light-outline-variant bg-light-surface-container-low">{['Crew & lead', 'Status', 'Work function', 'Assignment / staging', 'Shift hrs'].map((h, i) => <th key={h} className={cx('px-gutter-md py-gutter-sm font-label text-label-sm text-light-on-surface-variant uppercase', i === 4 && 'text-right')}>{h}</th>)}</tr></thead>
              <tbody className="divide-y divide-light-outline-variant">
                {rows.map((v) => <Row key={v.crew.id} v={v} on={v.crew.id === selected?.crew.id} hours={crewHours(v)} length={length} onPick={() => pick(v.crew.id)} />)}
                {!rows.length && <tr><td colSpan={5} className="p-gutter-md font-body text-body-sm text-light-on-surface-variant">{views.length ? 'No crew has this status.' : `No crews${storm ? ` for ${storm.name}` : ''} yet.`}</td></tr>}
              </tbody>
            </table>
          </div>
        </Card>
        {selected && <Inspector key={selected.crew.id} v={selected} shift={shift} from={win.from} hours={crewHours(selected)} length={length} fleet={fleet.data?.devices ?? []} crewName={(id) => names.get(id) ?? 'another crew'} />}
      </div>
      {making && <NewCrew onClose={() => setMaking(false)} onMade={(c) => { setMaking(false); setFilter('all'); pick(c.id); }} />}
    </Page>
  );
}

const functions = (v: CrewView) => [...new Set([v.crew.work_function, ...v.members.flatMap((m) => m.work_functions)].filter((x): x is string => !!x))];
const ACT: Record<string, string> = { off_shift: 'Off shift', available: 'Available', reporting: 'Reporting', verifying: 'Checking a transcript', en_route: 'En route', on_job: 'On site', unavailable: 'Unavailable' };

function assignment(v: CrewView, hazardName: (c: string) => string): [string, string, string] {
  if (v.order) { const f = v.order.flags[0]; return [f ? `${faultName(f.id)} · ${hazardName(f.hazard_type)}` : 'Work order', v.status === 'clearing' ? 'Fixed · awaiting verify' : `${ACT[v.onShift.find((m) => m.state === 'on_job' || m.state === 'en_route')?.state ?? ''] ?? 'Assigned'}${v.order.etr ? ` · ETR ${clockZone(v.order.etr)}` : ''}`, v.status === 'clearing' ? 'text-light-on-surface-variant' : 'text-light-primary']; }
  if (v.zone) return [`${zoneName(v.zone.id)} · ${v.zone.name}`, 'Patrolling', 'text-warning'];
  if (v.status === 'off') return ['—', 'Nobody on shift', 'text-light-on-surface-variant'];
  return ['No assignment', v.place ? (v.stale ? 'Last position is old' : 'Ready · position known') : 'Ready · no position', 'text-light-secondary'];
}

function Row({ v, on, hours, length, onPick }: { v: CrewView; on: boolean; hours: number; length: number; onPick: () => void }) {
  const { hazardName } = useApp();
  const [text, tone] = CREW_STATUS[v.status];
  const [main, sub, subTone] = assignment(v, hazardName);
  const n = v.crew.members.length;
  return (
    <tr onClick={onPick} className={cx('cursor-pointer tr', on ? 'bg-light-surface-container-low' : 'hover:bg-light-surface-container-low')}>
      <td className="px-gutter-md py-gutter-sm"><button type="button" aria-pressed={on} onClick={onPick} className="font-title text-title-md text-left">{v.crew.name}</button><div className="font-body text-body-sm text-light-on-surface-variant">{v.lead ?? 'No lead'} · {n} {n === 1 ? 'person' : 'people'}</div></td>
      <td className="px-gutter-md py-gutter-sm"><Badge tone={tone}>{text}</Badge></td>
      <td className="px-gutter-md py-gutter-sm"><div className="font-body text-body-md">{functions(v).map(words).slice(0, 2).join(', ') || 'Not set'}</div><div className="font-mono text-mono-sm text-light-on-surface-variant">{v.crew.mutual_aid ? 'Mutual aid' : 'Own crew'}</div></td>
      <td className="px-gutter-md py-gutter-sm"><div className="font-body text-body-md">{main}</div><div className={cx('font-mono text-mono-sm', subTone)}>{sub}</div></td>
      <td className="px-gutter-md py-gutter-sm text-right font-mono text-mono-md tabular-nums whitespace-nowrap">{hours.toFixed(1)} / {length}h</td>
    </tr>
  );
}

function Inspector({ v, shift, from, hours, length, fleet, crewName }: { crewName: (id: string) => string; v: CrewView; shift: Shift; from: string; hours: number; length: number; fleet: { user_id: string; battery?: { pct?: number } | null }[] }) {
  const { can, now } = useApp();
  const [picking, setPicking] = useState(false);
  const [fault, setFault] = useState<string | null>(null);
  const [writing, setWriting] = useState(false), [editing, setEditing] = useState(false);
  const [text, tone] = CREW_STATUS[v.status];
  const share = Math.min(1, hours / length);
  const h3 = 'font-label text-label-sm text-light-on-surface-variant uppercase mb-2';
  return (
    <aside aria-label="Resource inspector" className="lg:col-span-4 rounded bg-light-surface-container-lowest border border-light-outline-variant p-gutter-md flex flex-col gap-gutter-md">
      <div className="pb-gutter-sm border-b border-light-outline-variant">
        <div className="flex items-center justify-between"><span className="font-mono text-mono-sm text-light-on-surface-variant uppercase">Resource inspector</span><Badge tone={tone}>{text}</Badge></div>
        <h2 className="font-headline text-headline-md mt-gutter-xs">{[v.crew.name, v.lead].filter(Boolean).join(' · ')}</h2>
        <p className="font-body text-body-sm text-light-on-surface-variant">{functions(v).map(words).join(' · ') || 'No work function set'}</p>
      </div>
      <div className="p-gutter-sm rounded bg-light-surface-container-low border border-light-outline-variant">
        <div className="flex items-center justify-between"><span className="font-label text-label-sm text-light-on-surface-variant uppercase">Shift {shift} hours on duty</span><span className="font-mono text-mono-md tabular-nums">{hours.toFixed(1)}h / {length.toFixed(1)}h</span></div>
        <div role="meter" aria-label="Hours on duty" aria-valuemin={0} aria-valuemax={length} aria-valuenow={Number(hours.toFixed(1))} className="my-gutter-xs h-1.5 rounded-sm border border-light-outline-variant bg-light-surface-container overflow-hidden"><div className={cx('h-full', share > 0.85 ? 'bg-light-primary' : 'bg-light-secondary')} style={{ width: `${share * 100}%` }} /></div>
        <div className="flex items-center justify-between font-mono text-mono-sm text-light-on-surface-variant tabular-nums"><span>{clockZone(from)} IN</span><span>{clockZone(new Date(Date.parse(from) + length * 3_600_000))} OUT</span></div>
      </div>
      <div>
        <div className="flex items-start justify-between"><h3 className={h3}>People and phones</h3>{can('crew.manage') && <Button small icon="edit" onClick={() => setEditing(true)}>Edit members</Button>}</div>
        <ul className="p-gutter-sm rounded bg-light-surface-container-low border border-light-outline-variant space-y-2">
          {v.crew.members.map((m) => {
            const s = v.members.find((x) => x.user_id === m.user_id);
            const battery = s?.battery ?? fleet.find((d) => d.user_id === m.user_id)?.battery?.pct;
            return <li key={m.user_id} className="flex items-center justify-between gap-gutter-sm"><div><p className="font-title text-body-md">{m.display_name ?? 'Unnamed'}{m.lead && ' (lead)'}</p><p className="font-body text-body-sm text-light-on-surface-variant">{ACT[s?.state ?? 'off_shift']}{s?.last_fix_at && ` · position ${ago(s.last_fix_at, now)} old`}</p></div>{battery != null && <span className={cx('font-mono text-mono-sm tabular-nums whitespace-nowrap', battery < 20 ? 'text-light-primary' : 'text-light-secondary')}>PHONE {battery}%</span>}</li>;
          })}
          {!v.crew.members.length && <li className="font-body text-body-sm text-light-on-surface-variant">Nobody is on this crew.</li>}
        </ul>
      </div>
      <div><h3 className={h3}>Vehicle &amp; specialized gear</h3><NoData>Not recorded. This server keeps no vehicle, gear or fuel data.</NoData></div>
      <div><h3 className={h3}>Work functions</h3><div className="flex flex-wrap gap-gutter-xs">{functions(v).map((x) => <span key={x} className="px-gutter-sm py-gutter-xs rounded-sm bg-light-surface-container-low border border-light-outline-variant font-mono text-mono-sm">{words(x)}</span>)}{!functions(v).length && <span className="font-body text-body-sm text-light-on-surface-variant">None set.</span>}</div></div>
      <div className="mt-auto pt-gutter-sm border-t border-light-outline-variant flex flex-col gap-gutter-xs">
        <p className="font-body text-body-sm text-light-on-surface-variant">Status comes from the crew’s phones, work orders and patrol zones, so it can’t be set by hand.</p>
        {can('message.send') && <Button icon="mail" onClick={() => setWriting(true)} disabled={!v.crew.members.length}>Message this crew</Button>}
        {can('work_order.manage') && <Button kind="primary" icon="send" onClick={() => setPicking(true)}>Assign to fault queue</Button>}
      </div>
      {picking && <FaultPicker title={`Assign ${v.crew.name}`} near={v.place} onClose={() => setPicking(false)} onPick={(id) => { setPicking(false); setFault(id); }} />}
      {fault && <DispatchDialog faultId={fault} crewId={v.crew.id} onClose={() => setFault(null)} />}
      {editing && <EditMembers crew={v.crew} crewName={crewName} onClose={() => setEditing(false)} />}
      {writing && <MessageDialog to={{ crew_id: v.crew.id }} name={v.crew.name} onClose={() => setWriting(false)} />}
    </aside>
  );
}

import { useEffect, useMemo, useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { useCrews } from '../api/crews.ts';
import { isProblem, useGet, useSend } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { CREW_STATUS, type CrewStatus } from '../lib/crews.ts';
import { bandOf, clockZone, distance, duration, faultName, metersBetween, orderPriority, reportName, STATUS_LABEL, words } from '../lib/format.ts';
import { Badge, Button, cx, Dialog, ErrorNote, Icon, Input, Loaded, NoData, Segments, type Tone } from '../ui/kit.tsx';

export const BAND_TONE: Record<string, Tone> = { critical: 'error', elevated: 'warning', advisory: 'info' };
type Etr = '1' | '2' | '4' | 'custom' | 'none';
const ORDER: CrewStatus[] = ['idle', 'patrol', 'clearing', 'dispatched', 'off'];
const DOTS = ['text-light-primary', 'text-warning', 'text-light-tertiary'];
const localInput = (t: number) => { const d = new Date(t - new Date(t).getTimezoneOffset() * 60_000); return d.toISOString().slice(0, 16); };

/** Sends a crew to a fault: a new work order, or another crew on the order it already has. */
export function DispatchDialog({ faultId, crewId, onClose }: { faultId: string; crewId?: string; onClose: () => void }) {
  const { can, hazardName, storm } = useApp();
  const fault = useGet('/hazard-flags/{fid}', { params: { fid: faultId } });
  const priority = useGet('/hazard-flags/{fid}/priority', { params: { fid: faultId }, enabled: can('triage.read') });
  const candidates = useGet('/hazard-flags/{fid}/candidates', { params: { fid: faultId }, query: { limit: 20 }, enabled: can('recommend.read') });
  const orders = useGet('/work-orders', { query: { flag_id: faultId } });
  const { views, crews } = useCrews();
  useEffect(() => { void crews.refetch(); }, []); // the crew list is only polled, so read it anew for this choice
  const current = orders.data?.work_orders.find((o) => o.status === 'open' || o.status === 'assigned' || o.status === 'in_progress') ?? null;
  const [chosen, choose] = useState<string | null>(crewId ?? null);
  const [etr, setEtr] = useState<Etr>('2');
  const [custom, setCustom] = useState(() => localInput(Date.now() + 3 * 3_600_000));
  const [note, setNote] = useState('');

  // A crew's travel time is its nearest member's.
  const travel = useMemo(() => {
    const m = new Map<string, Schemas['Candidate']>();
    for (const c of candidates.data?.candidates ?? []) for (const crew of c.crews as { id?: string }[]) {
      const had = crew.id ? m.get(crew.id) : undefined;
      if (crew.id && (!had || (c.eta_s ?? Infinity) < (had.eta_s ?? Infinity))) m.set(crew.id, c);
    }
    return m;
  }, [candidates.data]);
  const rows = useMemo(() => views.slice().sort((a, b) =>
    ORDER.indexOf(a.status) - ORDER.indexOf(b.status) || (travel.get(a.crew.id)?.eta_s ?? Infinity) - (travel.get(b.crew.id)?.eta_s ?? Infinity)), [views, travel]);
  const pickedId = chosen ?? rows.find((r) => r.status !== 'off' && r.crew.id !== current?.crew_id)?.crew.id ?? null;
  const picked = views.find((v) => v.crew.id === pickedId);
  const etrAt = etr === 'none' ? null : etr === 'custom' ? (custom ? new Date(custom).toISOString() : null) : new Date(Date.now() + Number(etr) * 3_600_000).toISOString();

  const send = useSend(async () => {
    const body = { crew_id: pickedId, etr: etrAt, note: note.trim() || null };
    if (current) return apiSend<Schemas['WorkOrder']>('PATCH', `/work-orders/${current.id}`, { ...body, etr: etrAt ?? undefined, note: body.note ?? undefined }, { ifMatch: current.version });
    return apiSend<Schemas['WorkOrder']>('POST', '/work-orders', { ...body, flag_ids: [faultId], storm_event_id: storm?.status === 'active' ? storm.id : null, priority: orderPriority(priority.data?.score) });
  }, ['/work-orders', '/queue', '/attention', '/hazard-flags', '/crews', '/storm-events'], onClose);
  const conflict = isProblem(send.error, 'version_conflict');

  return (
    <Dialog title={`${current?.crew_id ? 'Reassign' : 'Dispatch Crew to'} ${faultName(faultId)}`} onClose={onClose}
      sub={fault.data && <span className="flex items-center gap-gutter-sm">{hazardName(fault.data.hazard_type)} · {STATUS_LABEL[fault.data.status]}{fault.data.report_id && ` · ${reportName(fault.data.report_id)}`}<Badge tone={BAND_TONE[bandOf(fault.data.severity)]!}>{fault.data.severity}</Badge></span>}
      footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" icon="send" disabled={!picked || send.isPending || orders.isPending} onClick={() => send.mutate(undefined)}>{send.isPending ? 'Sending…' : `Confirm Dispatch${picked ? ` · ${picked.crew.name}` : ''}`}</Button></>}>
      {can('triage.read') && <section aria-label="Priority score" className="rounded bg-light-surface-container-low border border-light-outline-variant p-gutter-md">
        <Loaded query={priority} what="the priority">{(p) => <>
          <header className="flex items-center justify-between pb-gutter-sm border-b border-light-outline-variant"><h3 className="flex items-center gap-gutter-sm font-label text-label-lg uppercase"><Icon name="analytics" className="text-title-md text-light-primary" />Priority score breakdown</h3><span className="font-mono text-mono-md text-light-on-surface-variant"><strong className="font-headline text-headline-md text-light-primary tabular-nums">P{Math.round(p.score)}</strong> / 100</span></header>
          <ul className="mt-gutter-sm space-y-2">{p.reasons.map((r, i) => <li key={r.factor} className="flex items-center justify-between gap-gutter-sm font-body text-body-md"><span className="flex items-center gap-gutter-sm"><span className={cx('w-1.5 h-1.5 rounded-full bg-current', DOTS[i % 3])} />{r.detail || words(r.factor)}</span><span className={cx('font-mono text-mono-md tabular-nums whitespace-nowrap', DOTS[i % 3])}>+{Math.round(r.points)} pts</span></li>)}</ul>
          {p.missing.length > 0 && <p className="mt-gutter-sm font-body text-body-sm text-light-on-surface-variant">Scored without: {p.missing.map((m) => words(m).toLowerCase()).join(', ')}.</p>}
        </>}</Loaded>
      </section>}
      <fieldset className="flex flex-col gap-gutter-sm">
        <div className="flex items-center justify-between"><legend className="font-label text-label-lg uppercase">Assign field crew</legend><span className="font-mono text-mono-sm text-light-on-surface-variant">{rows.length} CREWS</span></div>
        {!rows.length && <Loaded query={crews} what="crews">{() => <NoData>No crews{storm ? ` for ${storm.name}` : ''} yet. A supervisor or administrator sets crews up before a fault can be sent to one.</NoData>}</Loaded>}
        <div className="flex flex-col gap-gutter-sm max-h-72 overflow-y-auto p-px">
          {rows.map((v) => {
            const t = travel.get(v.crew.id), on = v.crew.id === pickedId, [text, tone] = CREW_STATUS[v.status], here = v.crew.id === current?.crew_id;
            return (
              <label key={v.crew.id} className={cx('flex items-center gap-gutter-md px-gutter-md py-gutter-sm rounded border cursor-pointer tr', on ? 'border-light-primary bg-light-surface-container-low' : 'border-light-outline-variant hover:bg-light-surface-container-low')}>
                <input type="radio" name="crew" className="accent-light-primary w-4 h-4" checked={on} onChange={() => choose(v.crew.id)} />
                <span className="flex-1 min-w-0"><span className="flex items-center gap-gutter-sm font-title text-title-md">{v.crew.name}<Badge tone={tone}>{text}</Badge>{here && <Badge tone="teal">Has this fault</Badge>}</span>
                  <span className="block font-body text-body-sm text-light-on-surface-variant">{[v.crew.work_function && words(v.crew.work_function), v.lead, v.zone?.name].filter(Boolean).join(' · ')}</span></span>
                <span className="text-right font-mono text-mono-md tabular-nums">{t?.eta_s != null ? <>ETA {duration(t.eta_s)}{t.approximate && '~'}</> : <span className="text-light-on-surface-variant">No ETA</span>}<br /><span className="text-light-on-surface-variant">{t?.distance_m != null ? distance(t.distance_m) : v.status === 'off' ? 'Off shift' : 'No position'}</span></span>
              </label>
            );
          })}
        </div>
        <ErrorNote error={candidates.error} />
        {candidates.data?.routing === 'estimate' && <p className="font-body text-body-sm text-light-on-surface-variant">Travel times are straight-line estimates; no road routing is installed.</p>}
      </fieldset>
      <div className="grid grid-cols-1 sm:grid-cols-2 gap-gutter-lg">
        <div className="flex flex-col gap-gutter-sm">
          <span className="font-label text-label-lg uppercase">Estimated restore (ETR)</span>
          <Segments label="Estimated restore" value={etr} onChange={setEtr} options={[['1', '1h'], ['2', '2h'], ['4', '4h'], ['custom', 'Custom'], ['none', 'None']]} />
          {etr === 'custom' && <Input type="datetime-local" aria-label="Custom restore time" value={custom} min={localInput(Date.now())} onChange={(e) => setCustom(e.target.value)} />}
        </div>
        <label className="flex flex-col gap-gutter-sm font-label text-label-lg uppercase">Dispatch note
          <textarea value={note} onChange={(e) => setNote(e.target.value)} maxLength={1000} rows={2} placeholder="What the crew should know first" className="normal-case rounded border border-light-outline-variant px-gutter-sm py-gutter-xs font-body text-body-md placeholder:text-light-on-surface-variant" />
        </label>
      </div>
      {picked && <p className="flex items-center gap-gutter-sm rounded border border-light-secondary bg-light-secondary-container/30 p-gutter-sm font-body text-body-md"><Icon name="info" className="text-title-md text-light-secondary" /><span>{picked.crew.name} gets {faultName(faultId)}{etrAt ? `, to restore by ${clockZone(etrAt)}` : ' with no restore time'}. The fault moves to Assigned.</span></p>}
      <ErrorNote error={send.error} onRetry={conflict ? () => { send.reset(); void orders.refetch(); } : undefined} />
    </Dialog>
  );
}

/** Picks an open fault: nearest to a crew first, or by priority. */
export function FaultPicker({ title, near, onPick, onClose, exclude }: { title: string; near?: { lat: number; lon: number } | null; onPick: (id: string) => void; onClose: () => void; exclude?: string }) {
  const { storm, hazardName } = useApp();
  const [q, setQ] = useState('');
  const queue = useGet('/queue', { query: { ...(storm ? { storm_event_id: storm.id } : {}), limit: 200 } });
  const rows = (queue.data?.flags ?? []).filter((f) => f.id !== exclude && `${faultName(f.id)} ${f.id} ${hazardName(f.hazard_type)} ${f.note ?? ''}`.toLowerCase().includes(q.trim().toLowerCase()));
  return (
    <Dialog title={title} icon="search" onClose={onClose} sub="Pick an open fault">
      <Input type="search" aria-label="Search faults" autoFocus placeholder="Search by number, kind or note" value={q} onChange={(e) => setQ(e.target.value)} />
      <Loaded query={queue} what="faults">{() => (
        <ul className="flex flex-col gap-gutter-xs max-h-96 overflow-y-auto">
          {rows.slice(0, 50).map((f) => <li key={f.id}><button type="button" onClick={() => onPick(f.id)} className="w-full text-left flex items-center justify-between gap-gutter-sm px-gutter-md py-gutter-sm rounded border border-light-outline-variant hover:bg-light-surface-container-low tr">
            <span><span className="font-title text-title-md block">{hazardName(f.hazard_type)}</span><span className="font-mono text-mono-sm text-light-on-surface-variant">{faultName(f.id)} · {STATUS_LABEL[f.status]}{near && ` · ${distance(metersBetween([near.lon, near.lat], f.point.coordinates as number[]))}`}</span></span>
            <span className="flex items-center gap-gutter-sm"><span className="font-mono text-mono-sm tabular-nums">P{Math.round(f.priority.score)}</span><Badge tone={BAND_TONE[bandOf(f.severity)]!}>{f.severity}</Badge></span></button></li>)}
          {!rows.length && <li className="font-body text-body-md text-light-on-surface-variant p-gutter-md">No open fault matches.</li>}
        </ul>)}</Loaded>
    </Dialog>
  );
}

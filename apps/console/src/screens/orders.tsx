import { useMemo, useState } from 'react';
import { apiSend, buildPath, type Schemas } from '../api/client.ts';
import { useCrews } from '../api/crews.ts';
import { download, useGet, useSend } from '../api/hooks.ts';
import { FAULT_QUERIES, usePeople } from '../api/people.ts';
import { useApp } from '../app.tsx';
import { ago, clockZone, duration, faultName, full, orderName, words } from '../lib/format.ts';
import { Link, navigate, setQuery, useLocation } from '../lib/router.tsx';
import { boundsOf, MapView, type LonLat } from '../map/map-view.tsx';
import { SeverityBadge, StatusBadge } from '../ui/fault-bits.tsx';
import { Check, Confirm, Field, fromLocal, Table, TextArea, toLocal } from '../ui/forms.tsx';
import { Badge, Button, Card, CardHeader, Dialog, ErrorNote, Input, Loaded, Mono, Select, type Tone } from '../ui/kit.tsx';
import { Page } from '../ui/shell.tsx';

type Order = Schemas['WorkOrder'];
type Status = Order['status'];
const TONE: Record<Status, Tone> = { open: 'warning', assigned: 'error', in_progress: 'error', complete: 'success', cancelled: 'info' };
/** The server's own moves (operations.py). `manage` ones need a supervisor. */
const MOVES: Record<Status, [Status, string][]> = {
  open: [['cancelled', 'Cancel it']], assigned: [['in_progress', 'Work started'], ['open', 'Take it off the crew'], ['cancelled', 'Cancel it']],
  in_progress: [['complete', 'Complete'], ['assigned', 'Back to assigned'], ['cancelled', 'Cancel it']], complete: [], cancelled: [],
};
const PAD = { top: 60, right: 60, bottom: 60, left: 60 };
const DONE: Status[] = ['complete', 'cancelled'];
const REFETCH = [...FAULT_QUERIES, '/crews', '/digest'];

function Etr({ o }: { o: Order }) {
  const { now } = useApp();
  if (!o.etr) return <span className="text-light-on-surface-variant">Not set</span>;
  const left = (Date.parse(o.etr) - now) / 1000, over = left < 0 && !DONE.includes(o.status);
  return <span title={full(o.etr)} className={over ? 'text-light-error' : ''}>{clockZone(o.etr)}{!DONE.includes(o.status) && ` (${over ? `${duration(-left)} late` : `in ${duration(left)}`})`}</span>;
}

export default function OrdersScreen({ id }: { id?: string }) { return id ? <Detail id={id} /> : <List />; }

function List() {
  const { storm, can } = useApp();
  const { query } = useLocation();
  const { names } = useCrews();
  const status = (query.get('status') ?? 'live') as Status | 'all' | 'live', crew = query.get('crew') ?? '';
  const orders = useGet('/work-orders', { query: { storm_event_id: storm?.id, crew_id: crew || undefined, status: status === 'all' || status === 'live' ? undefined : status }, keep: true });
  const [making, setMaking] = useState(false);
  return (
    <Page title="Work orders">
      <Card label="Work orders">
        <CardHeader title="Work orders" icon="assignment" right={can('work_order.manage') && <Button small kind="secondary" icon="add" onClick={() => setMaking(true)}>New work order</Button>} />
        <div className="flex flex-wrap items-end gap-gutter-sm">
          <Field label="Status"><Select value={status} onChange={(e) => setQuery({ status: e.target.value === 'live' ? null : e.target.value })}><option value="live">Not finished</option><option value="all">All</option>{Object.keys(MOVES).map((s) => <option key={s} value={s}>{words(s)}</option>)}</Select></Field>
          <Field label="Crew"><Select value={crew} onChange={(e) => setQuery({ crew: e.target.value })}><option value="">Any crew</option>{[...names].map(([id, n]) => <option key={id} value={id}>{n}</option>)}</Select></Field>
        </div>
        <Loaded query={orders} what="work orders">{({ work_orders }) => {
          const list = work_orders.filter((o) => (status as string) !== 'live' || !DONE.includes(o.status)).toSorted((a, b) => a.priority - b.priority || (a.etr ?? '~').localeCompare(b.etr ?? '~'));
          return <Table label="Work order list" head={['Order', 'Status', 'Priority', 'Crew', 'Restore time', 'Faults', 'Updated']} empty={!list.length && 'No work orders match.'}>{list.map((o) => (
            <tr key={o.id}>
              <td><Link to={`/orders/${o.id}`} className="font-mono text-mono-sm underline text-light-primary">{orderName(o.id)}</Link></td>
              <td><Badge tone={TONE[o.status]}>{words(o.status)}</Badge></td><td>{o.priority}</td>
              <td>{o.crew_id ? names.get(o.crew_id) ?? 'Another crew' : 'No crew yet'}</td><td><Etr o={o} /></td>
              <td>{o.flags.map((f) => `${faultName(f.id)} ${words(f.hazard_type).toLowerCase()}`).join(', ')}</td><td><Updated at={o.updated_at} /></td>
            </tr>))}</Table>;
        }}</Loaded>
      </Card>
      {making && <NewOrder onClose={() => setMaking(false)} />}
    </Page>
  );
}
const Updated = ({ at }: { at: string }) => { const { now } = useApp(); return <span title={full(at)}>{ago(at, now)}</span>; };

/** Open faults that no work order covers yet. */
function useFree() {
  const { storm } = useApp();
  const q = useGet('/queue', { query: { storm_event_id: storm?.id, limit: 200 } });
  return { q, free: (q.data?.flags ?? []).filter((f) => !f.work_order && ['reported', 'assigned', 'in_progress'].includes(f.status)) };
}
function PickFaults({ on, setOn }: { on: string[]; setOn: (ids: string[]) => void }) {
  const { hazardName } = useApp();
  const { q, free } = useFree();
  return <Loaded query={q} what="faults">{() => <fieldset className="flex flex-col gap-gutter-xs max-h-64 overflow-y-auto rounded border border-light-outline-variant p-gutter-sm"><legend className="font-label text-label-lg px-gutter-xs">Open faults with no work order</legend>
    {free.map((f) => <Check key={f.id} checked={on.includes(f.id)} onChange={(yes) => setOn(yes ? [...on, f.id] : on.filter((x) => x !== f.id))} label={<><Mono>{faultName(f.id)}</Mono> {hazardName(f.hazard_type)}, {f.severity}{f.note && <span className="text-light-on-surface-variant">: {f.note}</span>}</>} />)}
    {!free.length && <p className="font-body text-body-sm text-light-on-surface-variant">Every open fault has a work order.</p>}</fieldset>}</Loaded>;
}

function NewOrder({ onClose }: { onClose: () => void }) {
  const { storm } = useApp();
  const { names } = useCrews();
  const [on, setOn] = useState<string[]>([]);
  const [v, set] = useState({ crew: '', priority: '3', etr: '', note: '' });
  const make = useSend(() => apiSend<Order>('POST', '/work-orders', { flag_ids: on, storm_event_id: storm?.id ?? null, crew_id: v.crew || null, priority: Number(v.priority), etr: fromLocal(v.etr), note: v.note.trim() || null }), REFETCH, (o) => navigate(`/orders/${o.id}`));
  return (
    <Dialog title="New work order" icon="assignment" onClose={onClose} footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" disabled={!on.length || make.isPending} onClick={() => make.mutate(undefined)}>Create{on.length > 1 && ` for ${on.length} faults`}</Button></>}>
      <PickFaults on={on} setOn={setOn} />
      <div className="grid sm:grid-cols-3 gap-gutter-md">
        <Field label="Crew (optional)"><Select value={v.crew} onChange={(e) => set({ ...v, crew: e.target.value })}><option value="">Choose later</option>{[...names].map(([id, n]) => <option key={id} value={id}>{n}</option>)}</Select></Field>
        <Field label="Priority"><Priority value={v.priority} onChange={(priority) => set({ ...v, priority })} /></Field>
        <Field label="Restore time (optional)"><Input type="datetime-local" value={v.etr} onChange={(e) => set({ ...v, etr: e.target.value })} /></Field>
      </div>
      <Field label="Note (optional)"><TextArea maxLength={1000} value={v.note} onChange={(e) => set({ ...v, note: e.target.value })} /></Field>
      <ErrorNote error={make.error} />
    </Dialog>
  );
}
const Priority = ({ value, onChange }: { value: string; onChange: (v: string) => void }) => <Select value={value} onChange={(e) => onChange(e.target.value)}>{['1 (most urgent)', '2', '3', '4', '5 (least urgent)'].map((t) => <option key={t} value={t[0]}>{t}</option>)}</Select>;

function Detail({ id }: { id: string }) {
  const { can, hazardName } = useApp();
  const { names } = useCrews();
  const q = useGet('/work-orders/{wo_id}', { params: { wo_id: id } });
  const [dialog, setDialog] = useState<'edit' | 'faults' | 'pack' | Status | null>(null);
  const close = () => setDialog(null);
  return (
    <Page title={orderName(id)}>
      <Link to="/orders" className="self-start font-label text-label-lg underline text-light-primary">All work orders</Link>
      <Loaded query={q} what="the work order">{(o) => <>
        <div className="grid lg:grid-cols-2 gap-gutter-md items-start">
          <Card label="Order">
            <CardHeader title={orderName(id)} icon="assignment" right={<Badge tone={TONE[o.status]}>{words(o.status)}</Badge>} />
            <dl className="grid grid-cols-[max-content_1fr] gap-x-gutter-lg gap-y-gutter-xs font-body text-body-md [&>dt]:text-light-on-surface-variant">
              <dt>Crew</dt><dd>{o.crew_id ? names.get(o.crew_id) ?? 'Another crew' : 'No crew yet'}</dd><dt>Priority</dt><dd>{o.priority} of 5</dd><dt>Restore time</dt><dd><Etr o={o} /></dd>
              <dt>Note</dt><dd className="whitespace-pre-wrap">{o.note ?? 'None'}</dd><dt>Created</dt><dd>{full(o.created_at)}</dd>
            </dl>
            <div className="flex flex-wrap gap-gutter-sm">
              {can('work_order.manage') && !DONE.includes(o.status) && <><Button kind="primary" icon="edit" onClick={() => setDialog('edit')}>Change</Button><Button icon="add" onClick={() => setDialog('faults')}>Add faults</Button></>}
              {can('work_order.manage') && MOVES[o.status].map(([to, label]) => <Button key={to} onClick={() => setDialog(to)}>{label}</Button>)}
              {can('evidence.export') && <Button icon="download" onClick={() => setDialog('pack')}>Evidence pack</Button>}
            </div>
          </Card>
          <Card label="Faults on this order">
            <CardHeader title="Faults" icon="bolt" right={`${o.flags.length}`} />
            <FaultMap flags={o.flags} />
            <ul className="divide-y divide-light-outline-variant">{o.flags.map((f) => <li key={f.id} className="py-gutter-xs flex items-center gap-gutter-sm font-body text-body-md"><Link to={`/?fault=${f.id}`} className="font-mono text-mono-sm underline text-light-primary">{faultName(f.id)}</Link><span className="flex-1">{hazardName(f.hazard_type)}</span><SeverityBadge severity={f.severity as never} /><StatusBadge status={f.status as never} /></li>)}</ul>
          </Card>
        </div>
        <History o={o} />
        {dialog === 'edit' && <Edit o={o} onClose={close} />}
        {dialog === 'faults' && <AddFaults o={o} onClose={close} />}
        {dialog === 'pack' && <Pack o={o} onClose={close} />}
        {dialog && dialog in MOVES && <Move o={o} to={dialog as Status} label={MOVES[o.status].find(([s]) => s === dialog)?.[1] ?? ''} onClose={close} />}
      </>}</Loaded>
    </Page>
  );
}

function FaultMap({ flags }: { flags: Order['flags'] }) {
  const points = flags.map((f) => f.point.coordinates as LonLat);
  const bounds = useMemo(() => boundsOf(points), [JSON.stringify(points)]);
  return <MapView label="Map of the order’s faults" className="h-56 rounded border border-light-outline-variant" on={{ feeders: true }} bounds={bounds} padding={PAD}
    markers={flags.map((f) => ({ id: f.id, at: f.point.coordinates as LonLat, node: <span className="px-gutter-xs rounded-sm bg-light-surface-container-lowest border border-light-outline font-mono text-mono-sm whitespace-nowrap">{faultName(f.id)}</span> }))} />;
}

const FIELD: Record<string, string> = { crew_id: 'Crew', etr: 'Restore time', status: 'Status', priority: 'Priority', note: 'Note', flag_ids: 'Faults added', reason: 'Reason' };
function History({ o }: { o: Order }) {
  const person = usePeople(), { names } = useCrews();
  const say = (k: string, v: unknown): string => (v == null || v === '' ? 'none' : Array.isArray(v) ? v.map((x) => say(k, x)).join(', ') : k === 'etr' ? full(String(v)) : k === 'crew_id' ? names.get(String(v)) ?? 'another crew' : k === 'status' ? words(String(v)) : /^flt_/.test(String(v)) ? faultName(String(v)) : String(v));
  // Every change is [before, after]; a first value has nothing before it.
  const change = (k: string, v: unknown) => { const [from, to] = v as [unknown, unknown]; return `${FIELD[k] ?? words(k)}: ${from == null ? say(k, to) : `${say(k, from)} → ${say(k, to)}`}`; };
  return (
    <Card label="History">
      <CardHeader title="History" icon="history" />
      <Table label="Changes to this order" head={['When', 'Who', 'What changed']} empty={!o.revisions?.length && 'No changes recorded.'}>{o.revisions?.toReversed().map((r) => (
        <tr key={r.version}><td className="whitespace-nowrap">{full(r.at)}</td><td>{person(r.actor)}</td><td>{Object.entries(r.changes).filter(([, v]) => Array.isArray(v) && (v[0] != null || v[1] != null)).map(([k, v]) => <p key={k}>{change(k, v)}</p>)}</td></tr>))}</Table>
    </Card>
  );
}

const patch = (o: Order, body: Record<string, unknown>) => apiSend<Order>('PATCH', `/work-orders/${o.id}`, body, { ifMatch: o.version });

function Edit({ o, onClose }: { o: Order; onClose: () => void }) {
  const { names } = useCrews();
  const [v, set] = useState({ crew: o.crew_id ?? '', priority: String(o.priority), etr: toLocal(o.etr), note: o.note ?? '', reason: '' });
  // Only what was changed is sent, so a field someone else set in the meantime isn't put back.
  const body = { ...(v.crew && v.crew !== o.crew_id ? { crew_id: v.crew } : {}), ...(Number(v.priority) !== o.priority ? { priority: Number(v.priority) } : {}), ...(v.etr !== toLocal(o.etr) ? (v.etr ? { etr: fromLocal(v.etr) } : { clear_etr: true }) : {}), ...(v.note !== (o.note ?? '') ? { note: v.note } : {}) };
  const save = useSend(() => patch(o, { ...body, ...(v.reason.trim() ? { reason: v.reason.trim() } : {}) }), REFETCH, onClose);
  return (
    <Dialog title="Change work order" icon="edit" sub={orderName(o.id)} onClose={onClose} footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" disabled={!Object.keys(body).length || save.isPending} onClick={() => save.mutate(undefined)}>Save</Button></>}>
      <div className="grid sm:grid-cols-3 gap-gutter-md">
        <Field label="Crew"><Select value={v.crew} onChange={(e) => set({ ...v, crew: e.target.value })}>{!o.crew_id && <option value="">No crew yet</option>}{[...names].map(([id, n]) => <option key={id} value={id}>{n}</option>)}</Select></Field>
        <Field label="Priority"><Priority value={v.priority} onChange={(priority) => set({ ...v, priority })} /></Field>
        <Field label="Restore time" hint="Empty: not set"><Input type="datetime-local" value={v.etr} onChange={(e) => set({ ...v, etr: e.target.value })} /></Field>
      </div>
      <Field label="Note"><TextArea maxLength={1000} value={v.note} onChange={(e) => set({ ...v, note: e.target.value })} /></Field>
      <Field label="Reason for the change (optional)"><Input maxLength={500} value={v.reason} onChange={(e) => set({ ...v, reason: e.target.value })} /></Field>
      <ErrorNote error={save.error} />
    </Dialog>
  );
}

function AddFaults({ o, onClose }: { o: Order; onClose: () => void }) {
  const [on, setOn] = useState<string[]>([]);
  const save = useSend(() => patch(o, { add_flag_ids: on }), REFETCH, onClose);
  return <Confirm title="Add faults" icon="add" sub={orderName(o.id)} action="Add" m={save} disabled={!on.length} onRun={() => save.mutate(undefined)} onClose={onClose}><PickFaults on={on} setOn={setOn} /></Confirm>;
}

function Move({ o, to, label, onClose }: { o: Order; to: Status; label: string; onClose: () => void }) {
  const [reason, setReason] = useState('');
  const save = useSend(() => patch(o, { status: to, ...(reason.trim() ? { reason: reason.trim() } : {}) }), REFETCH, onClose);
  return (
    <Confirm title={label} icon="assignment" sub={orderName(o.id)} action={label} m={save} onRun={() => save.mutate(undefined)} onClose={onClose}>
      <p className="font-body text-body-md">{to === 'cancelled' ? 'A cancelled work order can’t be opened again. Its faults keep their status.' : to === 'complete' ? 'A completed work order can’t be opened again. Its faults keep their status; each is closed out on its own.' : `The status changes from ${words(o.status).toLowerCase()} to ${words(to).toLowerCase()}.`}</p>
      <Field label="Reason (optional)"><Input maxLength={500} value={reason} onChange={(e) => setReason(e.target.value)} /></Field>
    </Confirm>
  );
}

function Pack({ o, onClose }: { o: Order; onClose: () => void }) {
  const get = useSend(() => download(buildPath('/work-orders/{wo_id}/evidence-pack', { wo_id: o.id }), `${orderName(o.id)}-evidence.zip`), [], onClose);
  return (
    <Confirm title="Evidence pack" icon="download" sub={orderName(o.id)} action="Download" m={get} onRun={() => get.mutate(undefined)} onClose={onClose}>
      <p className="font-body text-body-md">This includes audio and photos, and the download is recorded in the audit log.</p>
      <p className="font-body text-body-sm text-light-on-surface-variant">The zip file holds everything recorded about this work order, with signatures. Check it offline with the verifier tool; the console doesn’t verify it.</p>
    </Confirm>
  );
}

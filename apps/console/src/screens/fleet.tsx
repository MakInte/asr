import { useState } from 'react';
import { apiSend, type ApiProblem, type Schemas } from '../api/client.ts';
import { isProblem, useGet, useSend } from '../api/hooks.ts';
import { usePeople } from '../api/people.ts';
import { useApp } from '../app.tsx';
import { ago, duration, full } from '../lib/format.ts';
import { setQuery, useLocation } from '../lib/router.tsx';
import { Check, Confirm, Field, Table, TextArea } from '../ui/forms.tsx';
import { Badge, Button, Card, CardHeader, Dialog, ErrorNote, Loaded, Loading, Mono, Select, Stat, type Tone } from '../ui/kit.tsx';
import { LiveChip, Page } from '../ui/shell.tsx';

type Device = Schemas['ManagedDevice'];
type Reported = Schemas['FleetDevice'];
const STATUS: Record<Device['status'], [string, Tone]> = { live: ['Live', 'success'], revoked: ['Revoked', 'info'], wipe_pending: ['Wipe pending', 'warning'], wiped: ['Wiped', 'info'] };
const STALE = [[30, '30 minutes'], [60, '1 hour'], [240, '4 hours'], [1440, '1 day']] as const;

/** "4 recordings, 12 pieces" waiting on the phone, or null when it said nothing is. */
export function queueText(q: Reported['reported_queue'] | null | undefined): string | null {
  if (!q) return null;
  const n = (k: number | undefined, one: string, many = `${one}s`) => (k ? `${k} ${k === 1 ? one : many}` : '');
  return [n(q.sessions_pending, 'recording'), n(q.chunks_pending, 'audio piece'), n(q.revisions_pending, 'edit'), n(q.metrics_pending, 'metric')].filter(Boolean).join(', ') || 'Nothing waiting';
}

export default function FleetScreen() {
  const { can } = useApp();
  return <Page title="Phones" right={<LiveChip />}>{can('kpi.read') && <Health />}{can('device.read') && <Devices />}</Page>;
}

function Health() {
  const { now } = useApp();
  const [stale, setStale] = useState(60);
  const fleet = useGet('/fleet', { query: { stale_after_min: stale }, keep: true, refetchMs: 60_000 });
  return (
    <Card label="Fleet health">
      <CardHeader title="Fleet health" icon="monitoring" right={<label className="flex items-center gap-gutter-sm font-body text-body-md">Stale after<Select value={stale} onChange={(e) => setStale(Number(e.target.value))}>{STALE.map(([v, n]) => <option key={v} value={v}>{n}</option>)}</Select></label>} />
      <Loaded query={fleet} what="fleet health">{(f) => <>
        <div className="grid grid-cols-2 lg:grid-cols-4 gap-gutter-md">
          <Stat icon="devices" label="Phones" value={f.summary.devices} sub={f.summary.app_versions.map((v) => `${v.devices} on ${v.app_version}`).join(' · ')} /><Stat icon="wifi_off" label="Stale" value={f.summary.stale} sub={`Nothing heard for ${STALE.find(([v]) => v === stale)![1]}`} tone={f.summary.stale ? 'text-warning' : undefined} />
          <Stat icon="bolt" label="Low battery" value={f.summary.low_battery} sub="Under 20% and not charging" tone={f.summary.low_battery ? 'text-light-error' : undefined} /><Stat icon="upload" label="Uploading now" value={f.summary.sessions_receiving} sub="Recordings being received" />
        </div>
        <Table label="Fleet health by phone" head={['Person', 'Phone', 'App', 'Last upload', 'Battery', 'Waiting on the phone']} empty={!f.devices.length && 'No phones enrolled yet.'}>{f.devices.map((d) => (
          <tr key={d.device_id}><td className="font-label text-label-lg">{d.display_name ?? 'Unnamed'}</td><td>{d.model ?? 'Unknown'}<br /><Mono>Android SDK {d.os_sdk ?? '?'} · enrolled {full(d.enrolled_at)}</Mono></td><td className="font-mono text-mono-md">{d.app_version ?? 'Unknown'}</td>
            <td title={d.last_upload_at ? full(d.last_upload_at) : undefined}>{d.last_upload_at ? ago(d.last_upload_at, now) : 'Never'} {d.stale && <Badge tone="warning">Stale</Badge>}</td>
            <td>{d.battery ? <span className={d.battery.pct < 20 && !d.battery.charging ? 'text-light-error font-label' : undefined}>{d.battery.pct}%{d.battery.charging ? ', charging' : ''}</span> : 'Not reported'}</td>
            <td>{queueText(d.reported_queue) ?? 'Not reported'}{d.reported_queue && <><br /><Mono>{d.reported_queue.oldest_pending_age_s ? `oldest ${duration(d.reported_queue.oldest_pending_age_s)} · ` : ''}reported {full(d.reported_queue.reported_at)}</Mono></>}</td></tr>))}</Table>
        <p className="font-body text-body-sm text-light-on-surface-variant">What is waiting comes from each phone’s latest support ticket, so it may be old.</p>
      </>}</Loaded>
    </Card>
  );
}

function Devices() {
  const { query } = useLocation();
  const person = usePeople(), status = (query.get('status') ?? '') as Device['status'] | '', id = query.get('device');
  const devices = useGet('/devices', { query: { status: status || undefined }, keep: true });
  return (
    <Card label="Enrolled phones">
      <CardHeader title="Enrolled phones" icon="devices" right={<Select aria-label="Status" value={status} onChange={(e) => setQuery({ status: e.target.value || null })}><option value="">Every status</option>{Object.entries(STATUS).map(([k, [n]]) => <option key={k} value={k}>{n}</option>)}</Select>} />
      <Loaded query={devices} what="phones">{({ devices: list }) => (
        <Table label="Phone list" head={['Person', 'Phone', 'App', 'Enrolled', 'Status', 'Not received yet', '']} empty={!list.length && 'No phones with this status.'}>{list.map((d) => (
          <tr key={d.device_id}><td className="font-label text-label-lg">{d.display_name ?? person(d.user_id)}</td><td>{[d.manufacturer, d.model].filter(Boolean).join(' ') || 'Unknown'}</td><td className="font-mono text-mono-md">{d.app_version ?? 'Unknown'}</td><td>{full(d.enrolled_at)}</td>
            <td><Badge tone={STATUS[d.status][1]}>{STATUS[d.status][0]}</Badge></td><td>{d.unsent_sessions ? `${d.unsent_sessions} recording${d.unsent_sessions === 1 ? '' : 's'}` : 'None'}</td><td><Button small onClick={() => setQuery({ device: d.device_id })}>Details</Button></td></tr>))}</Table>)}</Loaded>
      {id && <Detail key={id} id={id} onClose={() => setQuery({ device: null })} />}
    </Card>
  );
}

function Ids({ ids, label }: { ids: readonly string[]; label: string }) { return <ul aria-label={label} className="max-h-40 overflow-y-auto rounded border border-light-outline-variant p-gutter-sm font-mono text-mono-sm break-all">{ids.map((s) => <li key={s}>{s}</li>)}</ul>; }

function Detail({ id, onClose }: { id: string; onClose: () => void }) {
  const { can } = useApp();
  const person = usePeople(), q = useGet('/devices/{device_id}', { params: { device_id: id } });
  const [revoking, setRevoking] = useState(false);
  const d = q.data;
  if (d && revoking) return <Revoke d={d} onClose={() => setRevoking(false)} />;
  const wipeable = d && (d.status === 'live' || d.status === 'revoked');
  return (
    <Dialog title={d ? `${d.display_name ?? person(d.user_id)}’s phone` : 'Phone'} icon="devices" onClose={onClose}
      footer={<><Button onClick={onClose}>Close</Button>{wipeable && can('device.manage') && <Button kind="primary" onClick={() => setRevoking(true)}>{d.status === 'live' ? 'Revoke this phone' : 'Erase this phone'}</Button>}</>}>
      {q.error ? <ErrorNote error={q.error} /> : !d ? <Loading what="the phone" /> : <>
        <dl className="grid grid-cols-[auto_1fr] gap-x-gutter-md gap-y-gutter-xs font-body text-body-md [&>dt]:text-light-on-surface-variant">
          <dt>Status</dt><dd><Badge tone={STATUS[d.status][1]}>{STATUS[d.status][0]}</Badge></dd>
          <dt>Phone</dt><dd>{[d.manufacturer, d.model].filter(Boolean).join(' ') || 'Unknown'}, Android SDK {d.os_sdk ?? '?'}, app {d.app_version ?? 'unknown'}</dd>
          <dt>Enrolled</dt><dd>{full(d.enrolled_at)}</dd>
          {d.revoked_at && <><dt>Revoked</dt><dd>{full(d.revoked_at)}{d.revoked_by && ` by ${person(d.revoked_by)}`}{d.revoke_reason && `: “${d.revoke_reason}”`}</dd></>}
          {d.wipe_requested_at && <><dt>Erase ordered</dt><dd>{full(d.wipe_requested_at)}{d.wipe_requested_by && ` by ${person(d.wipe_requested_by)}`}</dd><dt>Erase confirmed</dt><dd>{d.wipe_confirmed_at ? full(d.wipe_confirmed_at) : 'Not yet. The phone erases itself the next time it reaches the server.'}</dd></>}
        </dl>
        {d.unsent_session_ids.length > 0 && <><p className="font-label text-label-lg">{d.unsent_sessions} recording{d.unsent_sessions === 1 ? '' : 's'} not received in full</p><Ids label="Recordings not received" ids={d.unsent_session_ids} /></>}
        {d.sessions_lost_to_wipe.length > 0 && <><p className="font-label text-label-lg">Recordings lost when it was erased</p><Ids label="Recordings lost" ids={d.sessions_lost_to_wipe} /></>}
      </>}
    </Dialog>
  );
}

function Revoke({ d, onClose }: { d: Device; onClose: () => void }) {
  const gone = d.status !== 'live';
  const [reason, setReason] = useState(d.revoke_reason ?? ''), [wipe, setWipe] = useState(gone), [lose, setLose] = useState(false);
  const run = useSend((v: { agreed?: number }) => apiSend('POST', `/devices/${d.device_id}/revoke`, { reason: reason.trim(), wipe, ...(wipe && v.agreed !== undefined ? { unsent_sessions: v.agreed } : {}) }), ['/devices', '/fleet'], onClose);
  const refused = isProblem(run.error, 'unsent_sessions') ? (run.error as ApiProblem).body as { unsent_sessions: number; session_ids: string[] } : null;
  const n = refused?.unsent_sessions, what = `${n} recording${n === 1 ? '' : 's'}`;
  return (
    <Confirm title={gone ? 'Erase this phone?' : 'Revoke this phone?'} icon="devices" sub={`${d.display_name ?? 'Unnamed'}, ${d.model ?? 'unknown model'}`} action={wipe ? (gone ? 'Erase' : 'Revoke and erase') : 'Revoke'} m={{ isPending: run.isPending, error: refused ? null : run.error }}
      disabled={!reason.trim() || (wipe && !!n && !lose)} onRun={() => run.mutate({ agreed: refused ? n : undefined })} onClose={onClose}>
      {!gone && <><p className="font-body text-body-md">The phone stops sending and receiving at once. What it already sent stays.</p>
        <Field label="Reason" hint="Kept on the server; the phone never sees it."><TextArea autoFocus maxLength={500} value={reason} onChange={(e) => setReason(e.target.value)} /></Field>
        <Check label="Also erase the phone" checked={wipe} onChange={(on) => { setWipe(on); setLose(false); run.reset(); }} /></>}
      {wipe && <p className="rounded bg-warning-container text-on-warning-container p-gutter-sm font-body text-body-md">Erasing can’t be undone. The phone erases its Rscribe data the next time it reaches the server. A phone that never comes online again isn’t erased: use your device management for that.</p>}
      {refused && <><p role="alert" className="font-body text-body-md text-light-error">This phone has {what} the server hasn’t received. Erasing loses them. Nothing has changed yet.</p><Ids label="Recordings that would be lost" ids={refused.session_ids} />
        <Check label={`Erase it and lose ${n === 1 ? 'this recording' : `these ${n} recordings`}`} checked={lose} onChange={setLose} /></>}
    </Confirm>
  );
}

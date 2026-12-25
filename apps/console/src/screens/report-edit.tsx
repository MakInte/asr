// Changing a report: an edit with a reason, the words that were really said, and the author's own review.
import { useMemo, useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { isProblem, useGet, useSend } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { coords, reportName, words } from '../lib/format.ts';
import { FIELDS, fromText, TYPES, toText, wordOp, type Op, type Segment } from '../lib/report.ts';
import { boundsOf, MapView, type LonLat } from '../map/map-view.tsx';
import { reportShapes } from '../map/shapes.ts';
import { Check, Confirm, Field, TextArea } from '../ui/forms.tsx';
import { Button, Card, CardHeader, Dialog, ErrorNote, Input, Loaded, Mono, Select } from '../ui/kit.tsx';
import { keyFor } from './fault.tsx';

type Detail = Schemas['ReportDetail'];
type Body = Schemas['report'];
const SEVERITIES = ['info', 'low', 'medium', 'high', 'critical'] as const;
export const bodyOf = (d: Detail) => d.report as unknown as Body;
export const segmentsOf = (d: Detail) => (d.transcript?.body as unknown as { id: string; segments: Segment[] } | null | undefined) ?? null;

export function EditReport({ d, onClose }: { d: Detail; onClose: () => void }) {
  const { can, hazardTypes } = useApp();
  // Changes are measured against the report as it was opened, so a save never undoes what someone else did meanwhile.
  const [was] = useState(() => ({ r: bodyOf(d), said: segmentsOf(d) }));
  const [version, setVersion] = useState(was.r.version);
  const fields = was.r.fields as Record<string, unknown>;
  const type0 = was.r.type.replace(/@.*$/, '');
  const [title, setTitle] = useState(was.r.title ?? ''), [type, setType] = useState(type0), [severity, setSeverity] = useState(was.r.severity), [reason, setReason] = useState('');
  const [draft, setDraft] = useState<Record<string, string>>(() => Object.fromEntries(FIELDS.map((f) => [f.key, toText(fields[f.key])])));
  const [said, setSaid] = useState<string[]>(() => was.said?.segments.map((s) => s.text) ?? []);
  const [moving, setMoving] = useState(false), [pin, setPin] = useState<LonLat | null>(null);
  const at = was.r.location?.point?.coordinates as LonLat | undefined;

  const ops: { label: string; op: Op }[] = [], problems: string[] = [];
  if (title.trim() !== (was.r.title ?? '')) { if (title.trim()) ops.push({ label: 'Title', op: { op: 'set_field', path: '/title', value: title.trim() } }); else problems.push('The title can’t be empty.'); }
  if (type !== type0) ops.push({ label: 'Type', op: { op: 'change_type', report_type: type } });
  if (severity !== was.r.severity) ops.push({ label: 'Severity', op: { op: 'set_severity', severity, ...(reason.trim() ? { justification: reason.trim() } : {}) } });
  for (const f of FIELDS) {
    if (draft[f.key]!.trim() === toText(fields[f.key])) continue;
    const v = fromText(f, draft[f.key]!);
    if ('problem' in v) problems.push(v.problem); else ops.push({ label: f.label, op: { op: 'set_field', path: `/fields/${f.key}`, value: v.value } });
  }
  if (pin) ops.push({ label: 'Pin', op: { op: 'move_pin', point: { type: 'Point', coordinates: pin } } });
  was.said?.segments.forEach((s, i) => { const op = wordOp(was.said!.id, s.idx, s.text, said[i]!); if (op) ops.push({ label: 'Words', op }); });
  const again = ops.some(({ op }) => op.op === 'fix_words' || op.op === 'change_type');
  const now = segmentsOf(d)?.segments.map((s) => s.text).join('\n'), stale = ops.some(({ op }) => op.op === 'fix_words') && now !== was.said?.segments.map((s) => s.text).join('\n');

  const save = useSend(() => {
    const body = { reason: reason.trim(), ops: ops.map((o) => o.op) };
    return apiSend<Schemas['RevisionAccepted']>('POST', `/reports/${was.r.id}/revisions`, body, { ifMatch: version, idempotencyKey: keyFor(JSON.stringify([was.r.id, version, body])) })
      .catch((e: unknown) => { if (isProblem(e, 'version_conflict') && typeof e.body.current_version === 'number') setVersion(e.body.current_version); throw e; });
  }, ['/reports', '/queue'], onClose);
  // The server names a bad change by its place in the list; people know it by its label.
  const refused = isProblem(save.error) ? save.error.errors.flatMap((e) => { const m = /^\/ops\/(\d+)/.exec(e.pointer ?? ''); return m && ops[Number(m[1])] ? [`${ops[Number(m[1])]!.label}: ${e.message}`] : []; }) : [];
  const set = (k: string) => (e: { target: { value: string } }) => setDraft({ ...draft, [k]: e.target.value });
  const input = (f: (typeof FIELDS)[number]) => {
    const value = draft[f.key]!, options = f.kind === 'hazard' ? hazardTypes.filter((t) => t.active || t.code === value).map((t) => [t.code, t.name] as const) : f.kind === 'yesno' ? [['yes', 'Yes'], ['no', 'No']] as const : Array.isArray(f.kind) ? (f.kind as string[]).map((k) => [k, words(k)] as const) : null;
    if (options) return <Select value={value} onChange={set(f.key)}>{!options.some(([k]) => k === value) && <option value={value}>{value ? words(value) : 'Not said'}</option>}{options.map(([k, t]) => <option key={k} value={k}>{t}</option>)}</Select>;
    return f.kind === 'long' ? <TextArea rows={2} maxLength={f.max} value={value} onChange={set(f.key)} /> : <Input inputMode={f.kind === 'number' ? 'numeric' : undefined} maxLength={f.kind === 'text' ? f.max : undefined} value={value} onChange={set(f.key)} />;
  };
  return (
    <Dialog title="Edit report" icon="edit" wide sub={`${reportName(was.r.id)} · version ${version}`} onClose={onClose}
      footer={<><Mono>{ops.length ? `${ops.length} ${ops.length === 1 ? 'change' : 'changes'}: ${[...new Set(ops.map((o) => o.label))].join(', ')}` : 'Nothing changed yet'}</Mono><span className="flex gap-gutter-sm"><Button onClick={onClose}>Cancel</Button><Button kind="primary" disabled={!ops.length || !reason.trim() || !!problems.length || stale || save.isPending} onClick={() => save.mutate(undefined)}>{save.isPending ? 'Saving…' : 'Save changes'}</Button></span></>}>
      <div className="grid grid-cols-1 sm:grid-cols-2 gap-gutter-md">
        <Field label="Title" className="sm:col-span-2"><Input autoFocus maxLength={200} value={title} onChange={(e) => setTitle(e.target.value)} /></Field>
        <Field label="Type"><Select value={type} onChange={(e) => setType(e.target.value)}>{(TYPES.includes(type0) ? TYPES : [type0, ...TYPES]).map((t) => <option key={t} value={t}>{words(t)}</option>)}</Select></Field>
        <Field label="Severity" hint={can('report.revise_others') ? undefined : 'Only a supervisor can lower it.'}><Select value={severity} onChange={(e) => setSeverity(e.target.value as Body['severity'])}>{SEVERITIES.map((s, i) => <option key={s} value={s} disabled={!can('report.revise_others') && i < SEVERITIES.indexOf(was.r.severity)}>{words(s)}</option>)}</Select></Field>
        {FIELDS.map((f) => <Field key={f.key} label={f.label} hint={f.hint} className={f.kind === 'long' ? 'sm:col-span-2' : undefined}>{input(f)}</Field>)}
      </div>
      <Check label="Move the pin" checked={moving} onChange={(on) => { setMoving(on); setPin(null); }} />
      {moving && <><p className="font-body text-body-sm text-light-on-surface-variant" role="status">{pin ? `The pin goes to ${coords(...pin)}. It replaces the area the server worked out.` : 'Click the map where it really is.'}</p>
        <PinMap r={was.r} at={at} pin={pin} onPick={setPin} /></>}
      {!!was.said?.segments.length && <fieldset className="flex flex-col gap-gutter-sm"><legend className="font-label text-label-lg pb-gutter-xs">What was said</legend>
        {was.said.segments.map((s, i) => <TextArea key={s.idx} rows={2} aria-label={`Words, part ${i + 1}`} value={said[i]} onChange={(e) => setSaid(said.map((x, n) => (n === i ? e.target.value : x)))} />)}</fieldset>}
      {again && <p className="rounded border border-warning bg-warning-container text-on-warning-container p-gutter-sm font-body text-body-sm">The server reads the words again after this change, so fields may be filled in anew. Look at the report again in a minute.</p>}
      {stale && <p role="alert" className="font-body text-body-sm text-light-error">Someone else changed the words meanwhile. Close this and open it again to correct them.</p>}
      <Field label="Why" hint="Kept in the report’s history."><Input required maxLength={500} value={reason} onChange={(e) => setReason(e.target.value)} placeholder="Heard on the recording: pole 14, not 40" /></Field>
      {problems.map((p) => <p key={p} role="alert" className="font-body text-body-sm text-light-error">{p}</p>)}
      {refused.length ? <div role="alert" className="rounded border border-light-error bg-light-error-container text-light-on-error-container p-gutter-sm font-body text-body-sm"><p className="font-label text-label-lg">Nothing was saved. Fix this first:</p>{refused.map((x) => <p key={x}>{x}</p>)}</div> : <ErrorNote error={save.error} />}
    </Dialog>
  );
}

function PinMap({ r, at, pin, onPick }: { r: Body; at?: LonLat; pin: LonLat | null; onPick: (at: LonLat) => void }) {
  const { storm } = useApp();
  const queue = useGet('/queue', { query: { storm_event_id: storm?.id, limit: 200 }, enabled: !at });
  const bounds = useMemo(() => boundsOf(at ? [at] : (queue.data?.flags ?? []).map((f) => f.point.coordinates), 0.004), [!queue.data]);
  const dot = (id: string, p: LonLat, cls: string) => ({ id, at: p, node: <span className={`block w-3.5 h-3.5 rounded-full border-2 border-light-surface-container-lowest ${cls}`} /> });
  return <MapView label="Map for the pin" className="h-72 rounded border border-light-outline-variant" crosshair on={{ feeders: true, clouds: true }} data={reportShapes([{ id: r.id, severity: r.severity, location: r.location ?? null }])} bounds={bounds} onClick={onPick}
    markers={[...(at ? [dot('was', at, 'bg-light-outline')] : []), ...(pin ? [dot('new', pin, 'bg-light-primary')] : [])]} />;
}

/** What they actually said. It measures the speech recognition; the report's own fields stay as they are. */
export function CorrectTranscript({ d, onClose }: { d: Detail; onClose: () => void }) {
  const sid = d.session!.id!;
  const had = useGet('/sessions/{sid}/transcript-correction', { params: { sid } });
  // No correction yet is a 404. Once the form is up it stays, so saving and reading again never takes away the result.
  const [ready, setReady] = useState(false);
  if (!ready && (had.data || (isProblem(had.error) && had.error.status === 404))) setReady(true);
  return (
    <Dialog title="Correct the transcript" icon="graphic_eq" sub={reportName(bodyOf(d).id)} onClose={onClose}>
      {ready ? <CorrectForm sid={sid} text={had.data?.corrected ?? d.transcript?.text ?? ''} machine={had.data?.machine ?? d.transcript?.text ?? ''} onClose={onClose} /> : <Loaded query={had} what="the last correction">{() => null}</Loaded>}
    </Dialog>
  );
}
function CorrectForm({ sid, text: text0, machine, onClose }: { sid: string; text: string; machine: string; onClose: () => void }) {
  const [text, setText] = useState(text0);
  const save = useSend(() => apiSend<Schemas['TranscriptCorrection']>('PUT', `/sessions/${sid}/transcript-correction`, { text: text.trim() }), ['/sessions', '/accuracy']);
  const r = save.data;
  return <>
    <Field label="What did they actually say?" hint="This feeds the accuracy report. It doesn’t change the report’s fields: use Edit report for those."><TextArea autoFocus rows={6} maxLength={100_000} value={text} onChange={(e) => setText(e.target.value)} /></Field>
    <p className="font-body text-body-sm text-light-on-surface-variant">The server heard: “{machine}”</p>
    <ErrorNote error={save.error} />
    {r && <p role="status" className="font-body text-body-md">{r.errors ? `Saved. ${r.errors} of ${r.ref_words} words were heard wrong${r.wer == null ? '' : ` (${(r.wer * 100).toFixed(1)}%)`}.` : 'Saved. Every word was heard right.'}</p>}
    <div className="flex justify-end gap-gutter-sm"><Button onClick={onClose}>{r ? 'Done' : 'Cancel'}</Button><Button kind="primary" disabled={!text.trim() || save.isPending || (!!r && text.trim() === r.corrected)} onClick={() => save.mutate(undefined)}>{save.isPending ? 'Saving…' : 'Save correction'}</Button></div>
  </>;
}

type Action = 'confirm' | 'cancel' | 'location_ok' | 'location_wrong';
/** Only the person who made a report can say it is right; everyone else edits it or gives a verdict on its fault. */
export function OwnReport({ d }: { d: Detail }) {
  const { me } = useApp();
  const r = bodyOf(d);
  const [withdrawing, setWithdrawing] = useState(false), [note, setNote] = useState('');
  const send = useSend((v: { action: Action; note?: string }) => apiSend('POST', `/reports/${r.id}/confirmations`, { action: v.action, channel: 'screen', ...(v.note ? { note: v.note } : {}) }, { ifMatch: r.version, idempotencyKey: keyFor(JSON.stringify([r.id, r.version, v])) }), ['/reports', '/queue'], () => setWithdrawing(false));
  if (d.session?.user_id !== me.user.id || r.review_state === 'withdrawn') return null;
  const go = (action: Action) => () => send.mutate({ action });
  return (
    <Card label="Your report">
      <CardHeader title="Your report" icon="fact_check" />
      <p className="font-body text-body-sm text-light-on-surface-variant">{r.review_state === 'confirmed' ? 'You confirmed this report.' : 'You made this report. Is it right?'}</p>
      <div className="flex flex-wrap gap-gutter-sm">
        {r.review_state !== 'confirmed' && <Button kind="primary" icon="check_circle" disabled={send.isPending} onClick={go('confirm')}>Confirm</Button>}
        {r.location?.point && <><Button disabled={send.isPending} onClick={go('location_ok')}>The place is right</Button><Button icon="wrong_location" disabled={send.isPending} onClick={go('location_wrong')}>The place is wrong</Button></>}
        <Button disabled={send.isPending} onClick={() => setWithdrawing(true)}>Withdraw</Button>
      </div>
      {!withdrawing && <ErrorNote error={send.error} />}
      {withdrawing && <Confirm title="Withdraw this report" sub={reportName(r.id)} action="Withdraw" m={send} onRun={() => send.mutate({ action: 'cancel', note: note.trim() || undefined })} onClose={() => setWithdrawing(false)}>
        <p className="font-body text-body-md">It stays in the record as withdrawn, and can’t be confirmed later. A fault already filed from it stays open.</p>
        <Field label="Why (optional)"><Input maxLength={500} value={note} onChange={(e) => setNote(e.target.value)} /></Field></Confirm>}
    </Card>
  );
}

// What is deleted and when, the receipts for it, and the legal holds that stop it (§7.19).
import { useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { useGet, useSend } from '../api/hooks.ts';
import { usePeople } from '../api/people.ts';
import { useApp } from '../app.tsx';
import { count, full, orderName } from '../lib/format.ts';
import { Link } from '../lib/router.tsx';
import { Confirm, CopyLine, Field, Table, TextArea } from '../ui/forms.tsx';
import { Badge, Button, Card, CardHeader, Dialog, Input, Loaded, Mono, Segments, Select } from '../ui/kit.tsx';
import { LiveChip, Page } from '../ui/shell.tsx';

type Rule = Schemas['RetentionRule'];
type Hold = Schemas['LegalHold'];
type Run = Schemas['RetentionRun'];
const NAMES: Record<Rule['data_type'], string> = { audio: 'Audio', transcript: 'Transcripts', photo: 'Photos', trail: 'Location trails' };
const SCOPES: Record<Hold['scope'], [string, string]> = {
  work_order: ['Work order', 'Keeps the recordings behind its faults’ reports, and its faults’ photos.'],
  user: ['Person', 'Keeps their recordings, photos and phones’ trails.'],
  session: ['Recording', 'Keeps its audio, transcript and photos, and its phone’s trail from an hour before to an hour after it.'],
  org: ['Everything', 'Keeps everything your organization has. Nothing at all is deleted while it lasts.'],
};
const days = (n: number | null) => (n === null ? 'Forever' : `${count(n)} day${n === 1 ? '' : 's'}`);
/** What a new rule does, said before it is set. */
export function consequence(type: Rule['data_type'], was: number | null, next: number | null): string {
  if (next === null) return `${NAMES[type]} will be kept forever.${was === null ? '' : ' What was already deleted doesn’t come back.'}`;
  return `${NAMES[type]} older than ${days(next)} will be deleted at the next daily run, unless on legal hold. This can’t be undone.`;
}

export default function RetentionScreen() {
  const { can } = useApp();
  const person = usePeople();
  const q = useGet('/retention'), [edit, setEdit] = useState<Rule | null>(null), [run, setRun] = useState<Run | null>(null), manage = can('retention.manage');
  return (
    <Page title="Retention" right={<LiveChip />}>
      <Loaded query={q} what="the retention rules">{(r) => <>
        {r.active_legal_holds > 0 && <p role="status" className="rounded border border-warning bg-warning-container text-on-warning-container px-gutter-md py-gutter-sm font-label text-label-lg">Retention is deleting nothing under {r.active_legal_holds} hold{r.active_legal_holds === 1 ? '' : 's'}.</p>}
        <Card label="What is kept">
          <CardHeader title="What is kept, and for how long" icon="inventory_2" />
          <Table label="Retention rules" head={['What', 'Kept for', 'Set by', '']}>{r.rules.map((x) => (
            <tr key={x.data_type}><td className="font-label text-label-lg">{NAMES[x.data_type]}</td><td>{days(x.days)}</td><td>{x.source === 'default' ? 'Default' : <>{x.updated_by ? person(x.updated_by) : 'Someone'}{x.updated_at && <><br /><Mono>{full(x.updated_at)}</Mono></>}</>}</td><td>{manage && <Button small onClick={() => setEdit(x)}>Change</Button>}</td></tr>))}</Table>
          <p className="font-body text-body-sm text-light-on-surface-variant">Deleting happens once a day. Each run leaves a receipt below.</p>
        </Card>
        <Holds />
        <Card label="Deletion receipts">
          <CardHeader title="Deletion receipts" icon="receipt_long" />
          <Table label="Deletion receipt list" head={['What', 'Older than', 'Finished', 'Deleted', 'On hold', 'Failed', 'Result', '']} empty={!r.runs.length && 'Nothing has been deleted yet.'}>{r.runs.map((x) => (
            <tr key={x.id}><td className="font-label text-label-lg">{NAMES[x.data_type]}</td><td>{full(x.cutoff)}</td><td>{full(x.finished_at)}</td><td>{count(x.deleted)}</td><td>{count(x.held)}</td><td className={x.failed ? 'text-light-error' : ''}>{count(x.failed)}</td>
              <td><span className="flex flex-wrap gap-gutter-xs">{x.org_hold && <Badge tone="warning">Everything on hold</Badge>}{x.more && <Badge tone="info">Continues next run</Badge>}<Badge tone={x.verified ? 'success' : 'error'}>{x.verified ? 'Checked gone' : 'Not checked'}</Badge></span></td>
              <td><Button small onClick={() => setRun(x)}>Receipt</Button></td></tr>))}</Table>
        </Card>
        {edit && <Change rule={edit} onClose={() => setEdit(null)} />}
        {run && <Receipt run={run} onClose={() => setRun(null)} />}
      </>}</Loaded>
    </Page>
  );
}

function Change({ rule, onClose }: { rule: Rule; onClose: () => void }) {
  const [forever, setForever] = useState(rule.days === null), [text, setText] = useState(String(rule.days ?? 90));
  const n = Number(text), next = forever ? null : n, bad = !forever && (!Number.isInteger(n) || n < 1 || n > 36_500);
  const send = useSend(() => apiSend('PUT', `/retention/${rule.data_type}`, { days: next }), ['/retention'], onClose);
  return (
    <Confirm title={`Keep ${NAMES[rule.data_type].toLowerCase()} for how long?`} icon="inventory_2" action={forever ? 'Keep forever' : bad ? 'Set the rule' : `Delete after ${days(n)}`} m={send} disabled={bad || next === rule.days} onRun={() => send.mutate(undefined)} onClose={onClose}>
      <Segments label="How long" value={forever ? 'forever' : 'days'} onChange={(v) => setForever(v === 'forever')} options={[['days', 'A number of days'], ['forever', 'Forever']]} className="self-start" />
      {!forever && <Field label="Days" hint="1 to 36,500."><Input type="number" min={1} max={36_500} value={text} aria-invalid={bad} onChange={(e) => setText(e.target.value)} /></Field>}
      {!bad && <p role="status" className={`font-body text-body-md rounded p-gutter-sm ${forever ? 'bg-light-surface-container-low' : 'bg-warning-container text-on-warning-container'}`}>{consequence(rule.data_type, rule.days, next)}</p>}
    </Confirm>
  );
}

function Holds() {
  const { can } = useApp();
  const person = usePeople();
  const [which, setWhich] = useState<'active' | 'all'>('active'), [adding, setAdding] = useState(false), [release, setRelease] = useState<Hold | null>(null);
  const q = useGet('/legal-holds', { query: { active: which === 'active' ? true : undefined }, keep: true }), manage = can('retention.manage');
  const subject = (h: Hold) => (h.scope === 'org' ? 'The whole organization' : h.scope === 'user' ? person(h.subject!) : h.scope === 'work_order' ? <Link to={`/orders/${h.subject}`} className="underline">{orderName(h.subject!)}</Link> : <Mono>{h.subject}</Mono>);
  return (
    <Card label="Legal holds">
      <CardHeader title="Legal holds" icon="gavel" right={<span className="flex items-center gap-gutter-sm"><Segments label="Which holds" value={which} onChange={setWhich} options={[['active', 'Active'], ['all', 'All']]} />{manage && <Button small kind="secondary" icon="add" onClick={() => setAdding(true)}>New hold</Button>}</span>} />
      <Loaded query={q} what="legal holds">{({ holds }) => (
        <Table label="Legal hold list" head={['What', 'Reason', 'Set', 'State', '']} empty={!holds.length && (which === 'active' ? 'Nothing is on hold.' : 'There has been no hold.')}>{holds.map((h) => (
          <tr key={h.id}><td className="font-label text-label-lg">{SCOPES[h.scope][0]}<br /><span className="font-body text-body-sm">{subject(h)}</span></td><td className="max-w-80 break-words">{h.reason}</td><td>{person(h.set_by)}<br /><Mono>{full(h.set_at)}</Mono></td>
            <td>{h.active ? <Badge tone="warning">On hold</Badge> : <><Badge tone="info">Released</Badge><p>{h.release_reason}</p><Mono>{h.released_by && person(h.released_by)}{h.released_at && `, ${full(h.released_at)}`}</Mono></>}</td>
            <td>{h.active && manage && <Button small onClick={() => setRelease(h)}>Release</Button>}</td></tr>))}</Table>)}</Loaded>
      {adding && <NewHold onClose={() => setAdding(false)} />}
      {release && <Release hold={release} onClose={() => setRelease(null)} />}
    </Card>
  );
}

function NewHold({ onClose }: { onClose: () => void }) {
  const [scope, setScope] = useState<Hold['scope']>('work_order'), [subject, setSubject] = useState(''), [reason, setReason] = useState('');
  const users = useGet('/users', { enabled: scope === 'user' });
  const send = useSend(() => apiSend('POST', '/legal-holds', { scope, subject: scope === 'org' ? null : subject.trim(), reason: reason.trim() }), ['/legal-holds', '/retention'], onClose);
  return (
    <Confirm title="New legal hold" icon="gavel" action="Put on hold" m={send} disabled={reason.trim().length < 3 || (scope !== 'org' && !subject.trim())} onRun={() => send.mutate(undefined)} onClose={onClose}>
      <Field label="Hold" hint={SCOPES[scope][1]}><Select value={scope} onChange={(e) => { setScope(e.target.value as Hold['scope']); setSubject(''); }}>{(Object.keys(SCOPES) as Hold['scope'][]).map((s) => <option key={s} value={s}>{SCOPES[s][0]}</option>)}</Select></Field>
      {scope === 'user' && <Field label="Person"><Select value={subject} onChange={(e) => setSubject(e.target.value)}><option value="">Choose a person</option>{(users.data?.users ?? []).map((u) => <option key={u.id} value={u.id}>{u.display_name ?? u.id}</option>)}</Select></Field>}
      {(scope === 'work_order' || scope === 'session') && <Field label={scope === 'work_order' ? 'Work order id' : 'Recording id'} hint={scope === 'work_order' ? 'The full id, as at the end of the work order page’s address.' : 'The full session id: 26 letters and numbers.'}><Input value={subject} onChange={(e) => setSubject(e.target.value)} className="font-mono" /></Field>}
      <Field label="Reason"><TextArea maxLength={2000} value={reason} onChange={(e) => setReason(e.target.value)} placeholder="Claim 26-118, Pier 4" /></Field>
    </Confirm>
  );
}

function Release({ hold, onClose }: { hold: Hold; onClose: () => void }) {
  const [reason, setReason] = useState('');
  const send = useSend(() => apiSend('POST', `/legal-holds/${hold.id}/release`, { reason: reason.trim() }), ['/legal-holds', '/retention'], onClose);
  return (
    <Confirm title="Release this hold?" icon="gavel" action="Release" m={send} disabled={reason.trim().length < 3} onRun={() => send.mutate(undefined)} onClose={onClose}>
      <p className="font-body text-body-md">What it kept past its time is deleted at the next daily run, unless another hold covers it.</p>
      <Field label="Reason"><TextArea maxLength={2000} value={reason} onChange={(e) => setReason(e.target.value)} /></Field>
    </Confirm>
  );
}

function Receipt({ run, onClose }: { run: Run; onClose: () => void }) {
  const q = useGet('/retention/runs/{run_id}', { params: { run_id: run.id } });
  return (
    <Dialog title={`${NAMES[run.data_type]} deleted ${full(run.finished_at)}`} icon="receipt_long" wide onClose={onClose} footer={<Button onClick={onClose}>Close</Button>}>
      <p className="font-body text-body-md">The rule was {days(run.days).toLowerCase()}, so everything from before {full(run.cutoff)} went. {count(run.deleted)} deleted, {count(run.held)} kept by a hold, {count(run.failed)} failed{run.failed ? ' and tried again next run' : ''}. It ran from {full(run.started_at)}.</p>
      <p className="font-label text-label-lg">Receipt fingerprint</p><CopyLine label="Receipt fingerprint" text={run.items_sha256} />
      <Loaded query={q} what="the items">{({ items }) => <div className="max-h-80 overflow-y-auto"><Table label="Deleted items" head={['Item', 'File', 'Fingerprint (SHA-256)']} empty={!items.length && 'No items.'}>{items.slice(0, 500).map((i) => <tr key={i.object_key + i.subject}><td><Mono className="break-all">{i.subject}</Mono></td><td><Mono className="break-all">{i.object_key}</Mono></td><td><Mono className="break-all" title={i.sha256}>{i.sha256.slice(0, 16)}…</Mono></td></tr>)}</Table>{items.length > 500 && <p className="font-body text-body-sm">The first 500 of {count(items.length)}.</p>}</div>}</Loaded>
      <p className="font-body text-body-sm text-light-on-surface-variant">Items are named by file and fingerprint, never by what was in them.</p>
    </Dialog>
  );
}

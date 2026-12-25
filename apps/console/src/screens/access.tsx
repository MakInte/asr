// Break-glass access (§7.18): a role for a while, approved by a second person, with every use recorded.
import { useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { useGet, useSend } from '../api/hooks.ts';
import { usePeople } from '../api/people.ts';
import { useApp } from '../app.tsx';
import { ago, full, words } from '../lib/format.ts';
import { Confirm, Field, Table, TextArea } from '../ui/forms.tsx';
import { Badge, Button, Card, CardHeader, Input, Loaded, Mono, Select, type Tone } from '../ui/kit.tsx';
import { LiveChip, Page } from '../ui/shell.tsx';

type Grant = Schemas['BreakGlass'];
type State = Grant['state'];
const STATES: Record<State, Tone> = { pending: 'warning', active: 'error', expired: 'info', denied: 'info', revoked: 'info', lapsed: 'info' };
const ROLES: Grant['role'][] = ['dispatcher', 'supervisor', 'admin', 'auditor', 'field_worker'];
const LAPSE = 60 * 60_000;
export const minutesLeft = (until: string | number, now: number) => Math.max(0, Math.ceil((new Date(until).getTime() - now) / 60_000));
/** Still waiting: the server lapses a request nobody decides within the hour, and says so up to 5 minutes later. */
export const waiting = (g: Grant, now: number) => g.state === 'pending' && Date.parse(g.requested_at) + LAPSE > now;

export default function AccessScreen() {
  const { me, can, now } = useApp();
  const person = usePeople();
  const [state, setState] = useState<State | ''>(''), [asking, setAsking] = useState(false), [ending, setEnding] = useState<Grant | null>(null), [deciding, setDeciding] = useState<{ g: Grant; approve: boolean } | null>(null);
  const all = useGet('/break-glass', { query: { state: state || undefined }, keep: true }), open = useGet('/break-glass', { query: { state: 'pending' } });
  const live = useGet('/break-glass', { query: { state: 'active' } });
  const end = useSend((g: Grant) => apiSend('POST', `/break-glass/${g.id}/revocation`), ['/break-glass', '/me'], () => setEnding(null));
  const mine = (g: Grant) => g.requested_by === me.user.id, decides = can('break_glass.decide'), everyone = can('break_glass.read_all');
  const pending = (open.data?.grants ?? []).filter((g) => waiting(g, now)), busy = pending.some(mine) || (live.data?.grants ?? []).some(mine);
  const who = (g: Grant) => (mine(g) ? 'You' : g.requested_by_name ?? person(g.requested_by));
  return (
    <Page title="Temporary access" right={<LiveChip />}>
      <Card label="Ask for temporary access">
        <CardHeader title="Temporary access" icon="shield_person" right={<Button small kind="secondary" icon="add" disabled={busy} onClick={() => setAsking(true)}>Ask for access</Button>} />
        <p className="font-body text-body-md">In an emergency you can have another role for 5 minutes to 4 hours. An administrator other than you must approve it, and everything done with it is recorded.</p>
        {busy && <p className="font-body text-body-sm text-light-on-surface-variant">You already have a request or grant open. End it before you ask again.</p>}
      </Card>
      {pending.length > 0 && <Card label="Waiting for a decision">
        <CardHeader title="Waiting for a decision" icon="schedule" tone="text-warning" />
        {pending.map((g) => (
          <div key={g.id} role="group" aria-label={`Request by ${who(g)}`} className="rounded border border-light-outline-variant p-gutter-sm flex flex-wrap items-start justify-between gap-gutter-md">
            <div className="min-w-0"><p className="font-label text-label-lg">{who(g)} asked to be {words(g.role).toLowerCase()} for {g.minutes} minutes</p><p className="font-body text-body-md break-words">{g.reason}</p>
              <Mono>{ago(g.requested_at, now)} ago · lapses in {minutesLeft(Date.parse(g.requested_at) + LAPSE, now)} minutes</Mono></div>
            {mine(g) ? <p className="font-body text-body-sm text-light-on-surface-variant">A second person must decide your own request.</p>
              : decides && <span className="flex gap-gutter-sm"><Button small onClick={() => setDeciding({ g, approve: false })}>Deny</Button><Button small kind="primary" onClick={() => setDeciding({ g, approve: true })}>Approve</Button></span>}
          </div>))}
      </Card>}
      <Card label="Access history">
        <CardHeader title={everyone ? 'Every request' : 'Your requests'} icon="history" right={<Select aria-label="State" value={state} onChange={(e) => setState(e.target.value as State | '')}><option value="">Every state</option>{(Object.keys(STATES) as State[]).map((s) => <option key={s} value={s}>{words(s)}</option>)}</Select>} />
        <Loaded query={all} what="access requests">{({ grants }) => (
          <Table label="Access requests" head={['Who', 'Role', 'State', 'Asked', 'Reason', 'Decided', '']} empty={!grants.length && 'No requests.'}>{grants.map((g) => (
            <tr key={g.id}><td className="font-label text-label-lg">{who(g)}</td><td>{words(g.role)}<br /><Mono>{g.minutes} min</Mono></td>
              <td><Badge tone={STATES[g.state]}>{words(g.state)}</Badge>{g.state === 'active' && g.expires_at && <><br /><Mono>{minutesLeft(g.expires_at, now)} min left</Mono></>}</td><td>{full(g.requested_at)}</td><td className="max-w-80 break-words">{g.reason}</td>
              <td>{g.decided_at ? <>{g.state === 'denied' ? 'Denied' : 'Approved'} by {g.decided_by ? person(g.decided_by) : 'someone'}<br /><Mono>{full(g.decided_at)}</Mono>{g.decision_note && <p>{g.decision_note}</p>}{g.revoked_at && <p>Ended early {full(g.revoked_at)}{g.revoked_by && ` by ${person(g.revoked_by)}`}</p>}</> : g.state === 'lapsed' ? 'Nobody decided' : 'Not yet'}</td>
              <td>{g.state === 'active' && (mine(g) || decides) && <Button small onClick={() => setEnding(g)}>End now</Button>}</td></tr>))}</Table>)}</Loaded>
      </Card>
      {asking && <Ask onClose={() => setAsking(false)} />}
      {deciding && <Decide {...deciding} who={who(deciding.g)} onClose={() => setDeciding(null)} />}
      {ending && <Confirm title="End this access now?" icon="shield_person" action="End now" m={end} onRun={() => end.mutate(ending)} onClose={() => setEnding(null)}><p className="font-body text-body-md">{mine(ending) ? 'You lose' : `${who(ending)} loses`} the {words(ending.role).toLowerCase()} role at once. A new request needs a new approval.</p></Confirm>}
    </Page>
  );
}

function Ask({ onClose }: { onClose: () => void }) {
  const { me } = useApp();
  const roles = ROLES.filter((r) => !me.roles.includes(r));
  const [role, setRole] = useState(roles[0]!), [reason, setReason] = useState(''), [minutes, setMinutes] = useState('60');
  const n = Number(minutes), bad = !Number.isInteger(n) || n < 5 || n > 240;
  const send = useSend(() => apiSend('POST', '/break-glass', { role, reason: reason.trim(), minutes: n }), ['/break-glass'], onClose);
  return (
    <Confirm title="Ask for temporary access" icon="shield_person" action="Send the request" m={send} disabled={bad || reason.trim().length < 10} onRun={() => send.mutate(undefined)} onClose={onClose}>
      <Field label="Role you need"><Select value={role} onChange={(e) => setRole(e.target.value as Grant['role'])}>{roles.map((r) => <option key={r} value={r}>{words(r)}</option>)}</Select></Field>
      <Field label="Why" hint="At least 10 characters. The administrators and auditors read it."><TextArea maxLength={2000} value={reason} onChange={(e) => setReason(e.target.value)} placeholder="The supervisor on shift can’t be reached and FLT-0409 must be verified" /></Field>
      <Field label="Minutes" hint="5 to 240, from the moment it is approved."><Input type="number" min={5} max={240} value={minutes} aria-invalid={bad} onChange={(e) => setMinutes(e.target.value)} /></Field>
      <p className="font-body text-body-sm text-light-on-surface-variant">The request lapses after 60 minutes if nobody decides.</p>
    </Confirm>
  );
}

function Decide({ g, approve, who, onClose }: { g: Grant; approve: boolean; who: string; onClose: () => void }) {
  const [note, setNote] = useState('');
  const send = useSend(() => apiSend('POST', `/break-glass/${g.id}/decision`, { approve, note: note.trim() || null }), ['/break-glass'], onClose);
  return (
    <Confirm title={approve ? `Approve ${words(g.role).toLowerCase()} access?` : 'Deny this request?'} icon="shield_person" action={approve ? 'Approve' : 'Deny'} m={send} onRun={() => send.mutate(undefined)} onClose={onClose}>
      <p className="font-body text-body-md">{approve ? `${who} can do everything the ${words(g.role).toLowerCase()} role allows for ${g.minutes} minutes from now, except approve access, set legal holds, change retention or register browsers.` : `${who} keeps only the role they have.`}</p>
      <p className="font-body text-body-md">Their reason: {g.reason}</p>
      <Field label="Note (optional)"><TextArea maxLength={2000} value={note} onChange={(e) => setNote(e.target.value)} /></Field>
    </Confirm>
  );
}

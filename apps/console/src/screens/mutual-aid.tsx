import { useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { useGet, useSend } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { full } from '../lib/format.ts';
import { Check, Confirm, CopyLine, Field, Table } from '../ui/forms.tsx';
import { Badge, Button, Card, CardHeader, Dialog, ErrorNote, Input, Loaded, Select, type Tone } from '../ui/kit.tsx';
import { Qr } from '../ui/qr.tsx';
import { LiveChip, Page } from '../ui/shell.tsx';

type Code = Schemas['EnrolmentCode'];
type Guest = Schemas['Guest'];
const STATUS: Record<Code['status'], [string, Tone]> = { active: ['Active', 'success'], expired: ['Expired', 'info'], used_up: ['Used up', 'info'], revoked: ['Revoked', 'info'] };

/** Territory names: every territory is a row here, with or without faults. */
function useTerritories() {
  const q = useGet('/fault-summaries/areas', { query: { by: 'territory' } }), list = q.data?.areas ?? [];
  return { q, list, name: (id: string) => list.find((t) => t.id === id)?.name ?? id };
}

export default function MutualAidScreen() {
  const { storms, now } = useApp();
  const [storm, setStorm] = useState('');
  const codes = useGet('/mutual-aid/codes', { query: { storm_event_id: storm || undefined }, keep: true }), guests = useGet('/mutual-aid/guests');
  const territory = useTerritories().name, event = (id: string) => storms.find((s) => s.id === id)?.name ?? id;
  const [making, setMaking] = useState(false), [ending, setEnding] = useState<{ code: Code } | { guest: Guest } | null>(null);
  const done = () => setEnding(null);
  const revoke = useSend((c: Code) => apiSend('POST', `/mutual-aid/codes/${c.id}/revocation`), ['/mutual-aid'], done);
  const end = useSend((g: Guest) => apiSend('POST', `/mutual-aid/guests/${g.user_id}/end`), ['/mutual-aid', '/users', '/crews'], done);
  return (
    <Page title="Mutual aid" right={<LiveChip />}>
      <Card label="Codes">
        <CardHeader title="Codes for visiting crews" icon="qr_code" right={<Button small kind="secondary" icon="add" onClick={() => setMaking(true)}>New code</Button>} />
        <p className="font-body text-body-md text-light-on-surface-variant">A visiting worker enters the code in the Rscribe app and gets an account for one storm and one territory. The account ends by itself.</p>
        <Field label="Storm event" className="self-start"><Select value={storm} onChange={(e) => setStorm(e.target.value)}><option value="">Every storm event</option>{storms.map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}</Select></Field>
        <Loaded query={codes} what="codes">{({ codes: list }) => (
          <Table label="Code list" head={['For', 'Storm event', 'Territory', 'Status', 'Used', 'Works until', 'Account lasts', '']} empty={!list.length && 'No codes yet.'}>{list.map((c) => (
            <tr key={c.id}><td className="font-label text-label-lg">{c.note ?? 'No note'}</td><td>{event(c.storm_event_id)}</td><td>{territory(c.territory_id)}</td><td><Badge tone={STATUS[c.status][1]}>{STATUS[c.status][0]}</Badge></td>
              <td>{c.uses} of {c.max_uses}</td><td>{full(c.expires_at)}</td><td>{c.guest_hours} hours</td><td>{c.status === 'active' && <Button small onClick={() => setEnding({ code: c })}>Revoke</Button>}</td></tr>))}</Table>)}</Loaded>
      </Card>
      <Card label="Guests">
        <CardHeader title="Guests" icon="handshake" right={guests.data && `${guests.data.guests.filter((g) => g.active).length} WITH ACCESS`} />
        <Loaded query={guests} what="guests">{({ guests: list }) => (
          <Table label="Guest list" head={['Name', 'Company', 'Storm event', 'Territory', 'Access', '']} empty={!list.length && 'Nobody has used a code yet.'}>{list.map((g) => { const on = g.active && Date.parse(g.expires_at) > now; return (
            <tr key={g.user_id}><td className="font-label text-label-lg">{g.display_name ?? g.username}</td><td>{g.company}</td><td>{event(g.storm_event_id)}</td><td>{territory(g.territory_id)}</td>
              <td><Badge tone={on ? 'success' : 'info'}>{on ? 'Has access' : 'Ended'}</Badge> {on ? 'until' : ''} {full(g.expires_at)}</td><td>{on && <Button small onClick={() => setEnding({ guest: g })}>End access now</Button>}</td></tr>); })}</Table>)}</Loaded>
      </Card>
      {making && <NewCode onClose={() => setMaking(false)} />}
      {ending && 'code' in ending && <Confirm title="Revoke this code?" icon="qr_code" sub={ending.code.note} action="Revoke" m={revoke} onRun={() => revoke.mutate(ending.code)} onClose={done}><p className="font-body text-body-md">Nobody else can use it. The {ending.code.uses} who already did keep their access; end that below if you need to.</p></Confirm>}
      {ending && 'guest' in ending && <Confirm title={`End ${ending.guest.display_name ?? ending.guest.username}’s access?`} icon="handshake" sub={ending.guest.company} action="End access now" m={end} onRun={() => end.mutate(ending.guest)} onClose={done}><p className="font-body text-body-md">Their phone stops working with Rscribe at once. What they reported stays. They need a new code to come back.</p></Confirm>}
    </Page>
  );
}

function NewCode({ onClose }: { onClose: () => void }) {
  const { storms, storm } = useApp();
  const open = storms.filter((s) => s.status === 'active');
  const { q: areas, list: territories } = useTerritories(), functions = useGet('/work-functions'), crews = useGet('/crews');
  const [f, set] = useState({ storm: open.find((s) => s.id === storm?.id)?.id ?? open[0]?.id ?? '', territory: '', crew: '', hours: '', valid: '24', uses: '20', note: '' }), [jobs, setJobs] = useState<string[]>([]);
  const make = useSend(() => apiSend<Code & { code: string }>('POST', '/mutual-aid/codes', { storm_event_id: f.storm, territory_id: f.territory, work_functions: jobs, crew_id: f.crew || null, guest_hours: f.hours ? Number(f.hours) : null, valid_hours: Number(f.valid), max_uses: Number(f.uses), note: f.note.trim() || null }), ['/mutual-aid/codes']);
  const within = (v: string, max: number) => Number.isInteger(Number(v)) && Number(v) >= 1 && Number(v) <= max;
  if (make.data) return (
    <Dialog title="The new code" icon="qr_code" onClose={onClose} footer={<Button kind="primary" onClick={onClose}>I’ve saved it</Button>}>
      <p className="rounded bg-warning-container text-on-warning-container p-gutter-sm font-body text-body-md">Copy or show the code now. You won’t see it again.</p>
      <CopyLine label="Code" text={make.data.code} />
      <Qr text={make.data.code} label="The same code as a QR code" />
      <p className="font-body text-body-md">Up to {make.data.max_uses} people can use it until {full(make.data.expires_at)}. Each gets access for {make.data.guest_hours} hours.</p>
    </Dialog>
  );
  return (
    <Dialog title="New code" icon="qr_code" wide onClose={onClose} footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" disabled={make.isPending || !f.storm || !f.territory || !within(f.valid, 168) || !within(f.uses, 500) || (!!f.hours && !within(f.hours, 720))} onClick={() => make.mutate(undefined)}>Make the code</Button></>}>
      {!open.length && <p role="alert" className="font-body text-body-md text-light-error">Open a storm event first: a code belongs to one.</p>}
      <div className="grid sm:grid-cols-2 gap-gutter-md">
        <Field label="Storm event"><Select value={f.storm} onChange={(e) => set({ ...f, storm: e.target.value })}>{open.map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}</Select></Field>
        <Field label="Territory" hint="The guest sees only this one."><Select value={f.territory} onChange={(e) => set({ ...f, territory: e.target.value })}><option value="">Choose a territory</option>{territories.map((t) => <option key={t.id} value={t.id}>{t.name}</option>)}</Select></Field>
        <Field label="Crew (optional)"><Select value={f.crew} onChange={(e) => set({ ...f, crew: e.target.value })}><option value="">No crew yet</option>{(crews.data?.crews ?? []).filter((c) => c.active).map((c) => <option key={c.id} value={c.id}>{c.name}</option>)}</Select></Field>
        <Field label="Who it is for (optional)"><Input maxLength={200} value={f.note} onChange={(e) => set({ ...f, note: e.target.value })} placeholder="Lakeside Power, 2 line crews" /></Field>
        <Field label="Code works for (hours, up to 168)"><Input type="number" min={1} max={168} value={f.valid} onChange={(e) => set({ ...f, valid: e.target.value })} /></Field>
        <Field label="People who can use it (up to 500)"><Input type="number" min={1} max={500} value={f.uses} onChange={(e) => set({ ...f, uses: e.target.value })} /></Field>
        <Field label="Account lasts (hours, optional)" hint="Your organization’s limit is used when this is empty or longer."><Input type="number" min={1} max={720} value={f.hours} onChange={(e) => set({ ...f, hours: e.target.value })} /></Field>
      </div>
      <fieldset className="flex flex-wrap gap-gutter-md"><legend className="font-label text-label-lg pb-gutter-xs">Work they do (optional)</legend>{(functions.data?.work_functions ?? []).map((w) => <Check key={w.code} label={w.name} checked={jobs.includes(w.code)} onChange={(on) => setJobs(on ? [...jobs, w.code] : jobs.filter((j) => j !== w.code))} />)}</fieldset>
      <ErrorNote error={make.error ?? areas.error ?? functions.error} />
    </Dialog>
  );
}

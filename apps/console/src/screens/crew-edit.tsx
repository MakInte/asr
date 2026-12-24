// Setting up a crew and who is on it (§7.5).
import { useMemo, useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { useGet, useSend } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { Check, Confirm, Field } from '../ui/forms.tsx';
import { Badge, Button, Dialog, ErrorNote, Input, Loaded, Select } from '../ui/kit.tsx';

type Crew = Schemas['Crew'];
const AFTER = ['/crews', '/roster', '/users'];

export function NewCrew({ onClose, onMade }: { onClose: () => void; onMade: (c: Crew) => void }) {
  const { storm, storms, can } = useApp();
  const open = storms.filter((s) => s.status === 'active');
  const [f, set] = useState({ name: '', storm: open.find((s) => s.id === storm?.id)?.id ?? '', work: '', territory: '', aid: false });
  const functions = useGet('/work-functions'), areas = useGet('/fault-summaries/areas', { query: { by: 'territory' }, enabled: can('summary.read') });
  const make = useSend(() => apiSend<Crew>('POST', '/crews', { name: f.name.trim(), storm_event_id: f.storm || null, work_function: f.work || null, territory_id: f.territory || null, mutual_aid: f.aid }), AFTER, (c) => { onMade(c); });
  return (
    <Confirm title="New crew" icon="groups" action="Create crew" m={make} disabled={!f.name.trim()} onRun={() => make.mutate(undefined)} onClose={onClose}>
      <Field label="Name"><Input autoFocus maxLength={100} value={f.name} onChange={(e) => set({ ...f, name: e.target.value })} placeholder="Crew 7" /></Field>
      <Field label="Storm event" hint="With none, the crew is listed in every storm."><Select value={f.storm} onChange={(e) => set({ ...f, storm: e.target.value })}><option value="">None: a standing crew</option>{open.map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}</Select></Field>
      <Field label="Work function"><Select value={f.work} onChange={(e) => set({ ...f, work: e.target.value })}><option value="">Not set</option>{(functions.data?.work_functions ?? []).map((w) => <option key={w.code} value={w.code}>{w.name}</option>)}</Select></Field>
      <Field label="Territory"><Select value={f.territory} onChange={(e) => set({ ...f, territory: e.target.value })}><option value="">Not set</option>{(areas.data?.areas ?? []).map((a) => <option key={a.id ?? a.name} value={a.id ?? ''}>{a.name}</option>)}</Select></Field>
      <Check label="A mutual-aid crew, from another company" checked={f.aid} onChange={(aid) => set({ ...f, aid })} />
    </Confirm>
  );
}

export function EditMembers({ crew, crewName, onClose }: { crew: Crew; crewName: (id: string) => string; onClose: () => void }) {
  const users = useGet('/users');
  const [pick, setPick] = useState(''), [lead, setLead] = useState(false);
  const put = (user: string, isLead: boolean) => apiSend<Crew>('PUT', `/crews/${crew.id}/members/${user}`, { lead: isLead });
  // The server lets a crew have two leads, so the earlier one steps down once the new one is in.
  const setAs = async (user: string, isLead: boolean) => { await put(user, isLead); if (isLead) for (const m of crew.members) if (m.lead && m.user_id !== user) await put(m.user_id, false); };
  const promote = useSend((user: string) => setAs(user, true), AFTER);
  const add = useSend(() => setAs(pick, lead), AFTER, () => { setPick(''); setLead(false); });
  const remove = useSend((user: string) => apiSend('DELETE', `/crews/${crew.id}/members/${user}`), AFTER);
  const busy = add.isPending || promote.isPending || remove.isPending;
  const others = useMemo(() => (users.data?.users ?? []).filter((u) => u.crew_id !== crew.id && u.status === 'active').sort((a, b) => Number(!!a.crew_id) - Number(!!b.crew_id) || (a.display_name ?? '').localeCompare(b.display_name ?? '')), [users.data, crew.id]);
  const chosen = others.find((u) => u.id === pick);
  return (
    <Dialog title={`${crew.name} members`} icon="groups" onClose={onClose} footer={<Button kind="primary" onClick={onClose}>Done</Button>}>
      <ul aria-label="Members" className="rounded border border-light-outline-variant divide-y divide-light-outline-variant">
        {crew.members.map((m) => {
          const name = m.display_name ?? 'Unnamed';
          return <li key={m.user_id} className="p-gutter-sm flex flex-wrap items-center justify-between gap-gutter-sm"><span className="font-label text-label-lg">{name} {m.lead && <Badge tone="teal">Lead</Badge>}</span>
            <span className="flex gap-gutter-xs">{!m.lead && <Button small aria-label={`Make ${name} the lead`} disabled={busy} onClick={() => promote.mutate(m.user_id)}>Make lead</Button>}<Button small aria-label={`Remove ${name}`} disabled={busy} onClick={() => remove.mutate(m.user_id)}>Remove</Button></span></li>;
        })}
        {!crew.members.length && <li className="p-gutter-sm font-body text-body-sm text-light-on-surface-variant">Nobody is on this crew yet.</li>}
      </ul>
      <Loaded query={users} what="people">{() => <>
        <Field label="Add someone"><Select disabled={busy} value={pick} onChange={(e) => setPick(e.target.value)}><option value="">Choose a person</option>{others.map((u) => <option key={u.id} value={u.id}>{u.display_name ?? 'Unnamed'}{u.crew_id ? ` (now on ${crewName(u.crew_id)})` : ' (no crew)'}</option>)}</Select></Field>
        {chosen?.crew_id && <p role="status" className="rounded bg-warning-container text-on-warning-container p-gutter-sm font-body text-body-md">{chosen.display_name ?? 'This person'} {chosen.lead ? 'leads' : 'is on'} {crewName(chosen.crew_id)}. A person is on one crew at a time, so adding them here takes them off it.</p>}
        <div className="flex flex-wrap items-center justify-between gap-gutter-sm"><Check label="As the crew’s lead" checked={lead} onChange={setLead} /><Button kind="secondary" icon="add" disabled={!pick || busy} onClick={() => add.mutate(undefined)}>{chosen?.crew_id ? 'Move to this crew' : 'Add to crew'}</Button></div>
      </>}</Loaded>
      <ErrorNote error={add.error ?? promote.error ?? remove.error} />
    </Dialog>
  );
}

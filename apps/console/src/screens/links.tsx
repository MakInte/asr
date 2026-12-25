// Faults that may be the same thing: suggested links to settle, links made by hand, and the group a merge makes.
import { useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { useGet, useSend } from '../api/hooks.ts';
import { FAULT_QUERIES } from '../api/people.ts';
import { useApp } from '../app.tsx';
import { faultName } from '../lib/format.ts';
import { Link } from '../lib/router.tsx';
import type { LonLat } from '../map/map-view.tsx';
import { StatusBadge } from '../ui/fault-bits.tsx';
import { Check, Confirm, Field, TextArea } from '../ui/forms.tsx';
import { Badge, Button, ErrorNote, Loaded, Mono, Segments } from '../ui/kit.tsx';
import { Existing } from './fault.tsx';

type FaultLink = Schemas['FaultLink'];
type Group = Schemas['FaultGroup'];
type Flag = Schemas['HazardFlag'];
const MERGE = 'The later fault becomes a duplicate of the group’s first one. Each keeps its own reports and photos, and splitting the group undoes it.';
const Fault = ({ id }: { id: string }) => <Link to={`/?fault=${id}`} className="font-mono text-mono-sm text-light-secondary underline">{faultName(id)}</Link>;

export function LinksSection({ f }: { f: Flag }) {
  const { can } = useApp();
  const q = useGet('/hazard-flags/{fid}/links', { params: { fid: f.id } });
  const [deciding, setDeciding] = useState<{ l: FaultLink; yes: boolean } | null>(null);
  const [open, setOpen] = useState<'link' | 'split' | null>(null);
  const links = (q.data?.links ?? []).filter((l) => l.state === 'suggested' || (l.state === 'confirmed' && l.kind === 'related')), g = q.data?.group && !q.data.group.dissolved_at ? q.data.group : null;
  const others = g ? g.members.filter((m) => m.id !== g.primary_flag_id) : [];
  return (
    <>
      <div className="flex items-center justify-between min-h-8"><h3 className="font-label text-label-sm text-light-on-surface-variant uppercase">Linked faults</h3>{can('fault.link') && <Button small icon="link" onClick={() => setOpen('link')}>Link a fault</Button>}</div>
      <ErrorNote error={q.error} />
      {links.map((l) => { const other = l.a === f.id ? l.b : l.a, sure = l.state === 'suggested'; return (
        <div key={l.id} className="px-gutter-sm py-gutter-xs rounded bg-light-surface-container-low border border-light-outline-variant flex flex-col gap-gutter-xs">
          <p className="flex flex-wrap items-center gap-gutter-xs font-body text-body-sm">{sure && <Badge tone="warning">Suggested</Badge>}{l.kind === 'duplicate' ? 'May be the same fault as' : 'Related to'} <Fault id={other} />{sure && l.score != null && <Mono>{Math.round(l.score * 100)}% MATCH</Mono>}</p>
          {!!l.reasons.length && <p className="font-body text-body-sm text-light-on-surface-variant">{(l.reasons as string[]).join(' · ')}</p>}
          {l.note && <p className="font-body text-body-sm text-light-on-surface-variant">“{l.note}”</p>}
          {sure && can('fault.link') && <div className="flex gap-gutter-xs"><Button small kind="secondary" onClick={() => setDeciding({ l, yes: true })}>{l.kind === 'duplicate' ? 'Same fault' : 'Related'}</Button><Button small onClick={() => setDeciding({ l, yes: false })}>{l.kind === 'duplicate' ? 'Separate faults' : 'Not related'}</Button></div>}
        </div>); })}
      {g && <div className="px-gutter-sm py-gutter-xs rounded bg-light-surface-container-low border border-light-outline-variant flex items-center justify-between gap-gutter-sm">
        <p className="font-body text-body-sm">{g.primary_flag_id === f.id ? `${others.length} ${others.length === 1 ? 'duplicate is' : 'duplicates are'} grouped under this fault.` : <>Grouped under <Fault id={g.primary_flag_id} />.</>}{g.state === 'auto' && ' Grouped by a rule; nobody has checked it.'}</p>
        <Button small onClick={() => setOpen('split')}>See group</Button></div>}
      {q.data && !links.length && !g && <p className="font-body text-body-sm text-light-on-surface-variant">None.</p>}
      {deciding && <Decide {...deciding} onClose={() => setDeciding(null)} />}
      {open === 'link' && <LinkDialog f={f} onClose={() => setOpen(null)} />}
      {open === 'split' && g && <GroupDialog g={g} onClose={() => setOpen(null)} />}
    </>
  );
}

function Decide({ l, yes, onClose }: { l: FaultLink; yes: boolean; onClose: () => void }) {
  const [note, setNote] = useState('');
  const m = useSend(() => apiSend('POST', `/fault-links/${l.id}/${yes ? 'confirm' : 'reject'}`, note.trim() ? { note: note.trim() } : {}), FAULT_QUERIES, onClose);
  const same = l.kind === 'duplicate';
  return (
    <Confirm title={yes ? (same ? 'Merge these faults' : 'Link these faults') : same ? 'Keep them separate' : 'Not related'} icon="link" sub={`${faultName(l.a)} and ${faultName(l.b)}`} action={yes ? (same ? 'Merge' : 'Link') : 'Keep separate'} m={m} onRun={() => m.mutate(undefined)} onClose={onClose}>
      <p className="font-body text-body-md">{!yes ? 'This pair won’t be suggested again.' : same ? MERGE : 'Both stay open; each shows the other.'}</p>
      <Field label="Note (optional)"><TextArea maxLength={500} value={note} onChange={(e) => setNote(e.target.value)} /></Field>
    </Confirm>
  );
}

function LinkDialog({ f, onClose }: { f: Flag; onClose: () => void }) {
  const [lon, lat] = f.point.coordinates as LonLat;
  const near = useGet('/hazard-flags', { query: { lat, lon, radius_m: 1600 } });
  const flags = (near.data?.flags ?? []).filter((x) => x.id !== f.id).sort((a, b) => (a.distance_m ?? 0) - (b.distance_m ?? 0)).slice(0, 20);
  const [pick, setPick] = useState<string | null>(null), [kind, setKind] = useState<'related' | 'duplicate'>('related'), [note, setNote] = useState('');
  const m = useSend(() => apiSend('POST', '/fault-links', { a: f.id, b: pick!, kind, ...(note.trim() ? { note: note.trim() } : {}) }), FAULT_QUERIES, onClose);
  return (
    <Confirm title={`Link ${faultName(f.id)}`} icon="link" action={kind === 'duplicate' ? 'Merge' : 'Link'} disabled={!pick} m={m} onRun={() => m.mutate(undefined)} onClose={onClose}>
      <Segments label="How they are linked" value={kind} onChange={setKind} options={[['related', 'Related'], ['duplicate', 'Same fault']]} />
      <p className="font-body text-body-sm text-light-on-surface-variant">{kind === 'duplicate' ? MERGE : 'Both stay open; each shows the other.'}</p>
      <Loaded query={near} what="nearby faults">{() => flags.length ? <Existing flags={flags} value={pick} onPick={setPick} /> : <p className="font-body text-body-md">No other fault within a mile.</p>}</Loaded>
      <Field label="Note (optional)"><TextArea maxLength={500} value={note} onChange={(e) => setNote(e.target.value)} /></Field>
    </Confirm>
  );
}

function GroupDialog({ g, onClose }: { g: Group; onClose: () => void }) {
  const { can, hazardName } = useApp();
  const members = g.members.filter((m) => m.id !== g.primary_flag_id), first = g.members.find((m) => m.id === g.primary_flag_id);
  const [out, setOut] = useState<string[]>([]), [note, setNote] = useState('');
  const all = out.length === members.length;
  const m = useSend(() => apiSend('POST', `/fault-groups/${g.id}/split`, { ...(all ? {} : { flag_ids: out }), ...(note.trim() ? { note: note.trim() } : {}) }), FAULT_QUERIES, onClose);
  const line = (f: Flag) => <span className="flex flex-wrap items-center gap-gutter-xs font-body text-body-md"><Mono className="text-light-on-surface">{faultName(f.id)}</Mono>{hazardName(f.hazard_type)}<StatusBadge status={f.status} /></span>;
  return (
    <Confirm title="Group of faults" icon="account_tree" sub={`${g.members.length} faults`} action={all ? 'Split up the group' : `Take out ${out.length || ''}`.trim()} disabled={!out.length || !can('fault.link')} m={m} onRun={() => m.mutate(undefined)} onClose={onClose}>
      {first && <div><h3 className="font-label text-label-lg">Leads the group</h3>{line(first)}</div>}
      <fieldset className="flex flex-col gap-gutter-xs"><legend className="font-label text-label-lg">Duplicates{can('fault.link') && ': check the ones that don’t belong'}</legend>
        {members.map((f) => can('fault.link') ? <Check key={f.id} label={line(f)} checked={out.includes(f.id)} onChange={(on) => setOut(on ? [...out, f.id] : out.filter((x) => x !== f.id))} /> : <div key={f.id}>{line(f)}</div>)}</fieldset>
      {can('fault.link') && <><p className="font-body text-body-sm text-light-on-surface-variant">Each one taken out goes back to the status it had before the merge.</p>
        <Field label="Note (optional)"><TextArea maxLength={500} value={note} onChange={(e) => setNote(e.target.value)} /></Field></>}
    </Confirm>
  );
}

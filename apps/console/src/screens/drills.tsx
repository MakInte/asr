import { useMemo, useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { isProblem, useGet, useSend } from '../api/hooks.ts';
import { usePeople } from '../api/people.ts';
import { duration, full, words } from '../lib/format.ts';
import { Link, navigate } from '../lib/router.tsx';
import { boundsOf, MapView, type LonLat } from '../map/map-view.tsx';
import { CopyLine, Field, Table, TextArea } from '../ui/forms.tsx';
import { Badge, Button, Card, CardHeader, Dialog, ErrorNote, Loaded, Mono, Select } from '../ui/kit.tsx';
import { LiveChip, Page } from '../ui/shell.tsx';
import { Close } from './storms.tsx';

type Drill = Schemas['Drill'];
const PAD = { top: 50, right: 50, bottom: 50, left: 50 };
/** 3725 → "1:02:05" from the drill's start. */
const at = (s: number) => [Math.floor(s / 3600), Math.floor(s / 60) % 60, s % 60].map((n) => String(n).padStart(2, '0')).join(':');

export default function DrillsScreen({ id }: { id?: string }) { return id ? <Detail id={id} /> : <List />; }

function List() {
  const drills = useGet('/drills');
  const [making, setMaking] = useState(false);
  return (
    <Page title="Drills" right={<LiveChip />}>
      <Card label="Drills">
        <CardHeader title="Storm drills" icon="exercise" right={<Button small kind="secondary" icon="add" onClick={() => setMaking(true)}>New drill</Button>} />
        <p className="font-body text-body-md text-light-on-surface-variant">A drill plays a scripted storm with real people and phones. What they report is exercise data: it stays out of real figures, exports and summaries.</p>
        <Loaded query={drills} what="drills">{({ drills: list }) => (
          <Table label="Drill list" head={['Name', 'Status', 'Calls', 'People', 'Made']} empty={!list.length && 'No drills yet.'}>{list.map((d) => (
            <tr key={d.id}><td><Link to={`/drills/${d.id}`} className="underline text-light-primary font-label text-label-lg">{d.name}</Link></td><td><Badge tone={d.storm_status === 'active' ? 'blue' : 'info'}>{d.storm_status}</Badge></td><td>{d.calls}</td><td>{Object.keys(d.cast).length}</td><td>{full(d.created_at)}</td></tr>))}</Table>)}</Loaded>
      </Card>
      {making && <NewDrill onClose={() => setMaking(false)} />}
    </Page>
  );
}

interface Scenario { version: 1; name: string; crews?: { name: string; members: string[] }[]; calls: { id: string; part: string; at_s: number; say: string }[] }
/** The first look at a script, before the server checks it in full. Returns what is wrong, or the script and its parts. */
export function readScenario(text: string): { error: string } | { scenario: Scenario; parts: string[] } {
  let s: Scenario;
  try { s = JSON.parse(text); } catch (e) { return { error: `This isn’t valid JSON: ${(e as Error).message}` }; }
  if (typeof s !== 'object' || s === null || Array.isArray(s)) return { error: 'The script must be one JSON object.' };
  if (s.version !== 1) return { error: 'The script needs "version": 1.' };
  if (typeof s.name !== 'string' || !s.name.trim()) return { error: 'The script needs a "name".' };
  if (!Array.isArray(s.calls) || !s.calls.length) return { error: 'The script needs at least one call in "calls".' };
  const bad = s.calls.findIndex((c) => typeof c?.id !== 'string' || typeof c.part !== 'string' || !Number.isInteger(c.at_s) || typeof c.say !== 'string' || !Array.isArray((c as { point?: unknown }).point));
  if (bad >= 0) return { error: `Call ${bad + 1} needs an "id", a "part", a whole number "at_s", a "point" and what to "say".` };
  const members = Array.isArray(s.crews) ? s.crews.flatMap((c) => (Array.isArray(c?.members) ? c.members : [])) : [];
  return { scenario: s, parts: [...new Set([...members, ...s.calls.map((c) => c.part)])].sort() };
}

function NewDrill({ onClose }: { onClose: () => void }) {
  const [text, setText] = useState(''), [cast, setCast] = useState<Record<string, string>>({});
  const users = useGet('/users');
  const read = useMemo(() => (text.trim() ? readScenario(text) : null), [text]);
  const parts = read && 'parts' in read ? read.parts : [];
  const chosen = parts.map((p) => cast[p]).filter(Boolean), full = parts.length > 0 && chosen.length === parts.length && new Set(chosen).size === chosen.length;
  const make = useSend(() => apiSend<Drill>('POST', '/drills', { scenario: (read as { scenario: Scenario }).scenario, cast: Object.fromEntries(parts.map((p) => [p, cast[p]])) }), ['/drills', '/storm-events', '/crews', '/patrol-zones', '/users'], (d) => navigate(`/drills/${d.id}`));
  const people = (users.data?.users ?? []).filter((u) => u.status === 'active');
  return (
    <Dialog title="New drill" icon="exercise" wide onClose={onClose} footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" disabled={!full || make.isPending} onClick={() => make.mutate(undefined)}>Start the drill</Button></>}>
      <Field label="Script file (JSON)"><input type="file" accept="application/json,.json" onChange={(e) => void e.target.files?.[0]?.text().then(setText)} className="font-body text-body-md" /></Field>
      <Field label="Or paste the script" hint="The format is schemas/drill-scenario.schema.json. An example is in schemas/examples."><TextArea rows={text ? 4 : 6} value={text} onChange={(e) => setText(e.target.value)} className="!font-mono !text-mono-sm" /></Field>
      {read && 'error' in read && <p role="alert" className="font-body text-body-md text-light-error">{read.error}</p>}
      {read && 'scenario' in read && <>
        <p className="font-body text-body-md"><strong>{read.scenario.name}</strong>: {read.scenario.calls.length} calls, {parts.length} parts. Everyone opens the app when you start; the first call is {duration(Math.min(...read.scenario.calls.map((c) => c.at_s)))} in.</p>
        <fieldset className="grid sm:grid-cols-2 gap-gutter-md"><legend className="font-label text-label-lg pb-gutter-xs">Who plays each part (one person per part)</legend>
          {parts.map((p) => <Field key={p} label={p}><Select value={cast[p] ?? ''} onChange={(e) => setCast({ ...cast, [p]: e.target.value })}><option value="">Choose a person</option>
            {people.map((u) => <option key={u.id} value={u.id} disabled={cast[p] !== u.id && chosen.includes(u.id)}>{u.display_name ?? u.id}{u.crew_id ? ' (on a crew)' : ''}</option>)}</Select></Field>)}
        </fieldset>
        <p className="font-body text-body-sm text-light-on-surface-variant">Someone on a real storm’s crew, or on a standing crew, can’t take part.</p>
      </>}
      <ErrorNote error={users.error ?? (isProblem(make.error, 'in_real_crew') ? new Error(`${words(make.error.detail ?? '')}. Take them off that crew, or choose someone else.`) : make.error)} />
    </Dialog>
  );
}

function Detail({ id }: { id: string }) {
  const drill = useGet('/drills/{drill_id}', { params: { drill_id: id } });
  const script = useGet('/drills/{drill_id}/script', { params: { drill_id: id } });
  const result = useGet('/drills/{drill_id}/result', { params: { drill_id: id }, refetchMs: drill.data?.storm_status === 'active' ? 30_000 : undefined });
  const storms = useGet('/storm-events');
  const person = usePeople();
  const [part, setPart] = useState(''), [ending, setEnding] = useState(false);
  const storm = storms.data?.storm_events.find((s) => s.id === drill.data?.storm_event_id);
  return (
    <Page title={drill.data?.name ?? 'Drill'} right={<LiveChip />}>
      <Link to="/drills" className="self-start font-label text-label-lg underline text-light-primary">All drills</Link>
      <Loaded query={drill} what="the drill">{(d) => (
        <Card label="Drill">
          <CardHeader title={d.name} icon="exercise" right={<Badge tone={d.storm_status === 'active' ? 'blue' : 'info'}>{d.storm_status}</Badge>} />
          <p className="font-body text-body-md">{d.calls} calls. Made {full(d.created_at)} by {person(d.created_by)}.</p>
          <ul className="flex flex-wrap gap-gutter-sm">{Object.entries(d.cast).map(([p, u]) => <li key={p} className="rounded border border-light-outline-variant px-gutter-sm py-gutter-xs font-body text-body-sm"><Mono>{p}</Mono> {person(u)}</li>)}</ul>
          {storm?.status === 'active' && <Button kind="primary" className="self-start" onClick={() => setEnding(true)}>End the drill</Button>}
        </Card>)}</Loaded>
      <Card label="Result">
        <CardHeader title="Result" icon="fact_check" right={result.data && `${result.data.totals.ok} OF ${result.data.totals.calls} AS EXPECTED`} />
        <Loaded query={result} what="the result">{(r) => <>
          <p className="font-body text-body-md">{r.totals.played} of {r.totals.calls} calls played, {r.totals.reports} reports, {r.totals.faults} faults{r.totals.extra_sessions ? `, ${r.totals.extra_sessions} recordings not in the script` : ''}.</p>
          <Table label="Result by call" head={['Call', 'Part', 'What came of it', 'Expected', 'Checks', '']}>{r.calls.map((c) => (
            <tr key={c.call_id}><td className="font-mono text-mono-sm">{c.call_id}</td><td className="font-mono text-mono-sm">{c.part}</td><td>{got(c.got)}</td><td>{Object.entries(c.expect).map(([k, v]) => <p key={k}>{words(k)}: {said(v)}</p>)}</td>
              <td>{Object.entries(c.checks).map(([k, ok]) => <p key={k} className={ok ? '' : 'text-light-error'}>{words(k)}: {ok ? 'yes' : 'no'}</p>)}</td><td><Badge tone={c.ok ? 'success' : c.got.session === 'missing' ? 'info' : 'error'}>{c.ok ? 'OK' : c.got.session === 'missing' ? 'Not played' : 'Differs'}</Badge></td></tr>))}</Table>
          <p className="font-body text-body-sm text-light-on-surface-variant">Result fingerprint. Two runs that went the same way have the same one.</p><CopyLine label="Result fingerprint" text={r.result_sha256} />
        </>}</Loaded>
      </Card>
      <Card label="Script">
        <CardHeader title="Script" icon="schedule" right={script.data && <Select aria-label="Part" value={part} onChange={(e) => setPart(e.target.value)}><option value="">Every part</option>{[...new Set(script.data.steps.map((s) => s.part))].map((p) => <option key={p}>{p}</option>)}</Select>} />
        <Loaded query={script} what="the script">{(s) => { const steps = s.steps.filter((x) => !part || x.part === part); return <Steps key={part} steps={steps} />; }}</Loaded>
      </Card>
      {ending && storm && <Close s={storm} onClose={() => setEnding(false)} />}
    </Page>
  );
}
const said = (v: unknown) => (typeof v === 'boolean' ? (v ? 'yes' : 'no') : Array.isArray(v) ? v.join(', ') || 'nobody' : words(String(v)));
function got(g: { session: string; outcome?: string | null; report?: boolean; hazard?: string | null; severity?: string | null; fault?: boolean; fault_in_drill?: boolean }) {
  if (g.session === 'missing') return 'No recording yet';
  return [g.report ? 'Report' : `No report (${words(g.outcome ?? g.session).toLowerCase()})`, g.hazard && words(g.hazard).toLowerCase(), g.severity, g.fault && (g.fault_in_drill === false ? 'fault outside the drill' : 'fault filed')].filter(Boolean).join(', ');
}

function Steps({ steps }: { steps: { call_id: string; part: string; at_s: number; point: number[]; say: string; clip: string | null }[] }) {
  const bounds = useMemo(() => boundsOf(steps.map((s) => s.point)), [steps.length]);
  return (
    <div className="grid lg:grid-cols-2 gap-gutter-md items-start">
      <ol className="divide-y divide-light-outline-variant max-h-[60vh] overflow-y-auto" tabIndex={0} aria-label="Calls in order">{steps.toSorted((a, b) => a.at_s - b.at_s).map((s, i) => <li key={s.call_id} className="py-gutter-sm flex gap-gutter-md"><Mono className="shrink-0 text-light-primary">{at(s.at_s)}</Mono><div><Mono>{i + 1} · {s.part}</Mono><p className="font-body text-body-md">“{s.say}”</p>{s.clip && <Mono>Clip: {s.clip}</Mono>}</div></li>)}</ol>
      <MapView label="Where to stand for each call" className="h-96 rounded border border-light-outline-variant" on={{}} bounds={bounds} padding={PAD}
        markers={steps.toSorted((a, b) => a.at_s - b.at_s).map((s, i) => ({ id: s.call_id, at: s.point as LonLat, node: <span title={s.part} className="px-gutter-xs rounded-full bg-light-tertiary text-light-on-tertiary font-mono text-mono-sm">{i + 1}</span> }))} />
    </div>
  );
}

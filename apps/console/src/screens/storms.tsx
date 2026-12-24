import { useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { useGet, useSend } from '../api/hooks.ts';
import { usePeople } from '../api/people.ts';
import { useApp } from '../app.tsx';
import { duration, full } from '../lib/format.ts';
import { navigate } from '../lib/router.tsx';
import { Check, Confirm, Field, Table } from '../ui/forms.tsx';
import { Badge, Button, Card, CardHeader, Input, Loaded } from '../ui/kit.tsx';
import { LiveChip, Page } from '../ui/shell.tsx';

type Storm = Schemas['StormEvent'];
export default function StormsScreen() {
  const { can, now, setStorm } = useApp();
  const person = usePeople();
  const storms = useGet('/storm-events');
  const [dialog, setDialog] = useState<'new' | Storm | null>(null);
  return (
    <Page title="Storm events" right={<LiveChip />}>
      <Card label="Storm events">
        <CardHeader title="Storm events" icon="thunderstorm" right={can('storm.manage') && <Button small kind="secondary" icon="add" onClick={() => setDialog('new')}>Open a storm event</Button>} />
        <Loaded query={storms} what="storm events">{({ storm_events }) => (
          <Table label="Storm event list" head={['Name', 'Status', 'Opened', 'Ended', 'Length', 'Opened by', '']} empty={!storm_events.length && 'No storm event yet. Faults and reports filed now belong to none.'}>{storm_events.toSorted((a, b) => b.started_at.localeCompare(a.started_at)).map((s) => (
            <tr key={s.id}>
              <td className="font-label text-label-lg">{s.name} {s.exercise && <Badge tone="blue">Exercise</Badge>}</td><td><Badge tone={s.status === 'active' ? 'error' : 'info'}>{s.status}</Badge></td>
              <td>{full(s.started_at)}</td><td>{s.ended_at ? full(s.ended_at) : 'Still open'}</td><td>{duration(((s.ended_at ? Date.parse(s.ended_at) : now) - Date.parse(s.started_at)) / 1000)}</td><td>{person(s.created_by)}</td>
              <td><span className="flex gap-gutter-xs justify-end">{can('triage.read') && <Button small onClick={() => { setStorm(s.id); navigate(can('kpi.read') ? '/kpis' : '/'); }}>{can('kpi.read') ? 'See KPIs' : 'See on map'}</Button>}{can('storm.manage') && s.status === 'active' && <Button small onClick={() => setDialog(s)}>Close event</Button>}</span></td>
            </tr>))}</Table>)}</Loaded>
      </Card>
      {dialog === 'new' && <Open onClose={() => setDialog(null)} />}
      {dialog && dialog !== 'new' && <Close s={storms.data?.storm_events.find((s) => s.id === dialog.id) ?? dialog} onClose={() => setDialog(null)} />}
    </Page>
  );
}

function Open({ onClose }: { onClose: () => void }) {
  const { setStorm, storms } = useApp();
  const [name, setName] = useState(''), [exercise, setExercise] = useState(false);
  const open = useSend(() => apiSend<Storm>('POST', '/storm-events', { name: name.trim(), exercise }), ['/storm-events'], (s) => { setStorm(s.id); onClose(); });
  const now = storms.filter((s) => s.status === 'active' && !s.exercise);
  return (
    <Confirm title="Open a storm event" icon="thunderstorm" action="Open" m={open} disabled={!name.trim()} onRun={() => open.mutate(undefined)} onClose={onClose}>
      {now.length > 0 && <p className="rounded bg-warning-container text-on-warning-container p-gutter-sm font-body text-body-md">{now.map((s) => s.name).join(', ')} {now.length === 1 ? 'is' : 'are'} still open. Close {now.length === 1 ? 'it' : 'them'} first unless this is a separate storm.</p>}
      <Field label="Name"><Input autoFocus maxLength={100} value={name} onChange={(e) => setName(e.target.value)} placeholder="Jan-12 Ice Storm" /></Field>
      <Check label="This is an exercise. Use Drills instead when you have a script: it sets up the crews and calls." checked={exercise} onChange={setExercise} />
    </Confirm>
  );
}

export function Close({ s, onClose }: { s: Storm; onClose: () => void }) {
  const close = useSend(() => apiSend('POST', `/storm-events/${s.id}/closure`, undefined, { ifMatch: s.version }), ['/storm-events', '/drills'], onClose);
  return (
    <Confirm title={`Close ${s.name}?`} icon="thunderstorm" action="Close event" m={close} onRun={() => close.mutate(undefined)} onClose={onClose}>
      <p className="font-body text-body-md">A closed event can’t be opened again. Its faults, reports and figures stay as they are, and open faults stay open.</p>
    </Confirm>
  );
}

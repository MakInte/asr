// Every report the caller may see, with the server's filters, and photos found by their captions.
// The address holds the filters, so a view can be shared.
import { useEffect, useState } from 'react';
import type { Schemas } from '../api/client.ts';
import { useGet } from '../api/hooks.ts';
import { usePeople } from '../api/people.ts';
import { useApp } from '../app.tsx';
import { ago, clock, faultName, reportName, words } from '../lib/format.ts';
import { Link, setQuery, useLocation } from '../lib/router.tsx';
import { Check, Field, fromLocal, stampText, Table, toLocal } from '../ui/forms.tsx';
import { SeverityBadge } from '../ui/fault-bits.tsx';
import { Badge, Button, Card, CardHeader, Input, Loaded, Mono, NoData, Segments, Select, Time, type Tone } from '../ui/kit.tsx';
import { LiveChip, Page } from '../ui/shell.tsx';
import { Caption, Photo } from './report.tsx';

type State = Schemas['ReportSummary']['review_state'];
export const REVIEW: Record<State, [string, Tone]> = { machine_draft: ['Machine draft', 'warning'], pending_review: ['Awaiting the scouter', 'warning'], confirmed: ['Confirmed', 'success'], auto_accepted: ['Accepted automatically', 'success'], withdrawn: ['Withdrawn', 'info'] };
const WHY: Record<string, string> = { location_disputed: 'place disputed' };
const PER = 50;

export default function ReportsScreen() {
  const { query } = useLocation();
  const photos = query.get('view') === 'photos';
  return (
    <Page title="Reports" right={<LiveChip />}>
      <Segments label="What to list" value={photos ? 'photos' : 'reports'} onChange={(v) => setQuery({ view: v === 'photos' ? v : null })} options={[['reports', 'Reports'], ['photos', 'Photos']] as const} />
      {photos ? <Photos /> : <List />}
    </Page>
  );
}

function List() {
  const { can, now, storms } = useApp();
  const { query } = useLocation();
  const person = usePeople();
  const users = useGet('/users', { enabled: can('user.read') });
  const v = (k: string) => query.get(k) ?? '';
  const urgent = v('urgent') === '1', cursor = v('cursor');
  // The cursor only goes forward, so the pages already seen are remembered here for the way back.
  const [seen, setSeen] = useState<string[]>([]);
  const q = useGet('/reports', { query: { storm_event_id: v('storm') || undefined, user_id: v('by') || undefined, review_state: v('state') ? [v('state') as State] : undefined, urgent: urgent || undefined, since: v('since') || undefined, until: v('until') || undefined, cursor: cursor || undefined, limit: PER }, keep: true });
  const filter = (patch: Record<string, string | null>) => { setSeen([]); setQuery({ ...patch, cursor: null }); };
  const set = (k: string) => (e: { target: { value: string } }) => filter({ [k]: e.target.value || null });
  const review = urgent && v('state') === 'pending_review', any = ['storm', 'by', 'state', 'urgent', 'since', 'until'].some(v);
  return (
    <Card label="Reports">
      <CardHeader title="From the field" icon="assignment" right={<span className="flex gap-gutter-sm"><Button small aria-pressed={review} kind={review ? 'dark' : 'plain'} onClick={() => filter(review ? { state: null, urgent: null } : { state: 'pending_review', urgent: '1' })}>Needs review</Button>{any && <Button small icon="close" onClick={() => filter({ storm: null, by: null, state: null, urgent: null, since: null, until: null })}>Clear filters</Button>}</span>} />
      <div className="flex flex-wrap items-end gap-gutter-sm">
        <Field label="Storm"><Select value={v('storm')} onChange={set('storm')}><option value="">Any</option>{storms.map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}</Select></Field>
        <Field label="Made by"><Select value={v('by')} onChange={set('by')}><option value="">Anyone</option>{(users.data?.users ?? []).map((u) => <option key={u.id} value={u.id}>{u.display_name ?? 'Unnamed'}</option>)}</Select></Field>
        <Field label="Review"><Select value={v('state')} onChange={set('state')}><option value="">Any</option>{Object.entries(REVIEW).map(([k, [t]]) => <option key={k} value={k}>{t}</option>)}</Select></Field>
        <Field label="From"><Input type="datetime-local" value={toLocal(v('since') || null)} onChange={(e) => filter({ since: fromLocal(e.target.value) })} /></Field>
        <Field label="Until"><Input type="datetime-local" value={toLocal(v('until') || null)} onChange={(e) => filter({ until: fromLocal(e.target.value) })} /></Field>
        <Check label="Urgent only" checked={urgent} onChange={(on) => filter({ urgent: on ? '1' : null })} />
      </div>
      <Loaded query={q} what="reports">{(d) => <>
        <Table label="Report list" head={['Report', 'What was said', 'Severity', 'Review', 'Made by', 'Received']} empty={!d.reports.length && (any ? 'No reports match these filters.' : 'No reports yet. They appear here as soon as a phone sends one.')}>{d.reports.map((r) => { const [t, tone] = REVIEW[r.review_state]; return (
          <tr key={r.id}>
            <td className="whitespace-nowrap"><Link to={`/reports/${r.id}`} className="underline text-light-primary font-mono text-mono-md">{reportName(r.id)}</Link></td>
            <td className="min-w-64">{r.spoken_summary ?? words(r.type)}<Mono className="block text-light-on-surface-variant">{words(r.type)}{!!r.flag_count && ` · ${r.flag_count} failed ${r.flag_count === 1 ? 'check' : 'checks'}`}</Mono></td>
            <td><span className="flex flex-wrap gap-gutter-xs"><SeverityBadge severity={r.severity} />{r.urgent && <Badge tone="error">Urgent</Badge>}</span></td>
            <td><Badge tone={tone}>{t}</Badge>{r.review_reason && <span className="block text-light-on-surface-variant">{WHY[r.review_reason] ?? words(r.review_reason)}</span>}</td>
            <td>{person(r.user_id)}</td><td className="whitespace-nowrap"><Time at={r.created_at}>{ago(r.created_at, now)} ago</Time></td>
          </tr>); })}</Table>
        <div className="flex gap-gutter-sm">{cursor && <Button small onClick={() => { const back = seen.at(-1); setSeen(seen.slice(0, -1)); setQuery({ cursor: back || null }); }}>Newer reports</Button>}{d.next_cursor && <Button small onClick={() => { setSeen([...seen, cursor]); setQuery({ cursor: d.next_cursor }); }}>Older reports</Button>}</div>
      </>}</Loaded>
    </Card>
  );
}

function Photos() {
  const { query } = useLocation();
  const q = (query.get('q') ?? '').trim();
  const [text, setText] = useState(q);
  useEffect(() => { setText(q); }, [q]);
  const found = useGet('/photos/search', { query: { q, limit: 100 }, enabled: q.length >= 2 });
  // A photo names its recording; the report made from that recording is what people want to open.
  const reports = useGet('/reports', { query: { limit: 500 }, enabled: !!found.data?.photos.some((p) => p.session_id) });
  return (
    <Card label="Photos">
      <CardHeader title="Find a photo" icon="photo_library" />
      <form role="search" className="flex items-center gap-gutter-sm" onSubmit={(e) => { e.preventDefault(); setQuery({ q: text.trim() }); }}>
        <Input type="search" aria-label="Search photos" maxLength={200} value={text} onChange={(e) => setText(e.target.value)} placeholder="tree on line, or: transformer -pole" />
        <Button type="submit" kind="primary" icon="search" disabled={text.trim().length < 2}>Search</Button>
      </form>
      <p className="font-body text-body-sm text-light-on-surface-variant">Searches captions written by the model, so only photos taken while photo captions are turned on can be found.</p>
      {q.length < 2 ? <NoData>Type what the photo shows. Put a minus before a word to leave it out.</NoData> : <Loaded query={found} what="photos">{(d) => (d.photos.length ? <ul className="grid grid-cols-2 lg:grid-cols-4 gap-gutter-md">{d.photos.map((p) => { const r = reports.data?.reports.find((x) => x.session_id === p.session_id); return (
        <li key={p.id} className="rounded border border-light-outline-variant overflow-hidden flex flex-col"><Photo p={p} /><div className="p-gutter-sm font-body text-body-sm flex flex-col gap-gutter-xs"><Caption p={p} /><Mono title={stampText(p.taken_at)}>Taken {clock(p.taken_at)}, {ago(p.taken_at)} ago</Mono>
          <span className="flex flex-wrap gap-gutter-sm">{p.flag_id && <Link to={`/?fault=${p.flag_id}`} className="underline text-light-primary">Open {faultName(p.flag_id)}</Link>}{r && <Link to={`/reports/${r.id}`} className="underline text-light-primary">Open {reportName(r.id)}</Link>}</span></div></li>); })}</ul> : <NoData>No photo’s caption matches “{q}”.</NoData>)}</Loaded>}
    </Card>
  );
}

// Search over reports, transcripts and fault notes. The address holds the question, so a search can be shared.
import { useEffect, useRef, useState } from 'react';
import type { Schemas } from '../api/client.ts';
import { useGet } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { ago, count, coords, faultName, reportName, STATUS_LABEL, words, type FaultStatus } from '../lib/format.ts';
import { Link, setQuery, useLocation } from '../lib/router.tsx';
import { SeverityBadge, STATUS_TONE } from '../ui/fault-bits.tsx';
import { Badge, Button, Card, CardHeader, Input, Loaded, Mono, NoData, Segments, Time } from '../ui/kit.tsx';
import { Page } from '../ui/shell.tsx';

type Hit = Schemas['SearchItem'];
const LIMIT = 50;
const WHERE: Record<NonNullable<Hit['where']>, string> = { note: 'Fault note', transcript: 'Transcript', report: 'Report', history: 'Fault history' };

/** Why a result is here, in words. */
export function reasons(i: Pick<Hit, 'matched' | 'asset' | 'kind'>): string {
  const why = { number: 'its number', asset: i.asset ? `on ${i.asset}` : 'its asset', words: 'the words', some_words: 'some of the words', meaning: 'similar meaning' };
  return i.matched.map((m) => why[m]).join(', ').replace(/^./, (c) => c.toUpperCase());
}

function Result({ i }: { i: Hit }) {
  const { hazardName, now } = useApp();
  const fault = i.kind === 'fault', hazard = i.hazard_type ? hazardName(i.hazard_type) : null;
  const at = i.point?.coordinates as [number, number] | undefined;
  return (
    <li className="rounded bg-light-surface-container-low border border-light-outline-variant p-gutter-md flex flex-col gap-gutter-xs">
      <div className="flex flex-wrap items-center gap-gutter-sm">
        <Mono className="text-light-primary">{fault ? faultName(i.id) : reportName(i.id)}</Mono>
        <SeverityBadge severity={i.severity} />
        {fault ? <Badge tone={STATUS_TONE[i.state as FaultStatus]}>{STATUS_LABEL[i.state as FaultStatus]}</Badge> : <Badge tone="info">{words(i.state)}</Badge>}
        {i.urgent && <Badge tone="error">Urgent</Badge>}
        <Mono className="ml-auto text-light-on-surface-variant"><Time at={i.created_at}>{ago(i.created_at, now)} ago</Time></Mono>
      </div>
      <h3 className="font-title text-title-md"><Link to={fault ? `/?fault=${i.id}` : `/reports/${i.id}`} className="hover:underline">{(fault ? hazard : i.title ?? hazard) ?? 'Untitled report'}</Link></h3>
      {i.snippet.length > 0 && <p className="font-body text-body-md">
        {i.where && <span className="font-label text-label-sm uppercase text-light-on-surface-variant mr-gutter-sm">{WHERE[i.where]}</span>}
        {i.snippet.map((p, n) => (p.hit ? <mark key={n} className="rounded-sm bg-warning-container text-on-warning-container">{p.text}</mark> : p.text))}
      </p>}
      <p className="flex flex-wrap items-center gap-x-gutter-md font-body text-body-sm text-light-on-surface-variant">
        <span>Matched: {reasons(i)}</span>
        {at && <Mono>{coords(at[0], at[1])}</Mono>}
        {fault && i.report_id && <Link to={`/reports/${i.report_id}`} className="underline">Open {reportName(i.report_id)}</Link>}
      </p>
    </li>
  );
}

export default function SearchScreen() {
  const { storm } = useApp();
  const { query } = useLocation();
  const q = (query.get('q') ?? '').trim(), kind = query.get('kind') === 'fault' ? 'fault' : query.get('kind') === 'report' ? 'report' : 'all', everywhere = query.get('storm') === 'all';
  const [text, setText] = useState(q);
  const field = useRef<HTMLInputElement>(null);
  useEffect(() => { setText(q); }, [q]);
  useEffect(() => { field.current?.focus(); }, []);
  const found = useGet('/search', { query: { q, kind: kind === 'all' ? undefined : kind, storm_event_id: everywhere ? undefined : storm?.id, limit: LIMIT }, enabled: q.length >= 2 });
  return (
    <Page title="Search">
      <Card label="Search">
        <form role="search" className="flex items-center gap-gutter-sm" onSubmit={(e) => { e.preventDefault(); setQuery({ q: text.trim() }); }}>
          <Input ref={field} type="search" aria-label="Search reports and faults" maxLength={200} value={text} onChange={(e) => setText(e.target.value)} placeholder="An asset or feeder, FLT-0413, or what someone said" />
          <Button type="submit" kind="primary" icon="search" disabled={text.trim().length < 2}>Search</Button>
        </form>
        <div className="flex flex-wrap items-center gap-gutter-md">
          <Segments label="What to search" value={kind} onChange={(k) => setQuery({ kind: k === 'all' ? null : k })} options={[['all', 'All'], ['fault', 'Faults'], ['report', 'Reports']] as const} />
          {storm && <Segments label="Which storm" value={everywhere ? 'all' : 'one'} onChange={(v) => setQuery({ storm: v === 'all' ? 'all' : null })} options={[['one', storm.name], ['all', 'All storms']] as const} />}
        </div>
      </Card>
      {q.length < 2 ? <NoData>Search looks through report transcripts and summaries, fault notes and asset names. It finds only what your role and territories let you see.</NoData>
        : <Card label="Results">
          <Loaded query={found} what="results">{(r) => <>
            <CardHeader title={r.count ? `${count(r.count)} ${r.count === 1 ? 'result' : 'results'}` : 'No results'} right={r.count > r.items.length ? `first ${r.items.length} shown` : undefined} />
            {!r.meaning && <NoData>Searched by words only: the AI model that finds similar wording isn’t answering. Try other words for the same thing.</NoData>}
            {r.items.length ? <ul className="flex flex-col gap-gutter-sm">{r.items.map((i) => <Result key={`${i.kind}${i.id}`} i={i} />)}</ul>
              : <p className="font-body text-body-md text-light-on-surface-variant">Nothing you can see matches “{r.query}”{everywhere || !storm ? '.' : ` in ${storm.name}. Try all storms.`}</p>}
          </>}</Loaded>
        </Card>}
    </Page>
  );
}

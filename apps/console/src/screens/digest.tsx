// The storm digest: sentences made by rules on the server, each linked to the records it counts.
import { useEffect, useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { useGet, useSend } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { alertName, clock, clockZone, count, faultName, reportName } from '../lib/format.ts';
import { Link, setQuery, useLocation } from '../lib/router.tsx';
import { Badge, Button, Card, CardHeader, ErrorNote, Loaded, Mono, NoData, Segments, Select, type IconName } from '../ui/kit.tsx';
import { Page } from '../ui/shell.tsx';

export type Digest = Schemas['Digest'];
type Line = Schemas['DigestLine'];
type Ref = Line['refs'][number];
type Draft = Schemas['DigestDraft'];

export const SECTIONS: [Line['section'], string, IconName][] = [
  ['open', 'Open Now', 'warning'], ['attention', 'Needs Attention', 'error'], ['changes', 'What Changed', 'schedule'], ['crews', 'Crews and Restore Times', 'groups'],
  ['feeders', 'Feeders Hit Hardest', 'account_tree'], ['reports', 'Reports to Confirm', 'assignment'], ['alerts', 'Road Alerts', 'wrong_location'],
];
const HOURS = [['4', '4 h'], ['8', '8 h'], ['12', '12 h'], ['24', '24 h']] as const;
const SHOWN = 6;

const NAME: Record<Ref['kind'], (id: string) => string> = { fault: faultName, report: reportName, crew_alert: alertName };
const HREF: Record<Ref['kind'], (id: string) => string> = { fault: (id) => `/?fault=${id}`, report: (id) => `/reports/${id}`, crew_alert: () => '/patrol' };

/** The digest as plain text, for a handover note or a message. */
export function asText(d: Pick<Digest, 'as_of' | 'lines'>, where: string): string {
  const parts = SECTIONS.flatMap(([key, title]) => { const own = d.lines.filter((l) => l.section === key); return own.length ? [[title, ...own.map((l) => `- ${l.text}`)].join('\n')] : []; });
  return [`${where}, as of ${clockZone(d.as_of)}`, ...parts].join('\n\n');
}

export function RefLinks({ line }: { line: Line }) {
  const [all, setAll] = useState(false);
  const shown = all ? line.refs : line.refs.slice(0, SHOWN), hidden = line.refs.length - shown.length;
  if (!line.refs.length) return null;
  return (
    <span className="flex flex-wrap items-center gap-x-gutter-sm gap-y-gutter-xs">
      {shown.map((r) => <Link key={r.id} to={HREF[r.kind](r.id)} className="font-mono text-mono-sm text-light-secondary hover:underline">{NAME[r.kind](r.id)}</Link>)}
      {hidden > 0 && <Button small onClick={() => setAll(true)}>Show {hidden} more</Button>}
      {!hidden && line.more > 0 && <Mono className="text-light-on-surface-variant">and {count(line.more)} more</Mono>}
    </span>
  );
}

const FAILED: Record<NonNullable<Draft['reason']>, string> = {
  busy: 'Reports were being processed the whole time, and they come first. Try again when it is quieter.',
  model: 'The AI model did not answer. The digest below does not need it.',
  checks: 'The draft did not match the digest, so it was thrown away.',
};

/** The AI's wording of the digest, when the organization has it on. Each sentence leads to the lines it is made from. */
export function DraftCard({ digest, filters }: { digest: Digest; filters: { storm_event_id?: string; territory_id?: string; hours: number } }) {
  const [waiting, setWaiting] = useState(false);
  const draft = useGet('/digest/draft', { query: filters, refetchMs: waiting ? 2000 : undefined });
  const ask = useSend(() => apiSend<Draft>('POST', `/digest/draft?${new URLSearchParams(Object.entries(filters).filter(([, v]) => v !== undefined).map(([k, v]) => [k, String(v)]))}`), ['/digest/draft']);
  const d = draft.data, writing = d?.state === 'waiting';
  useEffect(() => setWaiting(writing), [writing]);
  if (!d || d.state === 'off') return null; // it is an extra: when it can't be read, the digest is all there is
  const text = new Map(digest.lines.map((l) => [l.key, l.text]));
  const fresh = d.state === 'ready' && d.current;
  return (
    <Card label="Draft Summary">
      <CardHeader title="Draft Summary" icon="summarize" right={<>{d.as_of && <span>AS OF {clock(d.as_of)}</span>}<Badge tone="warning">AI draft</Badge></>} />
      <div role="status" className="font-body text-body-sm text-light-on-surface-variant">
        {d.state === 'none' && 'The AI model can put this digest into a few sentences to read aloud. It uses only the lines below.'}
        {writing && 'Writing… Reports come first, so this can take a few minutes on a busy day.'}
        {d.state === 'failed' && FAILED[d.reason ?? 'model']}
        {d.state === 'ready' && (d.current ? 'Check it against the lines below before you use it.' : 'Out of date: the digest has changed since this was written.')}
      </div>
      {!!d.sentences.length && (
        <ul className="flex flex-col gap-gutter-sm">{d.sentences.map((s, i) => (
          <li key={i} className={fresh ? undefined : 'text-light-on-surface-variant'}>
            <p className="font-body text-body-md">{s.text}</p>
            <span className="flex flex-wrap gap-x-gutter-sm">{s.lines.map((k) => text.has(k)
              ? <a key={k} href={`#${lineId(k)}`} title={text.get(k)} onClick={(e) => { e.preventDefault(); const el = document.getElementById(lineId(k)); el?.scrollIntoView({ block: 'center' }); el?.focus(); }} className="font-mono text-mono-sm text-light-secondary hover:underline">{lineName(k, digest)}</a>
              : <Mono key={k}>line no longer in the digest</Mono>)}</span>
          </li>))}</ul>)}
      <ErrorNote error={ask.error} />
      {!writing && !fresh && <Button className="self-start" disabled={ask.isPending} onClick={() => ask.mutate(undefined)}>{d.state === 'none' ? 'Write a draft' : d.state === 'failed' ? 'Try again' : 'Write a new draft'}</Button>}
    </Card>
  );
}

const lineId = (key: string) => `line-${key}`;
/** "Open Now 2": the section and the line's place in it. */
export function lineName(key: string, d: Pick<Digest, 'lines'>): string {
  const line = d.lines.find((l) => l.key === key)!, own = d.lines.filter((l) => l.section === line.section);
  return `${SECTIONS.find(([s]) => s === line.section)![1]}${own.length > 1 ? ` ${own.indexOf(line) + 1}` : ''}`;
}

export default function DigestScreen() {
  const { storm, can } = useApp();
  const { query } = useLocation();
  const hours = HOURS.find(([h]) => h === query.get('hours'))?.[0] ?? '12', territory = query.get('territory') ?? '';
  const [copied, setCopied] = useState<'' | 'done' | 'failed'>('');
  const areas = useGet('/fault-summaries/areas', { query: { by: 'territory', storm_event_id: storm?.id }, enabled: can('summary.read') });
  // Restore times pass and waits grow without an event, so it is asked for every minute too.
  const digest = useGet('/digest', { query: { storm_event_id: storm?.id, territory_id: territory || undefined, hours: Number(hours) }, enabled: can('triage.read'), keep: true, refetchMs: 60_000 });
  const where = [storm?.name ?? 'All storms', (areas.data?.areas ?? []).find((a) => a.id === territory)?.name].filter(Boolean).join(', ');
  const copy = async (d: Digest) => { try { await navigator.clipboard.writeText(asText(d, where)); setCopied('done'); } catch { setCopied('failed'); } setTimeout(() => setCopied(''), 4000); };
  return (
    <Page title="Digest">
      <Card label="Digest options" className="p-gutter-md flex flex-wrap items-center justify-between gap-gutter-md">
        <div className="flex flex-wrap items-center gap-gutter-md">
          <Segments label="Changes in the last" value={hours} onChange={(h) => setQuery({ hours: h })} options={HOURS} />
          {!!areas.data?.areas.length && <Select aria-label="Territory" value={territory} onChange={(e) => setQuery({ territory: e.target.value })}><option value="">All Territories</option>{areas.data.areas.map((a) => <option key={a.id} value={a.id}>{a.name ?? a.id}</option>)}</Select>}
        </div>
        <div className="flex items-center gap-gutter-md">
          {digest.data && <Mono className="text-light-on-surface-variant">AS OF {clock(digest.data.as_of)} · CHANGES SINCE {clock(digest.data.since)}</Mono>}
          <Button icon="assignment" disabled={!digest.data} onClick={() => digest.data && void copy(digest.data)}>Copy as text</Button>
          <span role="status" className="sr-only">{copied === 'done' ? 'Copied' : ''}</span>
          {copied && <span className="font-body text-body-sm text-light-on-surface-variant" aria-hidden={copied === 'done'}>{copied === 'done' ? 'Copied' : 'This browser didn’t allow copying'}</span>}
        </div>
      </Card>
      <Loaded query={digest} what="the digest">{(d) => <>
        {d.truncated && <NoData>There is more here than the digest looks at, so these counts are too low. Pick a territory to narrow it.</NoData>}
        <DraftCard digest={d} filters={{ storm_event_id: storm?.id, territory_id: territory || undefined, hours: Number(hours) }} />
        <div className="grid grid-cols-1 lg:grid-cols-2 gap-gutter-md items-start">
          {SECTIONS.map(([key, title, icon]) => { const own = d.lines.filter((l) => l.section === key); return !!own.length && (
            <Card key={key} label={title}>
              <CardHeader title={title} icon={icon} />
              <ul className="flex flex-col gap-gutter-sm">{own.map((l) => (
                <li key={l.key} id={lineId(l.key)} tabIndex={-1} className="rounded bg-light-surface-container-low border border-light-outline-variant p-gutter-sm flex flex-col gap-gutter-xs"><p className="font-body text-body-md">{l.text}</p><RefLinks line={l} /></li>))}</ul>
            </Card>); })}
        </div>
        <p className="font-body text-body-sm text-light-on-surface-variant">Counted by fixed rules from the records you can see, across electrical, gas and building faults. No AI is involved in these lines.</p>
      </>}</Loaded>
    </Page>
  );
}

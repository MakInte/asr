// The storm digest: sentences made by rules on the server, each linked to the records it counts.
import { useState } from 'react';
import type { Schemas } from '../api/client.ts';
import { useGet } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { alertName, clock, clockZone, count, faultName, reportName } from '../lib/format.ts';
import { Link, setQuery, useLocation } from '../lib/router.tsx';
import { Button, Card, CardHeader, Loaded, Mono, NoData, Segments, Select, type IconName } from '../ui/kit.tsx';
import { Page } from '../ui/shell.tsx';

export type Digest = Schemas['Digest'];
type Line = Schemas['DigestLine'];
type Ref = Line['refs'][number];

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
        <div className="grid grid-cols-1 lg:grid-cols-2 gap-gutter-md items-start">
          {SECTIONS.map(([key, title, icon]) => { const own = d.lines.filter((l) => l.section === key); return !!own.length && (
            <Card key={key} label={title}>
              <CardHeader title={title} icon={icon} />
              <ul className="flex flex-col gap-gutter-sm">{own.map((l) => (
                <li key={l.key} className="rounded bg-light-surface-container-low border border-light-outline-variant p-gutter-sm flex flex-col gap-gutter-xs"><p className="font-body text-body-md">{l.text}</p><RefLinks line={l} /></li>))}</ul>
            </Card>); })}
        </div>
        <p className="font-body text-body-sm text-light-on-surface-variant">Counted by fixed rules from the records you can see, across electrical, gas and building faults. No AI is involved.</p>
      </>}</Loaded>
    </Page>
  );
}

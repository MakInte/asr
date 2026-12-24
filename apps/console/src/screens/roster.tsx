// Everyone in the field (§7.23): what each scouter is doing now, and activity counts over a window.
import { useMemo, useState } from 'react';
import { useCrews } from '../api/crews.ts';
import { save, useGet } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { ago, count, orderName } from '../lib/format.ts';
import { Link, setQuery, useLocation } from '../lib/router.tsx';
import { placeText, STATE, type Scouter } from '../lib/scouters.ts';
import { COLUMNS, hm, show, sorted, toCsv, windowProblem } from '../lib/stats.ts';
import { Check, Field, fromLocal, stampText, Table, toLocal } from '../ui/forms.tsx';
import { Badge, Button, Card, CardHeader, cx, ErrorNote, Icon, Input, Loaded, Segments, Select, Stat, type Tone } from '../ui/kit.tsx';
import { LiveChip, Page } from '../ui/shell.tsx';
import { MessageDialog } from './message.tsx';

export default function RosterScreen() {
  const { query } = useLocation(), tab = query.get('view') === 'statistics' ? 'statistics' : 'now';
  return (
    <Page title="Scouters" right={<LiveChip />}>
      <div className="w-full max-w-sm"><Segments label="View" value={tab} onChange={(v) => setQuery({ view: v === 'now' ? null : v })} options={[['now', 'Right now'], ['statistics', 'Statistics']]} /></div>
      {tab === 'now' ? <Now /> : <Statistics />}
    </Page>
  );
}

/** Brings the row the map sent us to into view, once. */
const scrollTo = (row: HTMLTableRowElement | null) => row?.scrollIntoView({ block: 'center' });

function Now() {
  const { can, now } = useApp(), { crews } = useCrews();
  const [crew, setCrew] = useState(''), [off, setOff] = useState(true), [writing, setWriting] = useState<Scouter | 'crew' | null>(null);
  const roster = useGet('/roster', { query: { crew_id: crew || undefined, off_shift: off }, keep: true });
  const person = useLocation().query.get('person');
  const crewName = crews.data?.crews.find((c) => c.id === crew)?.name;
  return (
    <Loaded query={roster} what="the roster">{(r) => <>
      <Card label="Who is doing what">
        <CardHeader title={`${r.summary.on_shift} of ${r.summary.scouters} on shift`} icon="groups" right={`AS OF ${stampText(r.as_of)}`} />
        <ul aria-label="People by state" className="flex flex-wrap gap-gutter-sm">{Object.entries(r.summary.by_state).map(([s, n]) => <li key={s} className={cx('flex items-center gap-gutter-xs rounded bg-light-surface-container-low border border-light-outline-variant px-gutter-sm py-gutter-xs font-body text-body-sm')}><span className="font-mono text-mono-md tabular-nums">{n}</span>{STATE[s]?.[0] ?? s}</li>)}
          {r.summary.stale > 0 && <li className="flex items-center gap-gutter-xs rounded bg-warning-container text-on-warning-container px-gutter-sm py-gutter-xs font-body text-body-sm"><span className="font-mono text-mono-md tabular-nums">{r.summary.stale}</span>on shift with no word from the phone</li>}</ul>
        <p className="font-body text-body-sm text-light-on-surface-variant">{r.live_positions ? 'Live positions are on for this organization.' : 'Live positions are off, so a place is where someone last reported from.'}</p>
        <div className="flex flex-wrap items-end gap-gutter-md"><Field label="Crew"><Select value={crew} onChange={(e) => setCrew(e.target.value)}><option value="">Everyone</option>{(crews.data?.crews ?? []).filter((c) => c.active).map((c) => <option key={c.id} value={c.id}>{c.name}</option>)}</Select></Field>
          <Check label="Show people off shift" checked={off} onChange={setOff} />{crew && can('message.send') && <Button small icon="mail" onClick={() => setWriting('crew')}>Message {crewName ?? 'this crew'}</Button>}</div>
        <Table label="Scouter list" head={['Name', 'State', 'Place', 'Phone', 'Work', '']} empty={!r.scouters.length && 'Nobody matches.'}>{r.scouters.map((s) => {
          const [text, tone] = STATE[s.state] ?? [s.state, 'info' as Tone];
          return <tr key={s.user_id} ref={s.user_id === person ? scrollTo : undefined} aria-current={s.user_id === person || undefined} className={cx(s.user_id === person && 'outline outline-2 -outline-offset-2 outline-light-secondary', s.stale && 'bg-light-surface-container text-light-on-surface-variant')}>
            <td><span className="font-label text-label-lg">{s.display_name}</span><span className="block text-light-on-surface-variant">{[...s.crews.map((c) => (c.lead ? `${c.name} lead` : c.name)), ...s.work_functions].join(', ') || 'No crew'}</span></td>
            <td><Badge tone={tone}>{text}</Badge><span className="block mt-gutter-xs">{s.since ? `for ${ago(s.since, now)}` : 'No word yet'}{s.source === 'server' && ', set by the server'}{s.reason && `: ${s.reason}`}</span>{s.stale && <span className="block">No word for {s.heartbeat_at ? ago(s.heartbeat_at, now) : 'a while'}</span>}</td>
            <td>{placeText(s, now)}{s.position && s.state !== 'off_shift' && can('triage.read') && <Link to={`/?scouter=${s.user_id}`} aria-label={`Show on map: ${s.display_name}`} className="block underline text-light-primary">Show on map</Link>}</td>
            <td>{s.device_id ? <>{s.battery == null ? 'Battery unknown' : <span className={cx(s.battery < 20 && 'text-light-primary')}>{s.battery}% battery</span>}<span className="block text-light-on-surface-variant">{s.heartbeat_at ? `Heard ${ago(s.heartbeat_at, now)} ago` : 'Never heard from'}{s.app_version && `, app ${s.app_version}`}</span></> : 'No phone'}</td>
            <td>{s.work_order_id ? <Link to={`/orders/${s.work_order_id}`} className="underline text-light-primary">{orderName(s.work_order_id)}</Link> : s.session_id ? 'Recording' : '–'}</td>
            <td className="text-right">{can('message.send') && <Button small aria-label={`Message ${s.display_name}`} onClick={() => setWriting(s)}>Message</Button>}</td>
          </tr>;
        })}</Table>
      </Card>
      {writing && <MessageDialog to={writing === 'crew' ? { crew_id: crew } : { to_user_ids: [writing.user_id] }} name={writing === 'crew' ? crewName : writing.display_name} onClose={() => setWriting(null)} />}
    </>}</Loaded>
  );
}

const SPANS = [['1', 'Last 24 hours'], ['7', 'Last 7 days'], ['30', 'Last 30 days'], ['92', 'Last 92 days'], ['storm', 'A storm event'], ['own', 'Dates I choose']] as const;
function Statistics() {
  const { now, storm, storms } = useApp();
  const [span, setSpan] = useState<(typeof SPANS)[number][0]>('1'), [event, setEvent] = useState(storm?.id ?? '');
  const [from, setFrom] = useState(() => toLocal(Date.now() - 86_400_000)), [to, setTo] = useState(() => toLocal(Date.now()));
  const [sort, setSort] = useState<[string, boolean]>(['name', false]);
  const problem = span === 'own' ? windowProblem(fromLocal(from), fromLocal(to), now) : null;
  const query = useMemo(() => {
    if (span === 'storm') return { storm: event };
    if (span === '1') return {};
    if (span === 'own') return problem ? {} : { from: fromLocal(from)!, to: fromLocal(to)! };
    const end = Date.now(); return { from: new Date(end - Number(span) * 86_400_000).toISOString(), to: new Date(end).toISOString() };
  }, [span, event, from, to, problem]);
  const stats = useGet('/roster/stats', { query, enabled: !problem && (span !== 'storm' || !!event), keep: true });
  const by = (key: string) => setSort(([k, down]) => (k === key ? [key, !down] : [key, key !== 'name']));
  const th = 'px-gutter-sm py-gutter-sm font-label text-label-sm text-light-on-surface-variant align-bottom';
  const head = (key: string, text: string, hint: string, first = false) => <th key={key} scope="col" title={hint} aria-sort={sort[0] === key ? (sort[1] ? 'descending' : 'ascending') : 'none'} className={cx(th, first ? 'sticky left-0 z-10 bg-light-surface-container-low text-left' : 'text-right')}><button type="button" onClick={() => by(key)} className={cx('inline-flex items-end gap-gutter-xs hover:underline', first ? 'text-left' : 'text-right')}>{text}<Icon name="keyboard_arrow_down" className={cx('text-body-md', sort[0] !== key && 'invisible', sort[0] === key && !sort[1] && 'rotate-180')} /></button></th>;
  const td = 'px-gutter-sm py-gutter-sm text-right font-mono text-mono-sm tabular-nums whitespace-nowrap';
  return (
    <Card label="Statistics">
      <CardHeader title="Activity over a window" icon="monitoring" />
      <div className="flex flex-wrap items-end gap-gutter-md">
        <Field label="Window"><Select value={span} onChange={(e) => setSpan(e.target.value as typeof span)}>{SPANS.map(([v, t]) => <option key={v} value={v}>{t}</option>)}</Select></Field>
        {span === 'storm' && <Field label="Storm event"><Select value={event} onChange={(e) => setEvent(e.target.value)}><option value="">Choose a storm</option>{storms.map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}</Select></Field>}
        {span === 'own' && <><Field label="From"><Input type="datetime-local" max={to} value={from} onChange={(e) => setFrom(e.target.value)} /></Field><Field label="Until"><Input type="datetime-local" min={from} max={toLocal(now)} value={to} onChange={(e) => setTo(e.target.value)} /></Field></>}
        {stats.data && !problem && <Button icon="download" onClick={() => save(new Blob(['\ufeff', toCsv(sorted(stats.data!.scouters, ...sort))], { type: 'text/csv' }), `scouter-statistics-${stats.data!.to.slice(0, 10)}.csv`)}>Download CSV</Button>}
      </div>
      <p className="font-body text-body-sm text-light-on-surface-variant">These are activity counts for planning. They aren’t performance ratings: they don’t show how hard a route was or what the weather did.</p>
      {problem ? <p role="alert" className="font-body text-body-md text-light-primary">{problem}</p> : span === 'storm' && !event ? null : <Loaded query={stats} what="statistics">{(s) => <>
        {stats.error && <ErrorNote error={stats.error} />}
        <p className="font-mono text-mono-sm text-light-on-surface-variant">{stampText(s.from)} – {stampText(s.to)}{s.storm_event_id && '. Only faults of this storm are counted.'}</p>
        <section aria-label="Totals" className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-gutter-md">
          <Stat label="Time on shift" icon="schedule" value={hm(s.totals.on_shift_s)} sub={`${count(s.totals.scouters)} scouters, ${count(s.totals.shifts)} shifts began`} />
          <Stat label="Reports" icon="fact_check" value={count(s.totals.reports)} sub={s.totals.reports_per_on_shift_hour == null ? 'Nobody was on shift' : `${s.totals.reports_per_on_shift_hour.toFixed(1)} for each hour on shift`} />
          <Stat label="First report in a shift" icon="timer" value={s.totals.first_report_in_shift.count ? hm(s.totals.first_report_in_shift.median_s) : '–'} sub={`Median. ${count(s.totals.first_report_in_shift.shifts_without_report)} shifts had none`} />
          <Stat label="Transcript check" icon="graphic_eq" value={s.totals.verify_turnaround.count ? hm(s.totals.verify_turnaround.median_s) : '–'} sub={`Median. ${count(s.totals.verify_turnaround.timed_out)} timed out`} />
        </section>
        <div role="region" aria-label="Statistics by scouter" tabIndex={0} className="overflow-x-auto rounded border border-light-outline-variant">
          <table className="w-full font-body text-body-sm">
            <thead className="bg-light-surface-container-low"><tr>{head('name', 'Name', 'Scouter', true)}{COLUMNS.map((c) => head(c.key, c.head, c.hint))}</tr></thead>
            <tbody className="[&>tr]:border-t [&>tr]:border-light-outline-variant">
              <tr className="bg-light-surface-container-low"><th scope="row" className="sticky left-0 z-10 bg-light-surface-container-low px-gutter-sm py-gutter-sm text-left font-label text-label-lg whitespace-nowrap">Everyone</th>{COLUMNS.map((c) => <td key={c.key} className={td}>{show(c, s.totals)}</td>)}</tr>
              {sorted(s.scouters, ...sort).map((r) => <tr key={r.user_id}><th scope="row" className="sticky left-0 z-10 bg-light-surface-container-lowest px-gutter-sm py-gutter-sm text-left font-label text-label-lg whitespace-nowrap">{r.display_name ?? 'Unnamed'}</th>{COLUMNS.map((c) => <td key={c.key} className={td}>{show(c, r)}</td>)}</tr>)}
            </tbody>
          </table>
        </div>
        {!s.scouters.length && <p className="font-body text-body-sm text-light-on-surface-variant">There is no scouter to count in this window.</p>}
      </>}</Loaded>}
    </Card>
  );
}

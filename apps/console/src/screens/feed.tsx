import { useMemo, useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { useFeed, type FeedItem, type FeedQuery } from '../api/feed.ts';
import { isProblem, useBlobUrl, useGet, useSend } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { clock, full, words } from '../lib/format.ts';
import { Link, setQuery, useLocation } from '../lib/router.tsx';
import { BoxPicker } from '../ui/box-picker.tsx';
import { Check, Field } from '../ui/forms.tsx';
import { Badge, Button, Card, CardHeader, Dialog, ErrorNote, Input, Loaded, Mono, Select, type Tone } from '../ui/kit.tsx';
import { LiveChip, Page } from '../ui/shell.tsx';

type Severity = Schemas['FeedSeverity'];
type Rule = Schemas['FeedFilterRule'];
type Saved = Schemas['FeedFilter'];
const TYPES: [Schemas['FeedType'], string][] = [
  ['report_submitted', 'Report received'], ['transcript_verified', 'Transcript checked'], ['photo_added', 'Photo added'], ['photo_captioned', 'Photo described'], ['fault_filed', 'Fault filed'], ['fault_changed', 'Fault changed'],
  ['scouter_state', 'Scouter status'], ['message_sent', 'Message sent'], ['message_delivered', 'Message delivered'], ['message_spoken', 'Message read aloud'], ['message_acknowledged', 'Message acknowledged'],
  ['link_suggested', 'Possible duplicate'], ['weather_alert', 'Weather alert'], ['break_glass', 'Emergency access'], ['dispatch_suggested', 'Crew suggested'],
];
const NAME = new Map<string, string>(TYPES);
const TONE: Record<Severity, Tone> = { critical: 'error', high: 'warning', medium: 'warning', low: 'info', info: 'info' };
const LEVELS: [Severity, string][] = [['low', 'Low and above'], ['medium', 'Medium and above'], ['high', 'High and above'], ['critical', 'Critical only']];

/** The rule a saved filter would hold for what the page's own fields say now. */
export const ruleOf = (q: FeedQuery): Rule => ({
  ...(q.types ? { types: q.types.split(',') as Rule['types'] } : {}), ...(q.severity ? { min_severity: q.severity } : {}),
  ...(q.bbox ? { bbox: q.bbox.split(',').map(Number) as never } : {}), ...(q.user ? { user_ids: [q.user] } : {}), ...(q.q ? { q: q.q } : {}),
});

/** Where an item's records are. `refs` names them; an unknown name is left out. */
export function linksOf(i: FeedItem, can: (a: string) => boolean): [string, string][] {
  const r = i.refs as Record<string, string | undefined>, out: [string, string][] = [];
  if (r.report_id) out.push(['Open report', `/reports/${r.report_id}`]);
  if (r.flag_id) out.push([r.other_flag_id ? 'First fault' : 'Open fault', `/?fault=${r.flag_id}`]);
  if (r.other_flag_id) out.push(['Second fault', `/?fault=${r.other_flag_id}`]);
  if (r.work_order_id) out.push(['Work order', `/orders/${r.work_order_id}`]);
  if (r.weather_layer_id && can('weather.import')) out.push(['Weather layers', '/weather']);
  if (r.break_glass_id) out.push(['Access requests', '/access']);
  return out;
}

export default function FeedScreen() {
  const { can } = useApp();
  const { query } = useLocation();
  const get = (k: string) => query.get(k) || undefined;
  const q: FeedQuery = useMemo(() => ({ filter_id: get('filter_id'), types: get('types'), severity: get('severity') as Severity | undefined, bbox: get('bbox'), user: get('user'), q: get('q') }), [query.toString()]);
  const { feed, more, older } = useFeed(q);
  const saved = useGet('/feed-filters');
  const roster = useGet('/roster', { query: { off_shift: true }, enabled: can('roster.read') });
  const [text, setText] = useState(q.q ?? '');
  const [dialog, setDialog] = useState<'types' | 'area' | 'save' | 'manage' | null>(null);
  const picked = saved.data?.filters.find((f) => f.id === q.filter_id);
  const own = Object.keys(ruleOf(q)).length > 0, any = own || !!q.filter_id;
  const kinds = q.types?.split(',') ?? [];
  const clear = () => { setText(''); setQuery({ types: null, severity: null, bbox: null, user: null, q: null, filter_id: null }); };
  return (
    <Page title="Live feed" right={<LiveChip />}>
      <Card label="Feed filter" className="p-gutter-sm flex flex-wrap items-end gap-gutter-sm">
        <Field label="Saved filter"><Select value={q.filter_id ?? ''} onChange={(e) => setQuery({ filter_id: e.target.value })}><option value="">None</option>{saved.data?.filters.map((f) => <option key={f.id} value={f.id}>{f.name}</option>)}</Select></Field>
        <Field label="Least severity"><Select value={q.severity ?? ''} onChange={(e) => setQuery({ severity: e.target.value })}><option value="">Any, or none</option>{LEVELS.map(([v, t]) => <option key={v} value={v}>{t}</option>)}</Select></Field>
        {roster.data && <Field label="Scouter"><Select value={q.user ?? ''} onChange={(e) => setQuery({ user: e.target.value })}><option value="">Everyone</option>{roster.data.scouters.map((s) => <option key={s.user_id} value={s.user_id}>{s.display_name}</option>)}</Select></Field>}
        <form className="flex items-end gap-gutter-xs" onSubmit={(e) => { e.preventDefault(); setQuery({ q: text.trim() }); }}><Field label="Words in the headline"><Input value={text} maxLength={200} onChange={(e) => setText(e.target.value)} className="!py-gutter-xs !text-body-sm" /></Field><Button small type="submit" icon="search">Find</Button></form>
        <Button small icon="filter_alt" onClick={() => setDialog('types')}>{kinds.length ? `${kinds.length} of ${TYPES.length} kinds` : 'All kinds'}</Button>
        <Button small icon="map" onClick={() => setDialog('area')}>{q.bbox ? 'Area set' : 'Any place'}</Button>
        {any && <Button small onClick={clear}>Clear</Button>}
        <span className="flex-1" />
        {own && <Button small kind="secondary" onClick={() => setDialog('save')}>Save this filter</Button>}
        {picked && <Button small onClick={() => setDialog('manage')}>Edit “{picked.name}”</Button>}
        {(q.severity || q.bbox) && <p className="w-full font-body text-body-sm text-light-on-surface-variant">{[q.severity && 'Items with no severity are hidden.', q.bbox && 'Items with no place are hidden.'].filter(Boolean).join(' ')}</p>}
      </Card>
      <Card label="Feed items">
        <CardHeader title="What’s happening" icon="rss_feed" right={feed.data ? `${feed.data.items.length} SHOWN` : null} />
        <Loaded query={feed} what="the feed">{(f) => <>
          {feed.error && <ErrorNote error={feed.error} onRetry={() => feed.refetch()} />}
          {!f.items.length && <p className="font-body text-body-md text-light-on-surface-variant">{any ? `Nothing matches this filter${picked ? ` (${picked.name})` : ''}.` : 'Nothing has happened yet. Reports, faults and crew updates appear here as they come in.'}</p>}
          <ul className="flex flex-col divide-y divide-light-outline-variant">{f.items.map((i) => <Row key={i.seq} i={i} />)}</ul>
          <ErrorNote error={older.error} />
          {f.before && <Button className="self-center" disabled={older.busy} onClick={() => void more()}>{older.busy ? 'Loading…' : 'Show older'}</Button>}
        </>}</Loaded>
      </Card>
      {dialog === 'types' && <Kinds value={kinds} onClose={() => setDialog(null)} />}
      {dialog === 'area' && <BoxPicker value={q.bbox ?? ''} onPick={(bbox) => setQuery({ bbox })} onClose={() => setDialog(null)} />}
      {dialog === 'save' && <SaveFilter rule={ruleOf(q)} onClose={() => setDialog(null)} />}
      {dialog === 'manage' && picked && <EditFilter f={picked} rule={own ? ruleOf(q) : null} onClose={() => setDialog(null)} />}
    </Page>
  );
}

function Row({ i }: { i: FeedItem }) {
  const { can } = useApp();
  const [play, setPlay] = useState(false);
  const kind = NAME.get(i.type);
  const links = kind ? linksOf(i, can) : [];
  return (
    <li className="py-gutter-sm flex flex-wrap items-start gap-x-gutter-md gap-y-gutter-xs">
      <Mono title={full(i.at)} className="w-14 shrink-0 pt-gutter-xs">{clock(i.at)}</Mono>
      <span className="w-20 shrink-0">{i.severity && <Badge tone={TONE[i.severity]}>{i.severity}</Badge>}</span>
      <div className="flex-1 min-w-[240px]">
        <p className="font-body text-body-md">{i.headline}</p>
        {kind && <Mono>{kind}{i.user_name && ` · ${i.user_name}`}{i.type === 'photo_captioned' && ' · described by AI'}</Mono>}
        {play && i.audio_session_id && <Listen sid={i.audio_session_id} onEnd={() => setPlay(false)} />}
      </div>
      {kind && <div className="flex flex-wrap gap-gutter-xs justify-end">
        {i.audio_session_id && !play && <Button small icon="play_arrow" title="Every playback is recorded in the audit log" onClick={() => setPlay(true)}>Listen</Button>}
        {links.map(([text, to]) => <Link key={text} to={to} className="px-gutter-sm py-gutter-xs rounded border border-light-outline-variant bg-light-surface-container-lowest hover:bg-light-surface-container-low font-label text-label-sm tr">{text}</Link>)}
      </div>}
    </li>
  );
}

/** Plays a recording piece by piece until there is no next piece. */
function Listen({ sid, onEnd }: { sid: string; onEnd: () => void }) {
  const [seq, setSeq] = useState(1);
  const { url, error } = useBlobUrl(`/sessions/${sid}/audio/${seq}`);
  const over = seq > 1 && (isProblem(error, 'not_found') || isProblem(error, 'audio_gone'));
  if (over) return <p className="font-body text-body-sm text-light-on-surface-variant">End of the recording. <button type="button" className="underline" onClick={onEnd}>Close</button></p>;
  return <div className="pt-gutter-xs flex flex-col gap-gutter-xs"><p className="font-body text-body-sm text-light-on-surface-variant">This playback is recorded in the audit log.</p>{url && <audio aria-label="Recording" controls autoPlay src={url} onEnded={() => setSeq(seq + 1)} className="h-8 w-full max-w-md" />}<ErrorNote error={error} /></div>;
}

function Kinds({ value, onClose }: { value: string[]; onClose: () => void }) {
  const [on, setOn] = useState(new Set(value.length ? value : TYPES.map(([t]) => t as string)));
  const flip = (t: string) => setOn((s) => { const n = new Set(s); if (!n.delete(t)) n.add(t); return n; });
  return (
    <Dialog title="Kinds of item" icon="filter_alt" onClose={onClose}
      footer={<><span className="flex gap-gutter-xs"><Button onClick={() => setOn(new Set(NAME.keys()))}>All</Button><Button onClick={() => setOn(new Set())}>None</Button></span><Button kind="primary" disabled={!on.size} onClick={() => { setQuery({ types: on.size === TYPES.length ? null : [...on].join(',') }); onClose(); }}>Show these</Button></>}>
      <div className="grid sm:grid-cols-2 gap-gutter-sm">{TYPES.map(([t, name]) => <Check key={t} label={name} checked={on.has(t)} onChange={() => flip(t)} />)}</div>
    </Dialog>
  );
}

const NAMES: Record<string, string> = { filter_name_taken: 'You already have a filter with that name.', too_many_filters: 'You have 50 saved filters; delete one first.' };
const said = (e: unknown) => (isProblem(e) && NAMES[e.code] ? new Error(NAMES[e.code]) : e);

function SaveFilter({ rule, onClose }: { rule: Rule; onClose: () => void }) {
  const [name, setName] = useState('');
  // The saved filter holds the rule from here on, so the page's own fields go back to empty.
  const save = useSend(() => apiSend<Saved>('POST', '/feed-filters', { name: name.trim(), rule }), ['/feed-filters'], (f) => { setQuery({ filter_id: f.id, types: null, severity: null, bbox: null, user: null, q: null }); onClose(); });
  return (
    <Dialog title="Save this filter" icon="filter_alt" sub="Only you see your saved filters" onClose={onClose} footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" disabled={!name.trim() || save.isPending} onClick={() => save.mutate(undefined)}>Save</Button></>}>
      <Field label="Name"><Input autoFocus value={name} maxLength={100} onChange={(e) => setName(e.target.value)} /></Field>
      <Describe rule={rule} /><ErrorNote error={said(save.error)} />
    </Dialog>
  );
}

function Describe({ rule: r }: { rule: Rule }) {
  const parts = [r.types && `Kinds: ${r.types.map((t) => NAME.get(t) ?? words(t)).join(', ')}`, r.min_severity && `Severity: ${r.min_severity} and above`, r.bbox && 'Only one area of the map', r.user_ids?.length && `${r.user_ids.length} ${r.user_ids.length === 1 ? 'scouter' : 'scouters'}`, r.q && `Headline has “${r.q}”`].filter(Boolean);
  return <ul className="list-disc pl-gutter-lg font-body text-body-sm">{parts.map((p) => <li key={String(p)}>{p}</li>)}</ul>;
}

function EditFilter({ f, rule, onClose }: { f: Saved; rule: Rule | null; onClose: () => void }) {
  const [name, setName] = useState(f.name);
  const save = useSend((body: Schemas['FeedFilterPatch']) => apiSend('PATCH', `/feed-filters/${f.id}`, body), ['/feed'], (_, body) => { if (body.rule) setQuery({ types: null, severity: null, bbox: null, user: null, q: null }); onClose(); });
  const drop = useSend(() => apiSend('DELETE', `/feed-filters/${f.id}`), ['/feed-filters'], () => { setQuery({ filter_id: null }); onClose(); });
  return (
    <Dialog title={`Edit “${f.name}”`} icon="filter_alt" onClose={onClose}
      footer={<><Button disabled={drop.isPending} onClick={() => drop.mutate(undefined)}>Delete filter</Button><Button kind="primary" disabled={!name.trim() || name.trim() === f.name || save.isPending} onClick={() => save.mutate({ name: name.trim() })}>Rename</Button></>}>
      <Field label="Name"><Input value={name} maxLength={100} onChange={(e) => setName(e.target.value)} /></Field>
      <p className="font-label text-label-lg">What it shows</p><Describe rule={f.rule} />
      {rule && <><p className="font-label text-label-lg">What the page’s own fields say now</p><Describe rule={rule} /><Button className="self-start" disabled={save.isPending} onClick={() => save.mutate({ rule })}>Use this instead</Button></>}
      <ErrorNote error={said(save.error ?? drop.error)} />
    </Dialog>
  );
}

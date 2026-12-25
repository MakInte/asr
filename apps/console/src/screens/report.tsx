import type React from 'react';
import { useEffect, useImperativeHandle, useMemo, useRef, useState } from 'react';
import type { Schemas } from '../api/client.ts';
import { useCrews } from '../api/crews.ts';
import { download, useBlobUrl, useGet } from '../api/hooks.ts';
import { usePeople } from '../api/people.ts';
import { useApp } from '../app.tsx';
import { isReady } from '../lib/crews.ts';
import { clock, clockZone, CLOSED, coords, distance, faultName, metersBetween, OPEN, reportName, words } from '../lib/format.ts';
import { changesOf, FIELDS, labelOf, numbered, toText, type Segment } from '../lib/report.ts';
import { Link, navigate } from '../lib/router.tsx';
import { boundsOf, MapView, type LonLat, type MarkerSpec } from '../map/map-view.tsx';
import { anchorOf, reportShapes, ringOf } from '../map/shapes.ts';
import { AssetChip, MoveDialog, SeverityBadge, StatusBadge } from '../ui/fault-bits.tsx';
import { Badge, Button, Card, CardHeader, cx, ErrorNote, Icon, Loaded, Mono, NoData, type Tone } from '../ui/kit.tsx';
import { CrewPin, Tag } from '../ui/map-pins.tsx';
import { Banners } from '../ui/shell.tsx';
import { DispatchDialog } from './dispatch.tsx';
import { DuplicateDialog, FileFaultDialog } from './fault.tsx';
import { View } from './guides.tsx';
import { MessageDialog, MessagesAbout } from './message.tsx';
import { NotifyDialog } from './notify.tsx';
import { CorrectTranscript, EditReport, OwnReport, segmentsOf } from './report-edit.tsx';

type Detail = Schemas['ReportDetail'];
type Body = Schemas['report'];
type Verdict = 'confirmed' | 'recon' | 'duplicate' | 'false';
const STATE: Record<Body['review_state'], [string, Tone]> = {
  machine_draft: ['Machine draft', 'warning'], pending_review: ['Awaiting the scouter', 'warning'], confirmed: ['Confirmed by the scouter', 'success'], auto_accepted: ['Accepted automatically', 'success'], withdrawn: ['Withdrawn by the scouter', 'info'],
};
const mmss = (ms: number) => `${String(Math.floor(ms / 60000)).padStart(2, '0')}:${String(Math.floor(ms / 1000) % 60).padStart(2, '0')}`;

export function BackHeader({ children, right }: { children: React.ReactNode; right?: React.ReactNode }) {
  return (
    <header className="mx-gutter-lg mt-gutter-lg flex flex-wrap items-center justify-between gap-gutter-md px-gutter-md py-gutter-sm rounded bg-light-surface-container-lowest border border-light-outline-variant">
      <div className="flex flex-wrap items-center gap-gutter-sm"><Link to="/" className="inline-flex items-center gap-gutter-xs px-gutter-sm py-gutter-xs rounded bg-light-surface-container-low border border-light-outline-variant hover:bg-light-surface-container tr font-label text-label-lg"><Icon name="arrow_back" className="text-title-md" />Back to Ops Map</Link><span className="h-6 w-px bg-light-outline-variant mx-gutter-xs" />{children}</div>
      <div className="flex items-center gap-gutter-sm">{right}</div>
    </header>
  );
}
export const Chip = ({ children, tone = 'text-light-on-surface-variant' }: { children: React.ReactNode; tone?: string }) => <span className={cx('px-gutter-sm py-gutter-xs rounded-sm bg-light-surface-container-low border border-light-outline-variant font-mono text-mono-sm tabular-nums', tone)}>{children}</span>;

export default function ReportScreen({ id }: { id: string }) {
  const q = useGet('/reports/{rid}', { params: { rid: id } });
  useEffect(() => { document.title = `${reportName(id)} · Rscribe`; }, [id]);
  if (q.data) return <ReportView d={q.data} />;
  return <div className="min-h-screen bg-light-surface"><BackHeader><Chip>{reportName(id)}</Chip><h1 className="font-headline text-headline-md">Report</h1></BackHeader><main className="p-gutter-lg"><Loaded query={q} what="the report">{() => null}</Loaded></main></div>;
}

function ReportView({ d }: { d: Detail }) {
  const { can, hazardName, me, storm } = useApp();
  const r = d.report as unknown as Body;
  const person = usePeople();
  const { views } = useCrews();
  const queue = useGet('/queue', { query: { status: [...OPEN, ...CLOSED], limit: 500, sort: 'newest' }, enabled: can('triage.read') });
  const faults = (queue.data?.flags ?? []).filter((f) => f.report_id === r.id);
  const primary = faults.find((f) => !CLOSED.includes(f.status)) ?? faults[0] ?? null;
  const [open, setOpen] = useState<'dispatch' | 'file' | 'message' | 'duplicate' | 'cancel' | 'notify' | 'edit' | 'correct' | null>(null);
  const scouter = d.session?.user_id;
  const own = scouter === me.user.id;
  const player = useRef<PlayerHandle>(null);
  const segments = segmentsOf(d)?.segments ?? [];
  const fields = r.fields as Record<string, unknown>, headline = typeof fields.dispatcher_headline === 'string' ? fields.dispatcher_headline : null;
  // Fields the server made no slot for, and what was said about the place.
  const more = [...FIELDS.map((f) => f.key), 'location_phrases', 'location_confidence'].filter((k) => k !== 'dispatcher_headline' && k !== 'summary' && toText(fields[k]) && !r.slots.some((x) => x.key === k));
  const say = (k: string, v: unknown) => (k === 'hazard' ? hazardName(toText(v)) : words(toText(v)));
  const photos = numbered(d.photos, fields.photo_refs as { photo: number; about: string }[] | undefined);
  const at = (r.location?.point?.coordinates as LonLat | undefined) ?? null;
  const mine = useGet('/reports', { query: { user_id: scouter, limit: 200 }, enabled: !!scouter });
  const disputed = mine.data?.reports.find((x) => x.id === r.id)?.review_reason === 'location_disputed'; // only the list says why a report waits
  const near = useMemo(() => (at ? views.filter((v) => v.place && isReady(v)).map((v) => ({ v, m: metersBetween([v.place!.lon, v.place!.lat], at) })).sort((a, b) => a.m - b.m)[0] ?? null : null), [views, at?.[0], at?.[1]]);
  const crew = views.find((v) => v.crew.members.some((m) => m.user_id === scouter));
  const title = r.title ?? (r.fields as { dispatcher_headline?: string }).dispatcher_headline ?? reportName(r.id);
  const started = d.session?.t0_utc;
  const crewOf = (cid?: string | null) => views.find((v) => v.crew.id === cid)?.crew.name;
  const openFault = primary && !CLOSED.includes(primary.status) && primary.status !== 'remediated' ? primary : null;
  const hazard = (r.fields as { hazard?: unknown; hazard_type?: unknown }).hazard ?? (r.fields as { hazard_type?: unknown }).hazard_type;
  const lost = !r.location || r.location.verdict === 'unresolved';
  const position: [string, boolean][] = [['Location accepted', !lost && !disputed], ['Location disputed', !lost && disputed], ['Unresolved', lost]];
  const [state, tone] = STATE[r.review_state];

  return (
    <div className="min-h-screen bg-light-surface">
      <BackHeader right={<>
        {(own ? r.review_state !== 'withdrawn' || can('report.revise_others') : can('report.revise_others')) && <Button icon="edit" onClick={() => setOpen('edit')}>Edit</Button>}
        {can('recommend.read') && can('message.send') && r.review_state !== 'withdrawn' && <Button icon="campaign" onClick={() => setOpen('notify')}>Who should hear</Button>}
        {started && <Chip>{storm ? `${storm.name} · ` : ''}{clock(started)}</Chip>}
        {openFault && can('work_order.manage') && <Button kind="primary" icon="local_shipping" onClick={() => setOpen('dispatch')}>{openFault.work_order?.crew_id ? 'Reassign' : 'Dispatch'}{!openFault.work_order?.crew_id && near ? ` ${near.v.crew.name}` : ''}</Button>}
      </>}>
        <Chip>{reportName(r.id)}</Chip><h1 className="font-headline text-headline-md">{title}</h1><SeverityBadge severity={r.severity} />{r.urgent && <Badge tone="error">Urgent</Badge>}<Chip>{words(r.type).toUpperCase()}</Chip><AssetChip id={primary?.asset_id} />
      </BackHeader>
      <Banners />
      <main className="p-gutter-lg grid grid-cols-1 lg:grid-cols-3 gap-gutter-lg items-start">
        <div className="lg:col-span-2 flex flex-col gap-gutter-lg min-w-0">
          <Card label="Field observation">
            <header className="flex flex-wrap items-center justify-between gap-gutter-sm pb-gutter-sm border-b border-light-outline-variant">
              <h2 className="flex items-center gap-gutter-xs font-headline text-title-md"><Icon name="assignment" className="text-title-md text-light-primary" />Field Observation & Metadata</h2>
              <span className="flex flex-wrap items-center gap-gutter-xs"><span aria-label="Location" className="inline-flex gap-px p-px rounded border border-light-outline-variant">{position.map(([t, on]) => <span key={t} aria-current={on || undefined} className={cx('px-gutter-sm py-gutter-xs rounded-sm font-mono text-mono-sm', on ? 'bg-light-tertiary text-light-on-tertiary' : 'text-light-on-surface-variant')}>{t}</span>)}</span><Badge tone={tone}>{state}</Badge></span>
            </header>
            {headline && <p className="font-title text-title-md">{headline} <Machine>line for dispatch</Machine></p>}
            <p className="font-body text-body-md">{r.spoken_summary}</p>
            {r.transcript_verification === 'unverified' && <p className="flex items-start gap-gutter-sm rounded border border-warning bg-warning-container text-on-warning-container p-gutter-sm font-body text-body-md"><Icon name="warning" className="text-title-md" />The scouter didn’t check these words. The report was made from what the server heard.</p>}
            {disputed && <p className="flex items-start gap-gutter-sm rounded border border-warning bg-warning-container text-on-warning-container p-gutter-sm font-body text-body-sm"><Icon name="wrong_location" className="text-title-md" />The phone’s own position and the place the scouter described don’t agree. Check the pin before you send a crew.</p>}
            {r.location?.explanation && <p className="font-body text-body-sm text-light-on-surface-variant">{r.location.explanation}</p>}
            {!d.verification.ok && <div className="rounded border border-warning bg-warning-container text-on-warning-container p-gutter-sm font-body text-body-sm"><strong>Not found in what was said:</strong> {(d.verification.flags as { message?: string; pointer?: string; value?: unknown }[]).map((f) => f.message ?? [f.pointer, f.value].filter(Boolean).join(' ')).join('; ') || 'some values'}. Check the recording.</div>}
            <dl className="grid grid-cols-2 xl:grid-cols-4 gap-gutter-sm">
              <Fact label="Submitted by">{person(scouter)}{crew && ` (${crew.crew.name})`}</Fact>
              <Fact label="Coordinates">{at ? coords(...at) : 'Not placed'}</Fact>
              <Fact label="Location found as">{r.location ? words(r.location.verdict) : 'None'}</Fact>
              <Fact label="Uncertainty" tone="text-light-tertiary">{r.location?.radius68_m != null ? `68% within ${distance(r.location.radius68_m)}` : 'No radius'}</Fact>
              {r.slots.map((s) => <Fact key={s.key} label={s.label} title={s.evidence ? `Heard: “${s.evidence.text}”` : undefined}>{/^[a-z]+(_[a-z]+)*$/.test(s.display) ? say(s.key, s.display) : s.display}{s.confidence != null && <span className="text-light-on-surface-variant"> · {Math.round(s.confidence * 100)}%</span>}</Fact>)}
              {more.map((k) => <Fact key={k} label={labelOf(k)}>{k === 'location_phrases' ? (fields[k] as string[]).map((x) => `“${x}”`).join(', ') : say(k, fields[k])}</Fact>)}
            </dl>
          </Card>

          <Card label="Voice audio, transcript and device trail">
            <CardHeader title="Voice Audio, Transcript & Device Trail" icon="graphic_eq" tone="text-light-secondary" right={<>{d.trail.length} TRAIL PTS{d.trail_truncated && ' · SHORTENED'}</>} />
            {d.session?.id && d.audio.length ? (can('audio.play') ? <Player handle={player} sid={d.session.id} chunks={d.audio} name={`${reportName(r.id)} recording`} /> : <NoData>Your role can’t play recordings.</NoData>) : <NoData>No recording is stored for this report.</NoData>}
            <div className="grid grid-cols-1 md:grid-cols-3 gap-gutter-sm">
              <div className="md:col-span-2 rounded bg-light-surface-container-low border border-light-outline-variant p-gutter-sm">
                <h3 className="font-label text-label-sm text-light-on-surface-variant uppercase">Transcript{r.transcript_verification === 'verified' && ' · checked by the scouter'}{r.transcript_verification === 'unverified' && ' · not checked'}{r.transcript_verification === 'pending' && ' · not checked yet'}</h3>
                <Said text={d.transcript?.text ?? null} segments={segments} onSeek={can('audio.play') && d.audio.length ? (ms) => player.current?.jump(ms) : undefined} />
                {d.transcript?.text && <p className="flex flex-wrap items-center gap-gutter-sm mt-gutter-sm"><Mono>Heard by {d.transcript.engine ?? d.transcript.source}</Mono>{d.session?.id && (can('transcript.correct_others') || (own && can('transcript.correct'))) && <Button small icon="edit" onClick={() => setOpen('correct')}>Correct the transcript</Button>}</p>}</div>
              <Trail d={d} canExport={can('report.read')} rid={r.id} />
            </div>
          </Card>

          <Card label="Linked faults">
            <CardHeader title="Linked Faults" icon="account_tree" tone="text-light-tertiary" right={`${faults.length} LINKED ${faults.length === 1 ? 'RECORD' : 'RECORDS'}`} />
            <ErrorNote error={queue.error} />
            {faults.map((f) => <Link key={f.id} to={`/?fault=${f.id}`} className={cx('flex items-center gap-gutter-md rounded bg-light-surface-container-low border px-gutter-md py-gutter-sm hover:bg-light-surface-container tr', f === primary ? 'border-light-primary' : 'border-light-outline-variant')}>
              <span className={cx('w-3 h-3 shrink-0', CLOSED.includes(f.status) ? 'rounded-sm bg-light-surface-dim' : 'rounded-full bg-light-primary')} />
              <span className="flex-1 min-w-0"><span className="flex flex-wrap items-center gap-gutter-xs"><Mono className="text-light-on-surface">{faultName(f.id)}</Mono><StatusBadge status={f.status} />{f.duplicate_of ? <Mono>→ {faultName(f.duplicate_of)}</Mono> : <Mono className="text-light-primary">P{Math.round(f.priority.score)} / 100</Mono>}</span><span className="block font-body text-body-sm text-light-on-surface-variant">{[hazardName(f.hazard_type), crewOf(f.work_order?.crew_id) && `Assigned to ${crewOf(f.work_order?.crew_id)}`, f.note].filter(Boolean).join(' · ')}</span></span>
              <Mono className={f === primary ? 'text-light-secondary' : undefined}>{CLOSED.includes(f.status) ? 'CLOSED' : f === primary ? 'PRIMARY' : 'OPEN'}</Mono></Link>)}
            {queue.data && !faults.length && <p className="font-body text-body-sm text-light-on-surface-variant">No fault has been filed from this report.</p>}
          </Card>

          {!!photos.length && <Card label="Photos"><CardHeader title="Photos" icon="photo_library" right={photos.length} /><div className="grid grid-cols-2 md:grid-cols-3 gap-gutter-sm">{photos.map(({ p, n, about }) => (
            <figure key={p.id} className={cx('rounded border overflow-hidden', about !== null ? 'border-light-primary' : 'border-light-outline-variant')}><div className={p.kept === false ? 'grayscale opacity-60' : undefined}><Photo p={p} /></div>
              <figcaption className="p-gutter-sm font-body text-body-sm flex flex-col gap-gutter-xs"><Mono>Photo {n} · {clock(p.taken_at)}</Mono>{p.kept === false && <span>Left out by the scouter</span>}{about !== null && <span className="text-light-primary">The scouter spoke of this one{about && `: “${about}”`}</span>}<Caption p={p} /></figcaption></figure>))}</div></Card>}

          {d.protocols && <Procedures p={d.protocols} />}

          <Card label="Telemetry"><CardHeader title="Telemetry Snapshot" icon="show_chart" tone="text-light-secondary" /><NoData>No SCADA or sensor feed is connected to this server, so there is no voltage, temperature or load trend for this asset.</NoData></Card>
        </div>

        <div className="flex flex-col gap-gutter-lg min-w-0">
          <OwnReport d={d} />
          <VerdictCard d={d} fault={openFault} hasFault={!!primary} onAct={setOpen} />
          <PinContext r={r} near={near} trail={d.trail.map((t) => t.point.coordinates as LonLat)} />
          <MessagesAbout id={r.id} />
          <Timeline d={d} fault={primary?.id ?? null} />
        </div>
      </main>
      {open === 'dispatch' && openFault && <DispatchDialog faultId={openFault.id} crewId={openFault.work_order?.crew_id ? undefined : near?.v.crew.id} onClose={() => setOpen(null)} />}
      {open === 'duplicate' && openFault && <DuplicateDialog fault={openFault} onClose={() => setOpen(null)} />}
      {open === 'cancel' && openFault && <MoveDialog fault={openFault} to="cancelled" title="False alarm" action="Close fault" placeholder="Why this isn’t a fault" required onClose={() => setOpen(null)} />}
      {open === 'file' && at && <FileFaultDialog at={at} from={{ hazard: typeof hazard === 'string' ? hazard : undefined, severity: r.severity, note: `From ${reportName(r.id)}: ${title}`.slice(0, 500) }} onClose={() => setOpen(null)} onFiled={(fid) => navigate(`/?fault=${fid}`)} />}
      {open === 'edit' && <EditReport d={d} onClose={() => setOpen(null)} />}
      {open === 'correct' && <CorrectTranscript d={d} onClose={() => setOpen(null)} />}
      {open === 'notify' && <NotifyDialog rid={r.id} onClose={() => setOpen(null)} />}
      {open === 'message' && scouter && <MessageDialog to={{ to_user_ids: [scouter] }} name={person(scouter)} refs={{ report_id: r.id }} draft={`Please take another look at ${title} and report back.`} onClose={() => setOpen(null)} />}
    </div>
  );
}

function Fact({ label, children, tone, title }: { label: string; children: React.ReactNode; tone?: string; title?: string }) {
  return <div title={title} className="rounded bg-light-surface-container-low border border-light-outline-variant p-gutter-sm min-w-0"><dt className="font-label text-label-sm text-light-on-surface-variant uppercase">{label}</dt><dd className={cx('font-mono text-mono-md tabular-nums mt-gutter-xs break-words', tone)}>{children}</dd></div>;
}

export function Photo({ p, className = 'aspect-[4/3]' }: { p: Schemas['Photo']; className?: string }) {
  const { url, error } = useBlobUrl(p.content_deleted_at ? null : `/photos/${p.id}/content`);
  if (p.content_deleted_at || error) return <div className={cx('flex items-center justify-center p-gutter-md bg-light-surface-container font-body text-body-sm text-light-on-surface-variant', className)}>{p.content_deleted_at ? 'Deleted under the retention rule' : 'The photo couldn’t be loaded'}</div>;
  return url ? <a href={url} target="_blank" rel="noreferrer"><img src={url} alt={p.caption?.text ?? `${words(p.kind)} photo`} className={cx('w-full object-cover bg-light-surface-container', className)} /></a> : <div className={cx('bg-light-surface-container', className)} />;
}

export const Machine = ({ children }: { children: React.ReactNode }) => <span className="inline-block align-middle rounded-sm border border-light-outline-variant px-gutter-xs font-label text-label-sm text-light-on-surface-variant">Machine-made {children}</span>;

/** The model's words about a photo, never shown as anyone else's, and whether the phone was where the photo says. */
export function Caption({ p }: { p: Schemas['Photo'] }) {
  const c = p.caption, tags = c ? [...c.equipment, ...c.damage.filter((x) => x !== 'none_visible')] : [];
  return <>
    {c ? <span>{c.text}</span> : <span className="text-light-on-surface-variant">{words(p.kind)} photo, no caption</span>}
    {!!tags.length && <span className="text-light-on-surface-variant">{tags.map(words).join(', ')}</span>}
    {c && <span><Machine>caption</Machine></span>}
    {p.trail_check === 'mismatch' && <span className="text-warning">Taken away from where the phone’s trail was{p.trail_distance_m != null && ` (${distance(p.trail_distance_m)})`}.</span>}
    {p.trail_check === 'no_trail' && <span className="text-light-on-surface-variant">No trail to check its place against.</span>}
  </>;
}

/** The transcript. With word times, a word plays the recording from there. */
function Said({ text, segments, onSeek }: { text: string | null; segments: Segment[]; onSeek?: (ms: number) => void }) {
  if (!text) return <p className="font-body text-body-md mt-gutter-xs">No transcript.</p>;
  if (!onSeek || !segments.length) return <p className="font-body text-body-md mt-gutter-xs">“{text}”</p>;
  return <div className="font-body text-body-md mt-gutter-xs flex flex-col gap-gutter-xs">{segments.map((s) => (
    <p key={s.idx}><button type="button" title="Play from here" onClick={() => onSeek(s.start_ms)} className="mr-gutter-sm underline font-mono text-mono-sm text-light-secondary">{mmss(s.start_ms)}</button>
      {s.words?.length ? s.words.map((w, i) => <span key={i} title="Play from this word" onClick={() => onSeek(w.t_ms)} className="cursor-pointer hover:bg-warning-container">{w.w}{' '}</span>) : s.text}</p>))}</div>;
}

/** The guide sections that apply. Each quote is the guide's own text. */
function Procedures({ p }: { p: Schemas['ReportProtocols'] }) {
  const [open, setOpen] = useState<Schemas['ProtocolRef'] | null>(null);
  return (
    <Card label="Procedures">
      <CardHeader title="Procedures" icon="menu_book" />
      {p.refs.map((x) => <div key={x.chunk_id} className="rounded bg-light-surface-container-low border border-light-outline-variant p-gutter-sm flex flex-col gap-gutter-xs"><blockquote className="font-body text-body-md">“{x.quote}”</blockquote>
        <div className="flex flex-wrap items-center justify-between gap-gutter-sm"><Mono>{x.guide_title}, version {x.version} · {x.section}</Mono><Button small icon="menu_book" onClick={() => setOpen(x)}>Open guide</Button></div></div>)}
      {!p.refs.length && <p className="font-body text-body-sm text-light-on-surface-variant">None of your guides’ sections apply to this report.</p>}
      {open && <View id={open.guide_id} title={open.guide_title} version={open.version} cite={{ doc_id: open.guide_id, version: String(open.version), section_path: open.section, quote: open.quote, title: open.guide_title, offset: open.offset, length: open.length }} onVersion={() => undefined} onClose={() => setOpen(null)} />}
    </Card>
  );
}

const TOLD = 'rscribe.audio-notice';
interface PlayerHandle { jump: (ms: number) => void }
/** Plays the recording's pieces one after another. Nothing is fetched until play: each piece played is audited. */
function Player({ sid, chunks, name, handle }: { sid: string; chunks: Detail['audio']; name: string; handle?: React.Ref<PlayerHandle> }) {
  const [i, setI] = useState<number | null>(null);
  const [playing, setPlaying] = useState(false);
  const [ms, setMs] = useState(0);
  const audio = useRef<HTMLAudioElement>(null);
  const seek = useRef(0);
  const total = Math.max(...chunks.map((c) => c.offset_ms + c.dur_ms));
  const chunk = i === null ? null : chunks[i]!;
  const { url, error } = useBlobUrl(chunk ? `/sessions/${sid}/audio/${chunk.seq}` : null);
  const [told, setTold] = useState(() => sessionStorage.getItem(TOLD) === '1');
  useEffect(() => { if (url && !told) { sessionStorage.setItem(TOLD, '1'); setTold(true); } }, [url]);
  const toggle = () => { if (i === null) { setI(0); setPlaying(true); } else if (playing) { audio.current?.pause(); setPlaying(false); } else { void audio.current?.play(); setPlaying(true); } };
  const jump = (to: number) => {
    const n = Math.max(0, chunks.findLastIndex((c) => c.offset_ms <= to));
    seek.current = (to - chunks[n]!.offset_ms) / 1000;
    setMs(to); setPlaying(true);
    if (n === i && audio.current) { audio.current.currentTime = seek.current; seek.current = 0; void audio.current.play(); } else setI(n);
  };
  useImperativeHandle(handle, () => ({ jump }));
  return (
    <div className="rounded bg-light-surface-container-low border border-light-outline-variant p-gutter-sm flex flex-col gap-gutter-xs">
      <div className="flex items-center gap-gutter-sm">
        <Button kind="primary" aria-label={playing ? 'Pause' : 'Play'} onClick={toggle} className="!p-gutter-sm"><Icon name={playing ? 'pause' : 'play_arrow'} className="text-headline-lg" /></Button>
        <div className="flex-1 min-w-0"><div className="flex items-center justify-between font-label text-label-lg">{name}<Mono>{mmss(ms)} / {mmss(total)}</Mono></div>
          <input type="range" aria-label="Position in the recording" aria-valuetext={mmss(ms)} min={0} max={total} step={250} value={Math.min(ms, total)} onChange={(e) => jump(Number(e.target.value))} className="w-full accent-light-primary h-2" /></div>
      </div>
      {url && <audio ref={audio} src={url} autoPlay={playing} onLoadedMetadata={(e) => { if (seek.current) { e.currentTarget.currentTime = seek.current; seek.current = 0; } }}
        onTimeUpdate={(e) => setMs(chunk!.offset_ms + e.currentTarget.currentTime * 1000)} onError={() => setPlaying(false)}
        onEnded={() => { if (i! + 1 < chunks.length) setI(i! + 1); else { setPlaying(false); setI(null); setMs(0); } }} />}
      {!told && <p className="font-body text-body-sm text-light-on-surface-variant">Playing audio is recorded in the audit log.</p>}
      <ErrorNote error={error} />
    </div>
  );
}

function Trail({ d, rid, canExport }: { d: Detail; rid: string; canExport: boolean }) {
  const t = d.trail, [error, setError] = useState<unknown>(null);
  const walked = t.reduce((m, x, i) => (i ? m + metersBetween(t[i - 1]!.point.coordinates, x.point.coordinates) : 0), 0);
  return (
    <div className="rounded bg-light-surface-container-low border border-light-outline-variant p-gutter-sm"><h3 className="font-label text-label-sm text-light-on-surface-variant uppercase">Device trail</h3>
      {t.length ? <><Mono className="block mt-gutter-xs text-light-secondary">{clock(t[0]!.t)} → {clock(t.at(-1)!.t)} ({distance(walked)})</Mono>{canExport && <button type="button" onClick={() => download(`/reports/${rid}/gpx`, `${reportName(rid)}.gpx`).catch(setError)} className="mt-gutter-xs inline-flex items-center gap-gutter-xs font-label text-label-sm underline"><Icon name="download" />GPX for a GPS unit</button>}</> : <p className="font-body text-body-sm mt-gutter-xs">None recorded.</p>}
      <ErrorNote error={error} /></div>
  );
}

const VERDICTS: [Verdict, string, string][] = [['confirmed', '◆', 'Confirmed Fault'], ['recon', '▲', 'Needs Recon'], ['duplicate', '■', 'Duplicate'], ['false', '●', 'False Alarm']];

/** The supervisor's decision, each carried out by the operation that means it. A report's own confirmation stays its author's. */
function VerdictCard({ d, fault, hasFault, onAct }: { d: Detail; fault: Schemas['QueueItem'] | null; hasFault: boolean; onAct: (a: 'dispatch' | 'file' | 'message' | 'duplicate' | 'cancel') => void }) {
  const { can } = useApp();
  const [v, set] = useState<Verdict>('confirmed');
  const placed = !!(d.report as unknown as Body).location?.point;
  const closed = hasFault && !fault ? 'Its fault is already fixed or closed.' : null;
  const plan: Record<Verdict, { does: string; act: Parameters<typeof onAct>[0]; no: string | null }> = {
    confirmed: fault ? { does: 'Sends a crew to the fault already filed.', act: 'dispatch', no: can('work_order.manage') ? null : 'Only supervisors send crews.' }
      : { does: 'Files a fault at the report’s place.', act: 'file', no: closed ?? (!can('fault.file') ? 'Your role can’t file faults.' : placed ? null : 'The report has no place to file it at. File it from the Ops Map instead.') },
    recon: { does: 'Sends the scouter a message, read aloud by their phone, to look again.', act: 'message', no: !can('message.send') ? 'Your role can’t send messages.' : d.session?.user_id ? null : 'The report names no scouter.' },
    duplicate: { does: 'Folds its fault into the original you pick.', act: 'duplicate', no: closed ?? (!fault ? 'No fault was filed from this report.' : can('fault.move.duplicate') ? null : 'Your role can’t mark duplicates.') },
    false: { does: 'Closes its fault without a repair.', act: 'cancel', no: closed ?? (!fault ? 'No fault was filed from this report, so there is nothing to close.' : can('fault.move.cancelled') ? null : 'Only supervisors close faults.') },
  };
  const p = plan[v];
  return (
    <Card label="Supervisor verdict">
      <header className="pb-gutter-sm border-b border-light-outline-variant"><h2 className="font-headline text-title-md">Supervisor Verdict</h2><p className="font-body text-body-sm text-light-on-surface-variant">{p.does}</p></header>
      <div role="group" aria-label="Verdict" className="grid grid-cols-2 gap-gutter-xs">{VERDICTS.map(([k, mark, text]) => <button key={k} type="button" aria-pressed={k === v} onClick={() => set(k)} className={cx('text-left px-gutter-sm py-gutter-xs rounded border font-label text-label-lg tr', k === v ? 'border-light-primary text-light-primary bg-light-surface-container-low' : 'border-light-outline-variant hover:bg-light-surface-container-low')}><span aria-hidden="true" className="mr-gutter-xs">{mark}</span>{text}</button>)}</div>
      {p.no && <p className="font-body text-body-sm text-light-on-surface-variant">{p.no}</p>}
      <Button kind="secondary" disabled={!!p.no} onClick={() => onAct(p.act)}>Update Verdict</Button>
    </Card>
  );
}

function PinContext({ r, near, trail }: { r: Body; near: { v: ReturnType<typeof useCrews>['views'][number]; m: number } | null; trail: LonLat[] }) {
  const l = r.location ?? null, at = (l?.point?.coordinates as LonLat | undefined) ?? anchorOf(l);
  const data = useMemo(() => ({ ...reportShapes([{ id: r.id, severity: r.severity, location: l }]), trail: trail.length > 1 ? [{ type: 'Feature' as const, properties: {}, geometry: { type: 'LineString' as const, coordinates: trail } }] : [] }), [r, trail.length]);
  const crew = near && near.m < 8000 ? near : null;
  const bounds = boundsOf([...(at ? [at] : []), ...(l?.region95 ? ringOf(l.region95) : []), ...((l?.corridor?.coordinates as LonLat[]) ?? []), ...(crew ? [[crew.v.place!.lon, crew.v.place!.lat]] : [])], 0.001);
  const markers: MarkerSpec[] = [];
  if (at) markers.push({ id: 'r', at, node: <span className="relative block w-3.5 h-3.5 rounded-full bg-light-primary border-2 border-light-surface-container-lowest"><span className="absolute bottom-full left-1/2 -translate-x-1/2 mb-gutter-xs"><Tag tone="text-light-primary">{reportName(r.id)}</Tag></span></span> });
  if (crew) markers.push({ id: 'c', at: [crew.v.place!.lon, crew.v.place!.lat], node: <CrewPin view={crew.v} /> });
  return (
    <Card label="Pin context">
      <CardHeader title="Pin Context" right={near ? `${distance(near.m)} TO ${near.v.crew.name.toUpperCase()}` : undefined} />
      {at ? <MapView still label={`Map around ${reportName(r.id)}`} className="h-56 rounded border border-light-outline-variant" data={data} on={{ clouds: true, feeders: true }} markers={markers} bounds={bounds} /> : <NoData>{l?.explanation ?? 'The scouter gave no place, so there is nothing to draw.'}</NoData>}
    </Card>
  );
}

const DID: Record<string, string> = { confirm: 'Confirmed the report', cancel: 'Withdrew the report', location_ok: 'Said the place is right', location_wrong: 'Said the place is wrong' };
function Timeline({ d, fault }: { d: Detail; fault: string | null }) {
  const person = usePeople();
  const f = useGet('/hazard-flags/{fid}', { params: { fid: fault ?? '' }, enabled: !!fault });
  const events = [
    ...(d.session?.t0_utc ? [{ at: d.session.t0_utc, who: person(d.session.user_id), what: 'Report recorded', note: null as string | null, version: 0, changes: [] as ReturnType<typeof changesOf>, rerun: null as string | null }] : []),
    ...d.revisions.map((v) => { const q = v.request as { reason?: string; note?: string; action?: string; ops?: { op: string; text?: string }[] };
      return { at: v.at, who: person(v.actor), what: v.kind === 'confirmation' ? DID[q.action ?? ''] ?? 'Reviewed the report' : 'Revised the report', note: q.reason ?? q.note ?? null, version: v.version,
        changes: [...changesOf(v.before, v.after), ...(q.ops ?? []).filter((o) => o.op === 'fix_words').map((o) => ({ label: 'Words', from: '', to: o.text ? `“${o.text}”` : 'Removed' }))], rerun: v.rerun }; }),
    ...(f.data?.history ?? []).map((h) => ({ at: h.at, who: person(h.actor), what: `${faultName(f.data!.id)} ${h.from ? words(h.to).toLowerCase() : 'filed'}`, note: h.note ?? null, version: 0, changes: [], rerun: null })),
  ].sort((a, b) => Date.parse(b.at) - Date.parse(a.at));
  return (
    <Card label="Audit timeline">
      <CardHeader title="Audit Timeline" right={`${events.length} ${events.length === 1 ? 'EVENT' : 'EVENTS'}`} />
      <ol className="flex flex-col gap-gutter-sm">{events.map((e, i) => <li key={i} className="rounded bg-light-surface-container-low border border-light-outline-variant p-gutter-sm"><div className="flex items-start justify-between gap-gutter-sm"><Mono className="text-light-on-surface">{e.who} · {e.what}</Mono><time dateTime={e.at} title={clockZone(e.at)}><Mono>{clock(e.at)}</Mono></time></div>{e.note && <p className="font-body text-body-sm text-light-on-surface-variant mt-gutter-xs">{e.note}</p>}
        {!!(e.changes.length || e.rerun) && <details className="mt-gutter-xs font-body text-body-sm"><summary className="cursor-pointer">{e.changes.length ? `${e.changes.length} ${e.changes.length === 1 ? 'change' : 'changes'}` : 'What happened'}, version {e.version}</summary><ul className="mt-gutter-xs flex flex-col gap-gutter-xs">{e.changes.map((c, n) => <li key={n}><span className="font-label text-label-lg">{c.label}</span>: {c.from && <><del className="text-light-on-surface-variant">{c.from}</del> → </>}{c.to}</li>)}{e.rerun && <li className="text-light-on-surface-variant">{e.rerun === 'extract' ? 'The server read the words again after this.' : 'The server checked the values again after this.'}</li>}</ul></details>}</li>)}</ol>
    </Card>
  );
}

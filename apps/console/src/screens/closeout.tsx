import { useEffect, useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { useCrews } from '../api/crews.ts';
import { isProblem, useGet, useSend } from '../api/hooks.ts';
import { FAULT_QUERIES, moveFault, usePeople } from '../api/people.ts';
import { useApp } from '../app.tsx';
import { clock, CLOSED, coords, faultName, OPEN } from '../lib/format.ts';
import { navigate } from '../lib/router.tsx';
import { AssetChip, MoveDialog, StatusBadge } from '../ui/fault-bits.tsx';
import { Badge, Button, Card, CardHeader, cx, ErrorNote, Input, Loaded, Mono, NoData, Select } from '../ui/kit.tsx';
import { Banners } from '../ui/shell.tsx';
import { BackHeader, Chip, Photo } from './report.tsx';

const CODE = 'safe_to_reenergize';
type Fault = Schemas['HazardFlag'];
interface Item { id: string; text: string; kind: 'check' | 'yes_no' | 'text' | 'number' | 'choice' | 'photo'; unit?: string; min?: number; max?: number; choices?: string[]; required?: boolean }
type Answers = Record<string, unknown>;
const items = (t: Schemas['Template'] | undefined) => ((t?.body as { items?: Item[] } | undefined)?.items ?? []);
const spec = (i: Item) => i.min != null && i.max != null ? `${i.min} to ${i.max}` : i.min != null ? `${i.min} or more` : i.max != null ? `${i.max} or less` : null;

/** Mirrors the server's own check, which has the last word. */
export function answered(i: Item, v: unknown): boolean {
  if (i.kind === 'check') return v === true;
  if (i.kind === 'yes_no') return typeof v === 'boolean';
  if (i.kind === 'number') return typeof v === 'number' && Number.isFinite(v) && (i.min == null || v >= i.min) && (i.max == null || v <= i.max);
  return typeof v === 'string' && v.trim() !== '' && (i.kind !== 'choice' || !!i.choices?.includes(v));
}

/** What still stops the signature: a required item without an answer, or any answer outside its limits. */
export const unfinished = (list: Item[], a: Answers) => list.filter((i) => (a[i.id] == null || a[i.id] === '' || (i.kind === 'check' && a[i.id] === false) ? i.required !== false : !answered(i, a[i.id])));

export default function CloseoutScreen({ id }: { id: string }) {
  const { hazardName } = useApp();
  const person = usePeople();
  const fault = useGet('/hazard-flags/{fid}', { params: { fid: id }, refetchMs: 30_000 });
  useEffect(() => { document.title = `${faultName(id)} closeout · Rscribe`; }, [id]);
  const f = fault.data;
  return (
    <div className="min-h-screen bg-light-surface">
      <BackHeader right={f && <>{f.resolved_by && <Chip>FIXED BY: {person(f.resolved_by)}</Chip>}<Chip>v{f.version}</Chip></>}>
        <Chip tone="text-light-primary">{faultName(id)}</Chip><h1 className="font-headline text-headline-md">{f ? `${hazardName(f.hazard_type)} · ` : ''}Closeout</h1>{f && <StatusBadge status={f.status} />}
      </BackHeader>
      <Banners />
      <main className="p-gutter-lg">{f ? <Closeout f={f} /> : <Loaded query={fault} what="the fault">{() => null}</Loaded>}</main>
    </div>
  );
}

function Closeout({ f }: { f: Fault }) {
  const photos = useGet('/photos', { query: { flag_id: f.id } });
  const signed = useGet('/sign-offs', { query: { flag_id: f.id } });
  const last = signed.data?.sign_offs.filter((s) => s.template_code === CODE && !s.superseded_by).at(-1) ?? null;
  const template = useGet('/setup/templates/{code}', { params: { code: CODE }, query: last ? { version: last.template_version } : {}, enabled: !signed.isPending });
  const [answers, setAnswers] = useState<Answers>({});
  const queue = useGet('/queue', { query: { status: [...OPEN, ...CLOSED], limit: 500, sort: 'newest' } }); // the fault itself doesn't carry its asset
  const asset = queue.data?.flags.find((x) => x.id === f.id)?.asset_id;
  const missing = isProblem(template.error) && template.error.status === 404 && !template.data; // the organization has no such checklist
  const list = items(template.data), given = last ? (last.answers as Answers) : answers;
  const measures = list.filter((i) => i.kind === 'number'), taken = measures.filter((i) => typeof given[i.id] === 'number');
  const pass = measures.length > 0 && taken.length === measures.length && measures.every((i) => answered(i, given[i.id]));
  return (
    <div className="grid grid-cols-1 lg:grid-cols-3 gap-gutter-lg items-start">
      <div className="lg:col-span-2 flex flex-col gap-gutter-lg min-w-0">
        <Card label="Before and after evidence">
          <CardHeader title="Before & After Field Evidence" icon="photo_library" tone="text-light-secondary" right={<AssetChip id={asset} />} />
          <Loaded query={photos} what="photos">{({ photos: all }) => <div className="grid grid-cols-1 md:grid-cols-2 gap-gutter-md"><Evidence kind="before" all={all} /><Evidence kind="after" all={all} /></div>}</Loaded>
        </Card>
        <Card label="Post-repair measurements">
          <CardHeader title="Post-Repair Test Measurements" icon="monitoring" tone="text-light-secondary" right={taken.length > 0 && <Badge tone={pass ? 'success' : taken.every((i) => answered(i, given[i.id])) ? 'warning' : 'error'}>{pass ? 'All specs pass' : taken.every((i) => answered(i, given[i.id])) ? `${taken.length} of ${measures.length} taken` : 'Outside spec'}</Badge>} />
          {measures.length ? <dl className="grid grid-cols-2 xl:grid-cols-4 gap-gutter-sm">{measures.map((i) => { const v = given[i.id], ok = answered(i, v); return (
            <div key={i.id} className="rounded bg-light-surface-container-low border border-light-outline-variant p-gutter-sm"><dt className="font-label text-label-sm text-light-on-surface-variant uppercase">{i.text}</dt><dd><span className={cx('block font-mono text-headline-md tabular-nums mt-gutter-xs', typeof v !== 'number' ? 'text-light-on-surface-variant' : ok ? 'text-success' : 'text-light-primary')}>{typeof v === 'number' ? `${v}${i.unit ? ` ${i.unit}` : ''}` : '—'}</span><Mono>{spec(i) ? `Spec: ${spec(i)}` : 'No limits set'}</Mono></dd></div>); })}</dl>
            : missing ? <NoData>Measurements come from the safe-to-re-energize checklist, and none is set up yet.</NoData> : template.data && <NoData>The checklist asks for no measurements. An admin can add number items, with limits, to it.</NoData>}
        </Card>
        <Card label="History"><CardHeader title="Fault History" icon="schedule" right={`${f.history?.length ?? 0} CHANGES`} /><History f={f} /></Card>
      </div>
      <Card label="Checklist" className="p-gutter-md flex flex-col gap-gutter-sm">
        <CardHeader title={template.data?.name ?? 'Safe-to-Re-energize Checklist'} icon="verified" tone="text-success" right={list.length > 0 && <span className="text-success">{list.filter((i) => answered(i, given[i.id])).length} / {list.length}</span>} />
        <ErrorNote error={signed.error} />
        {missing ? <><NoData>No safe-to-re-energize checklist is set up. An administrator adds one to your organization’s templates. Until then, a repair can be verified only if your organization doesn’t require the checklist.</NoData><Checklist f={f} t={null} list={[]} last={null} answers={{}} set={() => {}} photos={[]} /></>
          : <Loaded query={template} what="the checklist">{(t) => <Checklist f={f} t={t} list={list} last={last} answers={given} set={(k, v) => setAnswers((a) => ({ ...a, [k]: v }))} photos={photos.data?.photos ?? []} />}</Loaded>}
      </Card>
    </div>
  );
}

function History({ f }: { f: Fault }) {
  const person = usePeople();
  return <ol className="flex flex-col gap-gutter-xs">{(f.history ?? []).map((h) => <li key={h.version} className="flex items-start justify-between gap-gutter-sm font-body text-body-sm"><span><StatusBadge status={h.to} /> {person(h.actor)}{h.note && <span className="text-light-on-surface-variant"> · {h.note}</span>}</span><Mono>{clock(h.at)}</Mono></li>)}</ol>;
}

function Evidence({ kind, all }: { kind: 'before' | 'after'; all: Schemas['Photo'][] }) {
  const person = usePeople();
  const [n, setN] = useState(0);
  const mine = all.filter((p) => p.kind === kind && p.layer === 'photo'), p = mine[Math.min(n, mine.length - 1)];
  const drawing = p && all.find((d) => d.drawing_of === p.id);
  return (
    <figure className={cx('rounded border overflow-hidden bg-light-surface-container-low flex flex-col', kind === 'after' ? 'border-success' : 'border-light-outline-variant')}>
      <div className="flex items-center justify-between px-gutter-sm py-gutter-xs"><Badge tone={kind === 'after' ? 'success' : 'error'}>{kind}</Badge>{p && <Mono>{clock(p.taken_at)} · {person(p.uploaded_by)}</Mono>}</div>
      {p ? <><div className="relative"><Photo p={p} />{drawing && <div className="absolute inset-0 pointer-events-none"><Photo p={drawing} className="h-full !bg-transparent" /></div>}</div>
        <figcaption className="p-gutter-sm font-body text-body-sm flex flex-col gap-gutter-xs">{p.caption?.text ?? 'No caption.'}<Mono>{coords(p.point.coordinates[0]!, p.point.coordinates[1]!)}</Mono>{p.trail_check === 'mismatch' && <span className="text-warning">Taken away from where the phone’s trail was.</span>}
          {mine.length > 1 && <span className="flex items-center gap-gutter-xs"><Button small disabled={n === 0} onClick={() => setN(n - 1)}>Previous</Button><Mono>{n + 1} / {mine.length}</Mono><Button small disabled={n >= mine.length - 1} onClick={() => setN(n + 1)}>Next</Button></span>}</figcaption></>
        : <p className="p-gutter-lg font-body text-body-sm text-light-on-surface-variant">No {kind} photo yet.</p>}
    </figure>
  );
}

function Checklist({ f, t, list, last, answers, set, photos }: { f: Fault; t: Schemas['Template'] | null; list: Item[]; last: Schemas['SignOff'] | null; answers: Answers; set: (k: string, v: unknown) => void; photos: Schemas['Photo'][] }) {
  const { can, me } = useApp();
  const { views } = useCrews();
  const [name, setName] = useState(me.user.display_name);
  const [note, setNote] = useState('');
  const [reject, setReject] = useState(false);
  const [saved, setSaved] = useState(false);
  const left = unfinished(list, answers);
  const done = useSend(async () => {
    // Signing and verifying are two operations. If the second fails, the signature stands and is not asked for again.
    if (t && !last && !saved) {
      const clean = Object.fromEntries(list.filter((i) => answered(i, answers[i.id])).map((i) => [i.id, answers[i.id]]));
      await apiSend('POST', '/sign-offs', { template_code: CODE, template_version: t.version, flag_id: f.id, answers: clean, signer_name: name.trim(), point: f.point });
      setSaved(true);
    }
    return moveFault(f, 'verified', note.trim() ? { note: note.trim() } : {});
  }, [...FAULT_QUERIES, '/sign-offs'], () => navigate(`/?fault=${f.id}`));
  const signs = !!last || saved, locked = signs || f.status !== 'remediated';
  const crew = views.find((v) => v.crew.members.some((m) => m.user_id === f.resolved_by))?.crew.name;
  const why = f.status === 'verified' ? null : f.status !== 'remediated' ? 'The crew hasn’t marked this fault fixed yet.' : !can('fault.move.verified') ? 'Only supervisors verify a repair.' : f.resolved_by_me ? 'You marked this fixed, so another supervisor must verify it.' : null;
  return (
    <div className="flex flex-col gap-gutter-sm">
      {(t?.body as { intro?: string } | undefined)?.intro && <p className="font-body text-body-sm text-light-on-surface-variant">{(t!.body as { intro?: string }).intro}</p>}
      <ul className="flex flex-col gap-gutter-xs">{list.map((i) => <Row key={i.id} i={i} v={answers[i.id]} locked={locked} photos={photos} set={(v) => set(i.id, v)} />)}</ul>
      {last && <p className="rounded border border-success bg-success-container text-on-success-container p-gutter-sm font-body text-body-sm">Signed by {last.signer_name} at {clock(last.signed_at)}.</p>}
      {f.status === 'verified' ? <Badge tone="success">Verified</Badge> : <>
        <div className="rounded bg-light-surface-container-low border border-light-outline-variant p-gutter-sm flex flex-col gap-gutter-xs">
          <h3 className="font-label text-label-lg">Supervisor sign-off</h3>
          <p className={cx('flex items-center gap-gutter-xs font-body text-body-sm', f.resolved_by_me ? 'text-light-primary' : 'text-success')}>{f.resolved_by_me ? 'You fixed this one yourself' : 'You aren’t the person who fixed it'}</p>
          {t && !signs && <label className="font-label text-label-sm text-light-on-surface-variant">Your name, as signed<Input value={name} maxLength={120} onChange={(e) => setName(e.target.value)} className="w-full mt-gutter-xs" /></label>}
          <label className="font-label text-label-sm text-light-on-surface-variant">Verification note<textarea value={note} maxLength={500} rows={2} onChange={(e) => setNote(e.target.value)} className="w-full mt-gutter-xs rounded border border-light-outline-variant bg-light-surface-container-lowest p-gutter-sm font-body text-body-md" /></label>
        </div>
        {why && <p className="font-body text-body-sm text-light-on-surface-variant">{why}</p>}
        <ErrorNote error={done.error} />
        <div className="flex flex-wrap justify-end gap-gutter-sm">
          <Button disabled={f.status !== 'remediated' || !can('fault.reopen')} onClick={() => setReject(true)}>Reject to {crew ?? 'crew'}</Button>
          <Button kind="primary" icon="verified" disabled={!!why || done.isPending || (!signs && (left.length > 0 || !name.trim() || !can('sign_off.create')))} onClick={() => done.mutate(undefined)}>{done.isPending ? 'Signing…' : 'Verify & Re-energize'}</Button>
        </div>
        {!why && !signs && left.length > 0 && <p className="text-right font-body text-body-sm text-light-on-surface-variant">{left.length} {left.length === 1 ? 'item' : 'items'} left.</p>}
      </>}
      {reject && <MoveDialog fault={f} to="in_progress" title={`Send back to ${crew ?? 'the crew'}`} action="Send back" placeholder="What still needs doing" required onClose={() => setReject(false)} onDone={() => navigate(`/?fault=${f.id}`)} />}
    </div>
  );
}

function Row({ i, v, locked, photos, set }: { i: Item; v: unknown; locked: boolean; photos: Schemas['Photo'][]; set: (v: unknown) => void }) {
  const ok = answered(i, v), field = 'mt-gutter-xs w-full';
  const optional = i.required === false && <span className="text-light-on-surface-variant"> · optional</span>;
  const box = cx('rounded border p-gutter-sm font-body text-body-md', ok ? 'border-success bg-success-container/40' : 'border-light-outline-variant bg-light-surface-container-low');
  if (i.kind === 'check') return <li className={box}><label className="flex items-start gap-gutter-sm"><input type="checkbox" checked={v === true} disabled={locked} onChange={(e) => set(e.target.checked)} className="mt-0.5 w-4 h-4 accent-success" /><span>{i.text}{optional}</span></label></li>;
  if (i.kind === 'yes_no') return <li className={box}><fieldset disabled={locked}><legend>{i.text}{optional}</legend><div className="flex gap-gutter-md mt-gutter-xs">{([[true, 'Yes'], [false, 'No']] as const).map(([b, t]) => <label key={t} className="flex items-center gap-gutter-xs"><input type="radio" name={i.id} checked={v === b} onChange={() => set(b)} className="accent-success" />{t}</label>)}</div></fieldset></li>;
  return (
    <li className={box}><label className="block">{i.text}{i.kind === 'number' && <span className="text-light-on-surface-variant">{i.unit && ` (${i.unit})`}{spec(i) && ` · ${spec(i)}`}</span>}{optional}
      {i.kind === 'number' ? <Input type="number" step="any" className={field} disabled={locked} value={typeof v === 'number' ? v : ''} aria-invalid={v != null && !ok} onChange={(e) => set(e.target.value === '' ? null : e.target.valueAsNumber)} />
        : i.kind === 'text' ? <Input className={field} maxLength={2000} disabled={locked} value={(v as string) ?? ''} onChange={(e) => set(e.target.value)} />
        : <Select className={field} disabled={locked} value={(v as string) ?? ''} onChange={(e) => set(e.target.value || null)}><option value="">Choose…</option>{i.kind === 'choice' ? i.choices?.map((c) => <option key={c}>{c}</option>) : photos.filter((p) => p.layer === 'photo').map((p) => <option key={p.id} value={p.id}>{p.kind === 'after' ? 'After' : p.kind === 'before' ? 'Before' : 'During'} · {clock(p.taken_at)}</option>)}</Select>}
    </label></li>
  );
}

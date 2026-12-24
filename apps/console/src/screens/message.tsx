// Messages the phones read aloud: writing one, and what became of the ones already sent.
import { useRef, useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { useGet, useSend } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { ago, clock, faultName, full, orderName, reportName } from '../lib/format.ts';
import { Link } from '../lib/router.tsx';
import { Field, TextArea } from '../ui/forms.tsx';
import { Badge, Button, Card, CardHeader, cx, Dialog, ErrorNote, Icon, Loaded, Mono, Segments, Select, Time } from '../ui/kit.tsx';

type Message = Schemas['DispatchMessage'];
type Refs = Schemas['MessageRefs'];
type Got = Message['recipients'][number];
const HOURS = [['', 'Never'], ['1', 'In 1 hour'], ['4', 'In 4 hours'], ['12', 'In 12 hours'], ['24', 'In 1 day'], ['72', 'In 3 days']] as const;
const REF_NAMES = { flag_id: faultName, report_id: reportName, work_order_id: orderName } as const;

/** Writes one message. With `to` the recipients are fixed; without it they are picked here. */
export function MessageDialog({ to, name, refs, source, draft = '', onClose }: { to?: { crew_id: string } | { to_user_ids: string[] }; name?: string; refs?: Refs; source?: string; draft?: string; onClose: () => void }) {
  const [text, setText] = useState(draft);
  const [priority, setPriority] = useState<'normal' | 'urgent'>('normal');
  const [hours, setHours] = useState('');
  const [picked, setPicked] = useState<{ crew: string; people: string[] }>({ crew: '', people: [] });
  const [sure, setSure] = useState(false);
  // The same message keeps its key, so trying again after a lost answer can't send it twice; a changed one gets a new key.
  const keys = useRef(new Map<string, string>());
  const send = useSend(() => {
    const body = { ...(to ?? { ...(picked.crew ? { crew_id: picked.crew } : {}), ...(picked.people.length ? { to_user_ids: picked.people } : {}) }), text: text.trim(), priority, ...(refs ? { refs } : {}), ...(source ? { source_recommendation_id: source } : {}) };
    const same = JSON.stringify([body, hours]);
    if (!keys.current.has(same)) keys.current.set(same, crypto.randomUUID());
    return apiSend('POST', '/messages', { ...body, ...(hours ? { expires_at: expiry(same, Number(hours)) } : {}) }, { idempotencyKey: keys.current.get(same) });
  }, ['/messages', '/recommendations'], onClose);
  const until = useRef(new Map<string, string>());
  const expiry = (same: string, h: number) => { if (!until.current.has(same)) until.current.set(same, new Date(Date.now() + h * 3_600_000).toISOString()); return until.current.get(same)!; };
  const crew = to ? 'crew_id' in to : !!picked.crew;
  const ready = !!text.trim() && (!!to || !!picked.crew || !!picked.people.length);
  const change = <T,>(set: (v: T) => void) => (v: T) => { set(v); setSure(false); };
  return (
    <Dialog title={name ? `Message ${name}` : 'New message'} icon="mail" sub="Read aloud by their phones" onClose={onClose}
      footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" icon="send" disabled={!ready || send.isPending} onClick={() => (priority === 'urgent' && !sure ? setSure(true) : send.mutate(undefined))}>{send.isPending ? 'Sending…' : sure ? 'Yes, send it as urgent' : 'Send message'}</Button></>}>
      {!to && <Recipients value={picked} onChange={change(setPicked)} />}
      {crew && <p className="font-body text-body-sm text-light-on-surface-variant">Goes to the people on the crew when you send it. Someone who joins later doesn’t get it.</p>}
      <Field label="Message" hint={<span className="flex justify-between gap-gutter-sm"><span>Plain words work best: phones read it out, so leave out links and symbols.</span><Mono>{text.length} / 500</Mono></span>}><TextArea autoFocus maxLength={500} value={text} onChange={(e) => change(setText)(e.target.value)} /></Field>
      <div className="flex flex-wrap items-end gap-gutter-md">
        <Segments label="Priority" value={priority} onChange={change(setPriority)} options={[['normal', 'Normal'], ['urgent', 'Urgent']]} />
        <Field label="Stop delivering it"><Select value={hours} onChange={(e) => change(setHours)(e.target.value)}>{HOURS.map(([v, t]) => <option key={v} value={v}>{t}</option>)}</Select></Field>
      </div>
      {priority === 'urgent' && <p className="font-body text-body-sm text-light-on-surface-variant">Urgent is read out ahead of other spoken lines, but never over a recording: during one the phone buzzes and waits.</p>}
      {refs && <p className="flex flex-wrap items-center gap-gutter-xs font-body text-body-sm">About <About refs={refs} plain /></p>}
      {sure && <p role="alert" className="rounded border border-warning bg-warning-container text-on-warning-container p-gutter-sm font-body text-body-md">A message can’t be changed or called back once it is sent.</p>}
      <ErrorNote error={send.error} />
    </Dialog>
  );
}

function Recipients({ value, onChange }: { value: { crew: string; people: string[] }; onChange: (v: { crew: string; people: string[] }) => void }) {
  const { can } = useApp();
  const crews = useGet('/crews', { enabled: can('crew.read') }), users = useGet('/users', { enabled: can('user.read') });
  const list = (users.data?.users ?? []).filter((u) => u.status === 'active'), named = new Map(list.map((u) => [u.id, u.display_name ?? 'Unnamed']));
  return (
    <div className="flex flex-col gap-gutter-sm">
      <div className="grid sm:grid-cols-2 gap-gutter-sm">
        <Field label="Crew"><Select value={value.crew} onChange={(e) => onChange({ ...value, crew: e.target.value })}><option value="">No crew</option>{(crews.data?.crews ?? []).filter((c) => c.active).map((c) => <option key={c.id} value={c.id} disabled={!c.members.length}>{c.name} ({c.members.length})</option>)}</Select></Field>
        <Field label="Add a person"><Select value="" onChange={(e) => onChange({ ...value, people: [...value.people, e.target.value] })}><option value="">Choose…</option>{list.filter((u) => !value.people.includes(u.id)).map((u) => <option key={u.id} value={u.id}>{named.get(u.id)}</option>)}</Select></Field>
      </div>
      {!!value.people.length && <ul aria-label="People" className="flex flex-wrap gap-gutter-xs">{value.people.map((id) => <li key={id}><Button small icon="close" aria-label={`Remove ${named.get(id)}`} onClick={() => onChange({ ...value, people: value.people.filter((x) => x !== id) })}>{named.get(id)}</Button></li>)}</ul>}
      <ErrorNote error={crews.error ?? users.error} />
    </div>
  );
}

const PATHS = { flag_id: (id: string) => `/?fault=${id}`, report_id: (id: string) => `/reports/${id}`, work_order_id: (id: string) => `/orders/${id}` } as const;
/** What a message is about, as links or, inside a dialog, as names. */
export function About({ refs, plain }: { refs: Refs; plain?: boolean }) {
  return <>{(Object.keys(REF_NAMES) as (keyof typeof REF_NAMES)[]).map((k) => { const id = refs[k]; return !id ? null : plain ? <Mono key={k} className="text-light-on-surface">{REF_NAMES[k](id)}</Mono> : <Link key={k} to={PATHS[k](id)} className="font-mono text-mono-sm underline text-light-primary">{REF_NAMES[k](id)}</Link>; })}</>;
}

/** How far a message got on one phone, in words. */
export function receipt(r: Pick<Got, 'delivered_at' | 'spoken_at' | 'acknowledged_at' | 'ack_via'>): { text: string; at: string | null; tone: string } {
  if (r.acknowledged_at) return { text: `Acknowledged${r.ack_via ? ` by ${r.ack_via}` : ''}`, at: r.acknowledged_at, tone: 'text-success' };
  if (r.spoken_at) return { text: 'Read aloud, no answer yet', at: r.spoken_at, tone: 'text-light-secondary' };
  if (r.delivered_at) return { text: 'On the phone, not read aloud yet', at: r.delivered_at, tone: 'text-light-tertiary' };
  return { text: 'Not on the phone yet', at: null, tone: 'text-light-on-surface-variant' };
}

export function MessageItem({ m, open: first = false }: { m: Message; open?: boolean }) {
  const { now, can } = useApp();
  const [open, setOpen] = useState(first);
  const c = m.counts, one = m.recipients.length === 1 ? m.recipients[0]! : null;
  const steps: [string, number][] = [['on the phone', c.delivered], ['read aloud', c.spoken], ['acknowledged', c.acknowledged]];
  return (
    <li className="rounded bg-light-surface-container-low border border-light-outline-variant p-gutter-sm flex flex-col gap-gutter-xs min-w-0">
      <div className="flex flex-wrap items-center gap-gutter-xs font-body text-body-sm">
        <span className="font-label text-label-lg">{m.from_name ?? 'Someone'} to {m.crew_name ?? (one ? one.display_name ?? 'someone' : `${c.recipients} people`)}</span>
        {m.priority === 'urgent' && <Badge tone="error">Urgent</Badge>}{m.expired && <Badge tone="info">Expired</Badge>}
        <Mono className="ml-auto text-light-on-surface-variant"><Time at={m.created_at}>{clock(m.created_at)}, {ago(m.created_at, now)} ago</Time></Mono>
      </div>
      <p className="font-body text-body-md break-words">{m.text}</p>
      <div className="flex flex-wrap items-center gap-x-gutter-sm gap-y-gutter-xs font-body text-body-sm text-light-on-surface-variant">
        {one ? <Got r={one} /> : steps.map(([t, n]) => <span key={t}>{n} of {c.recipients} {t}</span>)}
        {!one && !!c.replied && <span>{c.replied} replied</span>}
        <About refs={m.refs} />
        {m.source_recommendation_id && can('recommend.read') && <Link to={`/recommendations/${m.source_recommendation_id}`} className="underline">From a suggestion</Link>}
        {m.expires_at && !m.expired && <span title={full(m.expires_at)}>Stops at {clock(m.expires_at)}</span>}
        {!one && <button type="button" aria-expanded={open} onClick={() => setOpen(!open)} className="inline-flex items-center underline">Each person<Icon name="keyboard_arrow_down" className={cx('text-title-md tr', open && 'rotate-180')} /></button>}
      </div>
      {open && !one && <ul className="border-t border-light-outline-variant pt-gutter-xs flex flex-col gap-gutter-xs">{m.recipients.map((r) => <li key={r.user_id} className="flex flex-wrap justify-between gap-x-gutter-sm font-body text-body-sm"><span className="font-label text-label-lg">{r.display_name ?? 'Unnamed'}</span><Got r={r} /></li>)}</ul>}
    </li>
  );
}
function Got({ r }: { r: Got }) {
  const x = receipt(r);
  return <span><span className={x.tone}>{x.text}</span>{x.at && <> at {clock(x.at)}</>}{r.reply && <>. Answered “{r.reply}”</>}</span>;
}

/** Messages about one fault or report, for the side of its page. */
export function MessagesAbout({ id, bare }: { id: string; bare?: boolean }) {
  const { can } = useApp();
  const q = useGet('/messages', { query: { ref: id, limit: 20 }, enabled: can('message.read') });
  if (!can('message.read') || (bare && !q.data?.messages.length && !q.error)) return null;
  const list = <Loaded query={q} what="messages">{(d) => d.messages.length ? <ul className="flex flex-col gap-gutter-xs">{d.messages.map((m) => <MessageItem key={m.id} m={m} />)}</ul> : <p className="font-body text-body-sm text-light-on-surface-variant">Nobody has been messaged about this.</p>}</Loaded>;
  if (bare) return <><h3 className="font-label text-label-sm text-light-on-surface-variant uppercase">Messages</h3>{list}</>;
  return <Card label="Messages about this"><CardHeader title="Messages" icon="mail" right={q.data && q.data.messages.length} />{list}</Card>;
}

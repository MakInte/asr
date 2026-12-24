// Who should hear about a report: the server's suggestion, checked and sent by a person, and the record kept of it.
import { useEffect, useRef, useState, type ReactNode } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { useGet, useSend } from '../api/hooks.ts';
import { usePeople } from '../api/people.ts';
import { distance, duration, faultName, full, reportName, words } from '../lib/format.ts';
import { Link } from '../lib/router.tsx';
import { Check, TextArea } from '../ui/forms.tsx';
import { Badge, Button, Card, CardHeader, Dialog, ErrorNote, Loaded, Loading, Mono, Select } from '../ui/kit.tsx';
import { Page } from '../ui/shell.tsx';
import { MessageItem } from './message.tsx';

type Suggestion = Schemas['NotifySuggestions'];
type Recipient = Schemas['NotifyRecipient'];
const drafted = (by: string) => (by === 'template' ? null : 'Drafted by the local model. Check it before sending.');

/** One message per different text, so people given the same words share one. */
export function bundles(chosen: { user_id: string; text: string }[]): { text: string; ids: string[] }[] {
  const by = new Map<string, string[]>();
  for (const { user_id, text } of chosen) { const t = text.trim(); by.set(t, [...(by.get(t) ?? []), user_id]); }
  return [...by].map(([text, ids]) => ({ text, ids: ids.sort() }));
}

export function NotifyDialog({ rid, onClose }: { rid: string; onClose: () => void }) {
  const asked = useRef<Promise<Suggestion> | null>(null); // each ask is kept on the server, so ask once
  const [got, setGot] = useState<{ s?: Suggestion; error?: unknown }>({});
  useEffect(() => {
    let here = true;
    (asked.current ??= apiSend<Suggestion>('POST', `/reports/${rid}/notify-suggestions?draft=auto`)).then((s) => here && setGot({ s }), (error) => here && setGot({ error }));
    return () => { here = false; };
  }, [rid]);
  if (got.s) return <Choose s={got.s} rid={rid} onClose={onClose} />;
  return <Dialog title="Who should hear about this" icon="campaign" sub={reportName(rid)} onClose={onClose} footer={<Button onClick={onClose}>Close</Button>}>{got.error ? <ErrorNote error={got.error} /> : <Loading what="who is nearby" />}</Dialog>;
}

function Choose({ s, rid, onClose }: { s: Suggestion; rid: string; onClose: () => void }) {
  const [off, setOff] = useState<string[]>([]), [texts, setTexts] = useState<Record<string, string>>({}), [priority, setPriority] = useState(s.message.priority), [sent, setSent] = useState<string[]>([]);
  const keys = useRef(new Map<string, string>());
  const text = (r: Recipient) => texts[r.user_id] ?? r.text;
  const chosen = s.recipients.filter((r) => !off.includes(r.user_id) && !sent.includes(r.user_id)).map((r) => ({ user_id: r.user_id, text: text(r) }));
  const send = useSend(async () => {
    for (const b of bundles(chosen)) {
      const body = { to_user_ids: b.ids, text: b.text, priority, refs: s.message.refs, source_recommendation_id: s.recommendation_id }, k = JSON.stringify(body);
      if (!keys.current.has(k)) keys.current.set(k, crypto.randomUUID());
      await apiSend('POST', '/messages', body, { idempotencyKey: keys.current.get(k) });
      setSent((x) => [...x, ...b.ids]);
    }
  }, ['/messages', '/recommendations'], onClose);
  return (
    <Dialog wide title="Who should hear about this" icon="campaign" sub={`${reportName(rid)} · within ${distance(s.radius_m)}`} onClose={onClose}
      footer={<><Button onClick={onClose}>{sent.length ? 'Close' : 'Send nothing'}</Button><Button kind="primary" icon="send" disabled={!chosen.length || chosen.some((c) => !c.text.trim()) || send.isPending} onClick={() => send.mutate(undefined)}>{send.isPending ? 'Sending…' : `Send to ${chosen.length}${priority === 'urgent' ? ' as urgent' : ''}`}</Button></>}>
      {!s.recipients.length && <p className="font-body text-body-md">Nobody on shift is close enough to need this.</p>}
      <ul className="flex flex-col gap-gutter-sm">{s.recipients.map((r) => { const done = sent.includes(r.user_id), who = r.display_name ?? 'Unnamed'; return (
        <li key={r.user_id} className="rounded border border-light-outline-variant bg-light-surface-container-low p-gutter-sm flex flex-col gap-gutter-xs">
          <div className="flex flex-wrap items-center justify-between gap-gutter-sm">{done ? <span className="font-label text-label-lg">{who} <Badge tone="success">Sent</Badge></span> : <Check label={who} checked={!off.includes(r.user_id)} onChange={(on) => setOff(on ? off.filter((x) => x !== r.user_id) : [...off, r.user_id])} />}<Where r={r} /></div>
          <p className="font-body text-body-sm text-light-on-surface-variant">{r.reasons.join(' · ')}</p>
          <TextArea aria-label={`Message to ${who}`} rows={2} maxLength={500} disabled={done || off.includes(r.user_id)} value={text(r)} onChange={(e) => setTexts({ ...texts, [r.user_id]: e.target.value })} />
          {drafted(r.drafted_by) && texts[r.user_id] === undefined && <p className="font-body text-body-sm text-warning">{drafted(r.drafted_by)}</p>}
        </li>); })}</ul>
      {!!s.recipients.length && <label className="flex flex-wrap items-center gap-gutter-sm font-label text-label-lg">Priority<Select value={priority} onChange={(e) => setPriority(e.target.value as typeof priority)}><option value="normal">Normal</option><option value="urgent">Urgent: read out first</option></Select></label>}
      <p className="font-body text-body-sm text-light-on-surface-variant">A message can’t be changed or called back once it is sent.</p>
      <ErrorNote error={send.error} />
    </Dialog>
  );
}
const Where = ({ r }: { r: Pick<Recipient, 'distance_m' | 'position_source' | 'state'> }) => <Mono>{words(r.state)}{r.distance_m != null && ` · ${distance(r.distance_m)}`}{r.position_source === 'last_report' && ' · from their last report'}</Mono>;

export function CandidateRow({ c, children }: { c: Schemas['Candidate']; children?: ReactNode }) {
  return (
    <li className="flex items-center justify-between gap-gutter-sm px-gutter-sm py-gutter-xs rounded bg-light-surface-container-low border border-light-outline-variant">
      <div className="min-w-0"><p className="font-label text-label-lg">{c.display_name ?? 'Unnamed'} <Mono title="Estimated minutes to reach the fault, with penalties. Lower is better.">SCORE {Math.round(c.score)}</Mono></p>
        <p className="font-body text-body-sm text-light-on-surface-variant">{[c.eta_s != null && `${duration(c.eta_s)} away${c.approximate ? ', approximate' : ''}`, c.distance_m != null && distance(c.distance_m), ...c.reasons.filter((r) => !/away$/.test(r)), c.stale && 'position is old', c.qualified === false && 'not qualified for this'].filter(Boolean).join(' · ')}</p></div>
      {children}
    </li>
  );
}

const Sent = ({ id }: { id: string }) => { const q = useGet('/messages/{message_id}', { params: { message_id: id } }); return <Loaded query={q} what="the message">{(m) => <ul><MessageItem m={m} open /></ul>}</Loaded>; };

/** What was suggested, as it was answered then, and what was sent because of it. */
export default function RecommendationScreen({ id }: { id: string }) {
  const q = useGet('/recommendations/{rec_id}', { params: { rec_id: id } });
  const person = usePeople();
  return (
    <Page title="Suggestion">
      <Loaded query={q} what="the suggestion">{(r) => {
        const report = r.kind === 'notify', body = r.body as unknown as Pick<Suggestion, 'recipients'> & Pick<Schemas['FaultCandidates'], 'candidates'>;
        return <>
          <Card label="Suggestion">
            <CardHeader title={report ? 'Who should hear about a report' : 'Who could go to a fault'} icon={report ? 'campaign' : 'person_search'} />
            <p className="font-body text-body-md">{report ? <Link className="underline" to={`/reports/${r.subject_id}`}>{reportName(r.subject_id)}</Link> : <Link className="underline" to={`/?fault=${r.subject_id}`}>{faultName(r.subject_id)}</Link>} · {full(r.created_at)} · {r.created_by ? `asked for by ${person(r.created_by)}` : 'automatic'}</p>
            <ul className="flex flex-col gap-gutter-xs">{report
              ? body.recipients.map((x) => <li key={x.user_id} className="px-gutter-sm py-gutter-xs rounded bg-light-surface-container-low border border-light-outline-variant"><div className="flex flex-wrap justify-between gap-gutter-sm"><span className="font-label text-label-lg">{x.display_name ?? 'Unnamed'}</span><Where r={x} /></div><p className="font-body text-body-md">{x.text}</p><p className="font-body text-body-sm text-light-on-surface-variant">{x.reasons.join(' · ')}{drafted(x.drafted_by) && ' · drafted by the local model'}</p></li>)
              : body.candidates.map((c) => <CandidateRow key={c.user_id} c={c} />)}</ul>
          </Card>
          <Card label="Messages sent from it"><CardHeader title="Messages sent from it" icon="mail" right={r.message_ids.length} />
            {r.message_ids.length ? r.message_ids.map((m) => <Sent key={m} id={m} />) : <p className="font-body text-body-md text-light-on-surface-variant">None.</p>}</Card>
        </>;
      }}</Loaded>
    </Page>
  );
}

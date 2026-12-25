// Every message sent from the console and how far each got, newest first. The address holds the filters.
import { useState } from 'react';
import { useCrews } from '../api/crews.ts';
import { useGet } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { setQuery, useLocation } from '../lib/router.tsx';
import { Field } from '../ui/forms.tsx';
import { Button, Card, CardHeader, Loaded, Select } from '../ui/kit.tsx';
import { LiveChip, Page } from '../ui/shell.tsx';
import { About, MessageDialog, MessageItem } from './message.tsx';

const refOf = (id: string) => (id.startsWith('flt_') ? { flag_id: id } : id.startsWith('rpt_') ? { report_id: id } : { work_order_id: id });

export default function MessagesScreen() {
  const { can } = useApp();
  const { query } = useLocation();
  const { names } = useCrews();
  const users = useGet('/users', { enabled: can('user.read') });
  const v = (k: string) => query.get(k) ?? '';
  const q = useGet('/messages', { query: { to: v('to') || undefined, from: v('from') || undefined, crew_id: v('crew') || undefined, ref: v('ref') || undefined, before: v('before') || undefined, limit: 50 }, keep: true });
  const [writing, setWriting] = useState(false);
  const set = (k: string) => (e: { target: { value: string } }) => setQuery({ [k]: e.target.value, before: null });
  const people = (users.data?.users ?? []).map((u) => <option key={u.id} value={u.id}>{u.display_name ?? 'Unnamed'}</option>);
  return (
    <Page title="Messages" right={<LiveChip />}>
      <Card label="Messages">
        <CardHeader title="Sent to the phones" icon="mail" right={can('message.send') && <Button small kind="secondary" icon="edit" onClick={() => setWriting(true)}>New message</Button>} />
        <div className="flex flex-wrap items-end gap-gutter-sm">
          <Field label="Sent to"><Select value={v('to')} onChange={set('to')}><option value="">Anyone</option>{people}</Select></Field>
          <Field label="Crew"><Select value={v('crew')} onChange={set('crew')}><option value="">Any</option>{[...names].map(([id, n]) => <option key={id} value={id}>{n}</option>)}</Select></Field>
          <Field label="Sent by"><Select value={v('from')} onChange={set('from')}><option value="">Anyone</option>{people}</Select></Field>
          {v('ref') && <span className="flex items-center gap-gutter-xs font-body text-body-sm">About <About refs={refOf(v('ref'))} /><Button small icon="close" onClick={() => setQuery({ ref: null, before: null })}>Show all</Button></span>}
        </div>
        <Loaded query={q} what="messages">{(d) => <>
          {d.messages.length ? <ul className="flex flex-col gap-gutter-sm">{d.messages.map((m) => <MessageItem key={m.id} m={m} />)}</ul> : <p className="font-body text-body-md text-light-on-surface-variant">No messages{v('before') ? ' before these' : ' match'}.</p>}
          <div className="flex gap-gutter-sm">{v('before') && <Button small onClick={() => setQuery({ before: null })}>Back to the newest</Button>}{d.next && <Button small onClick={() => setQuery({ before: d.next!.before })}>Older messages</Button>}</div>
        </>}</Loaded>
      </Card>
      {writing && <MessageDialog onClose={() => setWriting(false)} />}
    </Page>
  );
}

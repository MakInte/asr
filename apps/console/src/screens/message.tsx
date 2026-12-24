import { useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { useSend } from '../api/hooks.ts';
import { Button, Dialog, ErrorNote, Segments } from '../ui/kit.tsx';

/** A message the phones read aloud to a crew or a person. Sent once: the same key on every try. */
export function MessageDialog({ to, name, refs, draft = '', onClose }: { to: { crew_id: string } | { to_user_ids: string[] }; name: string; refs?: Schemas['MessageRefs']; draft?: string; onClose: () => void }) {
  const [text, setText] = useState(draft);
  const [priority, setPriority] = useState<'normal' | 'urgent'>('normal');
  const [key] = useState(() => crypto.randomUUID());
  const send = useSend(() => apiSend('POST', '/messages', { ...to, text: text.trim(), priority, ...(refs ? { refs } : {}) }, { idempotencyKey: key }), ['/messages'], onClose);
  return (
    <Dialog title={`Message ${name}`} icon="mail" sub="Read aloud by their phones" onClose={onClose}
      footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" icon="send" disabled={!text.trim() || send.isPending} onClick={() => send.mutate(undefined)}>{send.isPending ? 'Sending…' : 'Send message'}</Button></>}>
      <label className="flex flex-col gap-gutter-xs font-label text-label-lg">Message<textarea autoFocus rows={3} maxLength={500} value={text} onChange={(e) => setText(e.target.value)} className="rounded border border-light-outline-variant px-gutter-sm py-gutter-xs font-body text-body-md" /></label>
      <Segments label="Priority" value={priority} onChange={setPriority} options={[['normal', 'Normal'], ['urgent', 'Urgent: interrupts them']]} />
      <ErrorNote error={send.error} />
    </Dialog>
  );
}

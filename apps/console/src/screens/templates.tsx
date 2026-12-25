// The checklists and briefings phones read out (§7.15). Saving always makes a new version; old sign-offs keep theirs.
import { useState } from 'react';
import { apiSend, buildPath, type Schemas } from '../api/client.ts';
import { useGet, useSend } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { full, words } from '../lib/format.ts';
import { checkTemplate, ID, KINDS, slug, tidy, type ItemKind, type TemplateBody, type TemplateItem } from '../lib/template.ts';
import { Check, Field, Table, TextArea } from '../ui/forms.tsx';
import { Badge, Button, Card, CardHeader, Dialog, ErrorNote, Input, Loaded, Mono, Select } from '../ui/kit.tsx';

type Template = Schemas['Template'];
const LINE = 'safe_to_reenergize';

export default function Templates() {
  const { can } = useApp();
  const q = useGet('/setup/templates'), [open, setOpen] = useState<string | null>(null), [draft, setDraft] = useState<Template | null>(null), manage = can('setup.manage');
  const blank = (code = ''): Template => ({ code, version: 0, kind: 'checklist', name: code ? 'Safe to re-energize' : '', body: { items: [{ id: '', text: '', kind: 'check' }] } as Template['body'] });
  return (
    <Card label="Checklists and briefings">
      <CardHeader title="Checklists and briefings" icon="fact_check" right={manage && <Button small kind="secondary" icon="add" onClick={() => setDraft(blank())}>New</Button>} />
      <p className="font-body text-body-md">A worker answers these by voice or touch. Closing a repair uses the one with the code <Mono>{LINE}</Mono>.</p>
      <Loaded query={q} what="the checklists">{({ templates }) => <>
        {!templates.some((t) => t.code === LINE) && <p role="status" className="rounded bg-warning-container text-on-warning-container p-gutter-sm font-body text-body-md flex items-center justify-between gap-gutter-sm">There is no safe-to-re-energize checklist yet.{manage && <Button small onClick={() => setDraft(blank(LINE))}>Make it</Button>}</p>}
        <Table label="Template list" head={['Name', 'Code', 'Kind', 'Version', 'Items', '']} empty={!templates.length && 'None yet.'}>{templates.map((t) => (
          <tr key={t.code}><td className="font-label text-label-lg">{t.name}</td><td><Mono>{t.code}</Mono></td><td>{words(t.kind)}</td><td>{t.version}</td><td>{t.body.items.length}</td><td><span className="flex gap-gutter-sm"><Button small onClick={() => setOpen(t.code)}>View</Button>{manage && <Button small icon="edit" onClick={() => setDraft(t)}>Edit</Button>}</span></td></tr>))}</Table>
        {open && <View latest={templates.find((t) => t.code === open)!} onEdit={manage ? (t) => { setOpen(null); setDraft(t); } : undefined} onClose={() => setOpen(null)} />}
        {draft && <Edit key={draft.code + draft.version} from={draft} latest={templates.find((t) => t.code === draft.code)?.version ?? 0} taken={templates.map((t) => t.code)} onClose={() => setDraft(null)} />}
      </>}</Loaded>
    </Card>
  );
}

const limits = (i: TemplateItem) => (i.kind === 'choice' ? (i.choices ?? []).join(', ') : i.kind === 'number' ? [i.min !== undefined && `from ${i.min}`, i.max !== undefined && `to ${i.max}`, i.unit].filter(Boolean).join(' ') : '');

function View({ latest, onEdit, onClose }: { latest: Template; onEdit?: (t: Template) => void; onClose: () => void }) {
  const [version, setVersion] = useState(latest.version);
  const q = useGet('/setup/templates/{code}', { params: { code: latest.code }, query: { version }, keep: true });
  return (
    <Dialog title={latest.name} icon="fact_check" wide sub={latest.code} onClose={onClose} footer={<><Button onClick={onClose}>Close</Button>{onEdit && <Button kind="primary" icon="edit" disabled={!q.data} onClick={() => onEdit(q.data!)}>{version === latest.version ? 'Edit' : `Edit from version ${version}`}</Button>}</>}>
      <Field label="Version"><Select value={version} onChange={(e) => setVersion(Number(e.target.value))}>{Array.from({ length: latest.version }, (_, i) => latest.version - i).map((v) => <option key={v} value={v}>{v}{v === latest.version ? ' (in use)' : ''}</option>)}</Select></Field>
      <Loaded query={q} what="this version">{(t) => { const b = t.body as TemplateBody; return <>
        <p className="font-body text-body-sm text-light-on-surface-variant">{t.name}{t.created_at && `, saved ${full(t.created_at)}`}</p>
        {b.intro && <p className="font-body text-body-md">{b.intro}</p>}
        <Table label="Items" head={['', 'Item', 'Answer', 'Limits or choices', '']}>{b.items.map((i, n) => <tr key={i.id}><td>{n + 1}</td><td>{i.text}{i.spoken && <p className="text-light-on-surface-variant">Read as: {i.spoken}</p>}</td><td>{KINDS[i.kind]}</td><td>{limits(i)}</td><td>{i.required === false && <Badge tone="info">Optional</Badge>}</td></tr>)}</Table>
      </>; }}</Loaded>
    </Dialog>
  );
}

/** An item in the form. `key` keeps its fields in place when items move; a new item's id comes from its text. */
interface Row extends TemplateItem { key: number; fresh?: boolean; list: string; low: string; high: string }
let keys = 0;
const row = (i: TemplateItem, fresh = false): Row => ({ ...i, key: ++keys, fresh, list: (i.choices ?? []).join('\n'), low: i.min?.toString() ?? '', high: i.max?.toString() ?? '' });

function Edit({ from, latest, taken, onClose }: { from: Template; latest: number; taken: string[]; onClose: () => void }) {
  const isNew = !latest, body = from.body as TemplateBody;
  const [name, setName] = useState(from.name), [code, setCode] = useState(from.code), [kind, setKind] = useState(from.kind), [intro, setIntro] = useState(body.intro ?? '');
  const [rows, setRows] = useState<Row[]>(() => body.items.map((i) => row(i, isNew)));
  const set = (key: number, v: Partial<Row>) => setRows((l) => l.map((r) => (r.key === key ? { ...r, ...v } : r)));
  const move = (n: number, by: number) => setRows((l) => { const x = [...l]; [x[n], x[n + by]] = [x[n + by]!, x[n]!]; return x; });
  const ids = rows.filter((r) => !r.fresh).map((r) => r.id), num = (s: string) => (s.trim() ? Number(s) : undefined);
  const items = rows.map(({ key: _k, fresh, list, low, high, ...i }) => { const id = fresh ? slug(i.text, ids) : i.id; if (fresh) ids.push(id); return tidy({ ...i, id, choices: list.split('\n'), min: num(low), max: num(high) }); });
  const out: TemplateBody = { ...(intro.trim() ? { intro: intro.trim() } : {}), items };
  const bad = [...(name.trim() ? [] : ['Give it a name.']), ...(isNew && !ID.test(code) ? ['The code must be lower case letters, digits and _, starting with a letter.'] : isNew && taken.includes(code) ? ['That code is in use.'] : []), ...checkTemplate(out)];
  const send = useSend(() => apiSend('POST', buildPath('/setup/templates/{code}', { code }), { kind, name: name.trim(), body: out }), ['/setup/templates'], onClose);
  return (
    <Dialog title={isNew ? 'New checklist or briefing' : `Edit ${from.name}`} icon="fact_check" wide sub={isNew ? undefined : `Saving makes version ${latest + 1}`} onClose={onClose}
      footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" disabled={send.isPending || bad.length > 0} onClick={() => send.mutate(undefined)}>{send.isPending ? 'Working…' : `Save version ${latest + 1}`}</Button></>}>
      <div className="grid grid-cols-1 sm:grid-cols-3 gap-gutter-md">
        <Field label="Name"><Input value={name} maxLength={200} onChange={(e) => setName(e.target.value)} /></Field>
        <Field label="Code"><Input value={code} disabled={!isNew || from.code === LINE} maxLength={48} onChange={(e) => setCode(e.target.value)} className="font-mono" /></Field>
        <Field label="Kind"><Select value={kind} onChange={(e) => setKind(e.target.value as Template['kind'])}><option value="checklist">Checklist</option><option value="briefing">Briefing</option></Select></Field>
      </div>
      <Field label="Introduction (optional)" hint="Read out before the first item."><TextArea rows={2} maxLength={1000} value={intro} onChange={(e) => setIntro(e.target.value)} /></Field>
      <ol className="flex flex-col gap-gutter-sm">{rows.map((r, n) => (
        <li key={r.key}><fieldset className="rounded border border-light-outline-variant p-gutter-sm flex flex-col gap-gutter-sm"><legend className="px-gutter-xs font-label text-label-lg">Item {n + 1}</legend>
          <div className="grid grid-cols-1 sm:grid-cols-[1fr_12rem] gap-gutter-sm">
            <Field label="Text"><Input value={r.text} maxLength={300} onChange={(e) => set(r.key, { text: e.target.value })} /></Field>
            <Field label="Answer"><Select value={r.kind} onChange={(e) => set(r.key, { kind: e.target.value as ItemKind })}>{(Object.keys(KINDS) as ItemKind[]).map((k) => <option key={k} value={k}>{KINDS[k]}</option>)}</Select></Field>
          </div>
          <Field label="Read out as (optional)"><Input value={r.spoken ?? ''} maxLength={300} onChange={(e) => set(r.key, { spoken: e.target.value })} /></Field>
          {r.kind === 'choice' && <Field label="Choices" hint="One on each line, 2 to 20."><TextArea value={r.list} onChange={(e) => set(r.key, { list: e.target.value })} /></Field>}
          {r.kind === 'number' && <div className="grid grid-cols-3 gap-gutter-sm"><Field label="Lowest"><Input type="number" step="any" value={r.low} onChange={(e) => set(r.key, { low: e.target.value })} /></Field><Field label="Highest"><Input type="number" step="any" value={r.high} onChange={(e) => set(r.key, { high: e.target.value })} /></Field><Field label="Unit"><Input value={r.unit ?? ''} maxLength={20} onChange={(e) => set(r.key, { unit: e.target.value })} /></Field></div>}
          <div className="flex flex-wrap items-center justify-between gap-gutter-sm"><Check label="Must be answered" checked={r.required !== false} onChange={(on) => set(r.key, { required: on ? undefined : false })} />
            <span className="flex gap-gutter-xs"><Button small disabled={n === 0} aria-label={`Move item ${n + 1} up`} onClick={() => move(n, -1)}>Up</Button><Button small disabled={n === rows.length - 1} aria-label={`Move item ${n + 1} down`} onClick={() => move(n, 1)}>Down</Button><Button small icon="delete" disabled={rows.length === 1} aria-label={`Remove item ${n + 1}`} onClick={() => setRows((l) => l.filter((x) => x.key !== r.key))}>Remove</Button></span></div>
        </fieldset></li>))}</ol>
      <Button icon="add" className="self-start" disabled={rows.length >= 100} onClick={() => setRows((l) => [...l, row({ id: '', text: '', kind: 'check' }, true)])}>Add an item</Button>
      {bad.length > 0 && <ul role="status" className="font-body text-body-sm text-light-error">{bad.slice(0, 6).map((b) => <li key={b}>{b}</li>)}</ul>}
      <ErrorNote error={send.error} />
    </Dialog>
  );
}

// What an organization sets up for itself (§7.15): lists, materials, checklists, words for speech recognition, and how accurate it is.
import { useState } from 'react';
import { apiFetch, apiSend, buildPath, type Schemas } from '../api/client.ts';
import { useGet, useSend } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { count, words } from '../lib/format.ts';
import { setQuery, useLocation } from '../lib/router.tsx';
import { Check, Confirm, Field, Table } from '../ui/forms.tsx';
import { Badge, Button, Card, CardHeader, cx, ErrorNote, Input, Loaded, Mono, Segments, Select } from '../ui/kit.tsx';
import { LiveChip, Page } from '../ui/shell.tsx';
import Accuracy from './accuracy.tsx';
import Templates from './templates.tsx';

type ListName = Schemas['SetupList']['list'];
type Item = Schemas['SetupListItem'];
type Material = Schemas['Material'];
const TABS = [['lists', 'Lists'], ['materials', 'Materials'], ['templates', 'Checklists and briefings'], ['words', 'Speech words'], ['accuracy', 'Accuracy']] as const;
type Tab = (typeof TABS)[number][0];
export const CODE = /^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$/;

export default function SetupScreen() {
  const { can } = useApp();
  const { query } = useLocation(), tabs = TABS.filter(([t]) => t !== 'accuracy' || can('accuracy.read')), tab: Tab = tabs.find(([t]) => t === query.get('tab'))?.[0] ?? 'lists';
  return (
    <Page title="Setup" right={<LiveChip />}>
      <Segments label="Part of setup" value={tab} onChange={(t) => setQuery({ tab: t })} options={tabs} className="self-start" />
      {tab === 'lists' && <Lists />}{tab === 'materials' && <Materials />}{tab === 'templates' && <Templates />}{tab === 'words' && <Words />}{tab === 'accuracy' && <Accuracy />}
    </Page>
  );
}

// ---- lists

interface Attr { key: string; label: string; hint?: string; options?: string[]; need?: boolean; many?: boolean; check?: (v: string, all: Record<string, string>) => string | null }
const regex = (p: string) => { try { return new RegExp(`^(?:${p})$`); } catch { return null; } };
export const LISTS: Record<ListName, { label: string; say: string; attrs: Attr[] }> = {
  hazard_type: { label: 'Hazard types', say: 'What a scouter can report. The phone offers them and the server listens for them.', attrs: [
    { key: 'spoken', label: 'How it is said', hint: 'What the phone reads aloud, if not the name.' }, { key: 'severity', label: 'Usual severity', options: ['info', 'low', 'medium', 'high', 'critical'] }, { key: 'safety', label: 'A danger to people', options: ['yes', 'no'] },
    { key: 'repair_hours', label: 'Usual hours to repair', hint: '0.1 to 240.', check: (v) => (Number(v) >= 0.1 && Number(v) <= 240 ? null : 'Usual hours to repair must be from 0.1 to 240.') }, { key: 'network', label: 'Network', options: ['electrical', 'gas', 'building'] }] },
  damage_code: { label: 'Damage codes', say: 'The codes a report can carry for what is broken.', attrs: [{ key: 'description', label: 'Description' }] },
  circuit: { label: 'Circuits', say: 'Names people use for circuits, so speech is matched to the right one.', attrs: [{ key: 'aliases', label: 'Also called', hint: 'Separate them with commas. Up to 20.', many: true, check: (v) => (v.split(',').filter((x) => x.trim()).length > 20 ? 'A circuit has at most 20 other names.' : null) }, { key: 'substation', label: 'Substation' }] },
  asset_id_format: { label: 'Asset id formats', say: 'What your pole and transformer tags look like, so a spoken or photographed tag can be read.', attrs: [
    { key: 'pattern', label: 'Pattern', need: true, hint: 'A regular expression, such as P-\\d{4}.', check: (v) => (regex(v) ? null : 'The pattern isn’t a valid regular expression.') }, { key: 'example', label: 'Example', need: true, hint: 'A real tag. It must fit the pattern.', check: (v, all) => (!regex(all.pattern ?? '') || regex(all.pattern!)!.test(v) ? null : 'The example doesn’t fit the pattern.') }] },
};
const shown = (v: unknown) => (Array.isArray(v) ? v.join(', ') : String(v));

function Lists() {
  const { can } = useApp();
  const [list, setList] = useState<ListName>('hazard_type'), [retired, setRetired] = useState(false), [edit, setEdit] = useState<Item | 'new' | null>(null);
  const q = useGet('/setup/lists/{list_name}', { params: { list_name: list } }), manage = can('setup.manage'), L = LISTS[list];
  return (
    <Card label={L.label}>
      <CardHeader title={L.label} icon="settings" right={<span className="flex items-center gap-gutter-sm"><Select aria-label="List" value={list} onChange={(e) => setList(e.target.value as ListName)}>{(Object.keys(LISTS) as ListName[]).map((k) => <option key={k} value={k}>{LISTS[k].label}</option>)}</Select>{manage && <Button small kind="secondary" icon="add" onClick={() => setEdit('new')}>Add</Button>}</span>} />
      <p className="font-body text-body-md">{L.say}</p>
      <Loaded query={q} what="the list">{({ items }) => { const rows = items.filter((i) => retired || i.active), old = items.filter((i) => !i.active).length; return <>
        {old > 0 && <Check label={`Show ${old} retired`} checked={retired} onChange={setRetired} />}
        <Table label={`${L.label} list`} head={['Code', 'Name', ...L.attrs.map((a) => a.label), 'State', '']} empty={!rows.length && 'Nothing here yet.'}>{rows.map((i) => (
          <tr key={i.code} className={cx(!i.active && 'text-light-on-surface-variant')}><td><Mono>{i.code}</Mono></td><td className="font-label text-label-lg">{i.name}</td>{L.attrs.map((a) => <td key={a.key}>{i.attrs[a.key] === undefined ? '' : a.options ? words(shown(i.attrs[a.key])) : shown(i.attrs[a.key])}</td>)}
            <td><Badge tone={i.active ? 'success' : 'info'}>{i.active ? 'In use' : 'Retired'}</Badge></td><td>{manage && <Button small icon="edit" onClick={() => setEdit(i)}>Edit</Button>}</td></tr>))}</Table>
        {edit && <EditItem list={list} item={edit === 'new' ? null : edit} taken={items.map((i) => i.code)} onClose={() => setEdit(null)} />}
      </>; }}</Loaded>
    </Card>
  );
}

function EditItem({ list, item, taken, onClose }: { list: ListName; item: Item | null; taken: string[]; onClose: () => void }) {
  const L = LISTS[list];
  const [code, setCode] = useState(item?.code ?? ''), [name, setName] = useState(item?.name ?? ''), [sort, setSort] = useState(String(item?.sort ?? 0)), [active, setActive] = useState(item?.active ?? true);
  const [attrs, setAttrs] = useState<Record<string, string>>(() => Object.fromEntries(L.attrs.map((a) => [a.key, item?.attrs[a.key] === undefined ? '' : shown(item.attrs[a.key])])));
  const n = Number(sort), wrong = !item && code && !CODE.test(code) ? 'A code is letters, digits, dots, dashes and _, starting with a letter or digit.' : !item && taken.includes(code) ? 'That code is in use. Edit it instead.'
    : !Number.isInteger(n) || Math.abs(n) > 1000 ? 'The order must be a whole number from -1000 to 1000.' : L.attrs.map((a) => { const v = attrs[a.key]!.trim(); return v ? a.check?.(v, attrs) ?? null : a.need && name ? `${a.label} is needed.` : null; }).find(Boolean) ?? null;
  const send = useSend(() => {
    // Attributes this form doesn't know stay as they are.
    const body: Record<string, unknown> = { ...(item?.attrs ?? {}) };
    for (const a of L.attrs) { const v = attrs[a.key]!.trim(); if (!v) delete body[a.key]; else body[a.key] = a.many ? v.split(',').map((x) => x.trim()).filter(Boolean) : v; }
    return apiSend('PUT', buildPath('/setup/lists/{list_name}/{code}', { list_name: list, code: code.trim() }), { name: name.trim(), attrs: body, active, sort: n });
  }, ['/setup/lists'], onClose);
  return (
    <Confirm title={item ? `Edit ${item.name}` : `Add to ${L.label.toLowerCase()}`} icon="settings" action="Save" m={send} disabled={!name.trim() || !code.trim() || !!wrong} onRun={() => send.mutate(undefined)} onClose={onClose}>
      <Field label="Code" hint={item ? 'Reports use the code, so it can’t change.' : undefined}><Input value={code} disabled={!!item} maxLength={64} onChange={(e) => setCode(e.target.value)} className="font-mono" /></Field>
      <Field label="Name"><Input value={name} maxLength={200} onChange={(e) => setName(e.target.value)} /></Field>
      {L.attrs.map((a) => <Field key={a.key} label={a.need ? a.label : `${a.label} (optional)`} hint={a.hint}>{a.options ? <Select value={attrs[a.key]} onChange={(e) => setAttrs({ ...attrs, [a.key]: e.target.value })}><option value="">Not set</option>{a.options.map((o) => <option key={o} value={o}>{words(o)}</option>)}</Select>
        : <Input value={attrs[a.key]} maxLength={500} onChange={(e) => setAttrs({ ...attrs, [a.key]: e.target.value })} />}</Field>)}
      <Field label="Order" hint="Lower comes first."><Input type="number" value={sort} onChange={(e) => setSort(e.target.value)} /></Field>
      <Check label="In use. Untick to retire it: old reports keep it, new ones can’t pick it." checked={active} onChange={setActive} />
      {wrong && <p role="status" className="font-body text-body-sm text-light-error">{wrong}</p>}
    </Confirm>
  );
}

// ---- materials

function Materials() {
  const { can } = useApp();
  const q = useGet('/setup/materials'), [find, setFind] = useState(''), [edit, setEdit] = useState<Material | 'new' | null>(null), [upload, setUpload] = useState(false), manage = can('setup.manage');
  return (
    <Card label="Materials">
      <CardHeader title="Materials" icon="inventory_2" right={manage && <span className="flex gap-gutter-sm"><Button small icon="upload" onClick={() => setUpload(true)}>Upload a spreadsheet</Button><Button small kind="secondary" icon="add" onClick={() => setEdit('new')}>Add</Button></span>} />
      <Loaded query={q} what="the materials">{({ materials }) => { const f = find.trim().toLowerCase(), rows = materials.filter((m) => !f || `${m.code} ${m.name} ${m.category ?? ''}`.toLowerCase().includes(f)); return <>
        <Input type="search" aria-label="Find a material" placeholder="Code, name or category" value={find} onChange={(e) => setFind(e.target.value)} className="self-start w-72" />
        <Table label="Material list" head={['Code', 'Name', 'Unit', 'Category', 'Unit cost', 'State', '']} empty={!rows.length && (materials.length ? 'Nothing matches.' : 'No materials yet.')}>{rows.slice(0, 200).map((m) => (
          <tr key={m.code}><td><Mono>{m.code}</Mono></td><td className="font-label text-label-lg">{m.name}</td><td>{m.unit}</td><td>{m.category}</td><td>{m.unit_cost === null ? '' : m.unit_cost.toLocaleString('en-US', { style: 'currency', currency: 'USD' })}</td><td><Badge tone={m.active ? 'success' : 'info'}>{m.active ? 'In use' : 'Retired'}</Badge></td><td>{manage && <Button small icon="edit" onClick={() => setEdit(m)}>Edit</Button>}</td></tr>))}</Table>
        {rows.length > 200 && <p className="font-body text-body-sm">The first 200 of {count(rows.length)}. Search to narrow them.</p>}
        {edit && <EditMaterial m={edit === 'new' ? null : edit} taken={materials.map((m) => m.code)} onClose={() => setEdit(null)} />}
      </>; }}</Loaded>
      {upload && <UploadMaterials onClose={() => setUpload(false)} />}
    </Card>
  );
}

function EditMaterial({ m, taken, onClose }: { m: Material | null; taken: string[]; onClose: () => void }) {
  const [v, setV] = useState({ code: m?.code ?? '', name: m?.name ?? '', unit: m?.unit ?? 'each', category: m?.category ?? '', cost: m?.unit_cost?.toString() ?? '', active: m?.active ?? true });
  const cost = v.cost.trim() ? Number(v.cost) : null, wrong = !m && v.code && !CODE.test(v.code) ? 'A code is letters, digits, dots, dashes and _, starting with a letter or digit.' : !m && taken.includes(v.code) ? 'That code is in use. Edit it instead.' : cost !== null && !(cost >= 0) ? 'The cost must be 0 or more.' : null;
  const send = useSend(() => apiSend('PUT', buildPath('/setup/materials/{code}', { code: v.code.trim() }), { name: v.name.trim(), unit: v.unit.trim(), category: v.category.trim() || null, unit_cost: cost, active: v.active }), ['/setup/materials'], onClose);
  return (
    <Confirm title={m ? `Edit ${m.name}` : 'Add a material'} icon="inventory_2" action="Save" m={send} disabled={!v.code.trim() || !v.name.trim() || !v.unit.trim() || !!wrong} onRun={() => send.mutate(undefined)} onClose={onClose}>
      <Field label="Code"><Input value={v.code} disabled={!!m} maxLength={64} onChange={(e) => setV({ ...v, code: e.target.value })} className="font-mono" /></Field>
      <Field label="Name"><Input value={v.name} maxLength={200} onChange={(e) => setV({ ...v, name: e.target.value })} /></Field>
      <Field label="Unit" hint="What one is: each, ft, gal."><Input value={v.unit} maxLength={20} onChange={(e) => setV({ ...v, unit: e.target.value })} /></Field>
      <Field label="Category (optional)"><Input value={v.category} maxLength={100} onChange={(e) => setV({ ...v, category: e.target.value })} /></Field>
      <Field label="Unit cost in dollars (optional)"><Input type="number" min={0} step="0.01" value={v.cost} onChange={(e) => setV({ ...v, cost: e.target.value })} /></Field>
      <Check label="In use" checked={v.active} onChange={(active) => setV({ ...v, active })} />
      {wrong && <p role="status" className="font-body text-body-sm text-light-error">{wrong}</p>}
    </Confirm>
  );
}

function UploadMaterials({ onClose }: { onClose: () => void }) {
  const [file, setFile] = useState<File | null>(null), [all, setAll] = useState(false), [done, setDone] = useState<Schemas['MaterialUpload'] | null>(null);
  const big = (file?.size ?? 0) > 10 * 1024 * 1024;
  const send = useSend(async () => (await apiFetch(buildPath('/setup/materials/upload', {}, { full: all }), { method: 'POST', headers: { 'Content-Type': 'application/octet-stream' }, body: file! })).json() as Promise<Schemas['MaterialUpload']>, ['/setup/materials'], setDone);
  return (
    <Confirm title="Upload materials" icon="upload" action={done ? 'Upload again' : 'Upload'} m={send} disabled={!file || big} onRun={() => send.mutate(undefined)} onClose={onClose}>
      <p className="font-body text-body-md">A CSV or Excel (.xlsx) file whose first row names the columns: code, name, unit, and if you like category, unit_cost and active. A code already here is updated.</p>
      <Field label="File" hint="Up to 10 MB."><input type="file" accept=".csv,.xlsx" onChange={(e) => { setFile(e.target.files?.[0] ?? null); setDone(null); }} className="font-body text-body-md" /></Field>
      <Check label="This is the whole catalog: retire every material that isn’t in the file" checked={all} onChange={setAll} />
      {big && <ErrorNote error={new Error('The file is over 10 MB.')} />}
      {done && <div role="status" className="flex flex-col gap-gutter-sm"><p className="font-label text-label-lg">{Object.entries(done.counts).map(([k, n]) => `${count(Number(n))} ${words(k).toLowerCase()}`).join(', ')}</p>
        {done.rejects.length > 0 && <Table label="Refused rows" head={['Row', 'Code', 'Why']}>{done.rejects.map((r) => <tr key={r.row}><td>{r.row}</td><td><Mono>{r.code}</Mono></td><td>{r.reason}</td></tr>)}</Table>}</div>}
    </Confirm>
  );
}

// ---- words speech recognition favors

function Words() {
  const { can } = useApp();
  const q = useGet('/setup/boost-terms'), [term, setTerm] = useState(''), [weight, setWeight] = useState('1'), [drop, setDrop] = useState<string | null>(null), manage = can('setup.manage'), n = Number(weight), ok = Number.isInteger(n) && n >= 1 && n <= 1000;
  const add = useSend(() => apiSend('PUT', buildPath('/setup/boost-terms/{term}', { term: term.trim() }), { weight: n }), ['/setup/boost-terms'], () => { setTerm(''); setWeight('1'); });
  const remove = useSend((t: string) => apiSend('DELETE', buildPath('/setup/boost-terms/{term}', { term: t })), ['/setup/boost-terms'], () => setDrop(null));
  return (
    <Card label="Words speech recognition favors">
      <CardHeader title="Words speech recognition favors" icon="graphic_eq" />
      <p className="font-body text-body-md">Local names and terms the recognizer should expect. Those from corrections are kept up to date by the server, from what people fix in transcripts.</p>
      {manage && <form className="flex flex-wrap items-end gap-gutter-sm" onSubmit={(e) => { e.preventDefault(); if (term.trim() && ok) add.mutate(undefined); }}><Field label="Word or phrase"><Input value={term} maxLength={100} onChange={(e) => setTerm(e.target.value)} /></Field><Field label="Weight"><Input type="number" min={1} max={1000} value={weight} aria-invalid={!ok} onChange={(e) => setWeight(e.target.value)} className="w-24" /></Field><Button kind="secondary" type="submit" icon="add" disabled={!term.trim() || !ok || add.isPending}>Save word</Button></form>}
      <ErrorNote error={add.error} />
      <Loaded query={q} what="the words">{({ terms }) => (
        <Table label="Word list" head={['Word', 'Weight', 'From', '']} empty={!terms.length && 'No words yet.'}>{terms.map((t) => (
          <tr key={t.term}><td className="font-label text-label-lg">{t.term}</td><td>{t.weight}</td><td>{t.source === 'manual' ? 'Added here' : 'Corrections'}</td><td>{manage && t.source === 'manual' && <span className="flex gap-gutter-sm"><Button small onClick={() => { setTerm(t.term); setWeight(String(t.weight)); }}>Change weight</Button><Button small icon="delete" onClick={() => setDrop(t.term)}>Remove</Button></span>}</td></tr>))}</Table>)}</Loaded>
      {drop && <Confirm title={`Remove “${drop}”?`} icon="delete" action="Remove" m={remove} onRun={() => remove.mutate(drop)} onClose={() => setDrop(null)}><p className="font-body text-body-md">Speech recognition stops favoring it. If people correct it often, it can come back from corrections.</p></Confirm>}
    </Card>
  );
}

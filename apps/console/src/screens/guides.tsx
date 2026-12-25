import { useEffect, useRef, useState, type FormEvent } from 'react';
import { apiFetch, apiSend, type Schemas } from '../api/client.ts';
import { download, isProblem, useBlobUrl, useGet, useSend } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { words } from '../lib/format.ts';
import { Markdown } from '../lib/markdown.tsx';
import { bytes, Check, Confirm, Field, shortDate, Table } from '../ui/forms.tsx';
import { Badge, Button, Card, CardHeader, Dialog, ErrorNote, Input, Loaded, Mono } from '../ui/kit.tsx';
import { LiveChip, Page } from '../ui/shell.tsx';

type Guide = Schemas['Guide'];
type Answer = Schemas['ProtocolAnswer'];
type Citation = Answer['citations'][number];
const KINDS: Record<string, string> = { 'application/pdf': 'PDF', 'image/png': 'Picture', 'image/jpeg': 'Picture', 'video/mp4': 'Video', 'text/markdown': 'Text' };
const TYPE: Record<string, string> = { pdf: 'application/pdf', png: 'image/png', jpg: 'image/jpeg', jpeg: 'image/jpeg', mp4: 'video/mp4', md: 'text/markdown', markdown: 'text/markdown' };
const MAX = 100 * 1024 * 1024;

export default function GuidesScreen() {
  const { can } = useApp();
  const manage = can('guide.manage');
  const guides = useGet('/guides', { enabled: manage || can('guest.manage') });
  const [edit, setEdit] = useState<Guide | 'new' | null>(null), [upload, setUpload] = useState<Guide | null>(null);
  const [view, setView] = useState<{ id: string; title: string; version: number; type?: string; cite?: Citation } | null>(null), [retired, setRetired] = useState(false);
  const type = (id: string, version: number) => guides.data?.guides.find((g) => g.id === id)?.versions.find((v) => v.version === version)?.content_type;
  return (
    <Page title="Guides" right={<LiveChip />}>
      <Ask onOpen={(c) => setView({ id: c.doc_id, title: c.title, version: Number(c.version), type: type(c.doc_id, Number(c.version)), cite: c })} />
      {manage && <Card label="Guides">
        <CardHeader title="Guides" icon="menu_book" right={<Button small kind="secondary" icon="add" onClick={() => setEdit('new')}>New guide</Button>} />
        <Check label="Show retired guides" checked={retired} onChange={setRetired} />
        <Loaded query={guides} what="guides">{(d) => { const list = d.guides.filter((g) => retired || !g.retired); return (
          <Table label="Guide list" head={['Title', 'For', 'Current version', 'Searchable', '']} empty={!list.length && 'No guides yet. Add the procedures your crews follow; the phones keep a copy.'}>{list.map((g) => { const v = g.versions.find((x) => x.version === g.current_version); return (
            <tr key={g.id}>
              <td className="font-label text-label-lg">{g.title} {g.retired && <Badge tone="info">Retired</Badge>}</td><td>{g.work_functions.length ? g.work_functions.map(words).join(', ') : 'Everyone'}</td>
              <td>{v ? <button type="button" className="underline text-light-primary text-left" onClick={() => setView({ id: g.id, title: g.title, version: v.version, type: v.content_type })}>Version {v.version}, {KINDS[v.content_type] ?? v.content_type}, {bytes(v.size)}</button> : 'No file yet'}</td>
              <td>{!v ? '' : !v.index ? 'Being read…' : v.index.chunks ? `Yes, ${v.index.chunks} sections` : `No${v.index.note ? `: ${v.index.note}` : ''}`}</td>
              <td><span className="flex gap-gutter-xs justify-end"><Button small icon="upload" onClick={() => setUpload(g)}>New version</Button><Button small icon="edit" onClick={() => setEdit(g)}>Edit</Button></span></td>
            </tr>); })}</Table>); }}</Loaded>
      </Card>}
      {edit && <Edit g={edit === 'new' ? null : edit} onClose={() => setEdit(null)} onMade={(g) => { setEdit(null); setUpload(g); }} />}
      {upload && <Upload g={upload} onClose={() => setUpload(null)} />}
      {view && <View {...view} versions={guides.data?.guides.find((g) => g.id === view.id)?.versions} onVersion={(version) => setView({ ...view, version, type: type(view.id, version), cite: undefined })} onClose={() => setView(null)} />}
    </Page>
  );
}

function Ask({ onOpen }: { onOpen: (c: Citation) => void }) {
  const { me } = useApp();
  const [q, setQ] = useState('');
  const ask = useSend((question: string) => apiSend<Answer>('POST', '/protocols/ask', { question }), []);
  const a = ask.data;
  const submit = (e: FormEvent) => { e.preventDefault(); if (q.trim().length >= 3) ask.mutate(q.trim()); };
  return (
    <Card label="Ask the guides">
      <CardHeader title="Ask the guides" icon="help" />
      <form onSubmit={submit} className="flex gap-gutter-sm"><Input aria-label="Question" maxLength={500} value={q} onChange={(e) => setQ(e.target.value)} placeholder="How far do we keep people from a downed line?" /><Button kind="primary" type="submit" disabled={q.trim().length < 3 || ask.isPending}>{ask.isPending ? 'Looking…' : 'Ask'}</Button></form>
      <div aria-live="polite" className="flex flex-col gap-gutter-sm">
        {isProblem(ask.error) && ask.error.status === 503 ? <p role="alert" className="font-body text-body-md">Protocol answers are not available: the local models are not running.</p> : <ErrorNote error={ask.error} />}
        {a && !ask.isPending && <>
          <Mono>{a.question}</Mono>
          {a.covered && a.answer ? <>
            <p className="font-body text-body-md">{a.answer}</p>
            <p className="font-body text-body-sm text-light-on-surface-variant">Written by AI from your guides, checked against their text. Confirm with the guide before acting.</p>
            <ul aria-label="Quotes" className="flex flex-col gap-gutter-xs">{a.citations.map((c, i) => <li key={i}><button type="button" onClick={() => onOpen(c)} className="w-full text-left rounded border border-light-outline-variant p-gutter-sm hover:bg-light-surface-container-low"><span className="font-body text-body-md block">“{c.quote}”</span><Mono>{[c.title, c.section_path, `version ${c.version}`].filter(Boolean).join(' · ')}</Mono></button></li>)}</ul>
          </> : <p className="font-body text-body-md">The guides don’t answer this.</p>}
          {a.dropped > 0 && me.roles.includes('admin') && <p className="font-body text-body-sm text-light-on-surface-variant">{a.dropped} {a.dropped === 1 ? 'quote was' : 'quotes were'} left out because the words weren’t in a guide.</p>}
        </>}
      </div>
    </Card>
  );
}

export function View({ id, title, version, type, cite, versions, onVersion, onClose }: { id: string; title: string; version: number; type?: string; cite?: Citation; versions?: Guide['versions']; onVersion: (v: number) => void; onClose: () => void }) {
  const path = `/guides/${id}/versions/${version}/content`;
  const { url, blob, error } = useBlobUrl(path);
  const [got, setGot] = useState<{ type: string; text?: string } | null>(null);
  const body = useRef<HTMLDivElement>(null);
  const save = useSend(() => download(path, `${title}.${Object.keys(TYPE).find((k) => TYPE[k] === got?.type) ?? 'bin'}`), []);
  // The file's own type says how to show it; someone who can't list guides has nothing else to go by.
  useEffect(() => { setGot(null); if (!blob) return; let gone = false; const t = blob.type.split(';')[0] || type || ''; void (async () => { const text = t === 'text/markdown' ? await blob.text() : undefined; if (!gone) setGot({ type: t, text }); })(); return () => { gone = true; }; }, [blob]);
  useEffect(() => { if (got?.text && cite) body.current?.querySelector('[data-quoted]')?.scrollIntoView({ block: 'center' }); }, [got]);
  return (
    <Dialog title={title} icon="menu_book" sub={`Version ${version}`} wide onClose={onClose}
      footer={<><span className="flex flex-wrap gap-gutter-xs">{versions && versions.length > 1 && versions.toSorted((a, b) => b.version - a.version).map((v) => <Button key={v.version} small aria-pressed={v.version === version} kind={v.version === version ? 'dark' : 'plain'} onClick={() => onVersion(v.version)}>Version {v.version}, {shortDate(v.created_at)}</Button>)}</span><Button icon="download" disabled={save.isPending} onClick={() => save.mutate(undefined)}>Download</Button></>}>
      <div ref={body} className="flex flex-col gap-gutter-md">
        {cite && got && got.type !== 'text/markdown' && <blockquote className="rounded bg-warning-container text-on-warning-container p-gutter-sm font-body text-body-md">“{cite.quote}”<br /><Mono className="">{cite.section_path}</Mono></blockquote>}
        <ErrorNote error={error ?? save.error} />
        {!got && !error && <p role="status">Loading the guide…</p>}
        {got?.text !== undefined && <Markdown source={got.text} quote={cite?.quote} />}
        {got && url && got.type.startsWith('image/') && <img src={url} alt={title} className="max-w-full" />}
        {got && url && got.type === 'video/mp4' && <video src={url} controls aria-label={title} className="max-w-full" />}
        {got && got.text === undefined && !/^(image\/|video\/mp4)/.test(got.type) && <p className="font-body text-body-md">{got.type === 'application/pdf' ? 'Download the PDF to read it. The console’s security rules don’t let it open one in the page.' : 'This file can’t be shown here. Download it to open it.'}</p>}
      </div>
    </Dialog>
  );
}

function Edit({ g, onClose, onMade }: { g: Guide | null; onClose: () => void; onMade: (g: Guide) => void }) {
  const list = useGet('/work-functions');
  const [title, setTitle] = useState(g?.title ?? ''), [on, setOn] = useState(g?.work_functions ?? []);
  const save = useSend((extra: { retired?: boolean }) => (g ? apiSend<Guide>('PATCH', `/guides/${g.id}`, 'retired' in extra ? extra : { title: title.trim(), work_functions: on }) : apiSend<Guide>('POST', '/guides', { title: title.trim(), work_functions: on })), ['/guides'], (made) => (g ? onClose() : onMade(made)));
  const items = list.data?.work_functions ?? [];
  return (
    <Dialog title={g ? 'Edit guide' : 'New guide'} icon="menu_book" onClose={onClose}
      footer={<>{g ? <Button disabled={save.isPending} onClick={() => save.mutate({ retired: !g.retired })}>{g.retired ? 'Bring back' : 'Retire'}</Button> : <Button onClick={onClose}>Cancel</Button>}<Button kind="primary" disabled={!title.trim() || save.isPending} onClick={() => save.mutate({})}>{g ? 'Save' : 'Next: choose the file'}</Button></>}>
      <Field label="Title"><Input autoFocus maxLength={200} value={title} onChange={(e) => setTitle(e.target.value)} /></Field>
      <fieldset className="flex flex-col gap-gutter-xs"><legend className="font-label text-label-lg pb-gutter-xs">Who gets it (none checked: everyone)</legend>
        <Loaded query={list} what="work functions">{() => <>{items.map((i) => <Check key={i.code} label={i.name} checked={on.includes(i.code)} onChange={(yes) => setOn(yes ? [...on, i.code] : on.filter((c) => c !== i.code))} />)}{!items.length && <p className="font-body text-body-sm text-light-on-surface-variant">No work functions are set up, so everyone gets it.</p>}</>}</Loaded></fieldset>
      {g && <p className="font-body text-body-sm text-light-on-surface-variant">{g.retired ? 'Phones don’t have this guide. Bringing it back sends it again.' : 'Retiring takes the guide off the phones. Its versions are kept here.'}</p>}
      <ErrorNote error={save.error} />
    </Dialog>
  );
}

function Upload({ g, onClose }: { g: Guide; onClose: () => void }) {
  const [file, setFile] = useState<File | null>(null);
  // By name: browsers disagree on what a .md file is.
  const type = TYPE[file?.name.split('.').pop()?.toLowerCase() ?? ''];
  const wrong = file && (!type ? 'A guide is a PDF, PNG, JPEG, MP4 or Markdown (.md) file.' : file.size > MAX ? 'The file is larger than 100 MB.' : !file.size ? 'The file is empty.' : null);
  const send = useSend(() => apiFetch(`/guides/${g.id}/file`, { method: 'PUT', headers: { 'Content-Type': type! }, body: file! }), ['/guides'], onClose);
  return (
    <Confirm title={`New version of ${g.title}`} icon="upload" action="Upload" m={send} disabled={!file || !!wrong} onRun={() => send.mutate(undefined)} onClose={onClose}>
      <Field label="File" hint="PDF, PNG, JPEG, MP4 or Markdown, up to 100 MB. Earlier versions are kept."><input type="file" accept=".pdf,.png,.jpg,.jpeg,.mp4,.md,.markdown" onChange={(e) => setFile(e.target.files?.[0] ?? null)} className="font-body text-body-md" /></Field>
      {file && !wrong && <p className="font-body text-body-md">{file.name}, {bytes(file.size)}. It becomes version {Math.max(0, ...g.versions.map((v) => v.version)) + 1}.</p>}
      {wrong && <p role="alert" className="font-body text-body-md text-light-error">{wrong}</p>}
    </Confirm>
  );
}

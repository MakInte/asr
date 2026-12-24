// Bringing in the utility's own records and public data (§7.16): say what the file is, send it, see what came of it.
import { useMemo, useRef, useState } from 'react';
import { apiSend, apiUpload, type Schemas } from '../api/client.ts';
import { save, useGet, useSend } from '../api/hooks.ts';
import { count, full, words } from '../lib/format.ts';
import { buildMapping, csvHeader, detectFormat, guessMapping, KIND_NAMES, mapFields, PUBLIC, SOURCE, toCsv, type Extra, type Format, type Kind } from '../lib/imports.ts';
import { bytes, Check, CopyLine, Field, shortDate, Table } from '../ui/forms.tsx';
import { Badge, Button, Card, CardHeader, Dialog, ErrorNote, Input, Loaded, Mono, NoData, Select, type Tone } from '../ui/kit.tsx';
import { LiveChip, Page } from '../ui/shell.tsx';

type Import = Schemas['DataImport'];
const MAX = 200 * 1024 * 1024;
const STATUS: Record<Import['status'], [string, Tone]> = { awaiting_file: ['Waiting for its file', 'warning'], queued: ['Waiting its turn', 'info'], running: ['Working', 'blue'], done: ['Done', 'success'], failed: ['Failed', 'error'] };
const FORMATS: Record<Format, string> = { geojson: 'GeoJSON', csv: 'CSV', shapefile: 'Shapefile (zip)', filegdb: 'File geodatabase (zip)', gpkg: 'GeoPackage', osm: 'OpenStreetMap', datapack: 'Signed data pack', eia861: 'EIA-861 (zip)' };
const going = (i?: Import) => i?.status === 'queued' || i?.status === 'running';

export default function ImportsScreen() {
  const [adding, setAdding] = useState(false), [open, setOpen] = useState<string | null>(null);
  const q = useGet('/data-imports', { refetchMs: 15_000 });
  return (
    <Page title="Imports" right={<LiveChip />}>
      <Card label="Imports">
        <CardHeader title="Imports" icon="upload" right={<Button small kind="secondary" icon="add" onClick={() => setAdding(true)}>New import</Button>} />
        <Loaded query={q} what="the imports">{({ imports }) => (
          <Table label="Import list" head={['File', 'Holds', 'Source', 'Started', 'Status', 'Rows', '']} empty={!imports.length && 'Nothing has been imported yet.'}>{imports.map((i) => (
            <tr key={i.id}><td className="font-label text-label-lg break-all">{i.filename}</td><td>{KIND_NAMES[i.kind]}</td><td><Mono>{i.source}</Mono></td><td>{full(i.created_at)}</td><td><span className="flex flex-wrap gap-gutter-xs"><Badge tone={STATUS[i.status][1]}>{STATUS[i.status][0]}</Badge>{i.dry_run && <Badge tone="info">Trial</Badge>}</span></td>
              <td>{i.counts && `${count(Number(i.counts.read ?? 0))} read${i.counts.rejected ? `, ${count(Number(i.counts.rejected))} refused` : ''}`}</td><td><Button small onClick={() => setOpen(i.id)}>{i.status === 'awaiting_file' ? 'Send the file' : 'Result'}</Button></td></tr>))}</Table>)}</Loaded>
      </Card>
      <Coverage /><Public /><Imagery />
      {adding && <Wizard onClose={() => setAdding(false)} onSent={(id) => { setAdding(false); setOpen(id); }} />}
      {open && <Result id={open} onClose={() => setOpen(null)} />}
    </Page>
  );
}

const Progress = ({ share }: { share: number }) => <div className="flex items-center gap-gutter-sm"><progress aria-label="Upload" max={1} value={share} className="w-full accent-light-secondary" /><Mono>{Math.round(share * 100)}%</Mono></div>;
const REFRESH = ['/data-imports', '/assets/coverage', '/public-data'];

function Wizard({ onClose, onSent }: { onClose: () => void; onSent: (id: string) => void }) {
  const [file, setFile] = useState<File | null>(null), [columns, setColumns] = useState<string[]>([]), [kind, setKind] = useState<Kind>('assets'), [picked, setPicked] = useState<Format | ''>(''), [source, setSource] = useState('gis');
  const [map, setMap] = useState<Record<string, string>>({}), [x, setX] = useState<Extra>({}), [dry, setDry] = useState(true), [whole, setWhole] = useState(false), [share, setShare] = useState<number | null>(null);
  const stop = useRef<AbortController | null>(null), made = useRef<{ key: string; id: string } | null>(null);
  const format = picked || (file ? detectFormat(file.name) : null), pub = PUBLIC[kind], fields = useMemo(() => mapFields(kind, format), [kind, format]);
  const src = pub?.source ?? (format === 'osm' ? 'osm' : source.trim()), built = file ? buildMapping(kind, format, map, x) : { error: 'Choose a file.' };
  const wrong = 'error' in built ? built.error : !SOURCE.test(src) ? 'The source must be lower case letters, digits and _, starting with a letter.' : file!.size > MAX ? (kind === 'eaglei_outages' ? 'The file is over 200 MB. Compress it (.csv.gz), or ask the administrator to load it on the server.' : 'The file is over 200 MB. Split it, or load it on the server.') : !file!.size ? 'The file is empty.' : null;
  const fit = (k: Kind, f: File | null, cols: string[], p: Format | '' = picked) => setMap(guessMapping(mapFields(k, p || (f ? detectFormat(f.name) : null)), cols));
  const choose = async (f: File | null) => {
    setFile(f); setPicked(''); if (!f) return;
    const as = detectFormat(f.name), k: Kind = as === 'eia861' ? 'eia861' : as === 'datapack' ? 'critical_loads' : as === 'osm' ? 'assets' : kind;
    const cols = as === 'csv' && !f.name.toLowerCase().endsWith('.gz') ? csvHeader(await f.slice(0, 65_536).text()) : [];
    setColumns(cols); setKind(k); fit(k, f, cols, '');
  };
  const send = useSend(async () => {
    const body = { kind, source: src, filename: file!.name, format: format!, mapping: (built as { mapping?: Schemas['DataImportMapping'] }).mapping, dry_run: dry, full: whole }, key = JSON.stringify(body);
    // If only the upload failed, the next try sends the file to the same import.
    if (made.current?.key !== key) made.current = { key, id: (await apiSend<Import>('POST', '/data-imports', body)).id };
    stop.current = new AbortController(); setShare(0);
    try { return await apiUpload<Import>(`/data-imports/${made.current.id}/file`, file!, setShare, stop.current.signal); } finally { setShare(null); }
  }, REFRESH, (i) => onSent(i.id));
  const text = (key: string, label: string, hint?: string) => <Field label={label} hint={hint}><Input value={x[key as keyof Extra] ?? ''} onChange={(e) => setX({ ...x, [key]: e.target.value })} /></Field>;
  return (
    <Dialog title="New import" icon="upload" wide onClose={() => { stop.current?.abort(); onClose(); }} footer={<><Button onClick={() => { stop.current?.abort(); onClose(); }}>Cancel</Button><Button kind="primary" disabled={!!wrong || send.isPending} onClick={() => send.mutate(undefined)}>{send.isPending ? 'Sending…' : dry ? 'Try it' : 'Import'}</Button></>}>
      <Field label="File" hint="GeoJSON, CSV, GeoPackage, zipped shapefile or geodatabase, OpenStreetMap extract, or a signed data pack. Up to 200 MB."><input type="file" onChange={(e) => void choose(e.target.files?.[0] ?? null)} className="font-body text-body-md" /></Field>
      <div className="grid grid-cols-1 sm:grid-cols-3 gap-gutter-md">
        <Field label="What it holds"><Select value={kind} onChange={(e) => { const k = e.target.value as Kind; setKind(k); fit(k, file, columns); }}>{(Object.keys(KIND_NAMES) as Kind[]).map((k) => <option key={k} value={k}>{KIND_NAMES[k]}</option>)}</Select></Field>
        <Field label="Format"><Select value={picked} onChange={(e) => { const p = e.target.value as Format | ''; setPicked(p); fit(kind, file, columns, p); }}><option value="">{format && !picked ? `${FORMATS[format]}, from its name` : 'From its name'}</option>{(Object.keys(FORMATS) as Format[]).map((f) => <option key={f} value={f}>{FORMATS[f]}</option>)}</Select></Field>
        <Field label="Source" hint={pub || format === 'osm' ? 'Fixed for this kind of file.' : 'A short name for where it came from. The same source and id updates the same row next time.'}><Input value={src} disabled={!!pub || format === 'osm'} maxLength={32} onChange={(e) => setSource(e.target.value)} className="font-mono" /></Field>
      </div>
      {pub && <><p className="font-body text-body-md">The layout of a {pub.file} is known, so there are no columns to match.{kind !== 'census_counties' && ' Load the counties first: rows for a county that isn’t loaded are left out.'}</p><div className="grid grid-cols-2 gap-gutter-md">{text('states', 'Only these states (optional)', 'Such as KS, MO.')}{text('year', 'Year (optional)', 'If the file’s name lacks it.')}</div></>}
      {fields.length > 0 && file && <>
        <datalist id="import-columns">{columns.map((c) => <option key={c} value={c} />)}</datalist>
        {!columns.length && <p className="font-body text-body-sm text-light-on-surface-variant">The console can’t read the columns of this format. Type their names as they are in the file.</p>}
        <Table label="Columns" head={['In Rscribe', 'Column in the file', 'Or the same for every row']}>{fields.map((f) => (
          <tr key={f.key}><td className="font-label text-label-lg">{f.label}{f.need && ' *'}</td>
            <td>{columns.length ? <Select aria-label={`Column for ${f.label}`} value={map[f.key] ?? ''} onChange={(e) => setMap({ ...map, [f.key]: e.target.value })}><option value="">None</option>{columns.map((c) => <option key={c} value={c}>{c}</option>)}</Select> : <Input aria-label={`Column for ${f.label}`} value={map[f.key] ?? ''} onChange={(e) => setMap({ ...map, [f.key]: e.target.value })} />}</td>
            <td>{f.or && (f.or.type === 'yes' ? <Select aria-label={`${f.label}: ${f.or.label}`} value={map[f.or.key] ?? ''} onChange={(e) => setMap({ ...map, [f.or!.key]: e.target.value })}><option value="">Not set</option><option value="true">Yes</option><option value="false">No</option></Select> : <Input type={f.or.type} aria-label={`${f.label}: ${f.or.label}`} value={map[f.or.key] ?? ''} onChange={(e) => setMap({ ...map, [f.or!.key]: e.target.value })} />)}</td></tr>))}</Table>
        <p className="font-body text-body-sm text-light-on-surface-variant">* needed.{kind === 'assets' && ' Every other column is kept as a detail of the asset.'}</p>
        <div className="grid grid-cols-1 sm:grid-cols-3 gap-gutter-md">{text('srid', 'Coordinate system (optional)', 'An EPSG code, if the file doesn’t say.')}{format !== 'csv' && text('layer', 'Layer (optional)', 'If the file has more than one.')}{kind === 'critical_loads' && map.asset && text('asset_source', 'Source of those assets', 'gis if left empty.')}</div>
      </>}
      <Check label="Only try it: check every row and show the result, but change nothing" checked={dry} onChange={setDry} />
      <Check label="This is the whole list: retire what this source no longer has" checked={whole} onChange={setWhole} />
      {wrong && file && <p role="status" className="font-body text-body-sm text-light-error">{wrong}</p>}
      {share !== null && <Progress share={share} />}
      <ErrorNote error={send.error} />
    </Dialog>
  );
}

function Result({ id, onClose }: { id: string; onClose: () => void }) {
  const [poll, setPoll] = useState(true), [share, setShare] = useState<number | null>(null);
  const q = useGet('/data-imports/{import_id}', { params: { import_id: id }, refetchMs: poll ? 3000 : undefined }), i = q.data;
  if (i && poll !== going(i)) setPoll(going(i));
  const send = useSend(async (f: File) => { setShare(0); try { return await apiUpload<Import>(`/data-imports/${id}/file`, f, setShare); } finally { setShare(null); } }, REFRESH, () => {});
  const refused = i?.rejects ?? [];
  return (
    <Dialog title={i?.filename ?? 'Import'} icon="upload" wide sub={i && `${KIND_NAMES[i.kind]} from ${i.source}`} onClose={onClose} footer={<><Button onClick={onClose}>Close</Button>{refused.length > 0 && <Button icon="download" onClick={() => save(new Blob([toCsv([['row', 'external_id', 'reason', 'warning'], ...refused.map((r) => [r.row, r.external_id, r.reason, r.warning ? 'yes' : 'no'])])], { type: 'text/csv' }), `refused-${id}.csv`)}>Save these rows (CSV)</Button>}</>}>
      <Loaded query={q} what="the import">{(i) => <>
        <p role="status" className="flex flex-wrap items-center gap-gutter-sm font-body text-body-md"><Badge tone={STATUS[i.status][1]}>{STATUS[i.status][0]}</Badge>{i.dry_run && (i.status === 'done' ? 'This was a trial. Nothing was changed.' : 'This is a trial. Nothing will be changed.')}{i.full && ' The file is the source’s whole list.'}{going(i) && ' You can close this; it goes on.'}</p>
        {i.status === 'awaiting_file' && <><Field label={`Send ${i.filename}`}><input type="file" disabled={send.isPending} onChange={(e) => { const f = e.target.files?.[0]; if (f) send.mutate(f); }} className="font-body text-body-md" /></Field>{share !== null && <Progress share={share} />}<ErrorNote error={send.error} /></>}
        {i.error && <ErrorNote error={new Error(i.error)} />}
        {i.counts && <dl className="flex flex-wrap gap-gutter-lg">{Object.entries(i.counts).map(([k, v]) => <div key={k}><dt className="font-label text-label-sm uppercase text-light-on-surface-variant">{words(k)}</dt><dd className="font-headline text-title-md">{typeof v === 'number' ? count(v) : String(v)}</dd></div>)}</dl>}
        {refused.length > 0 && <Table label="Refused rows" head={['Row', 'Id', 'Why', '']}>{refused.map((r, n) => <tr key={n}><td>{r.row}</td><td><Mono>{r.external_id}</Mono></td><td>{r.reason}</td><td>{r.warning ? <Badge tone="warning">Imported</Badge> : <Badge tone="error">Refused</Badge>}</td></tr>)}</Table>}
        {refused.length === 200 && <p className="font-body text-body-sm">These are the first 200.</p>}
      </>}</Loaded>
    </Dialog>
  );
}

function Coverage() {
  const q = useGet('/assets/coverage');
  return (
    <Card label="Where the assets come from">
      <CardHeader title="Where the assets come from" icon="database" />
      <Loaded query={q} what="asset coverage">{(c) => <><p className="font-body text-body-md">{count(c.assets)} assets in all.</p><Table label="Asset sources" head={['Source', 'Assets', 'Share', 'Kinds', 'Updated', 'Credit']} empty={!c.sources.length && 'No assets yet. Import your GIS export to match reports to poles and circuits.'}>{c.sources.map((s) => (
        <tr key={s.source}><td><Mono>{s.source}</Mono></td><td>{count(s.assets)}</td><td>{Math.round(s.share * 100)}%</td><td>{Object.entries(s.by_type).sort((a, b) => Number(b[1]) - Number(a[1])).map(([t, n]) => `${words(t)} ${count(Number(n))}`).join(', ')}</td><td>{full(s.updated_at)}</td><td>{s.attribution}</td></tr>))}</Table></>}</Loaded>
    </Card>
  );
}

function Public() {
  const q = useGet('/public-data');
  return (
    <Card label="Public data">
      <CardHeader title="Public data" icon="analytics" />
      <p className="font-body text-body-md">Census, EIA and EAGLE-I figures give estimates where your own customer counts don’t reach. Load the counties first.</p>
      <Loaded query={q} what="the public data">{(d) => (
        <Table label="Public data loaded" head={['Data', 'Loaded', 'From']}>
          <tr><td className="font-label text-label-lg">Counties</td><td>{d.counties.count ? `${count(d.counties.count)} in ${d.counties.states.join(', ')}` : 'Not loaded'}</td><td>{d.counties.vintage}</td></tr>
          <tr><td className="font-label text-label-lg">Census blocks</td><td>{d.blocks.count ? count(d.blocks.count) : 'Not loaded'}</td><td>{d.blocks.vintage}</td></tr>
          <tr><td className="font-label text-label-lg">Utilities (EIA-861)</td><td>{d.eia.utilities.length ? d.eia.utilities.slice(0, 5).map((u) => `${u.name} (${u.state}), ${count(u.customers)} customers`).join('; ') + (d.eia.utilities.length > 5 ? ` and ${d.eia.utilities.length - 5} more` : '') : 'Not loaded'}</td><td>{d.eia.year}</td></tr>
          <tr><td className="font-label text-label-lg">Modeled customers (EAGLE-I)</td><td>{d.counties.modeled_counties ? `${count(d.counties.customers_modeled ?? 0)} in ${count(d.counties.modeled_counties)} counties` : 'Not loaded'}</td><td /></tr>
          <tr><td className="font-label text-label-lg">Outage history (EAGLE-I)</td><td>{d.outage_history.counties ? `${count(d.outage_history.counties)} counties` : 'Not loaded'}</td><td>{d.outage_history.from_month && d.outage_history.to_month && `${d.outage_history.from_month.slice(0, 7)} to ${d.outage_history.to_month.slice(0, 7)}`}</td></tr>
        </Table>)}</Loaded>
      <p className="font-body text-body-md">Import the files here, or have a server with internet access fetch the Census and EIA ones. An EAGLE-I outage file is over 1 GB: compress it (.csv.gz), or load it on the server.</p>
      <CopyLine label="Command to fetch public data" text="fieldvoice-admin public-data-fetch SLUG --states KS,MO" />
    </Card>
  );
}

function Imagery() {
  const q = useGet('/imagery');
  return (
    <Card label="Aerial imagery">
      <CardHeader title="Aerial imagery" icon="layers" />
      <Loaded query={q} what="the imagery">{({ layers }) => (layers.length ? <Table label="Imagery layers" head={['Layer', 'Captured', 'Made by', 'Credit', 'Zoom', 'Size']}>{layers.map((l) => (
        <tr key={l.id}><td className="font-label text-label-lg">{l.title}</td><td>{l.captured ? `${l.captured_from && l.captured_from !== l.captured ? `${shortDate(`${l.captured_from}T12:00:00`)} to ` : ''}${shortDate(`${l.captured}T12:00:00`)}` : 'Not stated'}</td><td>{l.method}</td><td>{l.attribution}</td><td>{l.minzoom}–{l.maxzoom}</td><td>{bytes(l.bytes)}</td></tr>))}</Table> : <NoData>No imagery is installed.</NoData>)}</Loaded>
      <p className="font-body text-body-md">Imagery is built on the server, from your own GeoTIFFs or fetched for an area:</p>
      <CopyLine label="Command to import imagery" text="birdseye imagery import DIR --attribution TEXT" /><CopyLine label="Command to fetch imagery" text="birdseye imagery fetch --bbox W,S,E,N" />
    </Card>
  );
}

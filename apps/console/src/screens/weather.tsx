import { useMemo, useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { useGet, useSend } from '../api/hooks.ts';
import { usePeople } from '../api/people.ts';
import { useApp } from '../app.tsx';
import { ago, count, full, words } from '../lib/format.ts';
import { boundsOf, MapView } from '../map/map-view.tsx';
import { Check, Confirm, CopyLine, Field, fromLocal, Table, toLocal } from '../ui/forms.tsx';
import { Badge, Button, Card, CardHeader, Dialog, ErrorNote, Input, Loaded, Mono, Select } from '../ui/kit.tsx';
import { LiveChip, Page } from '../ui/shell.tsx';

type Layer = Schemas['WeatherLayer'];
const DEPTH: Record<string, number> = { Point: 0, MultiPoint: 1, LineString: 1, MultiLineString: 2, Polygon: 2, MultiPolygon: 3 };
const MAX_BYTES = 16 * 1024 * 1024;

/** The checks the server makes, so a bad file is caught before it is sent. */
export function readFeatures(text: string): { error: string } | { features: GeoJSON.Feature[]; points: [number, number][] } {
  if (new Blob([text]).size > MAX_BYTES) return { error: 'The file is over 16 MB.' };
  let c: { type?: string; features?: unknown };
  try { c = JSON.parse(text); } catch (e) { return { error: `This isn’t valid JSON: ${(e as Error).message}` }; }
  if (c?.type !== 'FeatureCollection' || !Array.isArray(c.features)) return { error: 'The file must be a GeoJSON FeatureCollection.' };
  if (!c.features.length || c.features.length > 5000) return { error: `A layer has 1 to 5,000 features; this has ${count(c.features.length)}.` };
  const points: [number, number][] = [];
  const walk = (x: unknown, depth: number): string | null => {
    if (!Array.isArray(x)) return 'has coordinates that aren’t a list';
    if (depth === 0) {
      if (x.length < 2 || x.length > 3 || !x.every((n) => typeof n === 'number')) return 'has a position that isn’t 2 or 3 numbers';
      const [lon, lat] = x as [number, number];
      if (Math.abs(lon) > 180 || Math.abs(lat) > 90) return 'has a position off the map (it must be longitude, latitude)';
      points.push([lon, lat]); return null;
    }
    if (!x.length) return 'has empty coordinates';
    for (const y of x) { const bad = walk(y, depth - 1); if (bad) return bad; }
    return null;
  };
  for (const [i, f] of (c.features as GeoJSON.Feature[]).entries()) {
    const g = f?.geometry as { type: string; coordinates: unknown } | null, props = f?.properties ?? {};
    const bad = f?.type !== 'Feature' || !g ? 'isn’t a Feature with a geometry' : !(g.type in DEPTH) ? `has a geometry of type ${g.type}, which can’t be shown`
      : walk(g.coordinates, DEPTH[g.type]!) ?? (Object.values(props).some((v) => v !== null && typeof v === 'object') ? 'has a property that isn’t a single value' : null);
    if (bad) return { error: `Feature ${i + 1} ${bad}.` };
    if (points.length > 500_000) return { error: 'The file has more than 500,000 positions. Simplify the shapes first.' };
  }
  return { features: c.features as GeoJSON.Feature[], points };
}
/** "ks, mo" → ["KS", "MO"], and what isn't a code. */
export function codes(text: string, rx: RegExp) { const all = [...new Set(text.toUpperCase().split(/[\s,;]+/).filter(Boolean))]; return { all, bad: all.filter((c) => !rx.test(c)) }; }

export default function WeatherScreen() {
  const { can, now, storms } = useApp();
  const person = usePeople();
  const [old, setOld] = useState(false), [adding, setAdding] = useState(false), [ending, setEnding] = useState<Layer | null>(null);
  const layers = useGet('/weather-layers', { query: { include_retired: old || undefined }, keep: true });
  const retire = useSend((l: Layer) => apiSend('DELETE', `/weather-layers/${l.id}`), ['/weather-layers', '/layers'], () => setEnding(null));
  const over = (l: Layer) => l.valid_to && Date.parse(l.valid_to) < now;
  return (
    <Page title="Weather layers" right={<LiveChip />}>
      <Card label="Weather layers">
        <CardHeader title="Weather layers" icon="cloud" right={<span className="flex items-center gap-gutter-md"><Check label="Show retired" checked={old} onChange={setOld} />{can('weather.import') && <Button small kind="secondary" icon="upload" onClick={() => setAdding(true)}>Upload a layer</Button>}</span>} />
        <Loaded query={layers} what="weather layers">{({ layers: list }) => (
          <Table label="Weather layer list" head={['Name', 'Kind', 'Source', 'Issued', 'Valid', 'Shapes', 'Added by', '']} empty={!list.length && 'No weather layers.'}>{list.map((l) => (
            <tr key={l.id}><td className="font-label text-label-lg">{l.name} {l.retired_at ? <Badge tone="info">Retired</Badge> : over(l) && <Badge tone="warning">Out of date</Badge>}{l.storm_event_id && <><br /><Mono>{storms.find((s) => s.id === l.storm_event_id)?.name}</Mono></>}</td><td>{words(l.kind).replace(/^Nws/, 'NWS')}</td><td>{l.source}</td><td>{full(l.issued_at)}</td>
              <td>{l.valid_from || l.valid_to ? `${l.valid_from ? full(l.valid_from) : 'Now'} to ${l.valid_to ? full(l.valid_to) : 'further notice'}` : 'No end given'}</td><td>{count(l.feature_count)}</td><td>{l.pull ? 'Weather pull' : l.created_by ? person(l.created_by) : 'Unknown'}</td>
              <td>{!l.retired_at && can('weather.import') && <Button small onClick={() => setEnding(l)}>Retire</Button>}</td></tr>))}</Table>)}</Loaded>
      </Card>
      <Pull />
      {adding && <Upload onClose={() => setAdding(false)} />}
      {ending && <Confirm title={`Retire ${ending.name}?`} icon="cloud" action="Retire" m={retire} onRun={() => retire.mutate(ending)} onClose={() => setEnding(null)}><p className="font-body text-body-md">It comes off everyone’s map. It stays in this list under “Show retired”.{ending.pull && ' The next weather pull may bring a new copy.'}</p></Confirm>}
    </Page>
  );
}

function Upload({ onClose }: { onClose: () => void }) {
  const { storms } = useApp();
  const [now] = useState(() => toLocal(Date.now()));
  const [f, set] = useState({ name: '', kind: 'forecast', source: '', issued: now, from: '', to: '', storm: '' }), [text, setText] = useState('');
  const read = useMemo(() => (text ? readFeatures(text) : null), [text]), ok = read && 'features' in read ? read : null;
  const send = useSend(() => apiSend<Layer>('POST', '/weather-layers', { name: f.name.trim(), kind: f.kind, source: f.source.trim(), issued_at: fromLocal(f.issued), valid_from: fromLocal(f.from), valid_to: fromLocal(f.to), storm_event_id: f.storm || null, features: { type: 'FeatureCollection', features: ok!.features } }), ['/weather-layers', '/layers'], onClose);
  const badKind = !/^[a-z][a-z0-9_]{0,31}$/.test(f.kind), badTimes = !!f.from && !!f.to && f.to <= f.from;
  const field = (k: keyof typeof f) => ({ value: f[k], onChange: (e: { target: { value: string } }) => set({ ...f, [k]: e.target.value }) });
  return (
    <Dialog title="Upload a weather layer" icon="cloud" wide onClose={onClose} footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" disabled={send.isPending || !ok || !f.name.trim() || !f.source.trim() || !f.issued || badKind || badTimes} onClick={() => send.mutate(undefined)}>{send.isPending ? 'Uploading…' : 'Put it on the map'}</Button></>}>
      <Field label="GeoJSON file" hint="Up to 16 MB and 5,000 shapes, in longitude and latitude."><input type="file" accept=".geojson,.json,application/geo+json,application/json" onChange={(e) => void e.target.files?.[0]?.text().then(setText)} className="font-body text-body-md" /></Field>
      {read && 'error' in read && <p role="alert" className="font-body text-body-md text-light-error">{read.error}</p>}
      {ok && <><p className="font-body text-body-md">{count(ok.features.length)} shape{ok.features.length === 1 ? '' : 's'}:</p><MapView label="Preview" className="h-56 rounded border border-light-outline-variant" on={{ feeders: true }} data={{ draw: ok.features.map((x) => ({ ...x, properties: {} })) }} bounds={boundsOf(ok.points)} fitKey={text.length + text.slice(0, 200)} /></>}
      <div className="grid sm:grid-cols-2 gap-gutter-md">
        <Field label="Name"><Input maxLength={200} {...field('name')} placeholder="Ice accretion, 6 pm run" /></Field><Field label="Source"><Input maxLength={100} {...field('source')} placeholder="NWS Wichita" /></Field>
        <Field label="Kind" hint="Small letters, numbers and _"><Input {...field('kind')} list="wx-kinds" aria-invalid={badKind} /><datalist id="wx-kinds">{['forecast', 'warning', 'radar', 'wind', 'ice', 'flood', 'lightning'].map((k) => <option key={k} value={k} />)}</datalist></Field><Field label="Issued"><Input type="datetime-local" {...field('issued')} /></Field>
        <Field label="Valid from (optional)"><Input type="datetime-local" {...field('from')} /></Field><Field label="Valid until (optional)"><Input type="datetime-local" {...field('to')} /></Field>
        <Field label="Storm event (optional)"><Select {...field('storm')}><option value="">None</option>{storms.map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}</Select></Field>
      </div>
      {badTimes && <p role="alert" className="font-body text-body-md text-light-error">The end must be after the start.</p>}
      <ErrorNote error={send.error} />
    </Dialog>
  );
}

const PULLS = [['nws_alerts', 'NWS alerts'], ['nws_observations', 'NWS observations'], ['iem_lsr', 'Local storm reports']] as const;
function Pull() {
  const { can, now } = useApp();
  const q = useGet('/weather-pull', { refetchMs: 60_000 }), person = usePeople();
  const [editing, setEditing] = useState(false);
  return (
    <Card label="Weather pull">
      <CardHeader title="Weather pull" icon="cloud_download" right={q.data && <Badge tone={q.data.enabled ? 'success' : 'info'}>{q.data.enabled ? 'On, every 5 minutes' : 'Off'}</Badge>} />
      <Loaded query={q} what="the weather pull">{(p) => <>
        <p className="font-body text-body-md">The server can fetch weather by itself from {p.hosts.join(' and ')}. Only the area codes, station ids and zone ids leave the building, with no customer details.</p>
        {!p.enabled && <><p className="font-body text-body-md">It is off. An administrator turns it on on the server: set <code className="font-mono text-mono-md">weather_pull</code> to true in a signed settings file, then run</p><CopyLine label="Command" text="fieldvoice-admin config-import SLUG FILE" /></>}
        <Table label="Weather pull status" head={['What', 'Last try', 'Last success', 'Last error']}>{PULLS.map(([k, name]) => { const s = p.status[k]; return <tr key={k}><td className="font-label text-label-lg">{name}</td><td>{s?.attempt_at ? ago(s.attempt_at, now) : 'Not yet'}</td><td>{s?.ok_at ? ago(s.ok_at, now) : 'Not yet'}</td><td>{s?.error ? <span className="text-light-error">{s.error}</span> : 'None'}</td></tr>; })}</Table>
        <p className="font-body text-body-sm text-light-on-surface-variant">When a pull fails, the last copy stays on the map with its time.</p>
        <p className="font-body text-body-md">Areas: <strong>{p.nws_areas.join(', ') || 'none'}</strong>. Stations: <strong>{p.stations.join(', ') || 'none'}</strong>.{p.updated_at && ` Set ${full(p.updated_at)}${p.updated_by ? ` by ${person(p.updated_by)}` : ''}.`}</p>
        {can('weather.import') && <Button className="self-start" icon="edit" onClick={() => setEditing(true)}>Change areas and stations</Button>}
        {editing && <Places p={p} onClose={() => setEditing(false)} />}
      </>}</Loaded>
    </Card>
  );
}

function Places({ p, onClose }: { p: Schemas['WeatherPull']; onClose: () => void }) {
  const [a, setA] = useState(p.nws_areas.join(', ')), [s, setS] = useState(p.stations.join(', '));
  const areas = codes(a, /^[A-Z]{2}$/), stations = codes(s, /^[A-Z0-9]{3,5}$/);
  const save = useSend(() => apiSend('PUT', '/weather-pull', { nws_areas: areas.all, stations: stations.all }), ['/weather-pull'], onClose);
  const wrong = areas.bad.length ? `Not a two-letter area code: ${areas.bad.join(', ')}` : areas.all.length > 20 ? 'At most 20 areas.' : stations.bad.length ? `Not a station id: ${stations.bad.join(', ')}` : stations.all.length > 50 ? 'At most 50 stations.' : null;
  return (
    <Confirm title="Areas and stations" icon="cloud_download" action="Save" m={save} disabled={!!wrong} onRun={() => save.mutate(undefined)} onClose={onClose}>
      <Field label="NWS areas" hint="Two-letter state or marine codes, up to 20."><Input value={a} onChange={(e) => setA(e.target.value)} placeholder="KS, MO" /></Field>
      <Field label="Observation stations" hint="Station ids, up to 50."><Input value={s} onChange={(e) => setS(e.target.value)} placeholder="KICT, KMCI" /></Field>
      {wrong && <p role="alert" className="font-body text-body-md text-light-error">{wrong}</p>}
    </Confirm>
  );
}

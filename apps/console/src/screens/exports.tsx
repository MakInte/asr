import { useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { download, isProblem, useGet, useSend } from '../api/hooks.ts';
import { usePeople } from '../api/people.ts';
import { useApp } from '../app.tsx';
import { count, full } from '../lib/format.ts';
import { BoxPicker } from '../ui/box-picker.tsx';
import { Confirm, CopyLine, Field, fromLocal, shortDate, Table, toLocal } from '../ui/forms.tsx';
import { Badge, Button, Card, CardHeader, Dialog, ErrorNote, Input, Loaded, Select } from '../ui/kit.tsx';
import { Page } from '../ui/shell.tsx';

export const LAYERS = [
  { id: 'faults', name: 'Faults', needs: 'fault.read', time: true, storm: true }, { id: 'reports', name: 'Reports', needs: 'report.read', time: true, storm: false },
  { id: 'assets', name: 'Assets', needs: 'asset.read', time: false, storm: false }, { id: 'critical_loads', name: 'Critical loads', needs: 'critical_load.read', time: false, storm: false },
  { id: 'patrol_zones', name: 'Patrol zones', needs: 'patrol.read', time: true, storm: true },
] as const;
const FORMATS = [['csv', 'Spreadsheet (CSV)'], ['geojson', 'GeoJSON'], ['kml', 'Google Earth (KML)'], ['shapefile', 'Shapefile (ZIP)'], ['gpx', 'GPX, for a GPS unit']] as const;
const DAY = 86_400_000;

/** Only what is set, since the server refuses a filter the layer doesn't have. */
export const exportPath = (layer: string, q: Record<string, string | null | undefined>) => `/exports/${layer}?${new URLSearchParams(Object.entries(q).filter((e): e is [string, string] => !!e[1]))}`;
/** What is wrong with a trail's window, or nothing. */
export const windowProblem = (from: string, to: string) => { const ms = Date.parse(to) - Date.parse(from); return !(ms > 0) ? 'The end must be after the start.' : ms > 7 * DAY ? 'Trails cover at most 7 days at a time.' : null; };

export default function ExportsScreen() {
  const { can, me } = useApp();
  return (
    <Page title="Exports and GIS">
      <div className="grid lg:grid-cols-2 gap-gutter-md items-start">
        <LayerExport />
        {can('trail.export') && !me.territories?.length && <TrailExport />}
      </div>
      {can('gis_key.manage') && <GisKeys />}
    </Page>
  );
}

function useExport() {
  const m = useSend(({ path, name }: { path: string; name: string }) => download(path, name), []);
  const h = m.data?.headers, cols = h?.get('X-Export-Columns')?.split(',');
  const note = <>
    {m.data && <p role="status" className="font-body text-body-sm rounded bg-success-container text-on-success-container p-gutter-sm">Saved {m.data.name}{h?.get('X-Export-Rows') && `: ${count(Number(h.get('X-Export-Rows')))} rows`}.{cols && ` Columns included: ${cols.join(', ')}. Columns your role can’t read are left out.`}</p>}
    <ErrorNote error={isProblem(m.error, 'export_too_large') ? new Error(`That is more than one file holds. ${m.error.detail ?? ''}`) : m.error} />
  </>;
  return { m, note };
}
const FormatField = ({ value, onChange }: { value: string; onChange: (v: string) => void }) => <Field label="Format"><Select value={value} onChange={(e) => onChange(e.target.value)}>{FORMATS.map(([v, n]) => <option key={v} value={v}>{n}</option>)}</Select></Field>;
function AreaField({ box, onBox }: { box: string; onBox: (box: string) => void }) {
  const [open, setOpen] = useState(false);
  return (
    <div className="flex items-center gap-gutter-sm font-body text-body-md">
      <Button small icon="map" onClick={() => setOpen(true)}>{box ? 'Change the area' : 'Only one area'}</Button>{box ? <Button small onClick={() => onBox('')}>Everywhere</Button> : 'Everywhere'}
      {open && <BoxPicker value={box} onPick={onBox} onClose={() => setOpen(false)} />}
    </div>
  );
}

function LayerExport() {
  const { can, storms } = useApp();
  const mine = LAYERS.filter((l) => can(l.needs));
  const [id, setId] = useState<string>(mine[0]?.id ?? 'faults'), [format, setFormat] = useState('csv'), [storm, setStorm] = useState(''), [from, setFrom] = useState(''), [to, setTo] = useState(''), [box, setBox] = useState('');
  const l = LAYERS.find((x) => x.id === id)!, { m, note } = useExport();
  const bad = l.time && from && to && Date.parse(to) <= Date.parse(from);
  return (
    <Card label="Export a layer">
      <CardHeader title="Export a layer" icon="cloud_download" />
      <div className="grid sm:grid-cols-2 gap-gutter-md">
        <Field label="Layer"><Select value={id} onChange={(e) => setId(e.target.value)}>{mine.map((x) => <option key={x.id} value={x.id}>{x.name}</option>)}</Select></Field>
        <FormatField value={format} onChange={setFormat} />
        {l.storm && <Field label="Storm event" hint="Exercises are left out unless you choose one." className="sm:col-span-2"><Select value={storm} onChange={(e) => setStorm(e.target.value)}><option value="">All real storms, and none</option>{storms.map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}</Select></Field>}
        {l.time && <><Field label="From"><Input type="datetime-local" value={from} onChange={(e) => setFrom(e.target.value)} /></Field><Field label="To"><Input type="datetime-local" value={to} onChange={(e) => setTo(e.target.value)} /></Field></>}
      </div>
      <AreaField box={box} onBox={setBox} />
      {format === 'gpx' && <p className="font-body text-body-sm text-light-on-surface-variant">Points become waypoints and lines become tracks. Rows with no place are left out.</p>}
      {bad && <p role="alert" className="font-body text-body-md text-light-error">The end must be after the start.</p>}
      {note}
      <Button kind="primary" icon="download" className="self-start" disabled={m.isPending || !!bad} onClick={() => m.mutate({ path: exportPath(id, { format, storm_event_id: l.storm ? storm : '', from: l.time ? fromLocal(from) : '', to: l.time ? fromLocal(to) : '', bbox: box }), name: `${id}.${format}` })}>{m.isPending ? 'Preparing…' : 'Download'}</Button>
      <p className="font-body text-body-sm text-light-on-surface-variant">Each download is recorded with your name.</p>
    </Card>
  );
}

function TrailExport() {
  const people = useGet('/users');
  const [now] = useState(() => Date.now());
  const [format, setFormat] = useState('gpx'), [from, setFrom] = useState(toLocal(now - DAY)), [to, setTo] = useState(toLocal(now)), [user, setUser] = useState(''), [box, setBox] = useState('');
  const { m, note } = useExport(), bad = windowProblem(from, to);
  return (
    <Card label="Export trails">
      <CardHeader title="Export trails" icon="polyline" />
      <p className="rounded bg-warning-container text-on-warning-container p-gutter-sm font-body text-body-md">Trails show where people were. This download is recorded.</p>
      <div className="grid sm:grid-cols-2 gap-gutter-md">
        <Field label="From"><Input type="datetime-local" required value={from} onChange={(e) => setFrom(e.target.value)} /></Field><Field label="To"><Input type="datetime-local" required value={to} onChange={(e) => setTo(e.target.value)} /></Field>
        <Field label="Person"><Select value={user} onChange={(e) => setUser(e.target.value)}><option value="">Everyone</option>{(people.data?.users ?? []).map((u) => <option key={u.id} value={u.id}>{u.display_name ?? u.id}</option>)}</Select></Field>
        <FormatField value={format} onChange={setFormat} />
      </div>
      <AreaField box={box} onBox={setBox} />
      <p className="font-body text-body-sm text-light-on-surface-variant">A trail holds only the minutes before each urgent report, unless your organization uploads whole shifts. GPX gives one track per phone; the other formats give one point per fix.</p>
      {bad && <p role="alert" className="font-body text-body-md text-light-error">{bad}</p>}
      {note}
      <Button kind="primary" icon="download" className="self-start" disabled={m.isPending || !!bad} onClick={() => m.mutate({ path: exportPath('trails', { format, from: fromLocal(from), to: fromLocal(to), user_id: user, bbox: box }), name: `trails.${format}` })}>{m.isPending ? 'Preparing…' : 'Download trails'}</Button>
    </Card>
  );
}

type Key = Schemas['GisKey'];
function GisKeys() {
  const { can, me, now } = useApp();
  const keys = useGet('/gis-keys'), person = usePeople(), all = can('gis_key.manage_all');
  const [making, setMaking] = useState(false), [ending, setEnding] = useState<Key | null>(null);
  const revoke = useSend((k: Key) => apiSend('DELETE', `/gis-keys/${k.id}`), ['/gis-keys'], () => setEnding(null));
  const state = (k: Key) => (k.revoked_at ? 'Revoked' : Date.parse(k.expires_at) <= now ? 'Expired' : 'Live');
  return (
    <Card label="GIS keys">
      <CardHeader title="GIS keys" icon="key" right={<Button small kind="secondary" icon="add" onClick={() => setMaking(true)}>New key</Button>} />
      <p className="font-body text-body-md text-light-on-surface-variant">A key lets ArcGIS or QGIS read these layers with your role. It only reads. You can have 10 live keys.</p>
      <Loaded query={keys} what="GIS keys">{({ keys: list }) => (
        <Table label="GIS key list" head={['Name', ...(all ? ['Owner'] : []), 'Starts with', 'State', 'Made', 'Expires', 'Last used', '']} empty={!list.length && 'No keys yet.'}>{list.map((k) => (
          <tr key={k.id}><td className="font-label text-label-lg">{k.name}</td>{all && <td>{k.user_id === me.user.id ? 'You' : person(k.user_id)}</td>}<td className="font-mono text-mono-md">{k.prefix}…</td>
            <td><Badge tone={state(k) === 'Live' ? 'success' : 'info'}>{state(k)}</Badge></td><td>{shortDate(k.created_at)}</td><td>{shortDate(k.expires_at)}</td><td>{k.last_used_at ? full(k.last_used_at) : 'Never'}</td>
            <td>{state(k) === 'Live' && <Button small onClick={() => setEnding(k)}>Revoke</Button>}</td></tr>))}</Table>)}</Loaded>
      {making && <NewKey onClose={() => setMaking(false)} />}
      {ending && <Confirm title={`Revoke ${ending.name}?`} icon="key" action="Revoke" m={revoke} onRun={() => revoke.mutate(ending)} onClose={() => setEnding(null)}><p className="font-body text-body-md">Maps that use this key stop loading at once. This can’t be undone; make a new key instead.</p></Confirm>}
    </Card>
  );
}

function NewKey({ onClose }: { onClose: () => void }) {
  const [name, setName] = useState(''), [days, setDays] = useState('90');
  const make = useSend(() => apiSend<Key & { key: string }>('POST', '/gis-keys', { name: name.trim(), expires_in_days: Number(days) }), ['/gis-keys']);
  const n = Number(days), url = `${location.origin}/api/v1/ogc`;
  if (make.data) return (
    <Dialog title="Your new GIS key" icon="key" onClose={onClose} footer={<Button kind="primary" onClick={onClose}>I’ve saved it</Button>}>
      <p className="rounded bg-warning-container text-on-warning-container p-gutter-sm font-body text-body-md">Copy the key now. You won’t see it again.</p>
      <CopyLine label="Key" text={make.data.key} />
      <p className="font-label text-label-lg">Address</p><CopyLine label="Address" text={url} />
      <p className="font-body text-body-md"><strong>QGIS:</strong> Layer → Add Layer → Add WFS / OGC API - Features Layer. Make a new connection with this address and Basic authentication: any user name, and the key as the password.</p>
      <p className="font-body text-body-md"><strong>ArcGIS Pro:</strong> Insert → Connections → Server → New OGC API Server, with the same address, user name and password.</p>
    </Dialog>
  );
  return (
    <Confirm title="New GIS key" icon="key" action="Make the key" m={{ isPending: make.isPending, error: isProblem(make.error, 'too_many_keys') ? new Error('You have 10 live keys. Revoke one first.') : make.error }} disabled={!name.trim() || !(Number.isInteger(n) && n >= 1 && n <= 365)} onRun={() => make.mutate(undefined)} onClose={onClose}>
      <Field label="Name" hint="Where it is used, so you know which to revoke."><Input autoFocus maxLength={100} value={name} onChange={(e) => setName(e.target.value)} placeholder="QGIS on the planning desk" /></Field>
      <Field label="Days until it expires (1 to 365)"><Input type="number" min={1} max={365} value={days} onChange={(e) => setDays(e.target.value)} /></Field>
    </Confirm>
  );
}

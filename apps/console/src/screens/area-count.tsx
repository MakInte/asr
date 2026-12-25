// Counting the faults inside an area drawn on the map (§7.1).
import { useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { save, useSend } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { csv } from '../lib/csv.ts';
import { count, faultName, STATUS_LABEL, words } from '../lib/format.ts';
import type { LonLat } from '../map/map-view.tsx';
import { stampText, Table } from '../ui/forms.tsx';
import { Button, Dialog, ErrorNote, Select } from '../ui/kit.tsx';

export type Inside = Schemas['FaultSummaryForPolygon'];
const MOST = 1000;

export function DrawArea({ points, set, onCounted }: { points: LonLat[]; set: (p: LonLat[] | null) => void; onCounted: (r: Inside, storm: string | null) => void }) {
  const { storm } = useApp(), [scope, setScope] = useState<'storm' | 'all'>('storm'), one = scope === 'storm' && storm;
  const m = useSend(() => apiSend<Inside>('POST', '/fault-summaries/area', { area: { type: 'Polygon', coordinates: [[...points, points[0]!]] }, ...(one ? { storm_event_id: one.id } : {}), limit: MOST }), [], (r) => onCounted(r, one ? one.name : null));
  return (
    <div className="mx-gutter-lg mt-gutter-sm px-gutter-md py-gutter-xs rounded border border-light-secondary bg-light-secondary-container text-light-on-secondary-container flex flex-wrap items-center gap-gutter-sm font-body text-body-md">
      <span role="status" className="flex-1">Click the map at each corner of the area. {points.length} {points.length === 1 ? 'corner' : 'corners'} so far; at least 3 are needed.</span>
      {storm && <Select aria-label="Faults to count" value={scope} onChange={(e) => setScope(e.target.value as typeof scope)}><option value="storm">{storm.name} only</option><option value="all">Any time</option></Select>}
      <Button small disabled={!points.length} onClick={() => set(points.slice(0, -1))}>Undo corner</Button><Button small onClick={() => set(null)}>Cancel</Button>
      <Button small kind="secondary" disabled={points.length < 3 || m.isPending} onClick={() => m.mutate(undefined)}>Count faults</Button>
      <ErrorNote error={m.error} />
    </div>
  );
}

export function AreaDialog({ r, storm, onClose, onFault }: { r: Inside; storm: string | null; onClose: () => void; onFault: (id: string) => void }) {
  const { hazardName } = useApp();
  const list = (o: Record<string, number>, name: (k: string) => string) => Object.entries(o).filter(([, n]) => n > 0).map(([k, n]) => `${n} ${name(k).toLowerCase()}`).join(', ');
  const out = () => save(new Blob([csv([['Fault', 'Hazard', 'Severity', 'Status', 'Filed at', 'Longitude', 'Latitude'], ...r.faults.map((f) => [f.id, hazardName(f.hazard_type), f.severity, f.status, f.created_at, f.lon, f.lat])])], { type: 'text/csv' }), 'faults-in-area.csv');
  return (
    <Dialog wide title={`${count(r.total)} ${r.total === 1 ? 'fault' : 'faults'} in this area`} icon="polyline" sub={storm ?? 'Any time, storm or not'} onClose={onClose}
      footer={<><Button onClick={onClose}>Close</Button><Button kind="secondary" icon="download" disabled={!r.faults.length} onClick={out}>Export these</Button></>}>
      {r.total > 0 && <p className="font-body text-body-md">By severity: {list(r.by_severity, words)}. By status: {list(r.by_status, (k) => STATUS_LABEL[k as keyof typeof STATUS_LABEL] ?? words(k))}. Duplicates are left out.</p>}
      <div className="max-h-[45vh] overflow-y-auto"><Table label="Faults in this area" head={['Fault', 'Hazard', 'Severity', 'Status', 'Filed']} empty={!r.faults.length && 'No fault was filed here.'}>{r.faults.slice(0, 200).map((f) => <tr key={f.id}><td><button type="button" onClick={() => onFault(f.id)} className="font-mono text-mono-sm text-light-secondary underline">{faultName(f.id)}</button></td><td>{hazardName(f.hazard_type)}</td><td>{words(f.severity)}</td><td>{STATUS_LABEL[f.status as keyof typeof STATUS_LABEL] ?? words(f.status)}</td><td>{stampText(f.created_at)}</td></tr>)}</Table></div>
      {r.faults.length > 200 && <p className="font-body text-body-sm text-light-on-surface-variant">The newest 200 are listed here.</p>}
      {r.truncated && <p className="rounded bg-warning-container text-on-warning-container p-gutter-sm font-body text-body-md">The export has the newest {count(r.faults.length)} of {count(r.total)}. Draw a smaller area for the rest.</p>}
    </Dialog>
  );
}

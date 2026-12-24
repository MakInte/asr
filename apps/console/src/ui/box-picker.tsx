import { useMemo, useState } from 'react';
import { useGet } from '../api/hooks.ts';
import { useApp } from '../app.tsx';
import { boundsOf, MapView, type LonLat } from '../map/map-view.tsx';
import { Button, Dialog } from './kit.tsx';

/** min_lon,min_lat,max_lon,max_lat from two opposite corners. */
export const boxOf = (a: LonLat, b: LonLat) => [Math.min(a[0], b[0]), Math.min(a[1], b[1]), Math.max(a[0], b[0]), Math.max(a[1], b[1])].map((n) => n.toFixed(5)).join(',');
const ring = (box: string): GeoJSON.Feature[] => { const [w, s, e, n] = box.split(',').map(Number) as [number, number, number, number]; return [{ type: 'Feature', properties: {}, geometry: { type: 'Polygon', coordinates: [[[w, s], [e, s], [e, n], [w, n], [w, s]]] } }]; };

export function BoxPicker({ value, onPick, onClose }: { value: string; onPick: (box: string) => void; onClose: () => void }) {
  const { storm } = useApp();
  // With no area yet, start where the storm's faults are.
  const queue = useGet('/queue', { query: { storm_event_id: storm?.id, limit: 200 }, enabled: !value });
  const start = useMemo(() => boundsOf((queue.data?.flags ?? []).map((f) => f.point.coordinates)), [!queue.data]);
  const [first, setFirst] = useState<LonLat | null>(null);
  const [box, setBox] = useState(value);
  const [w, s, e, n] = value.split(',').map(Number);
  return (
    <Dialog title="Choose a map area" icon="map" sub={first ? 'Now click the opposite corner' : 'Click two opposite corners'} wide onClose={onClose}
      footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" disabled={!box || !!first} onClick={() => { onPick(box); onClose(); }}>Use this area</Button></>}>
      <MapView label="Area map" className="h-[50vh] rounded border border-light-outline-variant" on={{ feeders: true }} crosshair bounds={value ? [w!, s!, e!, n!] : start}
        data={{ draw: first ? [{ type: 'Feature', properties: {}, geometry: { type: 'Point', coordinates: first } }] : box ? ring(box) : [] }}
        onClick={(at) => { if (first) { setBox(boxOf(first, at)); setFirst(null); } else { setBox(''); setFirst(at); } }} />
    </Dialog>
  );
}

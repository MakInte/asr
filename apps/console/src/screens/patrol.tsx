import { useEffect, useMemo, useRef, useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { useCrews } from '../api/crews.ts';
import { useGet, useSend } from '../api/hooks.ts';
import { usePeople } from '../api/people.ts';
import { useApp } from '../app.tsx';
import { alertName, clock, duration, zoneName } from '../lib/format.ts';
import { boundsOf, MapView, type LonLat, type MapHandle, type MarkerSpec } from '../map/map-view.tsx';
import { centerOf, ringOf } from '../map/shapes.ts';
import { Badge, Button, Card, CardHeader, cx, ErrorNote, Input, Loaded, Mono, NoData, Segments, Select } from '../ui/kit.tsx';
import { CrewPin, Diamond, Tag, Triangle } from '../ui/map-pins.tsx';
import { Banners, Header } from '../ui/shell.tsx';

type Zone = Schemas['PatrolZone'];
type Alert = Schemas['CrewAlert'];
const ZONES = ['/patrol-zones', '/storm-events'];
const PAD = { top: 100, right: 340, bottom: 40, left: 340 };
const mark = (a: Alert) => (a.alert_type === 'roadblock' ? <Triangle className="text-light-primary" /> : <Diamond className="text-light-tertiary">~</Diamond>);

export default function PatrolScreen() {
  const { storm, can } = useApp();
  const { views } = useCrews();
  const person = usePeople();
  const map = useRef<MapHandle>(null);
  const [draw, setDraw] = useState<LonLat[] | null>(null);
  const [tab, setTab] = useState<'all' | 'roadblock' | 'flooding'>('all');
  const [now, setNow] = useState(Date.now());
  useEffect(() => { const t = setInterval(() => setNow(Date.now()), 30_000); return () => clearInterval(t); }, []);
  const zones = useGet('/patrol-zones', { query: { storm_event_id: storm?.id }, enabled: !!storm, refetchMs: 60_000 });
  const alerts = useGet('/crew-alerts', { query: storm ? { storm_event_id: storm.id } : {}, refetchMs: 60_000 });
  const live = (zones.data?.zones ?? []).filter((z) => z.status !== 'closed');
  const active = (alerts.data?.alerts ?? []).filter((a) => a.status === 'active' && Date.parse(a.expires_at) > now);
  const shown = active.filter((a) => tab === 'all' || a.alert_type === tab);
  const [swept, setSwept] = useState<Record<string, number | null>>({});
  const crewName = (id: string | null) => views.find((v) => v.crew.id === id)?.crew.name ?? null;

  const data = useMemo(() => ({
    zones: live.map((z) => ({ type: 'Feature' as const, properties: { tone: z.crew_id ? (z.status === 'patrolled' ? 'blue' : 'teal') : 'amber' }, geometry: z.geometry as unknown as GeoJSON.Geometry })),
    draw: draw?.length ? [
      ...draw.map((c) => ({ type: 'Feature' as const, properties: {}, geometry: { type: 'Point' as const, coordinates: c } })),
      ...(draw.length > 1 ? [{ type: 'Feature' as const, properties: {}, geometry: draw.length > 2 ? { type: 'Polygon' as const, coordinates: [[...draw, draw[0]!]] } : { type: 'LineString' as const, coordinates: draw } }] : []),
    ] : [],
  }), [zones.data, draw]);
  const markers: MarkerSpec[] = [
    ...live.flatMap((z) => { const at = centerOf(z.geometry); return at ? [{ id: z.id, at, node: <Tag tone={z.crew_id ? 'text-light-secondary' : 'text-warning'}>{z.name.toUpperCase()} · {crewName(z.crew_id)?.toUpperCase() ?? 'UNASSIGNED'}{swept[z.id] != null && ` (${Math.round(swept[z.id]! * 100)}%)`}</Tag> }] : []; }),
    ...views.filter((v) => v.place).map((v) => ({ id: v.crew.id, at: [v.place!.lon, v.place!.lat] as LonLat, node: <CrewPin view={v} /> })),
    ...active.map((a) => ({ id: a.id, at: a.point.coordinates as LonLat, front: true, node: <span role="img" aria-label={`${a.alert_type === 'roadblock' ? 'Roadblock' : 'Flooding'} ${alertName(a.id)}`} className="relative block">{mark(a)}<span className="absolute left-full top-1/2 -translate-y-1/2 ml-gutter-xs"><Tag tone={a.alert_type === 'roadblock' ? 'text-light-primary' : 'text-light-tertiary'}>{alertName(a.id)} {a.alert_type.toUpperCase()}</Tag></span></span> })),
  ];
  const bounds = useMemo(() => boundsOf([...live.flatMap((z) => ringOf(z.geometry)), ...active.map((a) => a.point.coordinates)]), [zones.data, alerts.data]);
  const wide = typeof matchMedia !== 'undefined' && matchMedia('(min-width: 1024px)').matches;
  const chip = 'px-gutter-sm py-gutter-xs rounded bg-light-surface-container-low border border-light-outline-variant font-label text-label-lg';

  return (
    <div className="relative min-h-screen lg:h-screen lg:overflow-hidden flex flex-col bg-light-surface">
      <div className="relative z-20">
        <Header title="Patrol & Hazards" right={<>
          <span className={chip}>PATROL ZONES <span className="font-mono text-mono-md text-light-secondary ml-gutter-xs">{live.length}</span></span>
          <span className={chip}>ACTIVE ALERTS <span className="font-mono text-mono-md text-light-primary ml-gutter-xs">{active.length}</span></span>
        </>} />
        <Banners />
      </div>
      <MapView handle={map} label="Patrol map" className="h-[55vh] lg:h-auto lg:!absolute lg:inset-0 mt-gutter-md lg:mt-0" data={data} on={{ zones: true, feeders: true }} markers={markers} bounds={bounds} fitKey={storm?.id ?? 'none'} padding={wide ? PAD : undefined}
        crosshair={!!draw} onClick={(at) => setDraw((d) => (d ? [...d, at] : d))} />
      <main className="relative z-10 flex-1 min-h-0 p-gutter-lg flex flex-col lg:flex-row lg:justify-between gap-gutter-md lg:pointer-events-none [&>*]:pointer-events-auto">
        <div className="lg:w-[320px] shrink-0 lg:max-h-full lg:overflow-y-auto lg:self-start flex flex-col gap-gutter-md">
          <Card label="Patrol zones">
            <CardHeader title="Patrol Zones" icon="polyline" tone="text-light-secondary" right={can('patrol.manage') && storm && !draw && <Button small onClick={() => setDraw([])}>+ Draw Zone</Button>} />
            {draw && storm && <DrawZone storm={storm.id} points={draw} set={setDraw} />}
            {!storm ? <NoData>Start a storm event to plan patrols.</NoData> : <Loaded query={zones} what="patrol zones">{() => <>
              {live.map((z) => <ZoneCard key={z.id} z={z} onShare={(s) => setSwept((m) => (m[z.id] === s ? m : { ...m, [z.id]: s }))} onPick={() => { const b = boundsOf(ringOf(z.geometry)); if (b) map.current?.fit(b); }} />)}
              {!live.length && !draw && <p className="font-body text-body-sm text-light-on-surface-variant">No patrol zones yet.</p>}</>}</Loaded>}
          </Card>
        </div>
        <div className="lg:w-[320px] shrink-0 lg:max-h-full lg:overflow-y-auto lg:self-start">
          <Card label="Hazard alerts">
            <CardHeader title="Hazard Alerts" icon="warning" right={`${active.length} ACTIVE`} />
            <Segments label="Alert type" value={tab} onChange={setTab} options={[['all', 'All'], ['roadblock', 'Roadblock'], ['flooding', 'Flooding']]} />
            <Loaded query={alerts} what="alerts">{() => <>{shown.map((a) => <AlertCard key={a.id} a={a} now={now} who={person(a.created_by)} onPick={() => map.current?.flyTo(a.point.coordinates as LonLat, 15)} />)}{!shown.length && <p className="font-body text-body-sm text-light-on-surface-variant">Nothing reported.</p>}</>}</Loaded>
          </Card>
        </div>
      </main>
    </div>
  );
}

function CrewSelect({ label, value, onChange, none }: { label: string; value: string; onChange: (id: string) => void; none: string }) {
  const { views } = useCrews();
  return <Select aria-label={label} value={value} onChange={(e) => onChange(e.target.value)} className="flex-1 min-w-0 !text-body-sm !py-gutter-xs"><option value="">{none}</option>{views.map((v) => <option key={v.crew.id} value={v.crew.id}>{v.crew.name}</option>)}</Select>;
}

function ZoneCard({ z, onPick, onShare }: { z: Zone; onPick: () => void; onShare: (s: number | null) => void }) {
  const { can } = useApp();
  const { views } = useCrews();
  const cover = useGet('/patrol-zones/{zone_id}/coverage', { params: { zone_id: z.id }, enabled: !!z.crew_id, refetchMs: 60_000 });
  const share = cover.data?.share ?? null;
  useEffect(() => { onShare(share); }, [share]);
  const [pick, setPick] = useState('');
  const [edit, setEdit] = useState(false);
  const save = useSend((body: Record<string, unknown>) => apiSend('PATCH', `/patrol-zones/${z.id}`, body, { ifMatch: z.version }), ZONES, () => setEdit(false));
  const crew = views.find((v) => v.crew.id === z.crew_id)?.crew.name;
  const free = !z.crew_id;
  return (
    <section aria-label={z.name} className={cx('rounded border p-gutter-sm flex flex-col gap-gutter-xs bg-light-surface-container-low', free ? 'border-warning' : 'border-light-outline-variant')}>
      <div className="flex items-center justify-between gap-gutter-sm"><button type="button" onClick={onPick} className="text-left font-title text-title-md hover:underline min-w-0 truncate">{z.name}</button>{free ? <Badge tone="warning">Unassigned</Badge> : <Mono className="text-light-secondary" title={cover.data?.note ?? undefined}>{share == null ? '—' : `${Math.round(share * 100)}% SWEPT`}</Mono>}</div>
      {!free && <><div className="h-1.5 rounded-sm bg-light-surface-container-high overflow-hidden"><svg aria-hidden="true" width="100%" height="100%"><rect width={`${(share ?? 0) * 100}%`} height="100%" className="fill-light-secondary" /></svg></div>
        <p className="font-body text-body-sm">Assigned: <strong>{crew ?? 'a crew'}</strong> · {zoneName(z.id)}</p>{cover.data?.note && <p className="font-body text-body-sm text-light-on-surface-variant">{cover.data.note}</p>}</>}
      {can('patrol.manage') && (free || edit ? <div className="flex gap-gutter-xs"><CrewSelect label={`Crew for ${z.name}`} value={pick} onChange={setPick} none={edit ? 'No crew' : 'Choose a crew…'} /><Button small kind="secondary" disabled={save.isPending || (free && !pick)} onClick={() => save.mutate(pick ? { crew_id: pick } : { clear_crew: true })}>{edit ? 'Save' : 'Assign'}</Button></div>
        : <div className="flex gap-gutter-xs"><Button small onClick={() => { setPick(z.crew_id ?? ''); setEdit(true); }}>Reassign</Button>{z.status !== 'patrolled' && <Button small disabled={save.isPending} onClick={() => save.mutate({ status: 'patrolled' })}>Mark patrolled</Button>}<Button small disabled={save.isPending} onClick={() => save.mutate({ status: 'closed' })}>Close zone</Button></div>)}
      <ErrorNote error={save.error} />
    </section>
  );
}

function DrawZone({ storm, points, set }: { storm: string; points: LonLat[]; set: (p: LonLat[] | null) => void }) {
  const [name, setName] = useState('');
  const [crew, setCrew] = useState('');
  const save = useSend(() => apiSend('POST', '/patrol-zones', { storm_event_id: storm, name: name.trim(), geometry: { type: 'Polygon', coordinates: [[...points, points[0]!]] }, crew_id: crew || null }), ZONES, () => set(null));
  return (
    <form className="rounded border border-light-tertiary p-gutter-sm flex flex-col gap-gutter-xs" onSubmit={(e) => { e.preventDefault(); save.mutate(undefined); }}>
      <p className="font-body text-body-sm">Click the map at each corner. {points.length} {points.length === 1 ? 'corner' : 'corners'} so far; at least 3 are needed.</p>
      <Input aria-label="Zone name" placeholder="Zone name" value={name} maxLength={120} onChange={(e) => setName(e.target.value)} />
      <CrewSelect label="Crew" value={crew} onChange={setCrew} none="No crew yet" />
      <div className="flex gap-gutter-xs justify-end"><Button small type="button" onClick={() => set(null)}>Cancel</Button><Button small type="button" disabled={!points.length} onClick={() => set(points.slice(0, -1))}>Undo corner</Button><Button small kind="secondary" type="submit" disabled={points.length < 3 || !name.trim() || save.isPending}>Save zone</Button></div>
      <ErrorNote error={save.error} />
    </form>
  );
}

function AlertCard({ a, now, who, onPick }: { a: Alert; now: number; who: string; onPick: () => void }) {
  const { can } = useApp();
  const clear = useSend(() => apiSend('POST', `/crew-alerts/${a.id}/clearance`, {}, { ifMatch: a.version }), ['/crew-alerts']);
  const road = a.alert_type === 'roadblock';
  return (
    <section aria-label={alertName(a.id)} className={cx('rounded border p-gutter-sm flex flex-col gap-gutter-xs bg-light-surface-container-low', road ? 'border-light-primary' : 'border-light-tertiary')}>
      <div className="flex items-start justify-between gap-gutter-sm"><button type="button" onClick={onPick} className="flex items-center gap-gutter-sm text-left">{mark(a)}<span><span className="block font-title text-title-md hover:underline">{road ? 'Roadblock' : 'Flooding'}</span><Mono className="whitespace-nowrap">{alertName(a.id)} · {duration((Date.parse(a.expires_at) - now) / 1000)} LEFT</Mono></span></button><Badge tone={road ? 'error' : 'blue'}>{road ? 'Blocked' : 'Flooding'}</Badge></div>
      {a.note && <p className="font-body text-body-sm">{a.note}</p>}
      <div className="flex items-center justify-between"><Mono>By {who} · {clock(a.created_at)}</Mono>{can('crew_alert.clear') && <Button small disabled={clear.isPending} onClick={() => clear.mutate(undefined)}>Mark Cleared</Button>}</div>
      <ErrorNote error={clear.error} />
    </section>
  );
}

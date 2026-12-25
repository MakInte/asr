import { useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { useCrews } from '../api/crews.ts';
import type { Schemas } from '../api/client.ts';
import { useGet, useSend } from '../api/hooks.ts';
import { FAULT_QUERIES, moveFault, usePeople } from '../api/people.ts';
import { useApp } from '../app.tsx';
import { GROUPS, grouped, onNetwork, RULE, titleOf, type Attention, type GroupBy } from '../lib/attention.ts';
import { ago, bandOf, clock, CLOSED, coords, count, distance, duration, faultName, OPEN, reportName, STATUS_LABEL, words, type Band } from '../lib/format.ts';
import { onMap, sideBySide } from '../lib/scouters.ts';
import { during, readSpan } from '../lib/span.ts';
import { Link, navigate, setQuery, useLocation } from '../lib/router.tsx';
import { boundsOf, MapView, type LonLat, type MapHandle, type MarkerSpec } from '../map/map-view.tsx';
import { NEAR } from '../map/style.ts';
import { anchorOf, locationOf, outline, reportShapes } from '../map/shapes.ts';
import { AssetChip, MoveDialog, SeverityBadge } from '../ui/fault-bits.tsx';
import { Badge, Button, Card, CardHeader, cx, ErrorNote, Icon, Loaded, Mono, NoData, Segments, Select } from '../ui/kit.tsx';
import { CrewPin, FaultPin, ScouterPin, Tag, Triangle } from '../ui/map-pins.tsx';
import { Banners, Header, LiveChip, StormSelect } from '../ui/shell.tsx';
import { AreaDialog, DrawArea, type Inside } from './area-count.tsx';
import { AssetPanel } from './asset.tsx';
import { DispatchDialog } from './dispatch.tsx';
import { DuplicateDialog, FileFaultDialog } from './fault.tsx';
import { LinksSection } from './links.tsx';
import { credit, ImageryPicker, PublicSwitches, Switch } from './map-layers.tsx';
import { MessageDialog, MessagesAbout } from './message.tsx';
import { CandidateRow } from './notify.tsx';
import { TimeStrip } from './time-strip.tsx';

type Item = Schemas['QueueItem'];
type Summary = Schemas['ReportSummary'];
type Open = { kind: 'dispatch'; fault: { id: string } } | { kind: 'duplicate' | 'cancel'; fault: Item } | { kind: 'file'; at: LonLat } | { kind: 'area'; r: Inside; storm: string | null } | null;
const GREEK = 'αβγδεζηθικλμνξοπρστυφχψω';
const PIN_LIMIT = 300;
const PAD = { top: 110, right: 370, bottom: 60, left: 330 };
const date = (iso: string | null) => (iso ? iso.slice(0, 10) : 'no date');
const waiting = (r: Summary) => r.review_state === 'machine_draft' || r.review_state === 'pending_review';

export default function OpsMap() {
  const { can, me, storm, inNetwork, hazardName, network, now } = useApp();
  const { query } = useLocation();
  const { views, ready, names, roster } = useCrews();
  const map = useRef<MapHandle>(null);
  const [territory, setTerritory] = useState('');
  const [band, setBand] = useState<'all' | Band>('all');
  const [crew, setCrew] = useState<'' | 'none' | 'silent'>('');
  const [group, setGroup] = useState<GroupBy>('');
  const [closed, showClosed] = useState(false);
  const [on, setOn] = useState({ feeders: true, crews: true, reports: true, clouds: true, critical: true, prisons: false, customers: false, density: false, estimate: false, history: false, scouters: me.roles.includes('dispatcher') || !!query.get('scouter') });
  const [imagery, setImagery] = useState<string[]>([]), [timeline, showTimeline] = useState(!!query.get('time'));
  const [weatherOff, setWeatherOff] = useState<Record<string, boolean>>({});
  const [placing, place] = useState(false), [area, setArea] = useState<LonLat[] | null>(null);
  const [open, setOpen] = useState<Open>(null);
  useEffect(() => { document.title = 'Ops Map · Rscribe'; }, []);

  const scope = storm ? { storm_event_id: storm.id } : {};
  const queue = useGet('/queue', { query: { ...scope, territory_id: territory || undefined, status: closed ? [...OPEN, ...CLOSED] : undefined, crew: crew || undefined, limit: 500 }, enabled: can('triage.read'), keep: true });
  // Time passing alone puts things on this list, and nothing announces that: ask every minute.
  const attention = useGet('/attention', { query: { ...scope, territory_id: territory || undefined }, enabled: can('triage.read'), keep: true, refetchMs: 60_000 });
  const reports = useGet('/reports', { query: { ...scope, limit: 200 }, enabled: can('report.read'), keep: true });
  const areas = useGet('/fault-summaries/areas', { query: { by: 'territory', ...scope }, enabled: can('summary.read') });
  const layers = useGet('/layers', { enabled: can('layer.read') });

  const all = useMemo(() => (queue.data?.flags ?? []).filter((f) => inNetwork(f.hazard_type)), [queue.data, inNetwork]);
  const time = query.get('time'), span = useMemo(() => readSpan(time), [time]);
  const rows = all.filter((f) => (band === 'all' || bandOf(f.severity) === band) && during(f.created_at, span));
  const everyReport = reports.data?.reports ?? [], list = useMemo(() => everyReport.filter((r) => during(r.created_at, span)), [reports.data, span]);
  // A link (from search, say) may name a fault this queue leaves out: closed, filtered away or of another storm.
  const wanted = query.get('fault'), listed = (queue.data?.flags ?? []).find((f) => f.id === wanted);
  const other = useGet('/queue', { query: { flag_id: wanted ?? undefined }, enabled: can('triage.read') && !!wanted && !!queue.data && !listed });
  const linked = wanted && !listed ? other.data?.flags.find((f) => f.id === wanted) : undefined;
  const selected = listed ?? linked ?? null;
  useEffect(() => { if (linked) map.current?.flyTo(linked.point.coordinates as LonLat, 13); }, [linked?.id]);
  const pick = (f: Item | null) => { setQuery({ fault: f?.id ?? null, asset: null }); if (f) map.current?.flyTo(f.point.coordinates as LonLat, 13); };

  const alerts = onNetwork(attention.data?.items ?? [], inNetwork);
  /** Shows an alert's fault in the queue and on the map, whatever the filters were hiding. */
  const show = (i: Attention, id: string) => {
    setCrew(''); setBand('all'); setQuery({ fault: id });
    const at = i.faults.map((f) => f.point.coordinates as LonLat), box = i.rule === 'fault_cluster' ? boundsOf(at) : null;
    if (box) map.current?.fit(box); else map.current?.flyTo(i.faults.find((f) => f.id === id)!.point.coordinates as LonLat, 13);
  };

  const asset = query.get('asset');
  const plotted = list.filter((r) => r.review_state !== 'withdrawn');
  const shapes = useMemo(() => reportShapes(on.reports ? plotted : []), [list, on.reports]);
  const drawn = useMemo(() => ({ ...shapes, draw: outline(area ?? []) }), [shapes, area]);
  const clouds = plotted.filter((r) => locationOf(r)?.verdict === 'cloud');
  const cloudName = new Map(clouds.map((r, i) => [r.id, `Cloud ${GREEK[i % GREEK.length]}`]));
  const loose = list.filter((r) => r.review_state === 'withdrawn' || locationOf(r)?.verdict === 'unresolved' || !r.location);
  const faultOf = (r: Summary) => (queue.data?.flags ?? []).find((f) => f.report_id === r.id && !CLOSED.includes(f.status)) ?? null;
  const weather = (layers.data?.layers ?? []).filter((l) => l.group === 'weather' && (!l.storm_event_id || l.storm_event_id === storm?.id) && (!l.valid_to || Date.parse(l.valid_to) > now)).slice(0, 6);
  const weatherOn = weather.filter((l) => !weatherOff[l.id]).map((l) => l.id);
  const faulted = useMemo(() => [...new Set(all.filter((f) => ['reported', 'assigned', 'in_progress'].includes(f.status) && f.asset_id).map((f) => f.asset_id!))], [all]);

  const bounds = useMemo(() => {
    const pts = [...all.map((f) => f.point.coordinates as LonLat), ...everyReport.map((r) => anchorOf(locationOf(r))).filter((x): x is LonLat => !!x), ...views.filter((v) => v.place).map((v) => [v.place!.lon, v.place!.lat])];
    return queue.data && reports.data ? boundsOf(pts) : null;
  }, [all, reports.data, views]);
  const scouter = query.get('scouter'), scouters = useMemo(() => onMap(roster.data?.scouters ?? []), [roster.data]);
  const found = scouters.find((s) => s.user_id === scouter);
  useEffect(() => { if (found) map.current?.flyTo([found.position!.lon, found.position!.lat], 14); }, [found?.user_id, bounds === null]);
  const pictures = (layers.data?.layers ?? []).filter((l) => l.group === 'imagery' && ['png', 'jpg', 'webp', 'avif'].includes(l.tile_type ?? '')), shownPictures = imagery.flatMap((id) => pictures.find((l) => l.id === id) ?? []);
  const wide = matchMedia('(min-width: 1024px)').matches;

  const markers: MarkerSpec[] = [];
  if (on.crews) for (const v of views) if (v.place && v.status !== 'off') markers.push({ id: v.crew.id, at: [v.place.lon, v.place.lat], node: <CrewPin view={v} onPick={() => navigate('/crews')} /> });
  if (on.reports) for (const r of list) {
    const l = locationOf(r), at = anchorOf(l);
    if (!at || !l) continue;
    const href = `/reports/${r.id}`;
    const mark = (tone: string, text: string, icon?: ReactNode) => markers.push({ id: r.id, at, anchor: l.verdict === 'pin' ? 'left' : 'bottom', offset: l.verdict === 'pin' ? [10, -16] : [0, -4],
      node: <Link to={href} className="flex items-center gap-gutter-xs" aria-label={`Open ${reportName(r.id)}, ${text}`}>{icon}<Tag tone={tone}>{text}</Tag></Link> });
    if (r.review_state === 'withdrawn') mark('text-light-on-surface-variant', 'SCOUTER WITHDREW', <span aria-hidden="true" className="w-5 h-5 rotate-45 border border-dashed border-light-on-surface-variant bg-light-surface-container flex items-center justify-center"><span className="-rotate-45 font-mono text-mono-sm">?</span></span>);
    else if (r.urgent && waiting(r)) mark('text-light-on-error-container !bg-light-error-container', 'URGENT (UNCONFIRMED)', <Triangle className="text-light-primary" />);
    else if (l.verdict === 'cloud' && on.clouds) mark(r.severity === 'critical' ? 'text-light-primary' : 'text-light-tertiary', `${cloudName.get(r.id)!.replace('Cloud', 'CLOUD')} · 68% IN ${distance(l.radius68_m ?? 0).toUpperCase()}`);
    else if (l.verdict === 'candidates' && on.clouds) mark('text-light-tertiary', `${reportName(r.id)} · ${l.candidates?.length ?? 0} CANDIDATES`);
    else if (l.verdict === 'corridor' && on.clouds) mark('text-warning', `${reportName(r.id)} · CORRIDOR`);
  }
  const pinned = rows.slice(0, PIN_LIMIT);
  for (const f of selected && !pinned.includes(selected) ? [...pinned, selected] : pinned) markers.push({ id: f.id, at: f.point.coordinates as LonLat, front: f.id === selected?.id, node: <FaultPin fault={f} name={hazardName(f.hazard_type)} on={f.id === selected?.id} onPick={() => pick(f)} /> });

  if (on.scouters) for (const [p, side] of sideBySide(scouters.slice(0, PIN_LIMIT))) markers.push({ id: `scouter ${p.user_id}`, at: [p.position!.lon, p.position!.lat], anchor: 'bottom', offset: [side * 30, -12], front: p.user_id === scouter, node: <ScouterPin s={p} now={now} on={p.user_id === scouter} onPick={() => navigate(`/roster?person=${p.user_id}`)} /> });

  const chip = 'px-gutter-sm py-gutter-xs rounded bg-light-surface-container-low border border-light-outline-variant font-label text-label-sm text-light-on-surface-variant whitespace-nowrap';
  const located = layers.data?.layers.filter((l) => l.group === 'reference' && l.id !== 'assets') ?? [];

  return (
    <div className="relative min-h-screen lg:h-screen lg:overflow-hidden flex flex-col bg-light-surface">
      <div className="relative z-20">
        <Header title="Ops Map" right={<>
          <span className={chip} title="Reports a scouter hasn’t confirmed yet">ACTIVE REPORTS <span className="font-mono text-mono-md text-light-primary ml-gutter-xs tabular-nums">{reports.data ? everyReport.filter(waiting).length : '—'}</span></span>
          {ready !== null && <span className={chip}>CREWS READY <span className="font-mono text-mono-md text-light-secondary ml-gutter-xs tabular-nums">{ready}</span></span>}
          <Button small aria-label="Show everything on the map" title="Show everything" onClick={() => bounds && map.current?.fit(bounds)}><Icon name="my_location" className="text-title-md" /></Button>
        </>} />
        <Banners />
        {placing && <div role="status" className="mx-gutter-lg mt-gutter-sm px-gutter-md py-gutter-xs rounded border border-light-secondary bg-light-secondary-container text-light-on-secondary-container flex items-center justify-between font-body text-body-md"><span>Click the map where the fault is.</span><Button small onClick={() => place(false)}>Cancel</Button></div>}
        {timeline && can('analysis.read') && <TimeStrip span={span} set={(v) => setQuery({ time: v && v.join('~') })} shown={`${count(rows.length)} ${rows.length === 1 ? 'fault' : 'faults'} and ${count(plotted.length)} ${plotted.length === 1 ? 'report' : 'reports'} from then`} onClose={() => { showTimeline(false); setQuery({ time: null }); }} />}
        {area && <DrawArea points={area} set={setArea} onCounted={(r, name) => setOpen({ kind: 'area', r, storm: name })} />}
      </div>
      <MapView handle={map} label="Operations map" className="h-[55vh] lg:h-auto lg:!absolute lg:inset-0 mt-gutter-md lg:mt-0" markers={markers} padding={wide ? PAD : undefined} bounds={bounds} fitKey={storm?.id ?? 'none'}
        data={drawn} on={on} imagery={shownPictures} notes={[...rows.length > PIN_LIMIT ? [`Only the ${PIN_LIMIT} most urgent of ${count(rows.length)} faults are pinned. Filter the queue to see the rest.`] : [], ...shownPictures.map(credit)]} weather={weatherOn} faulted={faulted} crosshair={placing || !!area} onAsset={placing || area || !can('asset.read') ? undefined : (id) => setQuery({ asset: id, fault: null })}
        onClick={(at) => { if (area) setArea([...area, at]); else if (placing) { place(false); setOpen({ kind: 'file', at }); } }} />

      <main className="relative z-10 flex-1 min-h-0 p-gutter-lg flex flex-col lg:flex-row lg:justify-between gap-gutter-md lg:pointer-events-none [&>*]:pointer-events-auto">
        <div className="order-2 lg:order-none lg:w-[290px] shrink-0 flex flex-col gap-gutter-md lg:max-h-full lg:overflow-y-auto lg:self-start">
          {can('triage.read') && <Card label="Needs attention" className="p-gutter-md flex flex-col gap-gutter-sm shrink-0 lg:max-h-[46vh]">
            <CardHeader title="Needs Attention" icon="error" right={attention.data && <span className="px-gutter-xs rounded-sm bg-light-surface-container-low border border-light-outline-variant text-light-on-surface">{alerts.length}{attention.data.truncated && '+'}</span>} />
            <Loaded query={attention} what="what needs attention">{() => alerts.length ? <ul className="flex flex-col gap-gutter-xs lg:overflow-y-auto lg:min-h-0">
              {alerts.slice(0, 50).map((i) => <AlertRow key={i.id} i={i} onShow={(id) => show(i, id)} onDispatch={() => setOpen({ kind: 'dispatch', fault: i.faults[0]! })} />)}
              {alerts.length > 50 && <li className="font-body text-body-sm text-light-on-surface-variant">The worst 50 of {alerts.length} are listed.</li>}
            </ul> : <p className="font-body text-body-sm text-light-on-surface-variant">Nothing in {network} right now: no urgent fault waiting too long for a crew, no silent crew, no passed restore time, no cluster.</p>}</Loaded>
          </Card>}
          <Card label="Map layers">
            <CardHeader title="Modular Layers" icon="layers" tone="text-light-secondary" right={<Badge tone="primary">{network}</Badge>} />
            <div className="grid grid-cols-2 gap-gutter-xs">
              {(['feeders', 'crews', 'reports', 'clouds'] as const).map((k) => <Switch key={k} label={words(k)} on={on[k]} onChange={(v) => setOn({ ...on, [k]: v })} />)}
            </div>
            {can('roster.read') && <><Switch label="Scouters" on={on.scouters} onChange={(v) => { setOn({ ...on, scouters: v }); if (!v) setQuery({ scouter: null }); }} sub={roster.data ? `${scouters.length} on shift with a place` : 'Loading'} />
              {on.scouters && roster.data && <p className="font-body text-body-sm text-light-on-surface-variant">{roster.data.live_positions ? 'Where each phone is now, or was last heard.' : 'Live positions are off: each pin is where someone last reported from.'} The ring fades as a place gets older{scouters.length > PIN_LIMIT && `. The first ${PIN_LIMIT} are drawn`}.</p>}</>}
            <div className="flex items-center justify-between pt-gutter-xs border-t border-light-outline-variant"><h3 className="font-label text-label-sm text-light-on-surface-variant uppercase">Overlays</h3>{!can('customer_count.read') && <Badge tone="warning">Some locked</Badge>}</div>
            {located.map((l) => {
              const key = ({ critical_loads: 'critical', prisons: 'prisons', customer_counts: 'customers' } as const)[l.id as 'prisons'];
              return key && <Switch key={l.id} label={l.title} on={on[key] && l.count > 0} disabled={!l.count} onChange={(v) => setOn({ ...on, [key]: v })}
                sub={l.sources[0] ? `${l.sources[0].source} · ${date(l.sources[0].as_of)}` : 'Nothing imported'} />;
            })}
            {can('analysis.read') && <><Switch label="Fault density" on={on.density} onChange={(v) => setOn({ ...on, density: v })} sub="Open and fixed faults, every storm" />
              {on.density && <p className="flex items-center gap-gutter-xs font-mono text-mono-sm text-light-on-surface-variant">Faults nearby{NEAR.map(([n, c], i) => <span key={n} className="flex items-center gap-0.5"><span aria-hidden className="w-3 h-3" style={{ background: c, opacity: 0.7 }} />{n}{i === NEAR.length - 1 && '+'}</span>)}</p>}</>}
            {weather.map((l) => <Switch key={l.id} label={l.title} on={!weatherOff[l.id]} onChange={(v) => setWeatherOff({ ...weatherOff, [l.id]: !v })} sub={`${l.sources[0]?.source ?? 'Weather'} · ${l.sources[0]?.as_of ? clock(l.sources[0].as_of) : 'no time'}`} />)}
            {layers.data && !weather.length && <Switch label="Weather" on={false} disabled sub="No current layer" onChange={() => {}} />}
            {layers.data && <ImageryPicker layers={pictures} chosen={imagery} set={setImagery} />}
            {layers.data && <PublicSwitches layers={layers.data.layers.filter((l) => l.group === 'public')} on={on} set={(k, v) => setOn({ ...on, [k]: v })} />}
            {!can('customer_count.read') && <Switch label="Customer Counts" locked on={false} disabled sub="Not open to your role" onChange={() => {}} />}
            <Switch label="Medical Baseline" locked on={false} disabled sub="This server holds no such list" onChange={() => {}} />
            <ErrorNote error={layers.error} />
            {can('analysis.read') && !timeline && <Button small icon="timer" onClick={() => showTimeline(true)}>Show the timeline</Button>}
            {can('summary.read') && !area && <Button small icon="polyline" onClick={() => { place(false); setArea([]); }}>Count faults in an area</Button>}
          </Card>
          <Card label="Uncertainty regions">
            <CardHeader title="Uncertainty Regions" right={<span title="The inner line holds the true place 68% of the time, the outer line 95%">68% / 95%</span>} />
            {clouds.slice(0, 8).map((r) => { const l = locationOf(r)!; return (
              <Link key={r.id} to={`/reports/${r.id}`} className="block rounded bg-light-surface-container-low border border-light-outline-variant px-gutter-sm py-1.5 hover:bg-light-surface-container tr">
                <span className="flex items-center justify-between gap-gutter-sm"><span className="font-title text-title-md">{cloudName.get(r.id)} · {reportName(r.id)}</span><Mono className={r.severity === 'critical' ? 'text-light-primary' : 'text-light-tertiary'}>{distance(l.radius68_m ?? 0)}</Mono></span>
                <span className="block font-body text-body-sm text-light-on-surface-variant line-clamp-2">95% within {distance(l.radius95_m ?? 0)}{r.spoken_summary && ` · ${r.spoken_summary}`}</span></Link>); })}
            {!clouds.length && <p className="font-body text-body-sm text-light-on-surface-variant">{!reports.data ? (reports.error ? 'The reports didn’t load.' : can('report.read') ? 'Loading the reports…' : 'Not open to your role.') : span ? 'No report from the time shown has an uncertain location.' : 'Every placed report has a firm location.'}</p>}
          </Card>
          <Card label="Equipment telemetry">
            <CardHeader title="Equipment Telemetry" icon="show_chart" />
            <NoData>No SCADA or sensor feed is connected to this server, so there are no voltage, load or temperature readings to show.</NoData>
          </Card>
        </div>

        {selected && <Inspector key={selected.id} f={selected} names={names} onClose={() => pick(null)} onOpen={(kind) => setOpen({ kind, fault: selected })} />}

        {!selected && asset && can('asset.read') && <AssetPanel key={asset} id={asset} onClose={() => setQuery({ asset: null })} onFault={(id) => setQuery({ fault: id, asset: null })} onAsset={(id) => setQuery({ asset: id })} />}

        <div className="order-1 lg:order-none lg:w-[330px] shrink-0 flex flex-col gap-gutter-md lg:max-h-full lg:min-h-0 lg:self-start lg:ml-auto">
          <Card label="Fault queue" className="p-gutter-md flex flex-col gap-gutter-sm lg:min-h-0">
            <CardHeader title="Live Fault Queue" icon="warning" right={<><span className="px-gutter-xs rounded-sm bg-light-surface-container-low border border-light-outline-variant text-light-on-surface">{queue.data ? rows.length : '—'}</span><LiveChip bare /></>} />
            <div className="grid grid-cols-2 gap-gutter-xs">
              <StormSelect className="font-body text-body-sm" />
              <Select aria-label="Territory" value={territory} onChange={(e) => setTerritory(e.target.value)}><option value="">All Territories</option>{(areas.data?.areas ?? []).map((a) => <option key={a.id} value={a.id}>{a.name ?? a.id}</option>)}</Select>
              <Select aria-label="Crew" value={crew} onChange={(e) => setCrew(e.target.value as typeof crew)}><option value="">Any crew state</option><option value="none">No crew</option><option value="silent">No recent crew update</option></Select>
              <Select aria-label="Group the queue" value={group} onChange={(e) => setGroup(e.target.value as GroupBy)}>{GROUPS.map(([k, name]) => <option key={k} value={k}>{name}</option>)}</Select>
            </div>
            <Segments label="Severity" value={band} onChange={setBand} options={[['all', 'All'], ['critical', 'Crit'], ['elevated', 'Elev'], ['advisory', 'Adv']]} />
            <div className="flex items-center justify-between gap-gutter-sm">
              <label className="flex items-center gap-gutter-sm font-body text-body-sm text-light-on-surface-variant"><input type="checkbox" className="accent-light-secondary w-4 h-4" checked={closed} onChange={(e) => showClosed(e.target.checked)} />Show closed (verified / dup)</label>
              {can('fault.file') && <Button small icon="add_location_alt" onClick={() => { setArea(null); place(true); }}>File fault</Button>}
            </div>
            <div className="border-t border-light-outline-variant pt-gutter-sm lg:overflow-y-auto lg:min-h-0">
              <Loaded query={queue} what="the queue">{() => <>
                {grouped(rows.slice(0, 100), group, (id) => names.get(id) ?? 'Crew').map((g) => <section key={g.key} aria-label={g.name || undefined} className="mb-gutter-sm">
                {g.name && <h3 className="sticky top-0 z-10 py-gutter-xs bg-light-surface-container-lowest flex items-center justify-between font-label text-label-sm uppercase text-light-on-surface-variant">{g.name}<Mono>{g.rows.length}</Mono></h3>}
                <ul className="flex flex-col gap-gutter-sm">{g.rows.map((f) => <QueueCard key={f.id} f={f} on={f.id === selected?.id} crew={f.work_order?.crew_id ? names.get(f.work_order.crew_id) ?? 'Crew' : null} onPick={() => pick(f)} onDispatch={() => setOpen({ kind: 'dispatch', fault: f })} />)}</ul></section>)}
                {!rows.length && <p className="font-body text-body-sm text-light-on-surface-variant">No {band === 'all' ? '' : `${band} `}{network} faults{crew === 'none' ? ' without a crew' : crew === 'silent' ? ' whose crew has gone quiet' : ''}{storm ? ` in ${storm.name}` : ''}.</p>}
                {rows.length > 100 && <p className="font-body text-body-sm text-light-on-surface-variant">The first 100 of {rows.length} are listed. Filter to see the rest.</p>}
              </>}</Loaded>
            </div>
          </Card>
          {!!loose.length && <Card label="Unresolved and withdrawn" className="p-gutter-sm flex flex-col gap-gutter-xs shrink-0 lg:max-h-48 lg:overflow-y-auto">
            <header className="flex items-center justify-between pb-gutter-xs border-b border-light-outline-variant"><h2 className="font-label text-label-sm text-light-on-surface-variant uppercase">Unresolved & withdrawn</h2><Mono className="text-light-tertiary">{loose.length} {loose.length === 1 ? 'ITEM' : 'ITEMS'}</Mono></header>
            {loose.slice(0, 20).map((r) => { const gone = r.review_state === 'withdrawn', f = faultOf(r); return (
              <div key={r.id} className={cx('flex items-center justify-between gap-gutter-sm rounded border border-light-outline-variant px-gutter-sm py-gutter-xs', gone ? 'bg-warning-container/40' : 'bg-light-surface-container-low')}>
                <Link to={`/reports/${r.id}`} className="min-w-0 hover:underline"><Mono className="text-light-on-surface">{reportName(r.id)} <span className={gone ? 'text-warning' : 'text-light-on-surface-variant'}>{gone ? 'WITHDRAWN' : 'UNRESOLVED'}</span></Mono><span className="block font-body text-body-sm text-light-on-surface-variant line-clamp-2">{gone ? (f ? `Scouter withdrew · ${faultName(f.id)} still open` : 'Scouter withdrew · nothing left open') : `Not plotted · ${locationOf(r)?.explanation ?? 'no place given'}`}</span></Link>
                {gone ? f && can('fault.move.cancelled') && <Button small onClick={() => setOpen({ kind: 'cancel', fault: f })}>Close</Button> : <Icon name="location_off" className="text-title-md text-light-on-surface-variant" />}
              </div>); })}
          </Card>}
        </div>
      </main>

      {open?.kind === 'dispatch' && <DispatchDialog faultId={open.fault.id} onClose={() => setOpen(null)} />}
      {open?.kind === 'duplicate' && <DuplicateDialog fault={open.fault} onClose={() => setOpen(null)} onDone={(id) => setQuery({ fault: id })} />}
      {open?.kind === 'cancel' && <MoveDialog fault={open.fault} to="cancelled" title="Close without a repair" action="Close fault" placeholder="False alarm, withdrawn by the scouter…" required onClose={() => setOpen(null)} onDone={() => pick(null)} />}
      {open?.kind === 'area' && <AreaDialog r={open.r} storm={open.storm} onClose={() => { setOpen(null); setArea(null); }} onFault={(id) => { setOpen(null); setArea(null); setQuery({ fault: id, asset: null }); }} />}
      {open?.kind === 'file' && <FileFaultDialog at={open.at} onClose={() => setOpen(null)} onFiled={(id) => { setOpen(null); setQuery({ fault: id }); }} />}
    </div>
  );
}

function AlertRow({ i, onShow, onDispatch }: { i: Attention; onShow: (id: string) => void; onDispatch: () => void }) {
  const { hazardName, can } = useApp();
  const crew = i.rule === 'unassigned' ? null : i.crew;
  return (
    <li className="rounded border border-light-outline-variant bg-light-surface-container-low p-gutter-sm flex flex-col gap-gutter-xs">
      <div className="flex items-start justify-between gap-gutter-sm">
        <button type="button" onClick={() => onShow(i.faults[0]!.id)} className="text-left font-title text-title-md hover:underline flex items-start gap-gutter-xs"><Icon name={RULE[i.rule][1]} className="text-title-md mt-0.5 text-light-primary" />{titleOf(i, hazardName)}</button>
        <SeverityBadge severity={i.severity} />
      </div>
      <p className="font-body text-body-sm text-light-on-surface-variant">{i.reason}</p>
      <div className="flex items-center justify-between gap-gutter-sm">
        <span className="flex flex-wrap gap-x-gutter-sm">{i.faults.slice(0, 6).map((f) => <button key={f.id} type="button" title={hazardName(f.hazard_type)} onClick={() => onShow(f.id)} className="font-mono text-mono-sm text-light-secondary hover:underline">{faultName(f.id)}</button>)}{i.faults.length > 6 && <Mono>and {i.faults.length - 6} more</Mono>}</span>
        {i.rule === 'unassigned' && can('work_order.manage') && <Button small kind="primary" onClick={onDispatch}>Dispatch</Button>}
        {crew && <Link to="/crews" className="font-label text-label-sm text-light-secondary hover:underline whitespace-nowrap">{crew.name}</Link>}
      </div>
    </li>
  );
}

function QueueCard({ f, on, crew, onPick, onDispatch }: { f: Item; on: boolean; crew: string | null; onPick: () => void; onDispatch: () => void }) {
  const { hazardName, can, now } = useApp();
  const fixed = f.status === 'remediated';
  return (
    <li className={cx('rounded border p-gutter-sm flex flex-col gap-gutter-xs bg-light-surface-container-low', on ? 'border-light-primary' : 'border-light-outline-variant')}>
      <div className="flex items-start justify-between gap-gutter-sm">
        <button type="button" onClick={onPick} className="text-left min-w-0"><span className="block font-headline text-title-md hover:underline">{hazardName(f.hazard_type)}</span><Mono title={f.id}>{faultName(f.id)} · {STATUS_LABEL[f.status].toUpperCase()} · {ago(f.created_at, now)}</Mono></button>
        <SeverityBadge severity={f.severity} status={f.status} />
      </div>
      {(f.note || fixed) && <p className="font-body text-body-sm text-light-on-surface-variant line-clamp-2">{fixed ? 'Fixed by the crew; waiting for a supervisor to verify.' : f.note}</p>}
      <AssetChip id={f.asset_id} />
      <div className="flex items-center justify-between gap-gutter-sm pt-gutter-xs border-t border-light-outline-variant min-h-8">
        <Mono className={fixed ? 'text-success' : 'text-light-secondary'}>P{Math.round(f.priority.score)} · {fixed ? 'Ready to Verify' : crew ? `${crew}${f.work_order?.etr ? ` (ETR ${clock(f.work_order.etr)})` : ''}` : 'No crew yet'}</Mono>
        {fixed ? can('fault.move.verified') && <Button small kind="secondary" onClick={() => navigate(`/faults/${f.id}/closeout`)}>Verify</Button>
          : !CLOSED.includes(f.status) && can('work_order.manage') && <Button small kind={crew ? 'plain' : 'primary'} onClick={onDispatch}>{crew ? 'Reassign' : 'Dispatch'}</Button>}
      </div>
    </li>
  );
}

/** The three scouters who could get there soonest, by the server's score, and the rest when asked. */
function Nearby({ fid, first }: { fid: string; first: { data?: Schemas['FaultCandidates']; error: Error | null } }) {
  const { can } = useApp();
  const [more, setMore] = useState(false), [to, setTo] = useState<Schemas['Candidate'] | null>(null);
  const all = useGet('/hazard-flags/{fid}/candidates', { params: { fid }, query: { limit: 20 }, enabled: more });
  const d = (more ? all.data : undefined) ?? first.data;
  return (
    <>
      <div className="flex items-center justify-between"><h3 className="font-label text-label-sm text-light-on-surface-variant uppercase">Who could go</h3>{d && <Mono title="Estimated minutes to reach the fault, with penalties for being busy, short of shift time or unqualified">{d.considered} CONSIDERED</Mono>}</div>
      {d && <ul className="flex flex-col gap-gutter-xs">{d.candidates.map((c) => <CandidateRow key={c.user_id} c={c}>{can('message.send') && <Button small icon="mail" aria-label={`Message ${c.display_name ?? 'this scouter'}`} onClick={() => setTo(c)}>Message</Button>}</CandidateRow>)}{!d.candidates.length && <li className="font-body text-body-sm text-light-on-surface-variant">Nobody is on shift with a known place.</li>}</ul>}
      {d && !more && d.considered > d.candidates.length && <Button small onClick={() => setMore(true)}>More…</Button>}
      <ErrorNote error={first.error ?? all.error} />
      {to && d && <MessageDialog to={{ to_user_ids: [to.user_id] }} name={to.display_name ?? 'this scouter'} refs={{ flag_id: fid }} source={d.recommendation_id} onClose={() => setTo(null)} />}
    </>
  );
}

function Inspector({ f, names, onClose, onOpen }: { f: Item; names: Map<string, string>; onClose: () => void; onOpen: (k: 'dispatch' | 'duplicate' | 'cancel') => void }) {
  const { hazardName, can } = useApp();
  const person = usePeople();
  const full = useGet('/hazard-flags/{fid}', { params: { fid: f.id } });
  const near = useGet('/hazard-flags/{fid}/candidates', { params: { fid: f.id }, query: { limit: 3 }, enabled: can('recommend.read') && !CLOSED.includes(f.status) });
  const start = useSend(() => moveFault(f, 'in_progress'), FAULT_QUERIES);
  const c = near.data?.candidates[0], open = !CLOSED.includes(f.status);
  const [lon, lat] = f.point.coordinates as LonLat;
  const history = full.data?.history ?? [];
  const crewId = f.work_order?.crew_id;
  return (
    <section aria-label={`Fault ${faultName(f.id)}`} className="surface-in order-first lg:order-none lg:self-end lg:max-h-[62%] lg:w-[480px] lg:mx-auto min-w-0 overflow-y-auto rounded bg-light-surface-container-lowest border border-light-outline-variant p-gutter-md flex flex-col gap-gutter-sm">
      <header className="flex items-start justify-between gap-gutter-sm pb-gutter-sm border-b border-light-outline-variant">
        <div className="flex flex-col gap-gutter-xs items-start">
          <span className="flex flex-wrap items-center gap-gutter-xs"><Mono className="text-light-primary">{faultName(f.id)} · {bandOf(f.severity).toUpperCase()} · V{f.version}</Mono>{f.report_id && <Link to={`/reports/${f.report_id}`} className="px-gutter-xs py-gutter-xs rounded-sm bg-light-surface-container-low border border-light-outline-variant font-mono text-mono-sm text-light-secondary hover:underline">{reportName(f.report_id)}</Link>}<AssetChip id={f.asset_id} /></span>
          <h2 className="font-headline text-headline-md">{hazardName(f.hazard_type)}</h2>
        </div>
        <Button small aria-label="Close" onClick={onClose}><Icon name="close" className="text-title-md" /></Button>
      </header>
      <p className="font-body text-body-sm text-light-on-surface-variant">{(f.note ?? 'No note').replace(/([^.!?])$/, '$1.')} {crewId ? `${names.get(crewId) ?? 'A crew'} has it.` : c && `Nearest scouter: ${c.display_name ?? 'unnamed'}${c.distance_m != null ? ` (${distance(c.distance_m)}${c.eta_s != null ? `, ETA ${duration(c.eta_s)}` : ''})` : ''}.`}</p>
      <dl className="grid grid-cols-2 gap-gutter-xs px-gutter-sm py-gutter-xs rounded bg-light-surface-container-low border border-light-outline-variant">
        <div><dt className="font-label text-label-sm text-light-on-surface-variant uppercase">Identified by</dt><dd className="font-mono text-mono-sm">{person(f.identified_by)}</dd></div>
        <div><dt className="font-label text-label-sm text-light-on-surface-variant uppercase">Coordinates</dt><dd className="font-mono text-mono-sm tabular-nums">{coords(lon, lat)}</dd></div>
      </dl>
      <div className="flex items-center justify-between"><h3 className="font-label text-label-sm text-light-on-surface-variant uppercase">Revision history</h3><Mono>{history.length} {history.length === 1 ? 'EVENT' : 'EVENTS'}</Mono></div>
      <ul className="flex flex-col gap-gutter-xs">{history.slice().reverse().slice(0, 6).map((h) => (
        <li key={h.version} className="flex items-center justify-between gap-gutter-sm px-gutter-sm py-gutter-xs rounded bg-light-surface-container-low border border-light-outline-variant"><div><Mono className="text-light-on-surface">{h.from ? words(h.from).toLowerCase() : 'new'} → {words(h.to).toLowerCase()} · {person(h.actor)}</Mono>{h.note && <p className="font-body text-body-sm text-light-on-surface-variant">“{h.note}”</p>}</div><Mono>{clock(h.at)}</Mono></li>))}</ul>
      <LinksSection f={f} />
      {open && can('recommend.read') && <Nearby fid={f.id} first={near} />}
      <MessagesAbout id={f.id} bare />
      <ErrorNote error={start.error ?? full.error} />
      {open && <div className="flex flex-wrap gap-gutter-xs pt-gutter-sm border-t border-light-outline-variant">
        {can('work_order.manage') && f.status !== 'remediated' && <Button small kind="primary" icon="local_shipping" onClick={() => onOpen('dispatch')}>{crewId ? 'Reassign crew' : 'Dispatch crew'}</Button>}
        {f.status === 'remediated' && can('fault.move.verified') && <Button small kind="secondary" icon="verified" onClick={() => navigate(`/faults/${f.id}/closeout`)}>Review & verify</Button>}
        {f.status === 'assigned' && can('fault.move.in_progress') && <Button small disabled={start.isPending} onClick={() => start.mutate(undefined)}>Mark in progress</Button>}
        {can('fault.move.duplicate') && <Button small onClick={() => onOpen('duplicate')}>Mark duplicate</Button>}
        {can('fault.move.cancelled') && <Button small onClick={() => onOpen('cancel')}>Close without repair</Button>}
      </div>}
    </section>
  );
}

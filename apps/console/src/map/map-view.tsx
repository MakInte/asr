import { useEffect, useImperativeHandle, useRef, useState, type ReactNode, type Ref } from 'react';
import { createPortal } from 'react-dom';
import type { Map as GLMap, Marker, PositionAnchor } from 'maplibre-gl';
import { useGet } from '../api/hooks.ts';
import { cx, NoData } from '../ui/kit.tsx';
import { basemap, imageryUrl, maplibregl } from './engine.ts';
import { buildStyle, COLORS, faultedColor, gridLines, hatch, type DataName, type Group } from './style.ts';

export type LonLat = [number, number];
export type Bounds = [number, number, number, number];
export interface MarkerSpec { id: string; at: LonLat; node: ReactNode; anchor?: PositionAnchor; offset?: [number, number]; front?: boolean }
export interface MapHandle { flyTo: (at: LonLat, zoom?: number) => void; fit: (b: Bounds) => void }

interface Props {
  label: string; className?: string; handle?: Ref<MapHandle>;
  /** One aerial picture under the network, or two to swipe between: the first on the left, the second on the right. */
  imagery?: { id: string; title: string }[];
  /** Lines the map must carry, such as whose picture it is. */
  notes?: string[];
  data?: Partial<Record<DataName, GeoJSON.Feature[]>>;
  /** Groups that are on. Weather is shown per layer id. */
  on?: Partial<Record<Exclude<Group, 'weather'>, boolean>>; weather?: string[];
  /** Assets with an open fault. */
  faulted?: string[];
  markers?: MarkerSpec[];
  /** Fitted when it first arrives and when `fitKey` changes. */
  bounds?: Bounds | null; fitKey?: string;
  padding?: { top: number; right: number; bottom: number; left: number };
  onClick?: (at: LonLat) => void;
  /** A line, pole or station of the network that was clicked. */
  onAsset?: (id: string) => void;
  /** The `cells` square under the pointer, and where on the map's box that is; null when it leaves. */
  onHover?: (cell: Record<string, unknown> | null, x: number, y: number) => void; crosshair?: boolean; still?: boolean;
}

const NONE = { top: 40, right: 40, bottom: 40, left: 40 };
const USA: Bounds = [-125, 24, -66, 50];

export function boundsOf(points: readonly (readonly number[])[], pad = 0.004): Bounds | null {
  if (!points.length) return null;
  const x = points.map((p) => p[0]!), y = points.map((p) => p[1]!);
  return [Math.min(...x) - pad, Math.min(...y) - pad, Math.max(...x) + pad, Math.max(...y) + pad];
}

export function MapView(p: Props) {
  const box = useRef<HTMLDivElement>(null);
  const [map, setMap] = useState<GLMap | null>(null);
  const [failed, fail] = useState(false);
  const tiles = useGet('/tiles');
  const click = useRef(p.onClick);
  click.current = p.onClick;
  const asset = useRef(p.onAsset);
  asset.current = p.onAsset;
  const hover = useRef(p.onHover);
  hover.current = p.onHover;
  const catalogue = tiles.data;

  useEffect(() => {
    if (!catalogue && !tiles.error) return;
    let m: GLMap, gone = false;
    try {
      m = new maplibregl.Map({
        container: box.current!, style: buildStyle(catalogue?.layers ?? [], catalogue?.basemap ?? null), bounds: p.bounds ?? USA,
        fitBoundsOptions: { padding: p.padding ?? NONE, maxZoom: 16 }, attributionControl: catalogue?.basemap ? { compact: true } : false,
        interactive: !p.still, dragRotate: false, pitchWithRotate: false, maxPitch: 0, refreshExpiredTiles: false,
      });
    } catch { fail(true); return; }
    const red = hatch(COLORS.red), blue = hatch(COLORS.blue);
    const grid = () => {
      const b = m.getBounds();
      (m.getSource('grid') as maplibregl.GeoJSONSource | undefined)?.setData(gridLines({ west: b.getWest(), south: b.getSouth(), east: b.getEast(), north: b.getNorth() }, m.getZoom()));
    };
    m.on('load', () => {
      if (gone) return;
      m.addImage('hatch-red', red); m.addImage('hatch-blue', blue);
      grid(); m.on('moveend', grid);
      const assetAt = ({ x, y }: { x: number; y: number }) => {
        const near = m.queryRenderedFeatures([[x - 5, y - 5], [x + 5, y + 5]], { layers: ['assets-point', 'assets-sub', 'assets-line'].filter((id) => m.getLayer(id)) });
        return (near.find((f) => f.layer.id !== 'assets-line') ?? near[0])?.properties.id as string | undefined; // a pole wins over the line it holds up
      };
      m.on('click', (e) => { click.current?.([e.lngLat.lng, e.lngLat.lat]); const id = asset.current && e.originalEvent.target === m.getCanvas() && assetAt(e.point); // not through a pin
        if (id) asset.current!(id); });
      m.on('mousemove', (e) => { m.getCanvas().style.cursor = asset.current && assetAt(e.point) ? 'pointer' : ''; });
      m.on('mousemove', 'cells-fill', (e) => hover.current?.(e.features?.[0]?.properties ?? null, e.point.x, e.point.y));
      m.on('mouseleave', 'cells-fill', () => hover.current?.(null, 0, 0));
      setMap(m);
    });
    m.on('error', () => { /* one tile that fails leaves a hole; the lists beside the map still have the data */ });
    if (!p.bounds && catalogue?.basemap) basemap.getHeader().then((h) => { if (!gone && !fitted.current) m.fitBounds([h.minLon, h.minLat, h.maxLon, h.maxLat], { animate: false }); }, () => {});
    return () => { gone = true; setMap(null); m.remove(); };
  }, [catalogue, tiles.error]);

  const fitted = useRef<string | null>(null);
  useEffect(() => {
    const key = p.fitKey ?? 'once';
    if (!map || !p.bounds || fitted.current === key) return;
    fitted.current = key;
    map.fitBounds(p.bounds, { padding: p.padding ?? NONE, maxZoom: 16, animate: false });
  }, [map, p.bounds, p.fitKey]);

  useEffect(() => {
    if (!map) return;
    for (const name of ['cells', 'regions', 'traces', 'zones', 'trail', 'draw'] as const)
      (map.getSource(name) as maplibregl.GeoJSONSource).setData({ type: 'FeatureCollection', features: p.data?.[name] ?? [] });
  }, [map, p.data]);

  const on = JSON.stringify([p.on ?? {}, p.weather ?? [], p.faulted ?? []]);
  useEffect(() => {
    if (!map) return;
    const [groups, weather, faulted] = JSON.parse(on) as [Record<string, boolean>, string[], string[]];
    for (const l of map.getStyle().layers) {
      const g = (l.metadata as { group?: Group } | undefined)?.group;
      if (!g) continue;
      const show = g === 'weather' ? weather.length > 0 : groups[g] ?? false;
      map.setLayoutProperty(l.id, 'visibility', show ? 'visible' : 'none');
      if (g === 'weather') {
        const mine: maplibregl.ExpressionSpecification = ['in', ['get', 'layer_id'], ['literal', weather]];
        const shape = { 'weather-fill': ['==', ['geometry-type'], 'Polygon'], 'weather-line': ['!=', ['geometry-type'], 'Point'], 'weather-point': ['==', ['geometry-type'], 'Point'] }[l.id];
        map.setFilter(l.id, (shape ? ['all', shape, mine] : mine) as maplibregl.FilterSpecification);
      }
    }
    if (map.getLayer('assets-line')) {
      map.setPaintProperty('assets-line', 'line-color', faultedColor(faulted, COLORS.teal));
      map.setPaintProperty('assets-point', 'circle-color', faultedColor(faulted, COLORS.ink));
    }
  }, [map, on]);

  const split = useRef(0.5), pictures = JSON.stringify((p.imagery ?? []).map((i) => i.id));
  useEffect(() => {
    if (!map) return;
    const ids = JSON.parse(pictures) as string[], under = map.getLayer('b-road-names') ? 'b-road-names' : 'cells-fill', added: string[] = [];
    const put = (l: Parameters<GLMap['addLayer']>[0]) => { map.addLayer(l, under); added.push(l.id); };
    ids.forEach((id, i) => {
      map.addSource(id, { type: 'raster', url: imageryUrl(id), tileSize: 256 });
      if (i) put(scissor('swipe-on', split));
      put({ id, type: 'raster', source: id, paint: { 'raster-fade-duration': 0 } });
      if (i) put(scissor('swipe-off'));
    });
    return () => { if (!map.getStyle()) return; // the map itself is gone
      for (const id of added) map.removeLayer(id); for (const id of ids) map.removeSource(id); };
  }, [map, pictures]);

  useImperativeHandle(p.handle, () => ({
    flyTo: (at, zoom) => map?.easeTo({ center: at, zoom: Math.max(map.getZoom(), zoom ?? 0), padding: p.padding, duration: calm() ? 0 : 400 }),
    fit: (b) => map?.fitBounds(b, { padding: p.padding ?? NONE, maxZoom: 16, duration: calm() ? 0 : 400 }),
  }), [map, p.padding]);

  return (
    <div className={cx('relative shrink-0 overflow-hidden bg-light-surface', p.className)}>
      <div ref={box} role="region" aria-label={p.label} className={cx('!absolute inset-0', p.crosshair && '[&_canvas]:!cursor-crosshair [&_.maplibregl-marker]:pointer-events-none')} />
      {map && (p.markers ?? []).map((m) => <Pin key={m.id} map={map} spec={m} />)}
      {map && p.imagery?.length === 2 && <Swipe names={p.imagery.map((i) => i.title)} pad={p.padding ?? NONE} onMove={(x) => { split.current = x; map.triggerRepaint(); }} />}
      {failed && <NoData className="absolute inset-x-gutter-lg bottom-gutter-lg">This browser can’t draw the map (it needs WebGL 2). The lists beside it show the same faults, crews and reports.</NoData>}
      {!p.still && !failed && <div style={{ top: (p.padding?.top ?? 0) + 4 }} className="absolute z-[6] left-1/2 -translate-x-1/2 flex flex-col items-center gap-gutter-xs font-body text-body-sm text-light-on-surface-variant pointer-events-none [&>p]:bg-light-surface [&>p]:px-gutter-sm [&>p]:rounded">
        {catalogue && !catalogue.basemap && <p>No offline basemap is installed on this server, so streets aren’t drawn.</p>}
        {(p.notes ?? []).map((n) => <p key={n}>{n}</p>)}
      </div>}
    </div>
  );
}
const calm = () => matchMedia('(prefers-reduced-motion: reduce)').matches;

/** Keeps what is drawn between `on` and `off` to the right of the swipe line. MapLibre has no clip for one layer, and leaves the scissor test alone. */
const scissor = (id: 'swipe-on' | 'swipe-off', split?: { current: number }): maplibregl.CustomLayerInterface => ({
  id, type: 'custom',
  render(gl) {
    if (!split) { gl.disable(gl.SCISSOR_TEST); return; }
    const { width, height } = gl.canvas, x = Math.round(split.current * width);
    gl.enable(gl.SCISSOR_TEST); gl.scissor(x, 0, width - x, height);
  },
});

/** The line between two pictures: drag it, or move it with the arrow keys. */
function Swipe({ names, pad, onMove }: { names: string[]; pad: { left: number; right: number }; onMove: (x: number) => void }) {
  const [x, setX] = useState(0.5), line = useRef<HTMLDivElement>(null);
  const move = (to: number) => { const w = line.current!.parentElement!.clientWidth, v = Math.max(pad.left / w, Math.min(1 - pad.right / w, to)); setX(v); onMove(v); };
  const name = 'absolute top-1/4 whitespace-nowrap rounded bg-light-surface-container-lowest border border-light-outline-variant px-gutter-sm py-gutter-xs font-label text-label-sm pointer-events-none';
  return (
    <div ref={line} role="slider" tabIndex={0} aria-label={`Swipe between ${names[0]} and ${names[1]}`} aria-valuemin={0} aria-valuemax={100} aria-valuenow={Math.round(x * 100)} aria-valuetext={`${names[0]} up to ${Math.round(x * 100)}% of the map, then ${names[1]}`}
      style={{ left: `${x * 100}%` }} className="absolute inset-y-0 z-[6] w-6 -ml-3 cursor-ew-resize touch-none flex items-center justify-center"
      onPointerDown={(e) => { e.preventDefault(); e.currentTarget.focus(); e.currentTarget.setPointerCapture(e.pointerId); }}
      onPointerMove={(e) => { if (e.currentTarget.hasPointerCapture(e.pointerId)) { const b = e.currentTarget.parentElement!.getBoundingClientRect(); move((e.clientX - b.left) / b.width); } }}
      onKeyDown={(e) => { const by = { ArrowLeft: -0.02, ArrowRight: 0.02 }[e.key]; if (by) { e.preventDefault(); move(x + by); } }}>
      <span aria-hidden className="absolute inset-y-0 w-0.5 bg-light-surface-container-lowest shadow" />
      <span aria-hidden className="relative w-8 h-8 shrink-0 rounded-full bg-light-surface-container-lowest border border-light-outline-variant flex items-center justify-center font-mono text-mono-md">↔</span>
      <span aria-hidden className={cx(name, 'right-full')}>{names[0]}</span><span aria-hidden className={cx(name, 'left-full')}>{names[1]}</span>
    </div>
  );
}

/** A marker whose content React draws. */
function Pin({ map, spec }: { map: GLMap; spec: MarkerSpec }) {
  const [el] = useState(() => document.createElement('div'));
  const marker = useRef<Marker | null>(null);
  const [lon, lat] = spec.at;
  useEffect(() => {
    const m = new maplibregl.Marker({ element: el, anchor: spec.anchor ?? 'center', offset: spec.offset }).setLngLat([lon, lat]).addTo(map);
    el.removeAttribute('aria-label'); el.removeAttribute('role'); el.removeAttribute('tabindex'); // its content has its own
    marker.current = m;
    return () => { m.remove(); };
  }, [map, el, spec.anchor]);
  useEffect(() => { marker.current?.setLngLat([lon, lat]); }, [lon, lat]);
  const [dx, dy] = spec.offset ?? [0, 0];
  useEffect(() => { marker.current?.setOffset([dx, dy]); }, [dx, dy]);
  useEffect(() => { el.style.zIndex = spec.front ? '5' : '1'; }, [el, spec.front]);
  return createPortal(spec.node, el);
}

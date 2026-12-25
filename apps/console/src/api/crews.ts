import { useMemo } from 'react';
import { useApp } from '../app.tsx';
import { crewViews, isReady } from '../lib/crews.ts';
import { useGet } from './hooks.ts';

/** Every crew with its derived status, for the chosen storm. */
export function useCrews() {
  const { can, storm } = useApp();
  const q = storm ? { storm_event_id: storm.id } : {};
  const crews = useGet('/crews', { enabled: can('crew.read'), refetchMs: 30_000 }); // setting up a crew sends no `sync` event
  const roster = useGet('/roster', { query: { off_shift: true }, enabled: can('roster.read') });
  const orders = useGet('/work-orders', { query: q, enabled: can('work_order.read_all') });
  const zones = useGet('/patrol-zones', { query: q, enabled: can('patrol.read') });
  const views = useMemo(() => crewViews(
    (crews.data?.crews ?? []).filter((c) => !c.storm_event_id || !storm || c.storm_event_id === storm.id),
    roster.data?.scouters ?? [], orders.data?.work_orders ?? [], zones.data?.zones ?? []),
  [crews.data, roster.data, orders.data, zones.data, storm]);
  // Without the roster every crew looks off shift, so say nothing until it is here (null: this role never sees it).
  const ready = !can('roster.read') ? null : crews.data && roster.data ? `${views.filter(isReady).length} / ${views.length}` : '—';
  return { views, ready, crews, roster, orders, zones, names: useMemo(() => new Map((crews.data?.crews ?? []).map((c) => [c.id, c.name])), [crews.data]) };
}

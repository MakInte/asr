import { useMemo } from 'react';
import { useApp } from '../app.tsx';
import { apiSend, type Schemas } from './client.ts';
import { useGet } from './hooks.ts';

/** Names for the user ids on faults, reports and alerts. Someone no list names shows as the end of their id. */
export function usePeople(): (id: string | null | undefined) => string {
  const { me, can } = useApp();
  const roster = useGet('/roster', { query: { off_shift: true }, enabled: can('roster.read') });
  const crews = useGet('/crews', { enabled: can('crew.read') });
  const users = useGet('/users', { enabled: can('user.read') });
  const names = useMemo(() => {
    const m = new Map<string, string>([[me.user.id, me.user.display_name]]);
    for (const c of crews.data?.crews ?? []) for (const x of c.members) if (x.display_name) m.set(x.user_id, x.display_name);
    for (const s of roster.data?.scouters ?? []) m.set(s.user_id, s.display_name);
    for (const u of users.data?.users ?? []) if (u.display_name) m.set(u.id, u.display_name);
    return m;
  }, [me, roster.data, crews.data, users.data]);
  return (id) => (id ? names.get(id) ?? `User ${id.slice(-4)}` : 'Nobody');
}

/** Moves a fault, only from the version on screen. */
export const moveFault = (f: { id: string; version: number }, to: Schemas['HazardFlagStatus'], extra: { note?: string; duplicate_of?: string } = {}) =>
  apiSend<Schemas['HazardFlag']>('POST', `/hazard-flags/${f.id}/transitions`, { to, ...extra }, { ifMatch: f.version });
export const FAULT_QUERIES = ['/queue', '/attention', '/hazard-flags', '/work-orders', '/fault-summaries', '/storm-events', '/fault-groups'];

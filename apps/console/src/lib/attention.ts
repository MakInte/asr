// The attention list and the queue's groups, as the screen words and orders them.
import type { Schemas } from '../api/client.ts';
import type { IconName } from '../ui/kit.tsx';
import { STATUS_LABEL } from './format.ts';

export type Attention = Schemas['AttentionItem'];
type Item = Schemas['QueueItem'];

export const RULE: Record<Attention['rule'], [string, IconName]> = {
  unassigned: ['No crew', 'person_search'], crew_silent: ['No crew update', 'wifi_off'], etr_overdue: ['Restore time passed', 'timer'], fault_cluster: ['Fault cluster', 'hub'],
};

/** "No crew · Wire down", "Fault cluster · CKT-14A", "Restore time passed · Crew 6". */
export const titleOf = (i: Attention, hazardName: (code: string) => string) =>
  `${RULE[i.rule][0]} · ${i.circuit?.name ?? i.crew?.name ?? (i.faults.length > 1 ? `${i.faults.length} faults` : hazardName(i.faults[0]!.hazard_type))}`;

/** Items with at least one fault on the network being looked at. */
export const onNetwork = (items: Attention[], inNetwork: (hazard: string) => boolean) => items.filter((i) => i.faults.some((f) => inNetwork(f.hazard_type)));

export type GroupBy = '' | 'feeder' | 'crew' | 'status';
export const GROUPS: [GroupBy, string][] = [['', 'Not grouped'], ['feeder', 'By feeder'], ['crew', 'By crew'], ['status', 'By status']];

/** The queue in groups. Both the groups and their faults keep the queue's order; faults with no feeder or crew come last. */
export function grouped(rows: Item[], by: GroupBy, crewName: (id: string) => string): { key: string; name: string; rows: Item[] }[] {
  if (!by) return rows.length ? [{ key: '', name: '', rows }] : [];
  const groups = new Map<string, { key: string; name: string; rows: Item[] }>();
  for (const f of rows) {
    const crew = f.work_order?.crew_id;
    const [key, name] = by === 'feeder' ? [f.circuit?.id ?? '', f.circuit?.name ?? 'No known feeder'] : by === 'crew' ? [crew ?? '', crew ? crewName(crew) : 'No crew yet'] : [f.status, STATUS_LABEL[f.status]];
    const g = groups.get(key) ?? { key, name, rows: [] };
    g.rows.push(f);
    groups.set(key, g);
  }
  return [...groups.values()].sort((a, b) => Number(!a.key) - Number(!b.key));
}

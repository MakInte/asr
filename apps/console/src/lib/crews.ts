// What a crew is doing, worked out from its members' states, its work orders and its patrol zones. The API
// keeps no crew status of its own; this is the console's reading, and the same everywhere it is shown.
import type { Schemas } from '../api/client.ts';
import type { Tone } from '../ui/kit.tsx';

type Crew = Schemas['Crew'];
type Scouter = Schemas['RosterScouter'];
export type CrewStatus = 'idle' | 'dispatched' | 'patrol' | 'clearing' | 'off';
export const CREW_STATUS: Record<CrewStatus, [string, Tone]> = {
  idle: ['Idle', 'success'], dispatched: ['Dispatched', 'error'], patrol: ['Patrol', 'warning'], clearing: ['Clearing', 'info'], off: ['Off shift', 'info'],
};

export interface CrewView {
  crew: Crew; status: CrewStatus; members: Scouter[]; onShift: Scouter[]; lead: string | null;
  order: Schemas['WorkOrder'] | null; zone: Schemas['PatrolZone'] | null; place: { lat: number; lon: number } | null; stale: boolean;
}

const LIVE_ORDER = new Set(['assigned', 'in_progress']);

export function crewViews(crews: Crew[], scouters: Scouter[], orders: Schemas['WorkOrder'][], zones: Schemas['PatrolZone'][]): CrewView[] {
  const byId = new Map(scouters.map((s) => [s.user_id, s]));
  return crews.filter((c) => c.active).map((crew) => {
    const members = crew.members.map((m) => byId.get(m.user_id)).filter((s): s is Scouter => !!s);
    const onShift = members.filter((s) => s.state !== 'off_shift');
    const mine = orders.filter((o) => o.crew_id === crew.id && LIVE_ORDER.has(o.status)).sort((a, b) => a.priority - b.priority);
    const order = mine[0] ?? null;
    const zone = zones.find((z) => z.crew_id === crew.id && z.status === 'assigned') ?? null;
    const done = order !== null && order.flags.length > 0 && order.flags.every((f) => f.status === 'remediated' || f.status === 'verified');
    const status: CrewStatus = !onShift.length ? 'off' : order ? (done ? 'clearing' : 'dispatched') : zone ? 'patrol' : 'idle';
    const leadMember = crew.members.find((m) => m.lead) ?? crew.members[0];
    const placed = [members.find((s) => s.user_id === leadMember?.user_id), ...onShift].find((s) => s && s.position_source !== 'none' && s.position);
    return { crew, status, members, onShift, order, zone, lead: leadMember?.display_name ?? null, place: placed?.position ?? null, stale: placed?.stale ?? true };
  }).sort((a, b) => a.crew.name.localeCompare(b.crew.name, 'en', { numeric: true }));
}
/** Crews that could take a fault now. */
export const isReady = (v: CrewView) => v.status === 'idle' || v.status === 'patrol';
/** "Crew 4" → "C4": the map's square chips. */
export const initials = (name: string) => { const n = /\d+/.exec(name)?.[0]; return name.charAt(0).toUpperCase() + (n ?? name.split(/\s+/)[1]?.charAt(0).toUpperCase() ?? ''); };

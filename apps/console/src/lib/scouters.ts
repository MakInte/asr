// What a scouter's state is called and looks like, and how old their place is.
import type { Schemas } from '../api/client.ts';
import type { Tone } from '../ui/kit.tsx';
import { ago } from './format.ts';

export type Scouter = Schemas['RosterScouter'];
export const STATE: Record<string, [string, Tone]> = {
  off_shift: ['Off shift', 'info'], available: ['Available', 'success'], reporting: ['Recording a report', 'blue'], verifying: ['Checking a transcript', 'blue'], en_route: ['On the way', 'teal'], on_job: ['On a job', 'error'], unavailable: ['Unavailable', 'warning'],
};
/** “Live, 1m ago”, “Last report, 40m ago”, or that there is none. */
export const placeText = (s: Pick<Scouter, 'position' | 'position_source' | 'last_fix_at'>, now: number): string =>
  s.position_source === 'none' || !s.position ? 'No place' : `${s.position_source === 'live' ? 'Live' : 'Last report'}${s.last_fix_at ? `, ${ago(s.last_fix_at, now)} ago` : ''}`;

/** How strongly a pin's ring is drawn: a fresh place has a full ring, and it fades as the place gets older. */
export function ageBand(s: Pick<Scouter, 'last_fix_at'>, now: number): 'fresh' | 'aging' | 'old' {
  const min = s.last_fix_at ? (now - Date.parse(s.last_fix_at)) / 60_000 : Infinity;
  return min <= 5 ? 'fresh' : min <= 30 ? 'aging' : 'old';
}
/** Degrees: about 100 m, a crew around one truck. */
const NEAR = 0.001;
/** Each person with how many pins to the right of their place to draw them, so people standing together don't hide each other. */
export function sideBySide(list: readonly Scouter[]): [Scouter, number][] {
  const groups: Scouter[][] = [];
  for (const s of list) {
    const near = groups.find(([g]) => Math.abs(g!.position!.lat - s.position!.lat) < NEAR && Math.abs(g!.position!.lon - s.position!.lon) < NEAR);
    if (near) near.push(s); else groups.push([s]);
  }
  return groups.flatMap((g) => g.map((s, i): [Scouter, number] => [s, i - (g.length - 1) / 2]));
}
/** People on shift who have a place to draw. */
export const onMap = (list: readonly Scouter[]) => list.filter((s) => s.state !== 'off_shift' && s.position);

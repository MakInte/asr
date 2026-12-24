import type { ReactNode } from 'react';
import type { Schemas } from '../api/client.ts';
import { bandOf, faultName, STATUS_LABEL } from '../lib/format.ts';
import { CREW_STATUS, initials, type CrewView } from '../lib/crews.ts';
import { ageBand, placeText, STATE, type Scouter } from '../lib/scouters.ts';
import { cx, Icon } from './kit.tsx';

export const Tag = ({ tone, children }: { tone: string; children: ReactNode }) => <span className={cx('font-mono text-mono-sm tabular-nums whitespace-nowrap bg-light-surface-container-lowest/90 px-gutter-xs rounded-sm', tone)}>{children}</span>;

/** A fault: a filled dot in its band's color, a check once it is fixed. */
export function FaultPin({ fault, name, on, onPick }: { fault: Pick<Schemas['HazardFlag'], 'id' | 'severity' | 'status'>; name: string; on?: boolean; onPick?: () => void }) {
  const band = bandOf(fault.severity), done = fault.status === 'remediated' || fault.status === 'verified';
  const color = done ? 'bg-success' : band === 'critical' ? 'bg-light-primary' : band === 'elevated' ? 'bg-warning' : 'bg-light-tertiary';
  return (
    <button type="button" aria-pressed={on} onClick={(e) => { e.stopPropagation(); onPick?.(); }} aria-label={`${faultName(fault.id)}, ${name}, ${band}, ${STATUS_LABEL[fault.status]}`}
      className="relative flex items-center justify-center w-6 h-6">
      <span className={cx('flex items-center justify-center rounded-full border-2 border-light-surface-container-lowest text-light-on-primary', color, on ? 'w-6 h-6 ring-2 ring-light-on-surface' : 'w-[18px] h-[18px]')}>
        {done ? <Icon name="check_circle" className="text-body-sm" /> : <span aria-hidden="true" className="font-label text-[11px] leading-none">{band === 'critical' ? '!' : band === 'elevated' ? '▲' : 'i'}</span>}
      </span>
      {on && <span className="absolute left-full ml-gutter-xs"><Tag tone="text-light-primary">{faultName(fault.id)}</Tag></span>}
    </button>
  );
}

export function CrewPin({ view, onPick }: { view: CrewView; onPick?: () => void }) {
  const color = { idle: 'bg-light-secondary', patrol: 'bg-light-tertiary', dispatched: 'bg-light-primary', clearing: 'bg-success', off: 'bg-light-on-surface-variant' }[view.status];
  const text = { idle: 'text-light-secondary', patrol: 'text-light-tertiary', dispatched: 'text-light-primary', clearing: 'text-success', off: 'text-light-on-surface-variant' }[view.status];
  return (
    <button type="button" onClick={(e) => { e.stopPropagation(); onPick?.(); }} title={view.stale ? 'Last known place, not live' : 'Live position'} className="relative block">
      <span className={cx('flex items-center justify-center min-w-7 h-7 px-gutter-xs rounded font-mono text-mono-md text-light-on-primary border', color, view.stale ? 'border-dashed border-light-surface-container-lowest' : 'border-transparent')}>{initials(view.crew.name)}</span>
      <span className="absolute left-full top-1/2 -translate-y-1/2 ml-gutter-xs"><Tag tone={text}><span className="uppercase">{view.crew.name} ({CREW_STATUS[view.status][0]})</span>{view.stale && <span className="sr-only">, last known place</span>}</Tag></span>
    </button>
  );
}

/** A scouter: initials in a circle above their place. The ring fades as the place gets older, and is dashed when the phone has gone quiet. */
export function ScouterPin({ s, now, on, onPick }: { s: Scouter; now: number; on?: boolean; onPick: () => void }) {
  const tone = { available: 'bg-success', reporting: 'bg-light-tertiary', verifying: 'bg-light-tertiary', en_route: 'bg-light-secondary', on_job: 'bg-light-primary', unavailable: 'bg-warning' }[s.state as string] ?? 'bg-light-on-surface-variant';
  const ring = { fresh: 'border-light-on-surface', aging: 'border-light-on-surface-variant/60', old: 'border-light-on-surface-variant/25' }[ageBand(s, now)];
  const text = `${s.display_name}, ${(STATE[s.state]?.[0] ?? s.state).toLowerCase()}, ${placeText(s, now).toLowerCase()}${s.stale ? ', no word from the phone' : ''}`;
  return (
    <button type="button" onClick={(e) => { e.stopPropagation(); onPick(); }} title={text} className="relative flex flex-col items-center">
      <span className="sr-only">{text}</span>
      <span aria-hidden className={cx('flex items-center justify-center w-7 h-7 rounded-full border-2 bg-light-surface-container-lowest p-0.5', ring, s.stale && 'border-dashed', on && 'ring-2 ring-light-on-surface')}><span className={cx('flex items-center justify-center w-full h-full rounded-full font-mono text-[10px] leading-none text-light-on-primary', tone)}>{s.display_name.split(/[\s.]+/).map((x) => x.charAt(0)).join('').slice(0, 2).toUpperCase()}</span></span>
      <span aria-hidden className="w-0.5 h-1.5 bg-light-on-surface-variant" />
      {on && <span aria-hidden className="absolute left-full top-0 ml-gutter-xs"><Tag tone="text-light-on-surface">{s.display_name} · {placeText(s, now)}</Tag></span>}
    </button>
  );
}

export const Triangle = ({ className }: { className?: string }) => (
  <svg viewBox="0 0 24 22" width="24" height="22" aria-hidden="true" className={className}><path d="M12 0 24 22H0z" fill="currentColor" /><text x="12" y="19" textAnchor="middle" fontSize="13" fontWeight="700" fill="#fff">!</text></svg>
);
export const Diamond = ({ className, children }: { className?: string; children: string }) => (
  <svg viewBox="0 0 24 24" width="26" height="26" aria-hidden="true" className={className}><rect x="4" y="4" width="16" height="16" rx="1.5" transform="rotate(45 12 12)" fill="currentColor" /><text x="12" y="16.5" textAnchor="middle" fontSize="13" fontWeight="700" fill="#fff">{children}</text></svg>
);

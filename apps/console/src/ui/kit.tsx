// The mockups' building blocks: hairline cards, chips, toggles, dialogs. Class names are the design system's.
import { useEffect, useId, useRef, type ButtonHTMLAttributes, type InputHTMLAttributes, type ReactNode, type Ref, type SelectHTMLAttributes } from 'react';
import { ApiProblem } from '../api/client.ts';
import { full, clockZone } from '../lib/format.ts';
import { ICONS } from './icons.gen.ts';

export type IconName = keyof typeof ICONS;
export const cx = (...c: (string | false | null | undefined)[]) => c.filter(Boolean).join(' ');

export function Icon({ name, className = 'text-body-md', label }: { name: IconName; className?: string; label?: string }) {
  return (
    <svg viewBox="0 -960 960 960" width="1em" height="1em" fill="currentColor" className={cx('inline-block shrink-0', className)}
      role={label ? 'img' : undefined} aria-label={label} aria-hidden={label ? undefined : true}><path d={ICONS[name]} /></svg>
  );
}

const BUTTON = {
  primary: 'bg-light-primary text-light-on-primary border-light-primary hover:bg-light-primary-container',
  secondary: 'bg-light-secondary text-light-on-secondary border-light-secondary hover:bg-light-on-secondary-container',
  plain: 'bg-light-surface-container-lowest text-light-on-surface border-light-outline-variant hover:bg-light-surface-container-low',
  dark: 'bg-light-on-surface text-light-surface border-light-on-surface',
};
export type ButtonKind = keyof typeof BUTTON;
export function Button({ kind = 'plain', small, icon, className, children, ...rest }:
  { kind?: ButtonKind; small?: boolean; icon?: IconName } & ButtonHTMLAttributes<HTMLButtonElement>) {
  return (
    <button type="button" {...rest} className={cx('inline-flex items-center justify-center gap-gutter-xs rounded border font-label tr disabled:opacity-60 disabled:cursor-not-allowed',
      small ? 'px-gutter-sm py-gutter-xs text-label-sm' : 'px-gutter-md py-1.5 text-label-lg', BUTTON[kind], className)}>
      {icon && <Icon name={icon} className="text-title-md" />}{children}
    </button>
  );
}

const TONE = {
  error: 'bg-light-error-container text-light-on-error-container', warning: 'bg-warning-container text-on-warning-container',
  success: 'bg-success-container text-on-success-container', info: 'bg-light-surface-container text-light-on-surface',
  teal: 'bg-light-secondary-container text-light-on-secondary-container', primary: 'bg-light-primary-container text-light-on-primary',
  blue: 'bg-light-tertiary text-light-on-tertiary',
};
export type Tone = keyof typeof TONE;
export function Badge({ tone, children, title, className }: { tone: Tone; children: ReactNode; title?: string; className?: string }) {
  return <span title={title} className={cx('px-gutter-xs py-gutter-xs rounded-sm font-label text-label-sm uppercase whitespace-nowrap', TONE[tone], className)}>{children}</span>;
}

/** A framed mono label, as "P-412 · S-41B". */
export function Mono({ children, className, title }: { children: ReactNode; className?: string; title?: string }) {
  return <span title={title} className={cx('font-mono text-mono-sm tabular-nums', className ?? 'text-light-on-surface-variant')}>{children}</span>;
}

export function Card({ children, className, label, labelledBy }: { children: ReactNode; className?: string; label?: string; labelledBy?: string }) {
  return <section aria-label={label} aria-labelledby={labelledBy} className={cx('rounded bg-light-surface-container-lowest border border-light-outline-variant', className ?? 'p-gutter-md flex flex-col gap-gutter-sm')}>{children}</section>;
}

export function CardHeader({ title, icon, tone = 'text-light-primary', right, id }: { title: string; icon?: IconName; tone?: string; right?: ReactNode; id?: string }) {
  return (
    <header className="flex items-center justify-between gap-gutter-sm pb-gutter-xs border-b border-light-outline-variant">
      <div className="flex items-center gap-gutter-xs">
        {icon && <Icon name={icon} className={cx('text-title-md', tone)} />}
        <h2 id={id} className="font-headline text-title-md text-light-on-surface">{title}</h2>
      </div>
      {right && <div className="font-mono text-mono-sm text-light-on-surface-variant tabular-nums flex items-center gap-gutter-xs">{right}</div>}
    </header>
  );
}

export function Stat({ label, value, sub, icon, tone = 'text-light-on-surface', iconTone, title }:
  { label: string; value: ReactNode; sub?: ReactNode; icon: IconName; tone?: string; iconTone?: string; title?: string }) {
  return (
    <div title={title} className="rounded bg-light-surface-container-lowest border border-light-outline-variant p-gutter-md flex items-center justify-between gap-gutter-sm">
      <div className="min-w-0">
        <p className="font-label text-label-sm text-light-on-surface-variant uppercase">{label}</p>
        <p className={cx('font-headline text-headline-lg tabular-nums mt-0.5 truncate', tone)}>{value}</p>
        {sub && <p className="font-body text-body-sm text-light-on-surface-variant">{sub}</p>}
      </div>
      <span className={cx('p-gutter-sm rounded bg-light-surface-container-low border border-light-outline-variant inline-flex', iconTone ?? tone)}><Icon name={icon} className="text-headline-md" /></span>
    </div>
  );
}

export function Toggle({ on, onChange, label, disabled }: { on: boolean; onChange: (on: boolean) => void; label: string; disabled?: boolean }) {
  return (
    <button type="button" role="switch" aria-checked={on} aria-label={label} disabled={disabled} onClick={() => onChange(!on)}
      className={cx('relative w-[26px] h-[15px] rounded-full shrink-0 tr disabled:cursor-not-allowed', on ? 'bg-light-secondary' : 'bg-light-surface-dim')}>
      <span className={cx('absolute top-[2px] h-[11px] w-[11px] rounded-full bg-light-surface-container-lowest transition-all duration-state-change', on ? 'left-[13px]' : 'left-[2px]')} />
    </button>
  );
}

export function Select({ className, ...rest }: SelectHTMLAttributes<HTMLSelectElement>) {
  return <select {...rest} className={cx('rounded bg-light-surface-container-low border border-light-outline-variant px-gutter-sm py-gutter-xs text-light-on-surface min-w-0', className ?? 'font-body text-body-sm')} />;
}
export function Input({ className, ...rest }: InputHTMLAttributes<HTMLInputElement> & { ref?: Ref<HTMLInputElement> }) {
  return <input {...rest} className={cx('rounded bg-light-surface-container-low border border-light-outline-variant px-gutter-sm py-1.5 font-body text-body-md text-light-on-surface placeholder:text-light-on-surface-variant w-full min-w-0', className)} />;
}

/** A row of exclusive choices, as All / Crit / Elev / Adv. */
export function Segments<T extends string>({ value, options, onChange, label, className }:
  { value: T; options: readonly (readonly [T, ReactNode])[]; onChange: (v: T) => void; label: string; className?: string }) {
  return (
    <div role="group" aria-label={label} className={cx('flex items-center gap-gutter-xs', className)}>
      {options.map(([v, text]) => (
        <button key={v} type="button" aria-pressed={v === value} onClick={() => onChange(v)}
          className={cx('flex-1 whitespace-nowrap px-gutter-sm py-gutter-xs rounded-sm border font-label text-label-sm tr', v === value
            ? 'bg-light-on-surface text-light-surface border-light-on-surface'
            : 'bg-light-surface-container-low text-light-on-surface border-light-outline-variant hover:bg-light-surface-container')}>{text}</button>
      ))}
    </div>
  );
}

/** Something the picture shows and this server has no data for. Never a made-up number. */
export function NoData({ children, className }: { children: ReactNode; className?: string }) {
  return <p className={cx('px-gutter-sm py-gutter-sm rounded border border-dashed border-light-outline-variant bg-light-surface-container-low font-body text-body-sm text-light-on-surface-variant', className)}>{children}</p>;
}

export function Time({ at, children }: { at: string; children?: ReactNode }) {
  return <time dateTime={at} title={full(at)}>{children ?? clockZone(at)}</time>;
}

const CODE_TEXT: Record<string, string> = {
  after_photo_required: 'Add an after photo of the fix first.',
  checklist_required: 'The closeout checklist must be signed first.',
  forbidden: 'Your role can’t do this.',
  not_found: 'Not found, or not yours to see.',
  too_many_keys: 'You already use the console on five browsers, which is the limit. On one of them, open the account menu, choose Signed-in browsers and remove one, or ask an administrator to. Then continue here.',
  invalid_transition: 'That step isn’t possible from where this stands now.',
  precondition_failed: 'Someone changed this while you had it open. It has been reloaded; check it and try again.',
  unknown_recipient: 'One of the people is no longer active.',
  unknown_crew: 'That crew is no longer active.',
  no_recipients: 'The crew has no active members.',
  too_many_recipients: 'That is too many people for one message. Send it to fewer.',
  unknown_ref: 'You can’t see that fault, report or work order.',
  bad_expiry: 'A message can stop at most 7 days from now.',
  idempotency_key_reused: 'The first try got through with other words. Close this and check the list of messages.',
  different_groups: 'These faults are in different groups. Split one first.',
  group_primary: 'This fault leads a group with members; it can’t become a duplicate.',
  link_merged: 'These faults are already merged. Split the group to undo it.',
  group_dissolved: 'This group was already split up.',
  fault_closed: 'This fault is no longer open.',
  no_location: 'This report has no place yet; recommendations need one.',
  not_transcribed: 'This recording has no transcript to correct yet.',
  too_many_cells: 'Too many cells for this area. Use larger cells or a shorter window.',
  too_many_buckets: 'Too many bars for this window. Use wider bars or a shorter window.',
  gone: 'This was deleted under the retention rule.',
  version_conflict: 'Someone changed this while you had it open. It has been reloaded; check it and try again.',
};

export function ErrorNote({ error, onRetry }: { error: unknown; onRetry?: () => void }) {
  if (!error) return null;
  const p = error instanceof ApiProblem ? error : null;
  return (
    <div role="alert" className="rounded border border-light-error bg-light-error-container text-light-on-error-container p-gutter-sm font-body text-body-sm flex items-start justify-between gap-gutter-sm">
      <div>
        <p className="font-label text-label-lg">{p ? (CODE_TEXT[p.code] ?? p.title) : 'Something went wrong'}</p>
        <p>{p ? (CODE_TEXT[p.code] ? null : p.detail) : (error as Error).message}</p>
        {p?.errors.map((e, i) => <p key={i}>{[e.pointer, e.message].filter(Boolean).join(': ')}</p>)}
        {p?.requestId && <p className="font-mono text-mono-sm mt-gutter-xs">Reference: {p.requestId}</p>}
      </div>
      {onRetry && <Button small onClick={onRetry}>Try again</Button>}
    </div>
  );
}

export function Loading({ what }: { what: string }) {
  return <p role="status" className="p-gutter-md font-body text-body-sm text-light-on-surface-variant">Loading {what}…</p>;
}

/** Loading, failure or content, for one query. */
export function Loaded<T>({ query, what, children }: { query: { data?: T; error: unknown; isPending: boolean; refetch: () => unknown }; what: string; children: (data: T) => ReactNode }) {
  if (query.data !== undefined) return <>{children(query.data)}</>;
  if (query.error) return <ErrorNote error={query.error} onRetry={() => query.refetch()} />;
  return <Loading what={what} />;
}

export function Dialog({ title, icon, sub, onClose, children, footer, wide, tone = 'text-light-primary' }:
  { title: string; icon?: IconName; sub?: ReactNode; onClose: () => void; children: ReactNode; footer?: ReactNode; wide?: boolean; tone?: string }) {
  const ref = useRef<HTMLDialogElement>(null);
  const id = useId();
  useEffect(() => { const d = ref.current!; if (!d.open) d.showModal(); return () => d.close(); }, []);
  return (
    <dialog ref={ref} aria-labelledby={id} onCancel={(e) => { e.preventDefault(); onClose(); }}
      className={cx('surface-in m-auto w-[calc(100%-32px)] max-h-[calc(100vh-32px)] rounded-lg border border-light-outline-variant bg-light-surface-container-lowest text-light-on-surface p-0 overflow-hidden', wide ? 'max-w-4xl' : 'max-w-2xl')}>
      <div className="flex flex-col max-h-[calc(100vh-34px)]">
        <header className="flex items-start justify-between gap-gutter-md px-gutter-lg py-gutter-md border-b border-light-outline-variant bg-light-surface-container-low">
          <div className="flex items-start gap-gutter-sm">
            {icon && <Icon name={icon} className={cx('text-headline-md', tone)} />}
            <div>
              <h2 id={id} className="font-headline text-headline-md text-light-on-surface">{title}</h2>
              {sub && <div className="font-mono text-mono-sm text-light-on-surface-variant tabular-nums">{sub}</div>}
            </div>
          </div>
          <button type="button" aria-label="Close" onClick={onClose} className="p-gutter-xs rounded border border-light-outline-variant bg-light-surface-container-lowest hover:bg-light-surface-container tr"><Icon name="close" className="text-title-md block" /></button>
        </header>
        <div className="flex-1 overflow-y-auto p-gutter-lg flex flex-col gap-gutter-md">{children}</div>
        {footer && <footer className="px-gutter-lg py-gutter-md border-t border-light-outline-variant bg-light-surface-container-low flex items-center justify-between gap-gutter-sm">{footer}</footer>}
      </div>
    </dialog>
  );
}

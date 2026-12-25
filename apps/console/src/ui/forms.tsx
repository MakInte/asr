// What the record-keeping screens share: labelled fields, a table, a confirm dialog and a secret shown once.
import { useState, type ReactNode, type TextareaHTMLAttributes } from 'react';
import { Button, cx, Dialog, ErrorNote, type IconName } from './kit.tsx';

export function Field({ label, hint, children, className }: { label: string; hint?: ReactNode; children: ReactNode; className?: string }) {
  return <label className={cx('flex flex-col gap-gutter-xs font-label text-label-lg min-w-0', className)}>{label}{children}{hint && <span className="font-body text-body-sm text-light-on-surface-variant">{hint}</span>}</label>;
}
export function TextArea({ className, ...rest }: TextareaHTMLAttributes<HTMLTextAreaElement>) {
  return <textarea rows={3} {...rest} className={cx('rounded border border-light-outline-variant bg-light-surface-container-lowest px-gutter-sm py-gutter-xs font-body text-body-md placeholder:text-light-on-surface-variant w-full', className)} />;
}
export function Check({ label, checked, onChange, disabled }: { label: ReactNode; checked: boolean; onChange: (on: boolean) => void; disabled?: boolean }) {
  return <label className="flex items-start gap-gutter-sm font-body text-body-md"><input type="checkbox" checked={checked} disabled={disabled} onChange={(e) => onChange(e.target.checked)} className="mt-1 accent-light-secondary" /><span className="min-w-0">{label}</span></label>;
}

/** Scrolls sideways inside itself, so the page never does. */
export function Table({ label, head, children, empty }: { label: string; head: readonly string[]; children: ReactNode; empty?: ReactNode }) {
  return (
    <div role="region" aria-label={label} tabIndex={0} className="overflow-x-auto rounded border border-light-outline-variant">
      <table className="w-full font-body text-body-sm text-left">
        <thead className="bg-light-surface-container-low"><tr>{head.map((h) => <th key={h} scope="col" className="px-gutter-sm py-gutter-sm font-label text-label-sm text-light-on-surface-variant uppercase whitespace-nowrap">{h}</th>)}</tr></thead>
        <tbody className="[&>tr]:border-t [&>tr]:border-light-outline-variant [&_td]:px-gutter-sm [&_td]:py-gutter-sm [&_td]:align-top">{children}</tbody>
      </table>
      {empty && <p className="border-t border-light-outline-variant p-gutter-sm font-body text-body-sm text-light-on-surface-variant">{empty}</p>}
    </div>
  );
}

/** Says what will happen, then does it. `m` is the write, so the dialog shows its error and stays open. */
export function Confirm({ title, icon, sub, action, m, onRun, onClose, children, disabled }:
  { title: string; icon?: IconName; sub?: ReactNode; action: string; m: { isPending: boolean; error: unknown }; onRun: () => void; onClose: () => void; children: ReactNode; disabled?: boolean }) {
  return (
    <Dialog title={title} icon={icon} sub={sub} onClose={onClose}
      footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" disabled={m.isPending || disabled} onClick={onRun}>{m.isPending ? 'Working…' : action}</Button></>}>
      {children}<ErrorNote error={m.error} />
    </Dialog>
  );
}

export function CopyButton({ text, label = 'Copy' }: { text: string; label?: string }) {
  const [done, setDone] = useState('');
  return <Button small icon="content_copy" onClick={() => navigator.clipboard.writeText(text).then(() => setDone('Copied'), () => setDone('Couldn’t copy; select the text'))}>{done || label}</Button>;
}
/** Text to copy: a secret, a command, a fingerprint. */
export function CopyLine({ text, label }: { text: string; label: string }) {
  return <div className="flex items-center justify-between gap-gutter-sm rounded border border-light-outline-variant bg-light-surface-container-low p-gutter-sm"><code aria-label={label} className="font-mono text-mono-md break-all select-all">{text}</code><CopyButton text={text} /></div>;
}

/** A local date and time field's value, and back. */
export const toLocal = (iso: string | number | null | undefined) => { if (iso == null) return ''; const d = new Date(iso); return new Date(d.getTime() - d.getTimezoneOffset() * 60_000).toISOString().slice(0, 16); };
export const fromLocal = (v: string) => (v ? new Date(v).toISOString() : null);
export const shortDate = (iso: string) => new Date(iso).toLocaleDateString('en-US', { month: 'short', day: 'numeric', year: 'numeric' });
export const stampText = (iso: string) => new Date(iso).toLocaleString('en-US', { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' });
/** 1536 → "1.5 KB". */
export const bytes = (n: number) => { const u = ['B', 'KB', 'MB', 'GB', 'TB']; let i = 0; while (n >= 1000 && i < 4) { n /= 1000; i++; } return `${i && n < 10 ? n.toFixed(1) : Math.round(n)} ${u[i]}`; };

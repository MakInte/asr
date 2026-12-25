import { useState } from 'react';
import { useGet } from '../api/hooks.ts';
import { FAULT_QUERIES, moveFault } from '../api/people.ts';
import { useSend } from '../api/hooks.ts';
import type { Schemas } from '../api/client.ts';
import { useApp } from '../app.tsx';
import { bandOf, faultName, STATUS_LABEL, words } from '../lib/format.ts';
import { Badge, Button, Dialog, ErrorNote, Mono, type Tone } from './kit.tsx';

type Severity = Schemas['HazardFlag']['severity'];
const BAND: Record<string, [string, Tone]> = { critical: ['Critical', 'error'], elevated: ['Elevated', 'warning'], advisory: ['Advisory', 'info'] };
export function SeverityBadge({ severity, status }: { severity: Severity; status?: Schemas['HazardFlagStatus'] }) {
  if (status === 'remediated' || status === 'verified') return <Badge tone="success">Green</Badge>;
  const [text, tone] = BAND[bandOf(severity)]!;
  return <Badge tone={tone} title={`Severity: ${severity}`}>{text}</Badge>;
}
export const STATUS_TONE: Record<Schemas['HazardFlagStatus'], Tone> = { reported: 'warning', assigned: 'error', in_progress: 'error', remediated: 'success', verified: 'success', cancelled: 'info', duplicate: 'info' };
export const StatusBadge = ({ status }: { status: Schemas['HazardFlagStatus'] }) => <Badge tone={STATUS_TONE[status]}>{STATUS_LABEL[status]}</Badge>;

/** The asset a fault is on and what feeds it: "P-412 · CKT-14A". */
export function AssetChip({ id }: { id: string | null | undefined }) {
  const { can } = useApp();
  const q = useGet('/assets/{asset_id}', { params: { asset_id: id ?? '' }, enabled: !!id && can('asset.read') });
  if (!q.data) return null;
  const { properties: a, parent } = q.data;
  const parts = [a.name ?? a.external_id, parent && (parent.name ?? parent.external_id)].filter(Boolean);
  return <Mono title={`${words(a.asset_type)}${q.data.customers_below ? `, ${q.data.customers_below} customers below it` : ''}`} className="self-start inline-block px-gutter-xs py-gutter-xs rounded-sm bg-light-surface-container-lowest border border-light-outline-variant text-light-tertiary">{parts.join(' · ')}</Mono>;
}

/** Asks for a reason, then moves the fault. */
export function MoveDialog({ fault, to, title, action, placeholder, required, onClose, onDone }:
  { fault: { id: string; version: number }; to: Schemas['HazardFlagStatus']; title: string; action: string; placeholder: string; required?: boolean; onClose: () => void; onDone?: () => void }) {
  const [note, setNote] = useState('');
  const move = useSend(() => moveFault(fault, to, note.trim() ? { note: note.trim() } : {}), FAULT_QUERIES, () => { onClose(); onDone?.(); });
  return (
    <Dialog title={title} sub={faultName(fault.id)} onClose={onClose}
      footer={<><Button onClick={onClose}>Keep it as it is</Button><Button kind="primary" disabled={move.isPending || (required && !note.trim())} onClick={() => move.mutate(undefined)}>{action}</Button></>}>
      <label className="flex flex-col gap-gutter-xs font-label text-label-lg">Reason{required ? '' : ' (optional)'}
        <textarea autoFocus rows={3} maxLength={500} value={note} onChange={(e) => setNote(e.target.value)} placeholder={placeholder} className="rounded border border-light-outline-variant px-gutter-sm py-gutter-xs font-body text-body-md placeholder:text-light-on-surface-variant" /></label>
      <ErrorNote error={move.error} />
    </Dialog>
  );
}

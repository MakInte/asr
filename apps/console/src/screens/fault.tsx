// Filing a fault from the desk, and settling duplicates: the server refuses a second open fault of the same type
// close by (409 possible_duplicate) until someone says which it is.
import { useState } from 'react';
import { apiSend, type Schemas } from '../api/client.ts';
import { isProblem, useGet, useSend } from '../api/hooks.ts';
import { FAULT_QUERIES, moveFault, usePeople } from '../api/people.ts';
import { useApp } from '../app.tsx';
import { coords, distance, faultName, words } from '../lib/format.ts';
import type { LonLat } from '../map/map-view.tsx';
import { StatusBadge } from '../ui/fault-bits.tsx';
import { Button, cx, Dialog, ErrorNote, Icon, Input, Loaded, Mono, Select } from '../ui/kit.tsx';

type Flag = Schemas['HazardFlag'];
const SEVERITIES = ['info', 'low', 'medium', 'high', 'critical'] as const;
const Title = 'Fault Filing & Duplicate Resolution';

export function Existing({ flags, value, onPick }: { flags: Flag[]; value: string | null; onPick: (id: string) => void }) {
  const { hazardName } = useApp();
  const person = usePeople();
  return (
    <div className="flex flex-col gap-gutter-sm" role="radiogroup" aria-label="Existing faults">
      {flags.map((f) => (
        <label key={f.id} className={cx('flex items-center gap-gutter-md px-gutter-md py-gutter-sm rounded border cursor-pointer tr', f.id === value ? 'border-light-primary bg-light-surface-container-low' : 'border-light-outline-variant hover:bg-light-surface-container-low')}>
          <input type="radio" name="existing" className="accent-light-primary w-4 h-4" checked={f.id === value} onChange={() => onPick(f.id)} />
          <span className="flex-1 min-w-0"><span className="flex flex-wrap items-center gap-gutter-sm font-body text-body-md"><Mono className="text-light-on-surface">{faultName(f.id)}</Mono><StatusBadge status={f.status} />{hazardName(f.hazard_type)}</span>
            <span className="block font-body text-body-sm text-light-on-surface-variant">{[f.note, `Identified by ${person(f.identified_by)}`].filter(Boolean).join(' · ')}</span></span>
          {f.distance_m != null && <Mono className={f.id === value ? 'text-light-primary' : undefined}>{distance(f.distance_m)} away</Mono>}
        </label>))}
    </div>
  );
}

/** Files a fault at a place; when others are close by, asks whether it is one of them. */
export function FileFaultDialog({ at, from, onClose, onFiled }: { at: LonLat; from?: { hazard?: string; severity?: Flag['severity']; note?: string }; onClose: () => void; onFiled: (id: string) => void }) {
  const { hazardTypes, inNetwork, can } = useApp();
  const types = hazardTypes.filter((t) => t.active);
  const [hazard, setHazard] = useState(from?.hazard ?? '');
  const [severity, setSeverity] = useState<Flag['severity'] | null>(from?.severity ?? null);
  const [note, setNote] = useState(from?.note ?? '');
  const [pick, setPick] = useState<string | null>(null);
  const code = hazard || (types.find((t) => inNetwork(t.code)) ?? types[0])?.code || '';
  const usual = (types.find((t) => t.code === code)?.attrs as { severity?: Flag['severity'] } | undefined)?.severity ?? 'medium';
  const body = { hazard_type: code, severity: severity ?? usual, point: { type: 'Point', coordinates: at }, ...(note.trim() ? { note: note.trim() } : {}) };
  const file = useSend(async (as: { confirmed?: boolean; link?: string }) => {
    const f = await apiSend<Flag>('POST', '/hazard-flags', as.confirmed ? { ...body, confirm_new: true } : body, { idempotencyKey: keyFor(JSON.stringify([body, !!as.confirmed])) });
    if (as.link) await apiSend('POST', '/fault-links', { a: f.id, b: as.link, kind: 'duplicate' });
    return { shown: as.link ?? f.id };
  }, FAULT_QUERIES, (r) => onFiled(r.shown));
  const clash = isProblem(file.error, 'possible_duplicate') ? (file.error.body.existing as Flag[]) : null;
  const chosen = pick ?? clash?.[0]?.id ?? null;
  return (
    <Dialog title={Title} onClose={onClose} sub={`${coords(...at)}${clash ? ' · POSSIBLE DUPLICATE' : ''}`}
      footer={clash
        ? <><Button disabled={!chosen || file.isPending || !can('fault.link')} onClick={() => file.mutate({ confirmed: true, link: chosen! })}>Link to {chosen && faultName(chosen)}</Button><Button kind="primary" icon="add_location_alt" disabled={file.isPending} onClick={() => file.mutate({ confirmed: true })}>Confirm New Fault</Button></>
        : <><Button onClick={onClose}>Cancel</Button><Button kind="primary" icon="add_location_alt" disabled={!code || file.isPending} onClick={() => file.mutate({})}>{file.isPending ? 'Filing…' : 'File fault'}</Button></>}>
      {clash ? <>
        <div role="alert" className="flex items-start gap-gutter-md rounded border border-warning bg-warning-container text-on-warning-container p-gutter-md">
          <Icon name="warning" className="text-headline-md" />
          <div><p className="font-title text-title-md">{clash.length} existing {clash.length === 1 ? 'fault' : 'faults'} close by</p><p className="font-body text-body-md">{file.error!.message.replace(/^./, (c) => c.toUpperCase()).replace(/\.$/, '')}. Link the new pin to an existing fault, or confirm that it is a separate one.</p></div>
        </div>
        <h3 className="font-label text-label-lg uppercase">Matching faults</h3>
        <Existing flags={clash} value={chosen} onPick={setPick} />
        {!can('fault.link') && <p className="font-body text-body-sm text-light-on-surface-variant">Your role can’t link faults.</p>}
      </> : <>
        <div className="grid grid-cols-1 sm:grid-cols-2 gap-gutter-md">
          <label className="flex flex-col gap-gutter-xs font-label text-label-lg">What is wrong<Select className="font-body text-body-md" value={code} onChange={(e) => { setHazard(e.target.value); setSeverity(null); }}>{types.map((t) => <option key={t.code} value={t.code}>{t.name}</option>)}</Select></label>
          <label className="flex flex-col gap-gutter-xs font-label text-label-lg">Severity<Select className="font-body text-body-md" value={severity ?? usual} onChange={(e) => setSeverity(e.target.value as Flag['severity'])}>{SEVERITIES.map((s) => <option key={s} value={s}>{words(s)}</option>)}</Select></label>
        </div>
        <label className="flex flex-col gap-gutter-xs font-label text-label-lg">Note<Input maxLength={500} value={note} onChange={(e) => setNote(e.target.value)} placeholder="What was seen or phoned in" /></label>
        <ErrorNote error={file.error} />
      </>}
    </Dialog>
  );
}
const keys = new Map<string, string>();
/** The same request keeps its key, so a retry after a dropped connection can't file twice. */
export const keyFor = (s: string) => { let k = keys.get(s); if (!k) { k = crypto.randomUUID(); keys.set(s, k); } return k; };

/** Marks a fault a duplicate of one nearby. */
export function DuplicateDialog({ fault, onClose, onDone }: { fault: Flag; onClose: () => void; onDone?: (original: string) => void }) {
  const [lon, lat] = fault.point.coordinates as LonLat;
  const near = useGet('/hazard-flags', { query: { lat, lon, radius_m: 1600 } });
  const flags = (near.data?.flags ?? []).filter((f) => f.id !== fault.id && f.status !== 'duplicate' && f.status !== 'cancelled').sort((a, b) => (a.distance_m ?? 0) - (b.distance_m ?? 0)).slice(0, 20);
  const [pick, setPick] = useState<string | null>(null);
  const chosen = pick ?? flags[0]?.id ?? null;
  const [note, setNote] = useState('');
  const mark = useSend(() => moveFault(fault, 'duplicate', { duplicate_of: chosen!, ...(note.trim() ? { note: note.trim() } : {}) }), FAULT_QUERIES, (f) => { onClose(); onDone?.(f.duplicate_of ?? chosen!); }); // the original it joined may be its group’s
  return (
    <Dialog title={Title} sub={`${faultName(fault.id)} · ${coords(lon, lat)}`} onClose={onClose}
      footer={<><Button onClick={onClose}>Cancel</Button><Button kind="primary" icon="link" disabled={!chosen || mark.isPending} onClick={() => mark.mutate(undefined)}>{chosen ? `Mark duplicate of ${faultName(chosen)}` : 'Mark duplicate'}</Button></>}>
      <h3 className="font-label text-label-lg uppercase">Pick the original within a mile</h3>
      <Loaded query={near} what="nearby faults">{() => flags.length ? <Existing flags={flags} value={chosen} onPick={setPick} /> : <p className="font-body text-body-md text-light-on-surface-variant">No other fault within a mile.</p>}</Loaded>
      <label className="flex flex-col gap-gutter-xs font-label text-label-lg">Note (optional)<Input maxLength={500} value={note} onChange={(e) => setNote(e.target.value)} /></label>
      <ErrorNote error={mark.error} />
    </Dialog>
  );
}

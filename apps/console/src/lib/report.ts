// What a report's fields are called, and how an edit becomes the smallest set of operations (R5).
import type { Schemas } from '../api/client.ts';
import { coords, words } from './format.ts';

export type Op = Schemas['RevisionOp'];
export interface Segment { idx: number; start_ms: number; end_ms: number; text: string; words?: { w: string; t_ms: number; end_ms: number; conf?: number }[] }
type Kind = 'text' | 'long' | 'number' | 'yesno' | 'list' | 'hazard' | readonly string[];
interface FieldSpec { key: string; label: string; kind: Kind; max?: number; items?: number; hint?: string }

export const TYPES = ['utility.hazard', 'utility.equipment_noise', 'utility.gas_odor', 'utility.field_report'];
export const FIELDS: FieldSpec[] = [
  { key: 'hazard', label: 'Hazard', kind: 'hazard' },
  { key: 'dispatcher_headline', label: 'Line for the dispatcher', kind: 'text', max: 80 },
  { key: 'asset_type', label: 'Asset type', kind: 'text', max: 60 }, { key: 'asset_id', label: 'Asset', kind: 'text', max: 60 }, { key: 'circuit', label: 'Circuit', kind: 'text', max: 60 },
  { key: 'energized', label: 'Energized', kind: ['yes', 'no', 'unknown'] },
  { key: 'customers_out', label: 'Customers out', kind: 'number' },
  { key: 'safety_hazard', label: 'Danger to people', kind: 'yesno' },
  { key: 'road_access', label: 'Road', kind: ['clear', 'blocked', 'flooded', 'unknown'] },
  { key: 'crew_type_needed', label: 'Crew needed', kind: ['line', 'tree', 'pole', 'transformer', 'substation', 'underground', 'service', 'none', 'unknown'] },
  { key: 'equipment_needed', label: 'Equipment', kind: 'list', max: 60, items: 10, hint: 'Separated by commas' },
  { key: 'related_mentions', label: 'Ties in with', kind: 'list', max: 60, items: 6, hint: 'Assets, circuits or earlier reports, separated by commas' },
  { key: 'notes_for_others', label: 'Note for others', kind: 'long', max: 200, hint: 'Used to draft messages to people nearby' },
  { key: 'summary', label: 'Summary', kind: 'long', max: 500 },
];
/** What was said about the place. People move the pin instead of editing these. */
const SAID: Record<string, string> = { location_phrases: 'Place, as said', location_confidence: 'How sure of the place' };
export const labelOf = (key: string) => FIELDS.find((f) => f.key === key)?.label ?? SAID[key] ?? words(key);

/** A field's value as the form holds it. */
export const toText = (v: unknown): string => (v == null ? '' : Array.isArray(v) ? v.join(', ') : typeof v === 'boolean' ? (v ? 'yes' : 'no') : String(v));
/** And back, or a sentence saying why not. */
export function fromText(spec: FieldSpec, text: string): { value: unknown } | { problem: string } {
  const t = text.trim();
  if (spec.kind === 'number') return /^\d{1,9}$/.test(t) ? { value: Number(t) } : { problem: `${spec.label} must be a whole number.` };
  if (spec.kind === 'yesno') return { value: t === 'yes' };
  if (spec.kind === 'list') {
    const value = t.split(',').map((x) => x.trim()).filter(Boolean);
    if (value.length > spec.items!) return { problem: `${spec.label} takes at most ${spec.items} entries.` };
    return value.some((x) => x.length > spec.max!) ? { problem: `Each entry in ${spec.label} can be at most ${spec.max} characters.` } : { value };
  }
  return { value: t };
}

/** The words that differ between two versions of a segment, as one range that is never empty. */
export function wordOp(transcript_id: string, segment: number, before: string, after: string): Op | null {
  const a = before.split(/\s+/).filter(Boolean), b = after.split(/\s+/).filter(Boolean);
  let from = 0, back = 0;
  while (from < a.length && from < b.length && a[from] === b[from]) from++;
  if (from === a.length && from === b.length) return null;
  while (back < a.length - from && back < b.length - from && a[a.length - 1 - back] === b[b.length - 1 - back]) back++;
  let to = a.length - back, end = b.length - back;
  // Only words added: the range takes in a neighbor, which is written back unchanged.
  if (from === to) { if (from > 0) from--; else { to++; end++; } }
  return { op: 'fix_words', transcript_id, segment, from_word: from, to_word: to, text: b.slice(from, end).join(' ') };
}

export interface Change { label: string; from: string; to: string }
const QUIET = new Set(['version', 'slots', 'confidence', 'spoken_summary', 'updated_at', 'auto_accept_eligible', 'review_policy', 'id']);
const show = (v: unknown): string => (v == null || v === '' || (Array.isArray(v) && !v.length) ? 'Nothing' : typeof v === 'boolean' ? (v ? 'Yes' : 'No') : typeof v === 'object' ? (Array.isArray(v) && v.every((x) => typeof x !== 'object') ? v.join(', ') : JSON.stringify(v)) : String(v));
const place = (l: unknown): string => { const p = (l as { point?: { coordinates: number[] } } | null)?.point; return p ? coords(p.coordinates[0]!, p.coordinates[1]!) : 'Not placed'; };
/** What a stored change did to the report, a line for each value. */
export function changesOf(before: Record<string, unknown>, after: Record<string, unknown>): Change[] {
  const out: Change[] = [], same = (a: unknown, b: unknown) => JSON.stringify(a) === JSON.stringify(b);
  for (const k of new Set([...Object.keys(before), ...Object.keys(after)])) {
    if (QUIET.has(k) || same(before[k], after[k])) continue;
    if (k === 'fields') { const a = (before[k] ?? {}) as Record<string, unknown>, b = (after[k] ?? {}) as Record<string, unknown>; for (const f of new Set([...Object.keys(a), ...Object.keys(b)])) if (!same(a[f], b[f])) out.push({ label: labelOf(f), from: show(a[f]), to: show(b[f]) }); }
    else if (k === 'location') { const from = place(before[k]), to = place(after[k]); out.push({ label: 'Place', from, to: from === to ? `${to}, reviewed` : to }); }
    else out.push({ label: words(k), from: ['type', 'severity', 'review_state'].includes(k) ? words(show(before[k])) : show(before[k]), to: ['type', 'severity', 'review_state'].includes(k) ? words(show(after[k])) : show(after[k]) });
  }
  return out;
}

/** Photo numbers the scouter spoke of: photos counted in the order they were taken, from 1. */
export function numbered<P extends { taken_at: string }>(photos: P[], refs: { photo: number; about: string }[] = []) {
  return photos.toSorted((a, b) => Date.parse(a.taken_at) - Date.parse(b.taken_at)).map((p, i) => ({ p, n: i + 1, about: refs.find((r) => r.photo === i + 1)?.about ?? null }));
}

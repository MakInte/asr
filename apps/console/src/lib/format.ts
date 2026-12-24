// Words and numbers the way the mockups write them.
import type { Schemas } from '../api/client.ts';

type Severity = Schemas['HazardFlag']['severity'];
export type FaultStatus = Schemas['HazardFlagStatus'];

/** Short names for ULIDs: people read the end of the id, so that is what's shown. The full id is on hover. */
const short = (prefix: string) => (id: string) => `${prefix}-${id.slice(-4).toUpperCase()}`;
export const faultName = short('FLT');
export const reportName = short('RPT');
export const zoneName = short('PZ');
export const alertName = short('ALT');
export const orderName = short('WO');

export const words = (code: string) => { const s = code.replace(/^.*?\.(?=[a-z])/, '').replace(/@.*$/, '').replaceAll('_', ' '); return s.charAt(0).toUpperCase() + s.slice(1); };

/** The queue's three severity bands (Crit / Elev / Adv) over the API's five severities. */
export type Band = 'critical' | 'elevated' | 'advisory';
export const BANDS: Record<Band, Severity[]> = { critical: ['critical'], elevated: ['high', 'medium'], advisory: ['low', 'info'] };
export const bandOf = (s: Severity): Band => (s === 'critical' ? 'critical' : s === 'high' || s === 'medium' ? 'elevated' : 'advisory');

export const STATUS_LABEL: Record<FaultStatus, string> = {
  reported: 'Reported', assigned: 'Assigned', in_progress: 'In progress', remediated: 'Remediated',
  verified: 'Verified', cancelled: 'Cancelled', duplicate: 'Duplicate',
};
export const CLOSED: FaultStatus[] = ['verified', 'cancelled', 'duplicate'];
export const OPEN: FaultStatus[] = ['reported', 'assigned', 'in_progress', 'remediated'];

/** 90 → "1m", 6120 → "1h 42m". */
export function duration(seconds: number | null | undefined): string {
  if (seconds == null) return '—';
  const m = Math.floor(seconds / 60);
  if (m < 1) return '<1m';
  if (m < 60) return `${m}m`;
  const h = Math.floor(m / 60);
  if (h < 48) return m % 60 ? `${h}h ${m % 60}m` : `${h}h`;
  return `${Math.floor(h / 24)}d`;
}
/** A fault's score (0–100, high is worse) as a work order's priority (1–5, 1 is most urgent). */
export const orderPriority = (score: number | null | undefined) => (score == null ? 3 : Math.max(1, Math.min(5, 5 - Math.floor(score / 20))));
export const ago = (iso: string, now = Date.now()) => duration(Math.max(0, (now - Date.parse(iso)) / 1000));

export const clock = (iso: string | number | Date) => new Date(iso).toLocaleTimeString('en-US', { hour: '2-digit', minute: '2-digit', hourCycle: 'h23' });
export const clockZone = (iso: string | number | Date) => new Date(iso).toLocaleTimeString('en-US', { hour: '2-digit', minute: '2-digit', hourCycle: 'h23', timeZoneName: 'short' });
export const full = (iso: string | number | Date) => new Date(iso).toLocaleString('en-US', { dateStyle: 'medium', timeStyle: 'long' });

export const count = (n: number) => n.toLocaleString('en-US');
/** US units: field crews work in feet and miles. */
export const distance = (m: number) => { const ft = m / 0.3048; return ft < 1000 ? `${Math.round(ft)} ft` : `${(ft / 5280).toFixed(1)} mi`; };
export const coords = (lon: number, lat: number) => `${Math.abs(lat).toFixed(4)}° ${lat >= 0 ? 'N' : 'S'}, ${Math.abs(lon).toFixed(4)}° ${lon >= 0 ? 'E' : 'W'}`;

const R = 6371008.8;
const rad = (d: number) => (d * Math.PI) / 180;
export function metersBetween(a: readonly number[], b: readonly number[]): number {
  const [lon1 = 0, lat1 = 0] = a, [lon2 = 0, lat2 = 0] = b;
  const h = Math.sin(rad(lat2 - lat1) / 2) ** 2 + Math.cos(rad(lat1)) * Math.cos(rad(lat2)) * Math.sin(rad(lon2 - lon1) / 2) ** 2;
  return 2 * R * Math.asin(Math.sqrt(h));
}

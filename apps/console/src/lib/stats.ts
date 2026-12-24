// Roster statistics (§7.23): which columns there are, how each reads, and the same answer as a spreadsheet.
import type { Schemas } from '../api/client.ts';

export type Row = Schemas['RosterStats']['scouters'][number];
type Figures = Omit<Row, 'user_id' | 'display_name'>;
export const MAX_DAYS = 92;

/** 5400 → "1h 30m". Hours don't roll over into days: a week on shift reads as hours. */
export function hm(seconds: number | null | undefined): string {
  if (seconds == null) return '–';
  if (seconds > 0 && seconds < 59.5) return `${Math.max(1, Math.round(seconds))}s`;
  const m = Math.round(seconds / 60), h = Math.floor(m / 60);
  return h ? (m % 60 ? `${h}h ${m % 60}m` : `${h}h`) : `${m}m`;
}
type Kind = 'time' | 'count' | 'rate' | 'share';
export interface Column { key: string; head: string; hint: string; kind: Kind; of: (r: Figures) => number | null | undefined }
const state = (key: keyof Figures['time_in_state_s'], head: string): Column => ({ key, head, hint: `Time in the state “${head}”`, kind: 'time', of: (r) => r.time_in_state_s[key] });
export const COLUMNS: Column[] = [
  { key: 'on_shift', head: 'On shift', hint: 'Time on shift, every state but “Off shift”', kind: 'time', of: (r) => r.on_shift_s },
  { key: 'shifts', head: 'Shifts', hint: 'Shifts that began in the window', kind: 'count', of: (r) => r.shifts },
  { key: 'reports', head: 'Reports', hint: 'Reports made', kind: 'count', of: (r) => r.reports },
  { key: 'per_hour', head: 'Reports an hour', hint: 'Reports for each hour on shift', kind: 'rate', of: (r) => r.reports_per_on_shift_hour },
  { key: 'found', head: 'Faults found', hint: 'Faults first reported', kind: 'count', of: (r) => r.faults_found },
  { key: 'resolved', head: 'Faults resolved', hint: 'Faults fixed', kind: 'count', of: (r) => r.faults_resolved },
  { key: 'first_median', head: 'First report, median', hint: 'From the start of a shift to its first report', kind: 'time', of: (r) => (r.first_report_in_shift.count ? r.first_report_in_shift.median_s : null) },
  { key: 'first_p90', head: 'First report, 90% within', hint: 'Nine shifts in ten had a first report within this time', kind: 'time', of: (r) => (r.first_report_in_shift.count ? r.first_report_in_shift.p90_s : null) },
  { key: 'first_count', head: 'Shifts with a report', hint: 'How many shifts the first-report times come from', kind: 'count', of: (r) => r.first_report_in_shift.count },
  { key: 'no_report', head: 'Shifts without a report', hint: 'Counted, not timed', kind: 'count', of: (r) => r.first_report_in_shift.shifts_without_report },
  { key: 'check_median', head: 'Transcript check, median', hint: 'From a transcript being ready to the scouter sending it', kind: 'time', of: (r) => (r.verify_turnaround.count ? r.verify_turnaround.median_s : null) },
  { key: 'check_p90', head: 'Transcript check, 90% within', hint: 'Nine checks in ten were done within this time', kind: 'time', of: (r) => (r.verify_turnaround.count ? r.verify_turnaround.p90_s : null) },
  { key: 'check_count', head: 'Transcripts checked', hint: 'How many checks the times come from', kind: 'count', of: (r) => r.verify_turnaround.count },
  { key: 'timed_out', head: 'Checks timed out', hint: 'Not checked in time. Counted, not timed', kind: 'count', of: (r) => r.verify_turnaround.timed_out },
  { key: 'received', head: 'Messages received', hint: 'Dispatch messages sent to them', kind: 'count', of: (r) => r.messages?.received },
  { key: 'acked', head: 'Messages acknowledged', hint: 'How many of those they acknowledged', kind: 'count', of: (r) => r.messages?.acknowledged },
  { key: 'ack_share', head: 'Share acknowledged', hint: 'Acknowledged out of received', kind: 'share', of: (r) => r.messages?.acknowledged_share },
  state('available', 'Available'), state('reporting', 'Recording a report'), state('verifying', 'Checking a transcript'), state('en_route', 'On the way'), state('on_job', 'On a job'), state('unavailable', 'Unavailable'), state('off_shift', 'Off shift'),
];

export const show = (c: Column, r: Figures): string => {
  const v = c.of(r);
  if (v == null) return '–';
  return c.kind === 'time' ? hm(v) : c.kind === 'share' ? `${Math.round(v * 100)}%` : c.kind === 'rate' ? v.toFixed(1) : v.toLocaleString('en-US');
};

/** By a column's number, or by name; people with no number come last either way. */
export function sorted(rows: readonly Row[], key: string, down: boolean): Row[] {
  const c = COLUMNS.find((x) => x.key === key), name = (a: Row, b: Row) => (a.display_name ?? '').localeCompare(b.display_name ?? '');
  if (!c) return rows.toSorted((a, b) => (down ? name(b, a) : name(a, b)));
  return rows.toSorted((a, b) => { const x = c.of(a), y = c.of(b); if (x == null || y == null) return x == null && y == null ? name(a, b) : x == null ? 1 : -1; return (down ? y - x : x - y) || name(a, b); });
}

/** A name that begins like a formula gets an apostrophe, so a spreadsheet shows it and never runs it. */
const cell = (v: string | number | null | undefined) => { let s = String(v ?? ''); if (typeof v === 'string' && /^[=+\-@\t\r]/.test(s)) s = `'${s}`; return /[",\n\r]/.test(s) ? `"${s.replaceAll('"', '""')}"` : s; };
const SUFFIX: Record<Kind, string> = { time: ' (seconds)', count: '', rate: '', share: ' (0 to 1)' };
export const toCsv = (rows: readonly Row[]): string =>
  [['Name', 'User id', ...COLUMNS.map((c) => c.head + SUFFIX[c.kind])], ...rows.map((r) => [r.display_name, r.user_id, ...COLUMNS.map((c) => c.of(r))])].map((l) => l.map(cell).join(',')).join('\r\n') + '\r\n';

/** What is wrong with a window the user typed, or null. The server refuses the same ones. */
export function windowProblem(from: string | null, to: string | null, now: number): string | null {
  if (!from || !to) return 'Choose both a start and an end.';
  const a = Date.parse(from), b = Date.parse(to);
  if (a >= b) return 'The start has to come before the end.';
  if (b > now + 60_000) return 'The end can’t be in the future.';
  if (b - a > MAX_DAYS * 86_400_000) return `A window can be at most ${MAX_DAYS} days.`;
  return null;
}

import { describe, expect, it } from 'vitest';
import { COLUMNS, hm, show, sorted, toCsv, windowProblem, type Row } from '../src/lib/stats.ts';

const row = (display_name: string, o: Partial<Row> = {}): Row => ({
  user_id: `id-${display_name}`, display_name, on_shift_s: 3600, shifts: 1, reports: 2, reports_per_on_shift_hour: 2, faults_found: 0, faults_resolved: 0,
  time_in_state_s: { off_shift: 0, available: 3600, reporting: 0, verifying: 0, en_route: 0, on_job: 0, unavailable: 0 },
  first_report_in_shift: { count: 1, median_s: 600, p90_s: 900, shifts_without_report: 0 }, verify_turnaround: { count: 0, median_s: null, p90_s: null, timed_out: 0 },
  messages: { received: 0, acknowledged: 0, acknowledged_share: null }, ...o,
});
const column = (key: string) => COLUMNS.find((c) => c.key === key)!;

describe('roster statistics', () => {
  it('writes times in hours and minutes', () => {
    expect([0, 40, 90, 3600, 5400, 200_000, null].map(hm)).toEqual(['0m', '40s', '2m', '1h', '1h 30m', '55h 33m', '–']);
  });
  it('shows a dash, not a zero, for what could not be measured', () => {
    expect(show(column('check_median'), row('A'))).toBe('–');
    expect(show(column('ack_share'), row('A'))).toBe('–');
    expect(show(column('per_hour'), row('A', { reports_per_on_shift_hour: null }))).toBe('–');
    expect(show(column('ack_share'), row('A', { messages: { received: 4, acknowledged: 3, acknowledged_share: 0.75 } }))).toBe('75%');
  });
  it('puts people with no number last whichever way it sorts', () => {
    const rows = [row('B', { reports_per_on_shift_hour: null }), row('A', { reports_per_on_shift_hour: 1 }), row('C', { reports_per_on_shift_hour: 3 })];
    expect(sorted(rows, 'per_hour', true).map((r) => r.display_name)).toEqual(['C', 'A', 'B']);
    expect(sorted(rows, 'per_hour', false).map((r) => r.display_name)).toEqual(['A', 'C', 'B']);
    expect(sorted(rows, 'name', true).map((r) => r.display_name)).toEqual(['C', 'B', 'A']);
  });
  it('writes a spreadsheet that quotes commas and never holds a formula', () => {
    const [head, first, second] = toCsv([row('Chen, L.'), row('=HYPERLINK("x")')]).split('\r\n');
    expect(head).toMatch(/^Name,User id,On shift \(seconds\),Shifts,/);
    expect(first).toMatch(/^"Chen, L\.","id-Chen, L\."/);
    expect(second!.startsWith(`"'=HYPERLINK(""x"")"`)).toBe(true);
    expect(head!.match(/"[^"]*"|[^,]+/g)).toHaveLength(COLUMNS.length + 2);
  });
  it('refuses the windows the server would', () => {
    const now = Date.parse('2026-12-24T12:00:00Z'), d = (n: number) => new Date(now - n * 86_400_000).toISOString();
    expect(windowProblem(d(1), d(0), now)).toBeNull();
    expect(windowProblem(null, d(0), now)).toMatch(/both/);
    expect(windowProblem(d(0), d(1), now)).toMatch(/before/);
    expect(windowProblem(d(1), d(-1), now)).toMatch(/future/);
    expect(windowProblem(d(93), d(0), now)).toMatch(/92 days/);
  });
});

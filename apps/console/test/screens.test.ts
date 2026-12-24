import { describe, expect, it } from 'vitest';
import { answered, unfinished } from '../src/screens/closeout.tsx';
import { asText } from '../src/screens/digest.tsx';
import { funnel, samples } from '../src/screens/kpis.tsx';
import { reasons } from '../src/screens/search.tsx';

describe('closeout checklist', () => {
  const torque = { id: 't', text: 'Torque', kind: 'number' as const, min: 42, max: 48 };
  it('holds numbers to their limits', () => { expect([41.9, 42, 48, 48.1, NaN, '45'].map((v) => answered(torque, v))).toEqual([false, true, true, false, false, false]); });
  it('takes a no as an answer, but not an unticked check', () => {
    expect(answered({ id: 'a', text: '', kind: 'yes_no' }, false)).toBe(true);
    expect(answered({ id: 'a', text: '', kind: 'check' }, false)).toBe(false);
  });
  it('lets an optional item be empty but never wrong', () => {
    const list = [{ ...torque, required: false }];
    expect(unfinished(list, {})).toHaveLength(0);
    expect(unfinished(list, { t: 99 })).toHaveLength(1);
  });
  it('wants every required item', () => { expect(unfinished([torque, { id: 'c', text: '', kind: 'check' }], { t: 45, c: false }).map((i) => i.id)).toEqual(['c']); });
});

describe('storm numbers', () => {
  it('leaves duplicates and cancelled faults out of the shares', () => {
    const f = funnel({ reported: 1, assigned: 1, in_progress: 0, remediated: 0, verified: 2, cancelled: 3, duplicate: 4 });
    expect([f.total, f.left, f.rows.map((r) => r.share)]).toEqual([4, 7, [0.25, 0.25, 0, 0, 0.5]]);
  });
  it('divides by nothing without NaN', () => {
    expect(funnel({ reported: 0, assigned: 0, in_progress: 0, remediated: 0, verified: 0, cancelled: 0, duplicate: 0 }).rows.every((r) => r.share === 0)).toBe(true);
  });
  it('asks for whole hours inside the storm, seven at most', () => {
    const now = Date.parse('2026-12-18T20:39:00Z');
    expect(samples('2026-12-18T18:30:00Z', null, now)).toEqual(['2026-12-18T19:00:00.000Z', '2026-12-18T20:00:00.000Z']);
    expect(samples('2026-12-17T00:00:00Z', null, now)).toHaveLength(7);
    expect(samples('2026-12-17T00:00:00Z', '2026-12-17T01:10:00Z', now)).toEqual(['2026-12-17T00:00:00.000Z', '2026-12-17T01:00:00.000Z']);
  });
});

describe('search', () => {
  it('says why a result is there', () => {
    expect(reasons({ kind: 'fault', matched: ['asset', 'meaning'], asset: 'Feeder 12' })).toBe('On Feeder 12, similar meaning');
    expect(reasons({ kind: 'report', matched: ['some_words'], asset: null })).toBe('Some of the words');
  });
});

describe('digest', () => {
  it('copies as text, section by section, in the order of the screen', () => {
    const line = (key: string, text: string) => ({ key, section: key.split('.')[0] as 'open', text, count: 1, refs: [], more: 0 });
    const text = asText({ as_of: '2026-12-24T18:00:00Z', lines: [line('open.total', '1 fault is open: 1 high.'), line('changes.filed', '1 fault was filed.'), line('changes.fixed', '1 fault was fixed.')] }, 'Storm A');
    expect(text.split('\n').slice(1)).toEqual(['', 'Open Now', '- 1 fault is open: 1 high.', '', 'What Changed', '- 1 fault was filed.', '- 1 fault was fixed.']);
    expect(text).toMatch(/^Storm A, as of \d\d:\d\d /);
  });
});

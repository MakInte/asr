import { describe, expect, it } from 'vitest';
import { ageBand, onMap, placeText, sideBySide, type Scouter } from '../src/lib/scouters.ts';
import { covered, during, readSpan } from '../src/lib/span.ts';

const NOW = Date.parse('2026-12-20T18:00:00Z'), fix = (min: number) => new Date(NOW - min * 60_000).toISOString();
const person = (x: Partial<Scouter>) => ({ state: 'available', position: { lat: 47.6, lon: -122.3 }, position_source: 'live', last_fix_at: fix(1), ...x }) as Scouter;

describe('scouters on the map', () => {
  it('says whether a place is live or from the last report, and how old it is', () => {
    expect(placeText(person({}), NOW)).toMatch(/^Live, .+ ago$/);
    expect(placeText(person({ position_source: 'last_report', last_fix_at: fix(40) }), NOW)).toMatch(/^Last report, 40.* ago$/);
    expect(placeText(person({ position: null, position_source: 'none', last_fix_at: null }), NOW)).toBe('No place');
  });
  it('fades with age, and treats a place with no time as old', () => {
    expect([1, 5, 6, 30, 31].map((m) => ageBand({ last_fix_at: fix(m) }, NOW))).toEqual(['fresh', 'fresh', 'aging', 'aging', 'old']);
    expect(ageBand({ last_fix_at: null }, NOW)).toBe('old');
  });
  it('puts people at one place side by side', () => {
    const far = person({ position: { lat: 48, lon: -122 } } as Partial<Scouter>);
    expect(sideBySide([person({}), far, person({})]).map(([, n]) => n)).toEqual([-0.5, 0.5, 0]);
  });
  it('draws only people on shift with a place', () => {
    expect(onMap([person({}), person({ state: 'off_shift' }), person({ position: null })])).toHaveLength(1);
  });
});

describe('the time chosen on the map', () => {
  it('reads only a whole, forward span', () => {
    expect(readSpan('2026-12-20T10:00:00Z~2026-12-20T11:00:00Z')).toEqual(['2026-12-20T10:00:00Z', '2026-12-20T11:00:00Z']);
    for (const bad of [null, '', 'x', 'a~b', '2026-12-20T11:00:00Z~2026-12-20T10:00:00Z', '2026-12-20T10:00:00Z~2026-12-20T11:00:00Z~']) expect(readSpan(bad)).toBeNull();
  });
  it('compares times, not their text, and leaves out the end', () => {
    const s = readSpan('2026-12-20T10:00:00Z~2026-12-20T11:00:00Z');
    expect(['2026-12-20T10:00:00.000+00:00', '2026-12-20T05:30:00-05:00', '2026-12-20T11:00:00Z', '2026-12-20T09:59:59Z'].map((t) => during(t, s))).toEqual([true, true, false, false]);
    expect(during('2020-01-01T00:00:00Z', null)).toBe(true);
  });
  it('finds the bars it covers', () => {
    const bars = [10, 11, 12, 13].map((h) => ({ from: `2026-12-20T${h}:00:00Z`, to: `2026-12-20T${h + 1}:00:00Z` }));
    expect(covered(bars, ['2026-12-20T11:00:00Z', '2026-12-20T13:00:00Z'])).toEqual([1, 2]);
    expect(covered(bars, ['2026-12-20T11:20:00Z', '2026-12-20T11:40:00Z'])).toEqual([1, 1]);
    expect(covered(bars, ['2026-12-21T11:00:00Z', '2026-12-21T12:00:00Z'])).toBeNull();
    expect(covered(bars, null)).toBeNull();
  });
});

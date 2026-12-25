import { describe, expect, it } from 'vitest';
import { axisTop, bucketFor, bucketForStorm, HOT, middle, paintHot, RAMP, seriesOf, step, trimmed, utc, valueOf, type Timeline } from '../src/lib/analysis.ts';

const time = (...rows: Record<string, number>[]): Timeline => ({
  bucket: '1h', bucket_s: 3600, filters: { from: null, to: null, days: 30, storm: null, hazard: null }, total: 0, types: [],
  buckets: rows.map((by_type, i) => ({ from: `2026-12-24T0${i}:00:00Z`, to: `2026-12-24T0${i + 1}:00:00Z`, total: Object.values(by_type).reduce((a, b) => a + b, 0), by_type, by_severity: {} })),
});

describe('analysis', () => {
  it('picks bars that suit the window', () => {
    expect([0.3, 7, 30].map((d) => bucketFor(d * 86_400_000))).toEqual(['15m', '1h', '1d']);
  });
  it('suits a storm’s bars to the storm, and widens them when it was long ago', () => {
    const day = 86_400_000, at = (ago: number) => bucketForStorm(0, day / 2, ago * day);
    expect([1, 14, 40, 200].map(at)).toEqual(['15m', '15m', '1h', '1d']);
  });
  it('drops the empty bars after a storm, not the ones inside it', () => {
    expect(trimmed(time({ a: 1 }, {}, { a: 2 }, {}, {}).buckets)).toHaveLength(3);
    expect(trimmed(time({}, {}).buckets)).toHaveLength(0);
  });
  it('keeps a hazard type’s color when a filter takes the others away', () => {
    const colors = new Map<string, string>(), all = seriesOf(time({ a: 9, b: 3, c: 1 }), 'type', colors), less = seriesOf(time({ c: 1, d: 5 }), 'type', colors);
    expect(less.find((s) => s.key === 'c')!.color).toBe(all.find((s) => s.key === 'c')!.color);
    expect(new Set([...all, ...less].map((s) => s.color)).size).toBe(4);
  });
  it('folds the eighth type and on into one part, and loses none', () => {
    const t = time(Object.fromEntries('abcdefghij'.split('').map((k, i) => [k, 20 - i]))), s = seriesOf(t, 'type', new Map());
    expect(s.map((x) => x.key)).toEqual(['a', 'b', 'c', 'd', 'e', 'f', 'g', 'other']);
    expect(s.reduce((n, x) => n + valueOf(t.buckets[0]!, 'type', x.key, s), 0)).toBe(t.buckets[0]!.total);
  });
  it('puts the darkest step only at the top of the density scale', () => {
    expect([0, 19, 21, 99, 100].map((v) => step(v, 100))).toEqual([0, 0, 1, 4, 4]);
    expect(step(3, 0)).toBe(0);
    expect(RAMP).toHaveLength(5);
  });
  it('colors a cell by its class and finds its middle', () => {
    const cell = { type: 'Feature' as const, geometry: { type: 'Polygon', coordinates: [[[0, 0], [2, 0], [2, 2], [0, 2], [0, 0]]] }, properties: { col: 0, row: 0, class: 'hot' as const } };
    expect(paintHot({ features: [cell] } as never)[0]!.properties!.color).toBe(HOT.hot);
    expect(middle(cell)).toEqual([1, 1]);
  });
  it('has an even top to its axis, so its middle line is a whole number', () => {
    expect([0, 1, 3, 7, 9, 13, 95, 130].map(axisTop)).toEqual([2, 2, 4, 8, 10, 20, 100, 200]);
  });
  it('labels bars in UTC', () => {
    expect(utc('2026-12-24T23:15:00Z', '15m')).toBe('Dec 24, 23:15');
    expect(utc('2026-12-24T00:00:00Z', '1d')).toBe('Dec 24');
  });
});

import { describe, expect, it } from 'vitest';
import { onTop, type FeedItem } from '../src/api/feed.ts';
import { blocks, quoted } from '../src/lib/markdown.tsx';
import { readScenario } from '../src/screens/drills.tsx';
import { linksOf, ruleOf } from '../src/screens/feed.tsx';

const item = (seq: number, refs = {}) => ({ seq, refs }) as FeedItem;

describe('feed', () => {
  it('adds new items on top, once each', () => {
    const had = { items: [item(3), item(2)], head: 3, before: 2 };
    const now = onTop(had, [item(3), item(4), item(5)], 5);
    expect([now.items.map((i) => i.seq), now.head, now.before]).toEqual([[5, 4, 3, 2], 5, 2]);
  });
  it('keeps a thousand, and reads the rest again', () => {
    const now = onTop({ items: Array.from({ length: 1000 }, (_, i) => item(1000 - i)), head: 1000, before: null }, [item(1001)], 1001);
    expect([now.items.length, now.items[0]!.seq, now.before]).toEqual([1000, 1001, 2]);
  });
  it('turns the page’s fields into a rule', () => {
    expect(ruleOf({ types: 'fault_filed,break_glass', severity: 'high', bbox: '-122.3,47.6,-122.2,47.7' })).toEqual({ types: ['fault_filed', 'break_glass'], min_severity: 'high', bbox: [-122.3, 47.6, -122.2, 47.7] });
    expect(ruleOf({})).toEqual({});
  });
  it('links only where the person may go', () => {
    const i = item(1, { flag_id: 'flt_1', other_flag_id: 'flt_2', weather_layer_id: 'wx_1' });
    expect(linksOf(i, () => false)).toEqual([['First fault', '/?fault=flt_1'], ['Second fault', '/?fault=flt_2']]);
    expect(linksOf(i, () => true)).toHaveLength(3);
  });
});

describe('guides', () => {
  it('reads headings, lists, tables and paragraphs', () => {
    const b = blocks('# Title\n\nOne\ntwo.\n\n- a\n- b\n  more\n\n1. x\n\n| h | i |\n|---|---|\n| 1 | 2 |\n\n```\n# not a heading\n```\n> said');
    expect(b.map((x) => x.kind)).toEqual(['h', 'p', 'ul', 'ol', 'table', 'code', 'quote']);
    expect([b[1], b[2], b[4]]).toEqual([{ kind: 'p', level: 0, text: 'One two.' }, { kind: 'ul', items: ['a', 'b more'] }, { kind: 'table', rows: [['h', 'i'], ['1', '2']] }]);
  });
  it('gets through anything', () => { for (const s of ['', '-', '|', '| a', '```', '>', '#', '****', '- a\n> b\n# c', '<script>alert(1)</script>', '1.\n\n\n']) expect(Array.isArray(blocks(s))).toBe(true); });
  it('finds a quote through its Markdown', () => {
    expect(quoted('Keep everyone at least **35 feet** away.', 'Keep everyone at least 35 feet away.')).toBe(true);
    expect([quoted('Call first.', 'Keep back'), quoted('Call first.', undefined), quoted('', 'x')]).toEqual([false, false, false]);
  });
});

describe('drill scripts', () => {
  const call = { id: 'a', part: 'east-1', at_s: 60, point: [-89.6, 39.8], say: 'Wire down.' };
  it('names every part once: crew members and callers', () => {
    const r = readScenario(JSON.stringify({ version: 1, name: 'x', crews: [{ name: 'E', members: ['east-2', 'east-1'] }], calls: [call] }));
    expect('parts' in r && r.parts).toEqual(['east-1', 'east-2']);
  });
  it('says what is wrong', () => {
    const wrong = (x: unknown) => (readScenario(typeof x === 'string' ? x : JSON.stringify(x)) as { error: string }).error;
    expect(wrong('{')).toMatch(/valid JSON/); expect(wrong([])).toMatch(/one JSON object/); expect(wrong({ version: 2 })).toMatch(/version/);
    expect(wrong({ version: 1, name: 'x', calls: [] })).toMatch(/at least one/); expect(wrong({ version: 1, name: 'x', calls: [call, { ...call, at_s: 'soon' }] })).toMatch(/^Call 2/);
  });
});

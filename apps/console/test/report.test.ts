import { describe, expect, it } from 'vitest';
import { changesOf, FIELDS, fromText, numbered, wordOp } from '../src/lib/report.ts';

const apply = (text: string, op: ReturnType<typeof wordOp>) => { if (!op || op.op !== 'fix_words') return text; const w = text.split(/\s+/); return [...w.slice(0, op.from_word), ...op.text.split(/\s+/).filter(Boolean), ...w.slice(op.to_word)].join(' '); };

describe('word edits', () => {
  it.each([
    ['pole forty is down', 'pole fourteen is down'], ['is down', 'pole is down'], ['pole down', 'pole is down'], ['pole is', 'pole is down'],
    ['the the pole', 'the pole'], ['a b a b', 'a b'], ['a b', 'a b a b'], ['wrong', 'right words here'], ['cut this out', 'cut out'],
  ])('%s → %s', (a, b) => {
    const op = wordOp('tr_1', 0, a, b);
    if (op?.op !== 'fix_words') throw new Error('no edit');
    expect(op.from_word).toBeLessThan(op.to_word);
    expect(op.to_word).toBeLessThanOrEqual(a.split(' ').length);
    expect(apply(a, op)).toBe(b);
  });
  it('sends nothing when only spacing changed', () => { expect(wordOp('tr_1', 0, 'pole is down', ' pole  is down ')).toBeNull(); });
  it('names only the words that changed', () => { expect(wordOp('tr_1', 2, 'pole forty is down', 'pole fourteen is down')).toEqual({ op: 'fix_words', transcript_id: 'tr_1', segment: 2, from_word: 1, to_word: 2, text: 'fourteen' }); });
});

describe('fields', () => {
  const spec = (k: string) => FIELDS.find((f) => f.key === k)!;
  it('reads a list, and refuses one that is too long', () => {
    expect(fromText(spec('equipment_needed'), 'chipper, , bucket truck ')).toEqual({ value: ['chipper', 'bucket truck'] });
    expect(fromText(spec('related_mentions'), 'a,b,c,d,e,f,g')).toHaveProperty('problem');
    expect(fromText(spec('equipment_needed'), 'x'.repeat(61))).toHaveProperty('problem');
  });
  it('reads a count only from digits', () => { expect(fromText(spec('customers_out'), '40')).toEqual({ value: 40 }); expect(fromText(spec('customers_out'), 'forty')).toHaveProperty('problem'); expect(fromText(spec('customers_out'), '')).toHaveProperty('problem'); });
});

it('says what a change did, and leaves out what the server keeps for itself', () => {
  const at = (x: number) => ({ verdict: 'pin', point: { type: 'Point', coordinates: [x, 47.6] } });
  expect(changesOf({ version: 1, severity: 'low', fields: { road_access: 'clear', a: 1 }, location: at(-122.3) }, { version: 2, severity: 'high', fields: { road_access: 'blocked', a: 1 }, location: at(-122.4) })).toEqual([
    { label: 'Severity', from: 'Low', to: 'High' }, { label: 'Road', from: 'clear', to: 'blocked' }, { label: 'Place', from: '47.6000° N, 122.3000° W', to: '47.6000° N, 122.4000° W' },
  ]);
  expect(changesOf({}, {})).toEqual([]);
});

it('counts photos in the order they were taken', () => {
  const p = (id: string, taken_at: string) => ({ id, taken_at });
  expect(numbered([p('b', '2026-01-01T00:02:00Z'), p('a', '2026-01-01T00:01:00Z')], [{ photo: 2, about: 'the wire' }]).map((x) => [x.p.id, x.n, x.about])).toEqual([['a', 1, null], ['b', 2, 'the wire']]);
});

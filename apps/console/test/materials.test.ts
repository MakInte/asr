import { describe, expect, it } from 'vitest';
import { csv } from '../src/lib/csv.ts';
import { amount, costOf, dollars, sumOf, type Line } from '../src/lib/materials.ts';

const line = (code: string, quantity: number, o: Partial<Line> = {}): Line => ({ code, name: code, unit: 'each', quantity, reports: 1, unquantified: 0, ...o });
const prices = new Map<string, number | null>([['INS', 38.5], ['POLE', null], ['FREE', 0]]);

describe('materials', () => {
  it('keeps “no price” apart from “costs nothing”', () => {
    expect([line('INS', 4), line('POLE', 2), line('GONE', 1), line('FREE', 3)].map((l) => costOf(l, prices))).toEqual([154, null, null, 0]);
  });
  it('adds up what it can and counts what it left out', () => {
    expect(sumOf([line('INS', 4, { unquantified: 2 }), line('POLE', 2), line('GONE', 1)], prices)).toEqual({ total: 154, unpriced: 2, vague: 1 });
  });
  it('says an amount nobody gave was not said', () => {
    expect([line('W', 1200, { unit: 'ft' }), line('P', 2), line('X', 0, { unquantified: 1 })].map(amount)).toEqual(['1,200 ft', '2', 'Not said']);
    expect([dollars(3.5), dollars(12345.6)]).toEqual(['$3.50', '$12,346']);
  });
});
describe('csv', () => {
  it('quotes what needs it and defuses formulas, but leaves negative numbers alone', () => {
    expect(csv([['a,b', '=1+1', -122.3], ['say "hi"', null, 0]])).toBe('"a,b",\'=1+1,-122.3\r\n"say ""hi""",,0\r\n');
  });
});

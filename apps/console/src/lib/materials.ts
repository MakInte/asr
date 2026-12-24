// Materials named in a storm's reports, with what the catalogue says they cost (§7.4).
import type { Schemas } from '../api/client.ts';
export type Line = Schemas['MaterialLine'];

/** A line's cost, or null when the catalogue has no price for it. Never a guess, and never zero for "don't know". */
export const costOf = (l: Line, prices: ReadonlyMap<string, number | null>): number | null => { const each = prices.get(l.code); return each == null ? null : each * l.quantity; };
/** What the priced lines come to, and how many have no price or were named without an amount: the sum leaves those out. */
export function sumOf(lines: readonly Line[], prices: ReadonlyMap<string, number | null>): { total: number; unpriced: number; vague: number } {
  const costs = lines.map((l) => costOf(l, prices));
  return { total: costs.reduce<number>((s, c) => s + (c ?? 0), 0), unpriced: costs.filter((c) => c === null).length, vague: lines.filter((l) => l.unquantified > 0).length };
}
export const dollars = (n: number) => n.toLocaleString('en-US', { style: 'currency', currency: 'USD', maximumFractionDigits: n < 100 ? 2 : 0 });
export const amount = (l: Line) => (l.quantity ? `${l.quantity.toLocaleString('en-US')}${l.unit && l.unit !== 'each' ? ` ${l.unit}` : ''}` : 'Not said');

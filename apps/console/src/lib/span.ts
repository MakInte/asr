// The stretch of time chosen on the ops map's timeline, as the address carries it: `from~to`, both UTC.
export type Span = [from: string, to: string];

export function readSpan(text: string | null): Span | null {
  const [a, b, more] = text?.split('~') ?? [];
  return a && b && more === undefined && Date.parse(a) < Date.parse(b) ? [a, b] : null;
}
/** Whether something filed at `iso` is in the span. Times are compared as times: the server's text for one can differ. */
export const during = (iso: string, s: Span | null) => !s || (Date.parse(iso) >= Date.parse(s[0]) && Date.parse(iso) < Date.parse(s[1]));
/** The bars a span covers, first and last, or null when it covers none. */
export function covered(bars: readonly { from: string; to: string }[], s: Span | null): [number, number] | null {
  if (!s) return null;
  const a = bars.findIndex((b) => Date.parse(b.to) > Date.parse(s[0])), b = bars.findLastIndex((x) => Date.parse(x.from) < Date.parse(s[1]));
  return a < 0 || b < a ? null : [a, b];
}

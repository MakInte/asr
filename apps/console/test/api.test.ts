import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { DEFAULT_HAZARDS } from '../src/lib/hazards.ts';
import { buildPath } from '../src/api/client.ts';
import { sse } from '../src/api/live.ts';
import { anchorOf, centerOf, reportShapes } from '../src/map/shapes.ts';

describe('buildPath', () => {
  it('fills, escapes and repeats', () => { expect(buildPath('/a/{id}', { id: 'x/y' }, { s: ['1', '2'], none: null, empty: '', zero: 0 })).toBe('/a/x%2Fy?s=1&s=2&zero=0'); });
  it('refuses a missing part', () => { expect(() => buildPath('/a/{id}')).toThrow('id'); });
});

describe('sse', () => {
  const read = async (...chunks: string[]) => {
    const body = new ReadableStream<Uint8Array>({ start(c) { for (const s of chunks) c.enqueue(new TextEncoder().encode(s)); c.close(); } });
    const out = []; for await (const e of sse(body)) out.push(e); return out;
  };
  it('joins events split anywhere and keeps heartbeats', async () => {
    expect(await read('id: 7\nda', 'ta: {"a":1}\n', '\n: beat\n\ndata: x\ndata: y\n\n')).toEqual([{ id: '7', data: '{"a":1}' }, { id: undefined, data: null }, { id: undefined, data: 'x\ny' }]);
  });
  it('reads CRLF, even split between chunks', async () => { expect(await read('data: x\r', '\n\r\n')).toEqual([{ id: undefined, data: 'x' }]); });
});

describe('report shapes', () => {
  const square = { type: 'Polygon', coordinates: [[[0, 0], [2, 0], [2, 2], [0, 2], [0, 0]]] };
  it('draws a cloud as two regions, the wide one first', () => {
    const s = reportShapes([{ id: 'r', severity: 'critical', location: { verdict: 'cloud', region68: square, region95: square } }]);
    expect(s.regions.map((f) => [f.properties!.level, f.properties!.tone])).toEqual([[95, 'red'], [68, 'red']]);
  });
  it('never plots an unresolved report', () => {
    const location = { verdict: 'unresolved', point: { type: 'Point', coordinates: [1, 1] } };
    expect(reportShapes([{ id: 'r', severity: 'low', location }])).toEqual({ regions: [], traces: [] });
    expect(anchorOf(location as never)).toBeNull();
  });
  it('finds the middle of a polygon or multipolygon', () => { expect([centerOf(square), centerOf({ coordinates: [square.coordinates] })]).toEqual([[1, 1], [1, 1]]); });
});

/** A misspelled permission hides a button for everyone, silently. */
it('asks only for permissions the server knows', () => {
  const rules = readFileSync('../../services/api/src/fieldvoice_api/access.py', 'utf8');
  const src = import.meta.glob('../src/**/*.{ts,tsx}', { query: '?raw', import: 'default', eager: true }) as Record<string, string>;
  const asked = new Set(Object.values(src).flatMap((s) => [...s.matchAll(/\bcan\('([a-z_.]+)'/g)].map((m) => m[1]!)));
  expect(asked.size).toBeGreaterThan(20);
  expect([...asked].filter((p) => !rules.includes(`"${p}"`))).toEqual([]);
});

it('starts with the same hazard types as the server', () => {
  const py = readFileSync('../../services/api/src/fieldvoice_api/pipeline/extract.py', 'utf8');
  const block = py.slice(py.indexOf('DEFAULT_HAZARDS = ('), py.indexOf('ASSET_TYPES'));
  const theirs = [...block.matchAll(/HazardType\("(\w+)", "([^"]+)", \([^)]*\),\s*"(\w+)"/g)].map((m) => m.slice(1, 4));
  expect(theirs.length).toBe(8);
  expect(DEFAULT_HAZARDS.map((h) => [h.code, h.name, (h.attrs as { severity?: string }).severity])).toEqual(theirs);
});

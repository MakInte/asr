import Ajv from 'ajv/dist/2020.js';
import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { buildMapping, csvHeader, detectFormat, guessMapping, mapFields, toCsv } from '../src/lib/imports.ts';
import { checkTemplate, slug, tidy, type TemplateBody } from '../src/lib/template.ts';
import { series } from '../src/screens/accuracy.tsx';
import { waiting } from '../src/screens/access.tsx';
import { consequence } from '../src/screens/retention.tsx';

describe('a template', () => {
  const schema = new Ajv({ strict: false }).compile(JSON.parse(readFileSync('../../schemas/template.schema.json', 'utf8')));
  const one = (i: object, b: object = {}) => ({ items: [{ id: 'a', text: 'A', kind: 'check', ...i }], ...b }) as TemplateBody;
  it.each<[string, TemplateBody]>([
    ['plain', one({})], ['choice', one({ kind: 'choice', choices: ['x', 'y'] })], ['number', one({ kind: 'number', unit: 'ft', min: 1, max: 2 })], ['optional', one({ required: false, spoken: 'Ay' }, { intro: 'Hi' })],
    ['no items', { items: [] }], ['no text', one({ text: '' })], ['long text', one({ text: 'x'.repeat(301) })], ['bad id', one({ id: '1a' })], ['one choice', one({ kind: 'choice', choices: ['x'] })], ['same choice', one({ kind: 'choice', choices: ['x', 'x'] })],
    ['no choices', one({ kind: 'choice' })], ['stray choices', one({ choices: ['x', 'y'] })], ['stray unit', one({ unit: 'ft' })], ['long unit', one({ kind: 'number', unit: 'x'.repeat(21) })], ['long intro', one({}, { intro: 'x'.repeat(1001) })], ['empty spoken', one({ spoken: '' })],
  ])('is judged as the schema judges it: %s', (_, body) => { expect(checkTemplate(body).length === 0).toBe(schema(body)); });
  it('has no id twice, nor limits the wrong way round', () => {
    expect(checkTemplate({ items: [one({}).items[0]!, one({}).items[0]!] })).toEqual(['Item 2 has the same id as another item.']);
    expect(checkTemplate(one({ kind: 'number', min: 3, max: 2 }))).toEqual(['Item 1’s lowest value is above its highest.']);
  });
  it('drops what a kind has no use for, and makes ids from text', () => {
    expect(tidy({ id: 'a', text: ' A ', kind: 'check', choices: ['x'], unit: 'ft', min: 1, required: true, spoken: ' ' })).toEqual({ id: 'a', text: 'A', kind: 'check' });
    expect(slug('Is the line dead?')).toBe('is_the_line_dead');
    expect(slug('2 grounds', ['grounds'])).toBe('grounds_2');
    expect(slug('¿?')).toBe('item');
  });
});

describe('an import', () => {
  it('tells the format from the name, as the server does', () => {
    expect(['a.GeoJSON', 'a.csv.gz', 'a.osm.pbf', 'x.fvpack.zip', 'f8612024.zip', 'a.gdb.zip', 'a.zip', 'a.txt'].map(detectFormat)).toEqual(['geojson', 'csv', 'osm', 'datapack', 'eia861', 'filegdb', 'shapefile', null]);
  });
  it('reads a header with quotes and a byte order mark', () => { expect(csvHeader('\uFEFFid,"Pole, ""new""",lat\r\n1,2,3')).toEqual(['id', 'Pole, "new"', 'lat']); });
  it('guesses columns, and uses each once', () => {
    expect(guessMapping(mapFields('assets', 'csv'), ['Asset_ID', 'TYPE', 'lat', 'lon', 'geom'])).toEqual({ external_id: 'Asset_ID', asset_type: 'TYPE', lat: 'lat', lon: 'lon' });
    expect(guessMapping(mapFields('customer_counts', 'csv'), ['circuit_id', 'customers', 'as_of'])).toEqual({ external_id: 'circuit_id', customers: 'customers', as_of: 'as_of' });
  });
  it('asks for what the server would refuse to do without', () => {
    const base = { external_id: 'id', asset_type_value: 'pole' };
    expect(buildMapping('assets', 'csv', base, {})).toEqual({ error: 'A CSV needs latitude and longitude columns, or a WKT column.' });
    expect(buildMapping('assets', 'csv', { ...base, asset_type: 't', wkt: 'g' }, {})).toHaveProperty('error');
    expect(buildMapping('assets', 'gpkg', base, { srid: '26914', layer: 'poles' })).toEqual({ mapping: { ...base, srid: 26914, layer: 'poles' } });
    expect(buildMapping('customer_counts', 'csv', { external_id: 'c', customers: 'n', as_of_value: '2026-12-01' }, {})).toEqual({ mapping: { external_id: 'c', customers: 'n', as_of_value: '2026-12-01' } });
    expect(buildMapping('critical_loads', 'geojson', { external_id: 'i', name: 'n', category_value: 'hospital', source_date_value: '2026-01-01', restricted_value: 'false' }, {})).toEqual({ mapping: { external_id: 'i', name: 'n', category_value: 'hospital', source_date_value: '2026-01-01', restricted_value: false } });
  });
  it('sends no mapping where the layout is fixed', () => {
    expect(buildMapping('assets', 'osm', {}, {})).toEqual({});
    expect(buildMapping('census_counties', 'shapefile', {}, { states: 'ks, mo' })).toEqual({ mapping: { states: ['KS', 'MO'] } });
    expect(buildMapping('census_counties', 'csv', {}, {})).toHaveProperty('error');
    expect(buildMapping('assets', 'datapack', {}, {})).toHaveProperty('error');
  });
  it('writes CSV a spreadsheet won’t run', () => { expect(toCsv([[1, '=A1', 'a,"b"', null, -5]])).toBe('1,\'=A1,"a,""b""",,-5\r\n'); });
});

it('draws a line per engine, oldest week first, and leaves out weeks with nothing measured', () => {
  const r = (engine: string, period_until: string, wer: number | null) => ({ engine, period_until, wer }) as never;
  expect(series([r('b', '2026-12-08', 0.1), r('a', '2026-12-08', 0.2), r('b', '2026-12-01', 0.3), r('b', '2026-11-01', null)]).map((l) => [l.engine, l.points.map((p) => p.wer)])).toEqual([['a', [0.2]], ['b', [0.3, 0.1]]]);
});
it('says what a retention rule will do', () => {
  expect(consequence('audio', 90, 1)).toBe('Audio older than 1 day will be deleted at the next daily run, unless on legal hold. This can’t be undone.');
  expect(consequence('photo', 90, null)).toBe('Photos will be kept forever. What was already deleted doesn’t come back.');
});
it('stops waiting on a request after an hour', () => {
  const g = { state: 'pending', requested_at: '2026-12-24T10:00:00Z' } as never;
  expect([waiting(g, Date.parse('2026-12-24T10:59:00Z')), waiting(g, Date.parse('2026-12-24T11:00:01Z'))]).toEqual([true, false]);
});

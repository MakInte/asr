// What a data import needs, worked out before the file is sent: the same rules as the server's dataimport.py.
import type { Schemas } from '../api/client.ts';

export type Kind = Schemas['DataImport']['kind'];
export type Format = Schemas['DataImport']['format'];
type Mapping = Schemas['DataImportMapping'];
export const KIND_NAMES: Record<Kind, string> = { assets: 'Assets', customer_counts: 'Customer counts', critical_loads: 'Critical loads', census_counties: 'Census counties', census_blocks: 'Census blocks', eia861: 'EIA-861 utilities', eaglei_outages: 'EAGLE-I outage history', eaglei_customers: 'EAGLE-I customer model' };
/** The public kinds: a fixed source, file format and layout. */
export const PUBLIC: Partial<Record<Kind, { source: string; format: Format; file: string }>> = {
  census_counties: { source: 'census', format: 'shapefile', file: 'TIGER/Line county zip' }, census_blocks: { source: 'census', format: 'shapefile', file: 'TIGER/Line block zip, one per state' },
  eia861: { source: 'eia', format: 'eia861', file: 'f861YYYY.zip' }, eaglei_outages: { source: 'eaglei', format: 'csv', file: 'EAGLE-I outage CSV or .csv.gz' }, eaglei_customers: { source: 'eaglei', format: 'csv', file: 'EAGLE-I modeled customers CSV' },
};
export const SOURCE = /^[a-z][a-z0-9_]{0,31}$/;

export function detectFormat(filename: string): Format | null {
  const n = filename.toLowerCase(), ends = (...x: string[]) => x.some((e) => n.endsWith(e));
  if (ends('.geojson', '.json')) return 'geojson';
  if (ends('.csv', '.csv.gz')) return 'csv';
  if (ends('.gpkg')) return 'gpkg';
  if (ends('.osm.pbf', '.pbf', '.osm')) return 'osm';
  if (ends('.fvpack.zip')) return 'datapack';
  if (/^f861\d{4}/.test(n)) return 'eia861';
  if (ends('.gdb', '.gdb.zip')) return 'filegdb';
  if (ends('.shp', '.zip')) return 'shapefile';
  return null;
}

/** One line of the mapping form. `or` is the field that gives one value for every row instead of a column. */
export interface MapField { key: string; label: string; need?: boolean; or?: { key: string; label: string; type: 'text' | 'date' | 'yes' }; guess: RegExp }
const ID_FIELD: MapField = { key: 'external_id', label: 'Your id for it', need: true, guess: /^(external_?id|asset_?id|facility_?id|global_?id|object_?id|id)$/i };
const PLACE: MapField[] = [{ key: 'lat', label: 'Latitude', guess: /^(lat|latitude|y)$/i }, { key: 'lon', label: 'Longitude', guess: /^(lon|lng|long|longitude|x)$/i }, { key: 'wkt', label: 'Shape (WKT)', guess: /^(wkt|geom|geometry|shape)$/i }];

export function mapFields(kind: Kind, format: Format | null): MapField[] {
  if (kind in PUBLIC || format === 'osm' || format === 'datapack') return [];
  const place = format === 'csv' ? PLACE : [];
  if (kind === 'assets') return [ID_FIELD, { key: 'asset_type', label: 'Asset type', need: true, or: { key: 'asset_type_value', label: 'One type for all', type: 'text' }, guess: /^(asset_?type|type|class|equipment)$/i }, { key: 'name', label: 'Name', guess: /^(name|label)$/i }, { key: 'parent', label: 'Id of what feeds it', guess: /^(parent(_?id)?|feeder(_?id)?|upstream)$/i }, ...place];
  if (kind === 'customer_counts') return [{ ...ID_FIELD, label: 'Circuit or transformer id', guess: /^(circuit(_?id)?|feeder(_?id)?|transformer(_?id)?|external_?id|id)$/i }, { key: 'customers', label: 'Number of customers', need: true, guess: /^(customers?(_?count)?|count|meters)$/i }, { key: 'as_of', label: 'Date of the count', need: true, or: { key: 'as_of_value', label: 'One date for all', type: 'date' }, guess: /^(as_?of|date|count_?date)$/i }];
  return [ID_FIELD, { key: 'name', label: 'Name', need: true, guess: /^(name|facility(_?name)?)$/i }, { key: 'category', label: 'Category', need: true, or: { key: 'category_value', label: 'One category for all', type: 'text' }, guess: /^(category|type|class)$/i }, { key: 'source_date', label: 'Date of the data', need: true, or: { key: 'source_date_value', label: 'One date for all', type: 'date' }, guess: /^(source_?date|as_?of|date|updated)$/i },
    { key: 'asset', label: 'Id of the asset feeding it', guess: /^(asset(_?id)?|transformer(_?id)?|circuit(_?id)?)$/i }, { key: 'restricted', label: 'Residential critical care', or: { key: 'restricted_value', label: 'Same for all', type: 'yes' }, guess: /^(restricted|critical_?care)$/i }, ...place];
}

/** The columns each field probably means. A column is used once. */
export function guessMapping(fields: readonly MapField[], columns: readonly string[]): Record<string, string> {
  const out: Record<string, string> = {}, used = new Set<string>();
  for (const f of fields) { const c = columns.find((x) => !used.has(x) && f.guess.test(x.trim())); if (c) { out[f.key] = c; used.add(c); } }
  if (out.lat && out.lon) delete out.wkt;
  return out;
}

export interface Extra { srid?: string; layer?: string; asset_source?: string; states?: string; year?: string }
/** The mapping to send (undefined where the layout is fixed), or what is still missing. */
export function buildMapping(kind: Kind, format: Format | null, v: Record<string, string>, x: Extra): { mapping?: Mapping } | { error: string } {
  if (!format) return { error: 'The file’s name doesn’t say what it is. Choose its format.' };
  const pub = PUBLIC[kind], m: Record<string, unknown> = {};
  if (pub) {
    if (format !== pub.format) return { error: `${KIND_NAMES[kind]} are read from a ${pub.file}.` };
    const states = (x.states ?? '').toUpperCase().split(/[\s,]+/).filter(Boolean);
    if (states.length > 60 || states.some((s) => !/^[A-Z]{2}$/.test(s))) return { error: 'Give states as two-letter codes, such as KS, MO.' };
    if (states.length) m.states = states;
    if (x.year?.trim()) { const y = Number(x.year); if (!Number.isInteger(y) || y < 1990 || y > 2100) return { error: 'The year must be from 1990 to 2100.' }; m.year = y; }
    return Object.keys(m).length ? { mapping: m as Mapping } : {};
  }
  if (format === 'eia861') return { error: 'This is an EIA-861 file. Choose EIA-861 utilities as what it holds.' };
  if (format === 'osm') return kind === 'assets' ? {} : { error: 'An OpenStreetMap extract holds assets.' };
  if (format === 'datapack') return kind === 'critical_loads' ? {} : { error: 'A signed data pack holds critical loads.' };
  for (const f of mapFields(kind, format)) {
    const col = v[f.key]?.trim(), one = f.or && v[f.or.key]?.trim();
    if (col && one) return { error: `${f.label}: choose a column or one value for all, not both.` };
    if (f.need && !col && !one) return { error: `${f.label}: choose ${f.or ? 'a column, or give one value for all' : 'its column'}.` };
    if (col) m[f.key] = col;
    if (one) m[f.or!.key] = f.or!.type === 'yes' ? one === 'true' : one;
  }
  if (format === 'csv' && kind !== 'customer_counts' && !m.wkt && !(m.lat && m.lon)) return { error: 'A CSV needs latitude and longitude columns, or a WKT column.' };
  if (format !== 'csv' && x.layer?.trim()) m.layer = x.layer.trim();
  if (x.srid?.trim()) { const n = Number(x.srid); if (!Number.isInteger(n) || n < 1024 || n > 999_999) return { error: 'The coordinate system is an EPSG code, such as 4326.' }; m.srid = n; }
  if (m.asset && x.asset_source?.trim()) { if (!SOURCE.test(x.asset_source.trim())) return { error: 'The feeding assets’ source must be lower case letters, digits and _.' }; m.asset_source = x.asset_source.trim(); }
  return { mapping: m as Mapping };
}

/** The first line of a CSV as its column names. Quotes may hold commas. */
export function csvHeader(text: string): string[] {
  const out: string[] = []; let cell = '', quoted = false;
  for (let i = text.charCodeAt(0) === 0xfeff ? 1 : 0; i < text.length; i++) {
    const c = text[i]!;
    if (quoted) { if (c !== '"') cell += c; else if (text[i + 1] === '"') { cell += '"'; i++; } else quoted = false; }
    else if (c === '"') quoted = true;
    else if (c === ',') { out.push(cell); cell = ''; }
    else if (c === '\n' || c === '\r') break;
    else cell += c;
  }
  return [...out, cell].filter((c) => c.trim());
}

/** Rows as CSV. A cell a spreadsheet would run as a formula gets a quote mark first. */
export const toCsv = (rows: readonly (readonly (string | number | null)[])[]) => rows.map((r) => r.map((c) => {
  const s = c === null ? '' : typeof c === 'string' && /^[=+\-@\t\r]/.test(c) ? `'${c}` : String(c);
  return /[",\r\n]/.test(s) ? `"${s.replaceAll('"', '""')}"` : s;
}).join(',')).join('\r\n') + '\r\n';

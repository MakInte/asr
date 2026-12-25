import { describe, expect, it } from 'vitest';
import { exportPath, windowProblem } from '../src/screens/exports.tsx';
import { queueText } from '../src/screens/fleet.tsx';
import { codes, readFeatures } from '../src/screens/weather.tsx';
import { qrPath } from '../src/ui/qr.tsx';

it('sends only the filters that are set', () => {
  expect(exportPath('faults', { format: 'csv', storm_event_id: '', from: null, bbox: '1,2,3,4' })).toBe('/exports/faults?format=csv&bbox=1%2C2%2C3%2C4');
});
it('keeps a trail to a week', () => {
  expect(windowProblem('2026-12-01T00:00Z', '2026-12-08T00:00Z')).toBeNull();
  expect(windowProblem('2026-12-01T00:00Z', '2026-12-08T00:01Z')).toMatch(/7 days/);
  expect(windowProblem('2026-12-01T00:00Z', '2026-12-01T00:00Z')).toMatch(/after/);
  expect(windowProblem('', '')).toMatch(/after/);
});
it('says what waits on a phone', () => {
  expect(queueText(null)).toBeNull();
  expect(queueText({ sessions_pending: 0, reported_at: '' })).toBe('Nothing waiting');
  expect(queueText({ sessions_pending: 1, chunks_pending: 12, reported_at: '' })).toBe('1 recording, 12 audio pieces');
});
describe('weather files', () => {
  const file = (geometry: unknown, properties: unknown = {}) => JSON.stringify({ type: 'FeatureCollection', features: [{ type: 'Feature', properties, geometry }] });
  const error = (text: string) => (readFeatures(text) as { error: string }).error;
  it('takes a good one', () => { expect(readFeatures(file({ type: 'LineString', coordinates: [[-97, 37], [-96, 38, 400]] }, { mph: 60, note: null }))).toMatchObject({ points: [[-97, 37], [-96, 38]] }); });
  it('names what is wrong, and where', () => {
    expect(error('{')).toMatch(/isn’t valid JSON/);
    expect(error('null')).toMatch(/FeatureCollection/);
    expect(error('{"type":"FeatureCollection","features":[]}')).toMatch(/1 to 5,000/);
    expect(error(file(null))).toBe('Feature 1 isn’t a Feature with a geometry.');
    expect(error(file({ type: 'Point', coordinates: [37, -97] }))).toMatch(/off the map/);
    expect(error(file({ type: 'Point', coordinates: ['a', 1] }))).toMatch(/2 or 3 numbers/);
    expect(error(file({ type: 'GeometryCollection', geometries: [] }))).toMatch(/can’t be shown/);
    expect(error(file({ type: 'Point', coordinates: [1, 1] }, { a: {} }))).toMatch(/single value/);
  });
  it('reads codes however they are typed', () => { expect(codes('ks, mo KS;x1', /^[A-Z]{2}$/)).toEqual({ all: ['KS', 'MO', 'X1'], bad: ['X1'] }); });
});
it('draws a QR code with its finder squares', () => {
  const { d, size } = qrPath('DEMO-7KQ2-M9XW');
  expect(size).toBeGreaterThanOrEqual(29);
  for (const at of ['M4 4h', `M${size - 5} 4h`, `M4 ${size - 5}h`]) expect(d).toContain(at);
});

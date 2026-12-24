import { describe, expect, it } from 'vitest';
import { bandOf, coords, distance, duration, faultName, metersBetween, orderPriority, words } from '../src/lib/format.ts';
import { crewViews, initials, isReady } from '../src/lib/crews.ts';

describe('format', () => {
  it('writes durations the way the queue does', () => {
    expect([null, 20, 90, 3600, 6120, 172_800].map(duration)).toEqual(['—', '<1m', '1m', '1h', '1h 42m', '2d']);
  });
  it('uses feet, then miles', () => { expect([distance(12.8), distance(1609.344)]).toEqual(['42 ft', '1.0 mi']); });
  it('writes coordinates with hemispheres', () => { expect(coords(-122.3412, 47.6041)).toBe('47.6041° N, 122.3412° W'); });
  it('shortens ids to their end', () => { expect(faultName('hzf_00000000000000000000000000000409')).toBe('FLT-0409'); });
  it('turns codes into words', () => { expect(words('utility.equipment_noise@1.0.0')).toBe('Equipment noise'); });
  it('puts five severities in three bands', () => { expect((['info', 'low', 'medium', 'high', 'critical'] as const).map(bandOf)).toEqual(['advisory', 'advisory', 'elevated', 'elevated', 'critical']); });
  it('gives the worst faults priority 1', () => { expect([100, 94, 72, 40, 5, 0, null].map(orderPriority)).toEqual([1, 1, 2, 3, 5, 5, 3]); });
  it('measures a degree of latitude', () => { expect(metersBetween([0, 0], [0, 1])).toBeCloseTo(111_195, -2); });
});

describe('crews', () => {
  const crew = (id: string, name: string) => ({ id, name, active: true, members: [{ user_id: `u-${id}`, display_name: `Lead ${id}`, lead: true }] });
  const at = (id: string, state = 'available') => ({ user_id: `u-${id}`, state, position: { lat: 47, lon: -122 }, position_source: 'live', stale: false });
  const order = (id: string, status: string) => ({ crew_id: id, status: 'assigned', priority: 5, flags: [{ id: 'f', status }] });
  const views = (...a: unknown[][]) => crewViews(...(a as unknown as Parameters<typeof crewViews>));
  it('reads status from phones, work orders and zones', () => {
    const v = views(
      ['1', '2', '3', '4', '10'].map((n) => crew(n, `Crew ${n}`)),
      [at('1', 'off_shift'), at('2'), at('3'), at('4'), at('10')],
      [order('2', 'assigned'), order('3', 'remediated')],
      [{ crew_id: '4', status: 'assigned' }],
    );
    expect(v.map((x) => [x.crew.name, x.status])).toEqual([['Crew 1', 'off'], ['Crew 2', 'dispatched'], ['Crew 3', 'clearing'], ['Crew 4', 'patrol'], ['Crew 10', 'idle']]);
    expect(v.filter(isReady).map((x) => x.crew.name)).toEqual(['Crew 4', 'Crew 10']);
  });
  it('shows the most urgent of a crew’s orders (1 before 5)', () => {
    const v = views([crew('1', 'Crew 1')], [at('1')], [{ ...order('1', 'assigned'), priority: 4, id: 'later' }, { ...order('1', 'assigned'), priority: 1, id: 'first' }], []);
    expect(v[0]!.order!.id).toBe('first');
  });
  it('labels map chips', () => { expect([initials('Crew 4'), initials('North Line')]).toEqual(['C4', 'NL']); });
});

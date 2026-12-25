import { describe, expect, it } from 'vitest';
import { bandOf, coords, distance, duration, faultName, metersBetween, orderPriority, words } from '../src/lib/format.ts';
import { grouped, onNetwork, titleOf, type Attention } from '../src/lib/attention.ts';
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

describe('attention', () => {
  const item = (o: object) => ({ rule: 'unassigned', crew: null, circuit: null, faults: [{ hazard_type: 'wire_down' }], ...o }) as unknown as Attention;
  it('names what each item is about', () => {
    const name = (o: object) => titleOf(item(o), words);
    expect([name({}), name({ rule: 'crew_silent', crew: { id: 'c', name: 'Crew 6' } }), name({ rule: 'fault_cluster', circuit: { id: 'a', name: 'CKT-14A' } }), name({ rule: 'fault_cluster', faults: Array(5).fill({ hazard_type: 'x' }) })])
      .toEqual(['No crew · Wire down', 'No crew update · Crew 6', 'Fault cluster · CKT-14A', 'Fault cluster · 5 faults']);
  });
  it('keeps an item when any of its faults is on the network', () => {
    const mixed = item({ faults: [{ hazard_type: 'gas_leak' }, { hazard_type: 'wire_down' }] });
    expect(onNetwork([mixed, item({})], (h) => h === 'gas_leak')).toEqual([mixed]);
  });
  it('groups the queue in its own order, faults with no feeder or crew last', () => {
    const f = (id: string, feeder: string | null, crew: string | null) => ({ id, status: 'reported', circuit: feeder && { id: feeder, name: `CKT-${feeder}` }, work_order: crew && { crew_id: crew } });
    const rows = [f('1', null, 'x'), f('2', 'B', null), f('3', 'A', 'x'), f('4', 'B', null)] as unknown as Parameters<typeof grouped>[0];
    const g = (by: Parameters<typeof grouped>[1]) => grouped(rows, by, (id) => `Crew ${id}`).map((x) => [x.name, x.rows.map((r) => r.id).join('')]);
    expect(g('feeder')).toEqual([['CKT-B', '24'], ['CKT-A', '3'], ['No known feeder', '1']]);
    expect(g('crew')).toEqual([['Crew x', '13'], ['No crew yet', '24']]);
    expect([g('status'), g('')]).toEqual([[['Reported', '1234']], [['', '1234']]]);
    expect(grouped([], '', String)).toEqual([]);
  });
});

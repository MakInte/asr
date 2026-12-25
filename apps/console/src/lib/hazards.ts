// The hazard types an org starts with, until it sets up its own: the server's DEFAULT_HAZARDS (pipeline/extract.py).
import type { Schemas } from '../api/client.ts';

const LIST: [code: string, name: string, severity: Schemas['HazardFlag']['severity']][] = [
  ['wire_down', 'Wire down', 'critical'], ['arcing', 'Arcing or sparking', 'critical'], ['fire', 'Fire', 'critical'], ['pole_down', 'Pole down', 'high'],
  ['tree_on_line', 'Tree on line', 'high'], ['leaning_pole', 'Leaning pole', 'medium'], ['transformer_damage', 'Transformer damage', 'medium'], ['outage', 'Outage', 'medium'],
];
export const DEFAULT_HAZARDS: Schemas['SetupListItem'][] = LIST.map(([code, name, severity], sort) => ({ code, name, attrs: { severity } as never, active: true, sort, updated_at: '' }));

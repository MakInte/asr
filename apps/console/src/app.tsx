// Who is signed in, which storm and which network the console is looking at, and the live stream's state.
import { useQueryClient } from '@tanstack/react-query';
import { createContext, useContext, useEffect, useMemo, useState, type ReactNode } from 'react';
import { DEFAULT_HAZARDS } from './lib/hazards.ts';
import { listen, type Schemas } from './api/client.ts';
import { useGet } from './api/hooks.ts';
import { startLive, type LiveState } from './api/live.ts';
import { Loading } from './ui/kit.tsx';

export type Me = Schemas['Me'];
export type Storm = Schemas['StormEvent'];
export type Network = 'electrical' | 'gas' | 'building';

interface App {
  me: Me; can: (action: string) => boolean;
  storms: Storm[]; storm: Storm | null; setStorm: (id: string) => void;
  network: Network; setNetwork: (n: Network) => void;
  /** Whether a hazard type belongs to the chosen network (setup list `hazard_type`, attrs.network). */
  inNetwork: (hazardType: string) => boolean; hazardTypes: Schemas['SetupListItem'][];
  hazardName: (code: string) => string;
  live: LiveState; now: number; busyUntil: number | null; goneOut: (reason: string) => void;
}
const Ctx = createContext<App | null>(null);
export const useApp = () => useContext(Ctx)!;

const NETWORK_PREF = 'rscribe.network'; // a UI preference, not API data
const networkOf = (t: Schemas['SetupListItem']): Network => {
  const n = (t.attrs as Record<string, unknown>).network;
  return n === 'gas' || n === 'building' ? n : 'electrical';
};

export function AppProvider({ me, onSignedOut, children }: { me: Me; onSignedOut: (reason: string) => void; children: ReactNode }) {
  const client = useQueryClient();
  const [stormId, setStorm] = useState<string | null>(null);
  const [network, setNet] = useState<Network>(() => (localStorage.getItem(NETWORK_PREF) as Network | null) ?? 'electrical');
  const [live, setLive] = useState<LiveState>('connecting');
  const [now, setNow] = useState(Date.now());
  const [busyUntil, setBusy] = useState<number | null>(null);
  const can = useMemo(() => { const s = new Set([...me.permissions, ...me.break_glass_permissions]); return (a: string) => s.has(a); }, [me]);
  const storms = useGet('/storm-events');
  const types = useGet('/setup/lists/{list_name}', { params: { list_name: 'hazard_type' } });

  useEffect(() => { const t = setInterval(() => setNow(Date.now()), 15_000); return () => clearInterval(t); }, []);
  useEffect(() => { listen({ busy: (s) => setBusy(s === null ? null : Date.now() + s * 1000), forbidden: () => void client.invalidateQueries({ queryKey: ['/me'] }) }); }, [client]);
  const streams = can('events.dashboard');
  useEffect(() => (streams ? startLive(client, setLive, onSignedOut) : setLive('offline')), [client, streams, onSignedOut]);

  const list = storms.data?.storm_events ?? [];
  const storm = list.find((s) => s.id === stormId) ?? list.find((s) => s.status === 'active' && !s.exercise) ?? list.find((s) => s.status === 'active') ?? list[0] ?? null;
  const hazardTypes = types.data ? (types.data.items.length ? types.data.items : DEFAULT_HAZARDS) : [];
  const byCode = useMemo(() => new Map(hazardTypes.map((t) => [t.code, t])), [types.data]);
  const value: App = {
    me, can, storms: list, storm, setStorm, network, live, now, busyUntil, hazardTypes, goneOut: onSignedOut,
    setNetwork: (n) => { localStorage.setItem(NETWORK_PREF, n); setNet(n); },
    inNetwork: (code) => { const t = byCode.get(code); return (t ? networkOf(t) : 'electrical') === network; },
    hazardName: (code) => byCode.get(code)?.name ?? code.replaceAll('_', ' ').replace(/^./, (c) => c.toUpperCase()),
  };
  // Nearly every screen asks for one storm's data. Rendering before the storm is known would ask for everything
  // twice: once for no storm, then again. If the storms can't be loaded, the screens still open.
  if (storms.isPending && !storms.failureCount) return <Loading what="the page" />;
  return <Ctx.Provider value={value}>{children}</Ctx.Provider>;
}

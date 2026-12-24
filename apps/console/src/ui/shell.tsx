import { useEffect, useRef, useState, type ReactNode } from 'react';
import { useApp, type Network } from '../app.tsx';
import { signOut } from '../auth/session.ts';
import { useGet } from '../api/hooks.ts';
import { words } from '../lib/format.ts';
import { Link, useLocation } from '../lib/router.tsx';
import { cx, Icon, Select, type IconName } from './kit.tsx';

const NETWORKS: [Network, string, IconName][] = [['electrical', 'Electrical', 'bolt'], ['gas', 'Gas', 'local_fire_department'], ['building', 'Building', 'apartment']];
type View = { to: string; label: string; icon: IconName; needs: string };
/** The Views menu, by what the work is. Each entry shows only to those who may open it. */
export const VIEWS: { group: string; views: View[] }[] = [
  { group: 'Operations', views: [
    { to: '/', label: 'Ops Map', icon: 'map', needs: 'triage.read' },
    { to: '/feed', label: 'Live Feed', icon: 'rss_feed', needs: 'feed.read' },
    { to: '/digest', label: 'Digest', icon: 'summarize', needs: 'triage.read' },
    { to: '/crews', label: 'Crew Roster', icon: 'groups', needs: 'roster.read' },
    { to: '/orders', label: 'Work Orders', icon: 'assignment', needs: 'work_order.read_all' },
    { to: '/reports', label: 'Reports', icon: 'fact_check', needs: 'report.read' },
    { to: '/roster', label: 'Scouters', icon: 'badge', needs: 'roster.read' },
    { to: '/messages', label: 'Messages', icon: 'mail', needs: 'message.read' },
    { to: '/patrol', label: 'Patrol Zones', icon: 'polyline', needs: 'patrol.read' },
  ] },
  { group: 'Storm', views: [
    { to: '/storms', label: 'Storm Events', icon: 'thunderstorm', needs: 'storm.read' },
    { to: '/kpis', label: 'Storm KPIs', icon: 'monitoring', needs: 'kpi.read' },
    { to: '/drills', label: 'Drills', icon: 'exercise', needs: 'drill.manage' },
    { to: '/mutual-aid', label: 'Mutual Aid', icon: 'handshake', needs: 'guest.manage' },
    { to: '/weather', label: 'Weather Layers', icon: 'cloud', needs: 'weather.read' },
  ] },
  { group: 'Insights', views: [
    { to: '/analysis', label: 'Fault Analysis', icon: 'show_chart', needs: 'analysis.read' },
    { to: '/areas', label: 'Area Reports', icon: 'analytics', needs: 'summary.read' },
    { to: '/fleet', label: 'Phones', icon: 'devices', needs: 'device.read' },
    { to: '/exports', label: 'Exports & GIS', icon: 'cloud_download', needs: 'export.read' },
  ] },
  { group: 'Admin', views: [
    { to: '/guides', label: 'Guides', icon: 'menu_book', needs: 'guide.read' },
    { to: '/setup', label: 'Setup', icon: 'settings', needs: 'setup.read' },
    { to: '/imports', label: 'Imports', icon: 'upload', needs: 'data.import' },
  ] },
  { group: 'Governance', views: [
    { to: '/access', label: 'Temporary Access', icon: 'shield_person', needs: 'break_glass.request' },
    { to: '/retention', label: 'Retention', icon: 'inventory_2', needs: 'retention.read' },
    { to: '/audit', label: 'Audit', icon: 'policy', needs: 'audit.read' },
    { to: '/license', label: 'License & Support', icon: 'workspace_premium', needs: 'licence.read' },
  ] },
];

/** A button with a panel under it that closes on Escape and on a click elsewhere. */
export function Menu({ title, button, children, align = 'left', className }: { title?: string; button: ReactNode; children: (close: () => void) => ReactNode; align?: 'left' | 'right'; className?: string }) {
  const [open, setOpen] = useState(false);
  const root = useRef<HTMLDivElement>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  useEffect(() => {
    if (!open) return;
    const away = (e: PointerEvent) => { if (!root.current?.contains(e.target as Node)) setOpen(false); };
    const key = (e: KeyboardEvent) => { if (e.key === 'Escape') { setOpen(false); trigger.current?.focus(); } };
    document.addEventListener('pointerdown', away);
    document.addEventListener('keydown', key);
    return () => { document.removeEventListener('pointerdown', away); document.removeEventListener('keydown', key); };
  }, [open]);
  return (
    <div ref={root} className="relative">
      <button ref={trigger} type="button" title={title} aria-expanded={open} onClick={() => setOpen(!open)}
        className={cx('flex items-center gap-gutter-xs px-gutter-sm py-gutter-xs rounded bg-light-surface-container-low text-light-on-surface border border-light-outline-variant hover:bg-light-surface-container tr', className)}>{button}</button>
      {open && <div className={cx('surface-in absolute top-full mt-gutter-xs z-50 min-w-56 rounded bg-light-surface-container-lowest border border-light-outline-variant p-gutter-xs', align === 'right' ? 'right-0' : 'left-0')}>{children(() => setOpen(false))}</div>}
    </div>
  );
}

/** How many requests for temporary access wait for this person. They can't decide their own, and one lapses after an hour. */
function useWaiting() {
  const { me, can, now } = useApp();
  const q = useGet('/break-glass', { query: { state: 'pending' }, enabled: can('break_glass.decide') });
  return (q.data?.grants ?? []).filter((g) => g.requested_by !== me.user.id && Date.parse(g.requested_at) + 3_600_000 > now).length;
}
const Waiting = ({ n }: { n: number }) => (n ? <span role="img" aria-label={`${n} waiting for you`} className="ml-auto min-w-5 px-gutter-xs rounded-full bg-light-error text-light-on-error font-mono text-mono-sm text-center">{n}</span> : null);

const Rule = () => <div className="h-6 w-px bg-light-outline-variant" />;
const LIVE = { live: ['LIVE', 'text-light-secondary'], connecting: ['CONNECTING', 'text-light-on-surface-variant'], reconnecting: ['RECONNECTING', 'text-warning'], offline: ['OFFLINE', 'text-light-error'] } as const;

export function LiveChip({ bare }: { bare?: boolean }) {
  const { live } = useApp();
  const [text, tone] = LIVE[live];
  return <span role="status" title="Live updates from the server" className={cx('font-mono text-mono-sm tabular-nums whitespace-nowrap', tone, !bare && 'px-gutter-sm py-gutter-xs rounded bg-light-surface-container-low border border-light-outline-variant')}>{text}</span>;
}

export function StormSelect({ className }: { className?: string }) {
  const { storms, storm, setStorm } = useApp();
  if (!storms.length) return <span className="font-mono text-mono-sm text-light-on-surface-variant">No storm event yet</span>;
  return (
    <Select aria-label="Storm event" value={storm?.id} onChange={(e) => setStorm(e.target.value)} className={className ?? 'font-mono text-mono-sm'}>
      {storms.map((s) => <option key={s.id} value={s.id}>{s.exercise ? 'Exercise' : 'Storm'}: {s.name} ({s.status === 'active' ? 'Active' : 'Closed'})</option>)}
    </Select>
  );
}

function RoleMenu() {
  const { me, can } = useApp();
  const role = ['admin', 'supervisor', 'dispatcher', 'auditor'].find((r) => me.roles.includes(r)) ?? me.roles[0] ?? 'no role';
  const area = me.territories === null || !me.territories.length ? 'All' : me.territories.length === 1 ? me.territories[0]!.name : `${me.territories.length} territories`;
  return (
    <div className="flex items-center gap-gutter-sm">
      <Icon name="shield_person" className="text-title-md text-light-tertiary" />
      <Menu title="Your account" className="font-label text-label-lg min-w-[170px] justify-between" button={<><span>{words(role)} · {area} · {me.work_functions.length ? words(me.work_functions[0]!) : 'Ops'}</span><Icon name="keyboard_arrow_down" /></>}>
        {(close) => (
          <div className="w-72 flex flex-col">
            <div className="px-gutter-sm py-gutter-sm border-b border-light-outline-variant">
              <p className="font-title text-title-md">{me.user.display_name}</p>
              <p className="font-body text-body-sm text-light-on-surface-variant">{me.roles.map(words).join(', ')} at {me.org.name}</p>
              <p className="font-body text-body-sm text-light-on-surface-variant">{area === 'All' ? 'All territories' : `Limited to ${me.territories!.map((t) => t.name).join(', ')}`}</p>
            </div>
            {can('web_key.register') && <Link to="/browsers" onClick={close} className="flex items-center gap-gutter-sm px-gutter-sm py-gutter-sm rounded-sm hover:bg-light-surface-container-low font-body text-body-md"><Icon name="key" /> Signed-in browsers</Link>}
            {can('break_glass.request') && <Link to="/access" onClick={close} className="flex items-center gap-gutter-sm px-gutter-sm py-gutter-sm rounded-sm hover:bg-light-surface-container-low font-body text-body-md"><Icon name="shield_person" /> Request temporary access</Link>}
            <button type="button" onClick={signOut} className="flex items-center gap-gutter-sm px-gutter-sm py-gutter-sm rounded-sm hover:bg-light-surface-container-low font-body text-body-md text-left"><Icon name="logout" /> Sign out</button>
          </div>
        )}
      </Menu>
    </div>
  );
}

export function Header({ title, right, compact, className }: { title: string; right?: ReactNode; compact?: ReactNode; className?: string }) {
  const { me, can, network, setNetwork } = useApp();
  const asks = useWaiting();
  const { path } = useLocation();
  return (
    <header className={cx('flex flex-wrap items-center justify-between gap-gutter-md px-gutter-md py-gutter-sm rounded bg-light-surface-container-lowest border border-light-outline-variant', className ?? 'mx-gutter-lg mt-gutter-lg')}>
      <div className="flex items-center gap-gutter-md">
        <div className="flex items-center gap-gutter-sm">
          <Icon name="hub" className="text-headline-lg text-light-primary" />
          <div>
            <p className="font-headline text-title-md text-light-on-surface leading-none">Rscribe</p>
            <h1 className="font-mono text-mono-sm text-light-on-surface-variant tabular-nums uppercase">{me.org.name} · {title}</h1>
          </div>
        </div>
        <Rule />
        <div role="group" aria-label="Network" className="flex items-center gap-gutter-xs bg-light-surface-container-low p-gutter-xs rounded border border-light-outline-variant">
          {NETWORKS.map(([id, label, icon]) => (
            <button key={id} type="button" aria-pressed={network === id} onClick={() => setNetwork(id)}
              className={cx('flex items-center gap-gutter-xs px-gutter-md py-gutter-xs rounded-sm tr font-label text-label-lg', network === id ? 'bg-light-primary text-light-on-primary' : 'bg-light-surface-container-lowest text-light-on-surface hover:bg-light-surface-container')}>
              <Icon name={icon} />{label}</button>
          ))}
        </div>
        <Rule />
        <Menu className="font-label text-label-lg" button={<><Icon name="apps" className="text-body-md text-light-primary" />Views <Waiting n={asks} /><Icon name="keyboard_arrow_down" /></>}>
          {(close) => <nav aria-label="Views" className="p-gutter-sm grid grid-cols-[repeat(2,minmax(170px,1fr))] lg:grid-cols-[repeat(3,minmax(170px,1fr))] gap-gutter-md max-h-[75vh] overflow-y-auto">{VIEWS.map((g) => ({ ...g, views: g.views.filter((v) => can(v.needs)) })).filter((g) => g.views.length).map((g) => (
            <div key={g.group} role="group" aria-label={g.group}>
              <p className="px-gutter-sm pb-gutter-xs font-label text-label-sm uppercase text-light-on-surface-variant">{g.group}</p>
              {g.views.map((v) => (
                <Link key={v.to} to={v.to} onClick={close} aria-current={path === v.to ? 'page' : undefined}
                  className={cx('flex items-center gap-gutter-sm px-gutter-sm py-gutter-sm rounded-sm font-label text-label-lg whitespace-nowrap hover:bg-light-surface-container-low', path === v.to && 'bg-light-surface-container')}>
                  <Icon name={v.icon} className="text-title-md text-light-primary" />{v.label}{v.to === '/access' && <Waiting n={asks} />}</Link>
              ))}
            </div>
          ))}</nav>}
        </Menu>
        {compact}
      </div>
      <div className="flex items-center gap-gutter-sm">
        {right}
        {path !== '/search' && can('report.read') && <Link to="/search" title="Search reports and faults" className="inline-flex items-center gap-gutter-xs px-gutter-sm py-gutter-xs rounded bg-light-surface-container-lowest text-light-on-surface border border-light-outline-variant hover:bg-light-surface-container-low tr font-label text-label-lg"><Icon name="search" className="text-light-primary" />Search</Link>}
        <RoleMenu />
        {path !== '/' && <Link to="/" className="inline-flex items-center gap-gutter-xs px-gutter-sm py-gutter-xs rounded bg-light-surface-container-lowest text-light-on-surface border border-light-outline-variant hover:bg-light-surface-container-low tr font-label text-label-lg"><Icon name="map" className="text-light-primary" />Ops Map</Link>}
      </div>
    </header>
  );
}

function Banner({ tone, icon, children }: { tone: string; icon: IconName; children: ReactNode }) {
  return <div role="status" className={cx('mx-gutter-lg mt-gutter-sm px-gutter-md py-gutter-xs rounded border flex items-center gap-gutter-sm font-body text-body-md', tone)}><Icon name={icon} className="text-title-md" /><p>{children}</p></div>;
}

/** In the order the requirements give: exercise, break-glass, licence, server busy (§6). */
export function Banners() {
  const { storm, me, now, busyUntil, can, live } = useApp();
  const licence = useGet('/licence', { enabled: can('licence.read') });
  const amber = 'bg-warning-container text-on-warning-container border-warning';
  const red = 'bg-light-error-container text-light-on-error-container border-light-error';
  const l = licence.data?.banner;
  return (
    <>
      {storm?.exercise && <Banner tone="bg-light-tertiary text-light-on-tertiary border-light-tertiary" icon="info"><strong>EXERCISE.</strong> {storm.name} is a drill. Nothing here is a real outage.</Banner>}
      {me.break_glass.map((g) => <Banner key={g.id} tone={amber} icon="shield_person">Break-glass access as {words(g.role).toLowerCase()} ends in {Math.max(0, Math.ceil((Date.parse(g.expires_at) - now) / 60000))} minutes. Everything you do is recorded. {can('break_glass.request') && <Link to="/access" className="underline">See it or end it</Link>}</Banner>)}
      {l && <Banner tone={l.level === 'warning' ? amber : 'bg-light-surface-container-low border-light-outline-variant'} icon="info">{l.message}</Banner>}
      {busyUntil !== null && <Banner tone={amber} icon="schedule">The server is busy. What you see may be out of date.</Banner>}
      {live === 'offline' && <Banner tone={red} icon="cloud_off">Not connected. What you see may be out of date.</Banner>}
    </>
  );
}

export function Page({ title, right, children }: { title: string; right?: ReactNode; children: ReactNode }) {
  useEffect(() => { document.title = `${title} · Rscribe`; }, [title]);
  return (
    <div className="min-h-screen w-full bg-light-surface flex flex-col">
      <Header title={title} right={right ?? <><StormSelect /><LiveChip /></>} />
      <Banners />
      <main className="flex-1 p-gutter-lg max-w-[1440px] w-full mx-auto flex flex-col gap-gutter-md">{children}</main>
    </div>
  );
}

// The console's own small router: paths under /console/, back and forward, links that open in new tabs.
import { useSyncExternalStore, type AnchorHTMLAttributes, type MouseEvent } from 'react';

const BASE = '/console';
const subs = new Set<() => void>();
const notify = () => subs.forEach((f) => f());
window.addEventListener('popstate', notify);

export function navigate(to: string, replace = false) {
  history[replace ? 'replaceState' : 'pushState'](null, '', BASE + to);
  notify();
}
const subscribe = (f: () => void) => { subs.add(f); return () => { subs.delete(f); }; };

export function useLocation(): { path: string; query: URLSearchParams } {
  const s = useSyncExternalStore(subscribe, () => location.pathname + location.search);
  const [p = '', q = ''] = s.split('?');
  return { path: p.replace(/^\/console/, '').replace(/\/+$/, '') || '/', query: new URLSearchParams(q) };
}

/** Changes some query parameters of this page and keeps the others. */
export function setQuery(patch: Record<string, string | null>) {
  const u = new URL(location.href);
  for (const [k, v] of Object.entries(patch)) { if (v === null || v === '') u.searchParams.delete(k); else u.searchParams.set(k, v); }
  history.replaceState(null, '', u);
  notify();
}

export function match(pattern: string, path: string): Record<string, string> | null {
  const a = pattern.split('/'), b = path.split('/');
  if (a.length !== b.length) return null;
  const out: Record<string, string> = {};
  for (let i = 0; i < a.length; i++) {
    const x = a[i]!, y = b[i]!;
    if (x.startsWith(':')) { try { out[x.slice(1)] = decodeURIComponent(y); } catch { return null; } } else if (x !== y) return null;
  }
  return out;
}

export function Link({ to, onClick, ...rest }: { to: string } & AnchorHTMLAttributes<HTMLAnchorElement>) {
  const go = (e: MouseEvent<HTMLAnchorElement>) => {
    onClick?.(e);
    if (e.defaultPrevented || e.button !== 0 || e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) return;
    e.preventDefault();
    navigate(to);
  };
  return <a href={BASE + to} onClick={go} {...rest} />;
}

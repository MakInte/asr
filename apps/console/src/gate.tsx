// Between the browser and the console: sign-in, this browser's key, step-up, and which page to show.
import { useQueryClient } from '@tanstack/react-query';
import { lazy, Suspense, useCallback, useEffect, useRef, useState, type FormEvent, type ReactNode } from 'react';
import { AppProvider, useApp } from './app.tsx';
import { ApiProblem, apiGet, apiSend, listen, type Schemas } from './api/client.ts';
import { useGet, isProblem } from './api/hooks.ts';
import { finishSignIn, replaceKey, signedIn, signIn, signOut, stepUp } from './auth/session.ts';
import { match, navigate, useLocation } from './lib/router.tsx';
import { Button, Dialog, ErrorNote, Icon, Input, Loading, NoData } from './ui/kit.tsx';
import { Page, VIEWS } from './ui/shell.tsx';

const OpsMap = lazy(() => import('./screens/ops-map.tsx'));
const Crews = lazy(() => import('./screens/crews.tsx'));
const Report = lazy(() => import('./screens/report.tsx'));
const Kpis = lazy(() => import('./screens/kpis.tsx'));
const Closeout = lazy(() => import('./screens/closeout.tsx'));
const Patrol = lazy(() => import('./screens/patrol.tsx'));
const Areas = lazy(() => import('./screens/areas.tsx'));
const Browsers = lazy(() => import('./screens/browsers.tsx'));
const Digest = lazy(() => import('./screens/digest.tsx'));
const Feed = lazy(() => import('./screens/feed.tsx'));
const Orders = lazy(() => import('./screens/orders.tsx'));
const Storms = lazy(() => import('./screens/storms.tsx'));
const Drills = lazy(() => import('./screens/drills.tsx'));
const Guides = lazy(() => import('./screens/guides.tsx'));
const Exports = lazy(() => import('./screens/exports.tsx'));
const Fleet = lazy(() => import('./screens/fleet.tsx'));
const MutualAid = lazy(() => import('./screens/mutual-aid.tsx'));
const Weather = lazy(() => import('./screens/weather.tsx'));
const Access = lazy(() => import('./screens/access.tsx'));
const Retention = lazy(() => import('./screens/retention.tsx'));
const Messages = lazy(() => import('./screens/messages.tsx'));
const Recommendation = lazy(() => import('./screens/notify.tsx'));
const Audit = lazy(() => import('./screens/audit.tsx'));
const Setup = lazy(() => import('./screens/setup.tsx'));
const Imports = lazy(() => import('./screens/imports.tsx'));
const License = lazy(() => import('./screens/license.tsx'));
const Search = lazy(() => import('./screens/search.tsx'));
const Roster = lazy(() => import('./screens/roster.tsx'));
const Analysis = lazy(() => import('./screens/analysis.tsx'));
const Reports = lazy(() => import('./screens/reports.tsx'));

type Phase = { at: 'starting' } | { at: 'signed-out'; reason?: string } | { at: 'register' } | { at: 'refused' } | { at: 'in'; me: Schemas['Me'] } | { at: 'failed'; error: unknown };

const REASONS: Record<string, string> = {
  device_revoked: 'Your sign-in on this browser was withdrawn.', web_key_revoked: 'Your sign-in on this browser was withdrawn.',
  invalid_dpop_proof: 'This browser’s sign-in key wasn’t accepted. Sign in again.',
};

function Frame({ children }: { children: ReactNode }) {
  return (
    <main className="min-h-screen flex items-center justify-center p-gutter-lg bg-light-surface">
      <div className="w-full max-w-sm rounded border border-light-outline-variant bg-light-surface-container-lowest p-gutter-xl flex flex-col gap-gutter-md">
        <div className="flex items-center gap-gutter-sm"><Icon name="hub" className="text-headline-lg text-light-primary" /><h1 className="font-headline text-headline-md">Rscribe</h1></div>
        {children}
      </div>
    </main>
  );
}

function Register({ onDone, onRefused }: { onDone: () => void; onRefused: () => void }) {
  const [label, setLabel] = useState('');
  const [error, setError] = useState<unknown>(null);
  const [busy, setBusy] = useState(false);
  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true); setError(null);
    try { await apiSend('POST', '/web-keys', { label: label.trim() }); onDone(); }
    catch (err) {
      if (isProblem(err, 'key_is_a_device') || isProblem(err, 'key_in_use') || isProblem(err, 'web_key_revoked')) { await replaceKey(); void signIn(); return; }
      if (isProblem(err, 'forbidden')) { onRefused(); return; }
      setError(err); setBusy(false);
    }
  };
  return (
    <Frame>
      <form onSubmit={submit} className="flex flex-col gap-gutter-md">
        <p className="font-body text-body-md">This is the first sign-in on this browser. Name it, so you can recognize it later and withdraw it if it’s lost.</p>
        <label className="font-label text-label-lg flex flex-col gap-gutter-xs">Browser name<Input required maxLength={80} autoFocus value={label} onChange={(e) => setLabel(e.target.value)} placeholder="Chrome on desk 4" /></label>
        <ErrorNote error={error} />
        <Button kind="primary" type="submit" disabled={busy || !label.trim()}>Continue</Button>
      </form>
    </Frame>
  );
}

export function Gate() {
  const [phase, setPhase] = useState<Phase>({ at: 'starting' });
  const [step, setStep] = useState<{ maxAge: number; settle: (ok: boolean) => void } | null>(null);
  const client = useQueryClient();
  const started = useRef(false);

  const enter = useCallback(async () => {
    try {
      const me = await apiGet('/me');
      client.setQueryData(['/me', null, null], me);
      setPhase({ at: 'in', me });
    } catch (e) {
      if (isProblem(e, 'device_key_unknown')) setPhase({ at: 'register' });
      else setPhase({ at: 'failed', error: e });
    }
  }, [client]);

  const out = useCallback((reason: string) => {
    client.clear();
    if (reason === 'device_revoked' || reason === 'web_key_revoked') void replaceKey();
    setPhase((p) => (p.at === 'register' || reason === 'device_key_unknown' ? p : { at: 'signed-out', reason: REASONS[reason] ?? 'Your sign-in ended.' }));
  }, [client]);

  useEffect(() => {
    if (started.current) return;
    started.current = true;
    listen({ signedOut: out, stepUp: (maxAge) => new Promise((settle) => setStep({ maxAge, settle })) });
    (async () => {
      if (location.pathname === '/console/auth/callback') {
        try {
          const back = await finishSignIn(new URLSearchParams(location.search));
          if (back === null) return;
          navigate(back.replace(/^\/console/, '') || '/', true);
        } catch (e) { navigate('/', true); setPhase({ at: 'signed-out', reason: (e as Error).message }); return; }
      }
      if (signedIn()) await enter(); else setPhase({ at: 'signed-out' });
    })();
  }, [enter, out]);

  if (phase.at === 'starting') return <Frame><Loading what="your sign-in" /></Frame>;
  if (phase.at === 'signed-out') return (
    <Frame>
      {phase.reason && <p role="alert" className="font-body text-body-md rounded bg-warning-container text-on-warning-container p-gutter-sm">{phase.reason}</p>}
      <p className="font-body text-body-md text-light-on-surface-variant">Dispatch, storm operations and field reports for your utility.</p>
      <Button kind="primary" onClick={() => void signIn()}>Sign in</Button>
    </Frame>
  );
  // Signing out ends the identity server's session too; "Sign in" alone would come straight back as the same person.
  if (phase.at === 'refused') return (
    <Frame>
      <p role="alert" className="font-body text-body-md rounded bg-warning-container text-on-warning-container p-gutter-sm">This console is for supervisors, dispatchers, administrators and auditors. Scouters report from the Rscribe phone app.</p>
      <Button kind="primary" onClick={signOut}>Sign out</Button>
    </Frame>
  );
  if (phase.at === 'failed') return <Frame><ErrorNote error={phase.error} onRetry={() => { setPhase({ at: 'starting' }); void enter(); }} /></Frame>;
  return (
    <>
      {phase.at === 'register' ? <Register onDone={() => void enter()} onRefused={() => setPhase({ at: 'refused' })} /> : <SignedIn me={phase.me} onSignedOut={out} />}
      {step && <StepUp maxAge={step.maxAge} onDone={(ok) => { step.settle(ok); setStep(null); }} />}
    </>
  );
}

function StepUp({ maxAge, onDone }: { maxAge: number; onDone: (ok: boolean) => void }) {
  const [error, setError] = useState<unknown>(null);
  const go = () => { setError(null); stepUp(maxAge).then(() => onDone(true), setError); };
  return (
    <Dialog title="Sign in again" icon="lock" onClose={() => onDone(false)} footer={<><Button onClick={() => onDone(false)}>Cancel</Button><Button kind="primary" onClick={go}>Sign in</Button></>}>
      <p className="font-body text-body-md">This action needs you to sign in again. What you entered is kept.</p>
      <ErrorNote error={error} />
    </Dialog>
  );
}

function SignedIn({ me: first, onSignedOut }: { me: Schemas['Me']; onSignedOut: (reason: string) => void }) {
  const me = useGet('/me').data ?? first;
  if (!me.permissions.includes('events.dashboard')) return (
    <Frame><p className="font-body text-body-md">The console is for dispatchers, supervisors, administrators and auditors. Your account ({me.roles.join(', ') || 'no role'}) uses the phone app.</p></Frame>
  );
  return <AppProvider me={me} onSignedOut={onSignedOut}><Suspense fallback={<Loading what="the page" />}><Routes /></Suspense></AppProvider>;
}

function Routes() {
  const { path } = useLocation();
  const { can } = useApp();
  // The menu hides these; an address or a saved link still leads here.
  const view = VIEWS.flatMap((g) => g.views).find((v) => v.to === path);
  if (view && !can(view.needs)) return <Page title={view.label}><NoData>Your role can’t open {view.label}. An administrator can change your role.</NoData></Page>;
  if (path === '/') return <OpsMap />;
  if (path === '/crews') return <Crews />;
  if (path === '/kpis') return <Kpis />;
  if (path === '/patrol') return <Patrol />;
  if (path === '/areas') return <Areas />;
  if (path === '/digest') return <Digest />;
  if (path === '/search') return <Search />;
  if (path === '/browsers') return <Browsers />;
  if (path === '/feed') return <Feed />;
  if (path === '/storms') return <Storms />;
  if (path === '/exports') return <Exports />;
  if (path === '/fleet') return <Fleet />;
  if (path === '/mutual-aid') return <MutualAid />;
  if (path === '/weather') return <Weather />;
  if (path === '/access') return <Access />;
  if (path === '/retention') return <Retention />;
  if (path === '/messages') return <Messages />;
  if (path === '/roster') return <Roster />;
  if (path === '/analysis') return <Analysis />;
  if (path === '/reports') return <Reports />;
  const rec = match('/recommendations/:id', path);
  if (rec) return <Recommendation key={rec.id} id={rec.id!} />;
  if (path === '/audit') return <Audit />;
  if (path === '/setup') return <Setup />;
  if (path === '/imports') return <Imports />;
  if (path === '/license') return <License />;
  if (path === '/guides') return <Guides />;
  if (path === '/orders' || match('/orders/:id', path)) return <Orders key={path} id={match('/orders/:id', path)?.id} />;
  if (path === '/drills' || match('/drills/:id', path)) return <Drills key={path} id={match('/drills/:id', path)?.id} />;
  const r = match('/reports/:id', path);
  if (r) return <Report key={r.id} id={r.id!} />;
  const c = match('/faults/:id/closeout', path);
  if (c) return <Closeout key={c.id} id={c.id!} />;
  return <Page title="Not found"><ErrorNote error={new ApiProblem(404, 'not_found', 'Not found', undefined, undefined, [], {}, null, null)} /></Page>;
}

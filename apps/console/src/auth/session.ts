// Sign-in with Keycloak: Authorization Code + PKCE, DPoP-bound tokens held in memory only.
import { keyFor, loadKey, newKey, proof, randomUrl, sha256url, type KeyPair } from './dpop.ts';

const REALM = '/auth/realms/fieldvoice/protocol/openid-connect';
const CLIENT = 'fieldvoice-web';
const REDIRECT = () => `${location.origin}/console/auth/callback`;
const POPUP_REDIRECT = () => `${location.origin}/console/auth/popup`;
const PENDING = 'rscribe.signin'; // sessionStorage: state, PKCE verifier, the page to return to. No API data.

interface Tokens { access: string; refresh: string | null; id: string | null; expiresAt: number }
interface Pending { state: string; verifier: string; back: string }

export class SignInError extends Error {}

let key: KeyPair | null = null;
let tokens: Tokens | null = null;
let refreshing: Promise<void> | null = null;

export const signedIn = () => tokens !== null;
export async function dpopKey(): Promise<KeyPair> { return (key ??= await loadKey()); }
export async function replaceKey(): Promise<void> { key = await newKey(); tokens = null; }

async function authorizeUrl(redirect: string, state: string, verifier: string, extra: Record<string, string> = {}) {
  const q = new URLSearchParams({
    client_id: CLIENT, response_type: 'code', redirect_uri: redirect, state, scope: 'openid read organization',
    code_challenge: await sha256url(verifier), code_challenge_method: 'S256', ...extra,
  });
  return `${REALM}/auth?${q}`;
}

/** Leaves for Keycloak; comes back to `back` (a path under /console/). */
export async function signIn(back = location.pathname + location.search, extra?: Record<string, string>): Promise<void> {
  const p: Pending = { state: randomUrl(16), verifier: randomUrl(48), back };
  sessionStorage.setItem(PENDING, JSON.stringify(p));
  location.assign(await authorizeUrl(REDIRECT(), p.state, p.verifier, extra));
}

async function tokenRequest(form: Record<string, string>): Promise<void> {
  const url = `${REALM}/token`;
  let nonce: string | null = null;
  for (let attempt = 0; ; attempt++) {
    const r: Response = await fetch(url, {
      method: 'POST', body: new URLSearchParams({ client_id: CLIENT, ...form }), credentials: 'same-origin',
      headers: { DPoP: await proof(await dpopKey(), { method: 'POST', url, nonce }) },
    });
    const body = await r.json().catch(() => ({}));
    if (r.ok) {
      tokens = {
        access: body.access_token, refresh: body.refresh_token ?? null, id: body.id_token ?? tokens?.id ?? null,
        expiresAt: Date.now() + body.expires_in * 1000,
      };
      return;
    }
    nonce = r.headers.get('DPoP-Nonce');
    if (attempt === 0 && nonce && body.error === 'use_dpop_nonce') continue;
    throw new SignInError(body.error_description ?? body.error ?? `sign-in failed (${r.status})`);
  }
}

/** Who the ID token is about. It came straight from the identity server, so its signature needs no check. */
function personOf(id: string | null): string | null {
  try { return JSON.parse(atob(id!.split('.')[1]!.replaceAll('-', '+').replaceAll('_', '/'))).sub ?? null; } catch { return null; }
}

/** On /console/auth/callback: swaps the code for tokens. Returns the page to go back to, or null when it is
 *  leaving again: another person signed in here, and their tokens must be bound to their own key. */
export async function finishSignIn(query: URLSearchParams): Promise<string | null> {
  const p = JSON.parse(sessionStorage.getItem(PENDING) ?? 'null') as Pending | null;
  sessionStorage.removeItem(PENDING);
  if (!p || query.get('state') !== p.state) throw new SignInError('This sign-in link is not from this browser tab.');
  const code = query.get('code');
  if (!code) throw new SignInError(query.get('error_description') ?? query.get('error') ?? 'Sign-in was cancelled.');
  await tokenRequest({ grant_type: 'authorization_code', code, redirect_uri: REDIRECT(), code_verifier: p.verifier });
  const back = p.back.startsWith('/console/') && !p.back.startsWith('/console/auth/') ? p.back : '/console/';
  const person = personOf(tokens!.id), theirs = person && await keyFor(person, await dpopKey());
  if (!theirs) return back;
  key = theirs; tokens = null;
  await signIn(back); // the identity server remembers them, so nothing is asked again
  return null;
}

export async function accessToken(): Promise<string> {
  if (!tokens) throw new SignInError('signed out');
  if (tokens.expiresAt - Date.now() < 30_000) await refresh();
  return tokens.access;
}

export async function refresh(): Promise<void> {
  refreshing ??= (async () => {
    if (!tokens?.refresh) throw new SignInError('signed out');
    await tokenRequest({ grant_type: 'refresh_token', refresh_token: tokens.refresh });
  })().catch((e) => { tokens = null; throw e; }).finally(() => { refreshing = null; });
  return refreshing;
}

const CHANNEL = 'rscribe-stepup';

/** A fresh sign-in in a popup, so the page and its form stay. Call it from a click. */
export async function stepUp(maxAge: number): Promise<void> {
  const popup = window.open('about:blank', 'rscribe-stepup', 'popup,width=480,height=640');
  if (!popup) throw new SignInError('The browser blocked the sign-in window. Allow pop-ups for this site and try again.');
  const state = randomUrl(16);
  const verifier = randomUrl(48);
  const channel = new BroadcastChannel(CHANNEL);
  try {
    popup.location.replace(await authorizeUrl(POPUP_REDIRECT(), state, verifier, { prompt: 'login', max_age: String(maxAge) }));
    const code = await new Promise<string>((resolve, reject) => {
      const closed = setInterval(() => { if (popup.closed) { clearInterval(closed); setTimeout(() => reject(new SignInError('Sign-in was cancelled.')), 500); } }, 400);
      channel.onmessage = ({ data }) => {
        if (data?.state !== state) return;
        clearInterval(closed);
        if (data.code) resolve(data.code); else reject(new SignInError(data.error ?? 'Sign-in failed.'));
      };
    });
    await tokenRequest({ grant_type: 'authorization_code', code, redirect_uri: POPUP_REDIRECT(), code_verifier: verifier });
  } finally { channel.close(); popup.close(); }
}

/** What the popup page does: hands the code to the page that opened it. */
export function finishStepUp(query: URLSearchParams): void {
  new BroadcastChannel(CHANNEL).postMessage({
    state: query.get('state'), code: query.get('code'), error: query.get('error_description') ?? query.get('error'),
  });
  window.close();
}

export function signOut(): void { leave(tokens?.id); }

/** Withdraws this browser's key with `revoke`, then signs out. */
export async function signOutForGood(revoke: () => Promise<unknown>): Promise<void> {
  const id = tokens?.id;
  await revoke();
  await replaceKey();
  leave(id);
}

function leave(id?: string | null): void {
  tokens = null;
  const q = new URLSearchParams({ client_id: CLIENT, post_logout_redirect_uri: `${location.origin}/console/` });
  if (id) q.set('id_token_hint', id);
  location.assign(`${REALM}/logout?${q}`);
}

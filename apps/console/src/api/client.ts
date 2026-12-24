// The one fetch wrapper: every request to the API (JSON, audio, photos, tiles, the live stream) is signed here.
import { accessToken, dpopKey, refresh, SignInError } from '../auth/session.ts';
import { proof } from '../auth/dpop.ts';
import type { components, paths } from './schema.gen.ts';

export type Schemas = components['schemas'];
export type Json<T> = T extends { content: { 'application/json': infer J } } ? J : never;
export type GetPath = { [P in keyof paths]: paths[P] extends { get: { responses: { 200: { content: { 'application/json': unknown } } } } } ? P : never }[keyof paths];
export type GetResult<P extends GetPath> = paths[P] extends { get: { responses: { 200: infer R } } } ? Json<R> : never;
export type GetQuery<P extends GetPath> = paths[P] extends { get: { parameters: { query?: infer Q } } } ? NonNullable<Q> : never;

export interface FieldError { pointer?: string; message?: string }

/** An RFC 9457 problem. Unknown codes are fine: `title` and `detail` are for people. */
export class ApiProblem extends Error {
  constructor(readonly status: number, readonly code: string, readonly title: string, readonly detail: string | undefined,
              readonly requestId: string | undefined, readonly errors: FieldError[], readonly body: Record<string, unknown>,
              readonly retryAfter: number | null, readonly maxAge: number | null) {
    super(detail ?? title);
  }
}

const BASE = '/api/v1';
let nonce: string | null = null;

export interface Listeners {
  stepUp: (maxAge: number) => Promise<boolean>;
  signedOut: (reason: string) => void;
  forbidden: () => void;
  busy: (seconds: number | null) => void;
}
const listeners: Listeners = { stepUp: async () => false, signedOut: () => {}, forbidden: () => {}, busy: () => {} };
export function listen(l: Partial<Listeners>) { Object.assign(listeners, l); }

/** Codes that mean this browser's key or token is no longer good (§3.2). */
export const KEY_CODES = new Set(['dpop_required', 'invalid_dpop_proof', 'device_key_unknown', 'device_revoked', 'web_key_revoked']);

async function toProblem(r: Response): Promise<ApiProblem> {
  const body = (await r.json().catch(() => ({}))) as Record<string, unknown>;
  const retry = Number(r.headers.get('Retry-After'));
  const age = /max_age="?(\d+)/.exec(r.headers.get('WWW-Authenticate') ?? '');
  return new ApiProblem(r.status, String(body.code ?? `http_${r.status}`), String(body.title ?? r.statusText ?? 'Request failed'),
    body.detail as string | undefined, (body.request_id as string | undefined) ?? r.headers.get('X-Request-Id') ?? undefined,
    (body.errors as FieldError[] | undefined) ?? [], body, Number.isFinite(retry) && retry > 0 ? retry : null, age ? Number(age[1]) : null);
}

export interface Request extends Omit<RequestInit, 'headers'> { headers?: Record<string, string>; quiet?: boolean }

/** `path` is below /api/v1. Throws ApiProblem for any non-2xx answer (304 included in ok). */
export async function apiFetch(path: string, init: Request = {}): Promise<Response> {
  const url = path.startsWith('/api/') ? path : BASE + path;
  const method = init.method ?? 'GET';
  let nonceTried = false, refreshed = false, steppedUp = false;
  for (;;) {
    let token: string;
    try { token = await accessToken(); }
    catch (e) { listeners.signedOut(e instanceof SignInError ? e.message : 'signed out'); throw e; }
    const r = await fetch(url, {
      ...init, method, credentials: 'omit', cache: 'no-store',
      headers: { ...init.headers, Authorization: `DPoP ${token}`, DPoP: await proof(await dpopKey(), { method, url, nonce, accessToken: token }) },
    });
    nonce = r.headers.get('DPoP-Nonce') ?? nonce;
    if (r.ok || r.status === 304) { if (!init.quiet) listeners.busy(null); return r; }
    const p = await toProblem(r);
    if (r.status === 401 && p.code === 'use_dpop_nonce' && !nonceTried) { nonceTried = true; continue; }
    if (r.status === 401 && p.code === 'step_up_required' && !steppedUp) {
      steppedUp = true;
      if (await listeners.stepUp(p.maxAge ?? 300)) continue;
      throw p;
    }
    if (r.status === 401 && !KEY_CODES.has(p.code) && p.code !== 'step_up_required' && !refreshed) {
      refreshed = true;
      try { await refresh(); continue; } catch { /* below */ }
    }
    const withdrawn = r.status === 403 && (p.code === 'device_revoked' || p.code === 'web_key_revoked');
    if (withdrawn || (r.status === 401 && p.code !== 'step_up_required')) listeners.signedOut(p.code);
    else if (r.status === 403 && path !== '/me') listeners.forbidden();
    if (r.status === 503 && !init.quiet) listeners.busy(p.retryAfter ?? 5);
    throw p;
  }
}

export type QueryValue = string | number | boolean | null | undefined | readonly string[];

/** Fills `{name}` from `params` and appends `query`, leaving out empty values. Arrays repeat the name. */
export function buildPath(path: string, params: Record<string, string> = {}, query: Record<string, QueryValue> = {}): string {
  const filled = path.replace(/\{(\w+)\}/g, (_, n: string) => {
    if (params[n] === undefined) throw new Error(`missing path parameter ${n}`);
    return encodeURIComponent(params[n]);
  });
  const q = new URLSearchParams();
  for (const [k, v] of Object.entries(query)) {
    if (v === undefined || v === null || v === '') continue;
    if (Array.isArray(v)) v.forEach((x) => q.append(k, x)); else q.append(k, String(v));
  }
  const s = q.toString();
  return s ? `${filled}?${s}` : filled;
}

export async function apiGet<P extends GetPath>(path: P, params?: Record<string, string>, query?: GetQuery<P>, signal?: AbortSignal): Promise<GetResult<P>> {
  return (await apiFetch(buildPath(path, params, query as Record<string, QueryValue>), { signal })).json();
}

export interface Send { ifMatch?: number; idempotencyKey?: string }

export async function apiSend<T = unknown>(method: 'POST' | 'PUT' | 'PATCH' | 'DELETE', path: string, body?: unknown, opts: Send = {}): Promise<T> {
  const headers: Record<string, string> = {};
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (opts.ifMatch !== undefined) headers['If-Match'] = `"${opts.ifMatch}"`;
  if (opts.idempotencyKey) headers['Idempotency-Key'] = opts.idempotencyKey;
  const r = await apiFetch(path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  return (r.status === 204 ? undefined : await r.json()) as T;
}

/** Sends a file with its progress, which fetch can't report. Signed the same way; the server's nonce is fresh from the call before. */
export async function apiUpload<T>(path: string, file: Blob, onProgress: (share: number) => void, signal?: AbortSignal): Promise<T> {
  const url = BASE + path;
  for (let again = false; ; again = true) {
    const token = await accessToken(), signed = await proof(await dpopKey(), { method: 'PUT', url, nonce, accessToken: token });
    const r = await new Promise<Response>((done, fail) => {
      const x = new XMLHttpRequest();
      x.open('PUT', url);
      x.setRequestHeader('Authorization', `DPoP ${token}`); x.setRequestHeader('DPoP', signed); x.setRequestHeader('Content-Type', 'application/octet-stream');
      x.upload.onprogress = (e) => { if (e.lengthComputable) onProgress(e.loaded / e.total); };
      x.onload = () => {
        const headers = new Headers();
        for (const h of ['DPoP-Nonce', 'WWW-Authenticate', 'Retry-After', 'X-Request-Id']) { const v = x.getResponseHeader(h); if (v) headers.set(h, v); }
        done(new Response(x.responseText || null, { status: x.status, headers }));
      };
      x.onerror = () => fail(new Error('The upload was cut off. Send the file again.'));
      x.onabort = () => fail(new Error('The upload was stopped.'));
      signal?.addEventListener('abort', () => x.abort(), { once: true });
      x.send(file);
    });
    nonce = r.headers.get('DPoP-Nonce') ?? nonce;
    if (r.ok) return r.json();
    const p = await toProblem(r);
    if (r.status === 401 && !again) { if (p.code !== 'use_dpop_nonce') await refresh(); continue; }
    if (r.status === 401) listeners.signedOut(p.code);
    throw p;
  }
}

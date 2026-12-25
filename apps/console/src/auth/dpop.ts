// DPoP proofs (RFC 9449) with a P-256 key that can't be read out of the browser. IndexedDB keeps the
// CryptoKey pair itself, never key material (docs/frontend-ui-requirements.md §3.2).

const enc = new TextEncoder();

export function b64url(data: ArrayBuffer | Uint8Array): string {
  const bytes = data instanceof Uint8Array ? data : new Uint8Array(data);
  let s = '';
  for (const b of bytes) s += String.fromCharCode(b);
  return btoa(s).replaceAll('+', '-').replaceAll('/', '_').replace(/=+$/, '');
}

export async function sha256url(text: string): Promise<string> {
  return b64url(await crypto.subtle.digest('SHA-256', enc.encode(text)));
}

export function randomUrl(bytes = 32): string {
  return b64url(crypto.getRandomValues(new Uint8Array(bytes)));
}

const DB = 'rscribe-console';
const STORE = 'keys';

function idb<T>(mode: IDBTransactionMode, run: (s: IDBObjectStore) => IDBRequest<T>): Promise<T> {
  return new Promise((resolve, reject) => {
    const open = indexedDB.open(DB, 1);
    open.onupgradeneeded = () => open.result.createObjectStore(STORE);
    open.onerror = () => reject(open.error);
    open.onsuccess = () => {
      const tx = open.result.transaction(STORE, mode);
      const req = run(tx.objectStore(STORE));
      tx.oncomplete = () => { open.result.close(); resolve(req.result); };
      tx.onerror = () => { open.result.close(); reject(tx.error); };
    };
  });
}

export type KeyPair = CryptoKeyPair;

// People share desks, and the server ties a key to one person. So each person has a key here ('dpop:<their id>');
// 'dpop' is the one in use and 'owner' says whose it is. Private windows may refuse to store: then memory only.
const read = <T,>(name: string) => idb<T | undefined>('readonly', (s) => s.get(name)).catch(() => undefined);
const write = (name: string, value: unknown) => idb('readwrite', (s) => s.put(value, name)).catch(() => undefined);

export async function loadKey(): Promise<KeyPair> { return (await read<KeyPair>('dpop')) ?? newKey(); }

/** A new key in place of the one in use, for the same person. */
export async function newKey(): Promise<KeyPair> {
  const pair = await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, false, ['sign', 'verify']);
  const owner = await read<string>('owner');
  await write('dpop', pair);
  if (owner) await write(`dpop:${owner}`, pair);
  return pair;
}

/** Puts `person`'s key in use. Null if it already was; otherwise the tokens belong to someone else's key. */
export async function keyFor(person: string, inUse: KeyPair): Promise<KeyPair | null> {
  const owner = await read<string>('owner');
  if (owner === person) return null;
  await write('owner', person);
  if (!owner) { await write(`dpop:${person}`, inUse); return null; } // a key nobody has used yet
  const theirs = await read<KeyPair>(`dpop:${person}`);
  if (!theirs) return newKey();
  await write('dpop', theirs);
  return theirs;
}

export interface ProofInput { method: string; url: string; nonce?: string | null; accessToken?: string }

export async function proof(key: KeyPair, { method, url, nonce, accessToken }: ProofInput): Promise<string> {
  const { kty, crv, x, y } = await crypto.subtle.exportKey('jwk', key.publicKey);
  const u = new URL(url, location.origin);
  const header = { typ: 'dpop+jwt', alg: 'ES256', jwk: { kty, crv, x, y } };
  const claims: Record<string, unknown> = {
    htm: method.toUpperCase(), htu: u.origin + u.pathname, iat: Math.floor(Date.now() / 1000), jti: randomUrl(16),
  };
  if (nonce) claims.nonce = nonce;
  if (accessToken) claims.ath = await sha256url(accessToken);
  const input = `${b64url(enc.encode(JSON.stringify(header)))}.${b64url(enc.encode(JSON.stringify(claims)))}`;
  const sig = await crypto.subtle.sign({ name: 'ECDSA', hash: 'SHA-256' }, key.privateKey, enc.encode(input));
  return `${input}.${b64url(sig)}`;
}

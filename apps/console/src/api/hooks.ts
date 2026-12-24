import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useState } from 'react';
import { ApiProblem, apiFetch, apiGet, type GetPath, type GetQuery, type GetResult } from './client.ts';

interface Opts<P extends GetPath> { params?: Record<string, string>; query?: GetQuery<P>; enabled?: boolean; refetchMs?: number; keep?: boolean }

/** A GET as a query. Its key starts with the path template, which is what the live stream matches (live.ts). */
export function useGet<P extends GetPath>(path: P, { params, query, enabled = true, refetchMs, keep }: Opts<P> = {}) {
  return useQuery<GetResult<P>, Error>({
    queryKey: [path, params ?? null, query ?? null], enabled,
    queryFn: ({ signal }) => apiGet(path, params, query, signal),
    refetchInterval: refetchMs, placeholderData: keep ? keepPreviousData : undefined,
  });
}

/** A write. On success the given paths refetch, and on a conflict too. */
export function useSend<V, R = unknown>(run: (v: V) => Promise<R>, refetch: string[], onDone?: (r: R, v: V) => void) {
  const client = useQueryClient();
  const reload = () => client.invalidateQueries({ predicate: (q) => refetch.some((p) => String(q.queryKey[0]).startsWith(p)) });
  return useMutation<R, Error, V>({
    mutationFn: run,
    onSuccess: async (r, v) => { onDone?.(r, v); await reload(); },
    // Someone else changed it first (412), or it is no longer in a state for this (409): show what it is now.
    onError: (e) => { if (e instanceof ApiProblem && (e.status === 412 || e.status === 409)) void reload(); },
  });
}

/** Media behind the signed wrapper, as an object URL that goes away with the component. */
export function useBlobUrl(path: string | null): { url: string | null; blob?: Blob; error: Error | null } {
  const [state, set] = useState<{ url: string | null; blob?: Blob; error: Error | null }>({ url: null, error: null });
  useEffect(() => {
    set({ url: null, error: null });
    if (!path) return;
    let url: string | null = null, gone = false;
    const abort = new AbortController();
    apiFetch(path, { signal: abort.signal }).then((r) => r.blob()).then((b) => {
      if (gone) return;
      url = URL.createObjectURL(b);
      set({ url, blob: b, error: null });
    }).catch((error: Error) => { if (!gone) set({ url: null, error }); });
    return () => { gone = true; abort.abort(); if (url) URL.revokeObjectURL(url); };
  }, [path]);
  return state;
}

/** Hands the browser a file to save. */
export function save(data: Blob, name: string) {
  const url = URL.createObjectURL(data);
  Object.assign(document.createElement('a'), { href: url, download: name }).click();
  setTimeout(() => URL.revokeObjectURL(url), 10_000);
}
/** Saves a signed download under the server's file name, or `fallback`. */
export async function download(path: string, fallback: string): Promise<{ name: string; headers: Headers }> {
  const r = await apiFetch(path);
  const name = /filename="?([^";]+)/.exec(r.headers.get('Content-Disposition') ?? '')?.[1] ?? fallback;
  save(await r.blob(), name);
  return { name, headers: r.headers };
}

export const isProblem = (e: unknown, code?: string): e is ApiProblem => e instanceof ApiProblem && (!code || e.code === code);

// The dashboard's live stream (GET /events/dashboard): it says what changed; the queries refetch it.
import type { QueryClient } from '@tanstack/react-query';
import { apiFetch, type Schemas } from './client.ts';

export type LiveState = 'connecting' | 'live' | 'reconnecting' | 'offline';
type Frame = Schemas['StreamEvent'];

/** Paths to refetch for each `sync` type. A prefix matches the query keys made by useGet. */
export const REFETCH: Record<string, string[]> = {
  report: ['/reports', '/queue', '/attention', '/digest', '/storm-events'],
  hazard_flag: ['/queue', '/attention', '/digest', '/hazard-flags', '/storm-events', '/fault-summaries', '/work-orders', '/fault-groups'],
  crew_alert: ['/crew-alerts', '/digest'],
  work_order: ['/work-orders', '/queue', '/attention', '/digest', '/crews'],
  patrol_zone: ['/patrol-zones'],
  session_result: ['/reports'],
  transcript_ready: ['/reports'],
  transcript_verified: ['/reports', '/digest'],
  scouter_state: ['/roster', '/attention', '/digest', '/hazard-flags/{fid}/candidates'],
  message: ['/messages', '/recommendations'],
  break_glass: ['/me', '/break-glass'],
  feed: ['/feed'],
  guide: ['/guides'],
  catalogue: ['/setup'],
};

/** Splits an SSE byte stream into {id, data}. Comments (heartbeats) come through with data null. */
export async function* sse(body: ReadableStream<Uint8Array>): AsyncGenerator<{ id?: string; data: string | null }> {
  const reader = body.pipeThrough(new TextDecoderStream() as unknown as ReadableWritablePair<string, Uint8Array>).getReader();
  let buf = '';
  for (;;) {
    const { done, value } = await reader.read();
    if (done) return;
    buf = (buf + value).replaceAll('\r\n', '\n');
    let i: number;
    while ((i = buf.indexOf('\n\n')) >= 0) {
      const block = buf.slice(0, i);
      buf = buf.slice(i + 2);
      let id: string | undefined;
      const data: string[] = [];
      for (const line of block.split('\n')) {
        if (line.startsWith('id:')) id = line.slice(3).trim();
        else if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''));
      }
      yield { id, data: data.length ? data.join('\n') : null };
    }
  }
}

const SILENCE_MS = 75_000;

export function startLive(client: QueryClient, onState: (s: LiveState) => void, onEnd: (reason: string) => void): () => void {
  let stopped = false, lastId: string | undefined, delay = 1000, abort = new AbortController();
  const refetch = (prefixes: string[]) => client.invalidateQueries({
    predicate: (q) => typeof q.queryKey[0] === 'string' && prefixes.some((p) => (q.queryKey[0] as string).startsWith(p)),
  });
  const wait = (ms: number) => new Promise((r) => setTimeout(r, ms));
  (async () => {
    onState('connecting');
    while (!stopped) {
      abort = new AbortController();
      let watchdog = setTimeout(() => abort.abort(), SILENCE_MS);
      try {
        const r = await apiFetch('/events/dashboard', {
          signal: abort.signal, quiet: true, headers: { Accept: 'text/event-stream', ...(lastId ? { 'Last-Event-ID': lastId } : {}) },
        });
        for await (const { id, data } of sse(r.body!)) {
          clearTimeout(watchdog);
          watchdog = setTimeout(() => abort.abort(), SILENCE_MS);
          if (id) lastId = id;
          if (!data) continue;
          const f = JSON.parse(data) as Frame;
          if (f.t === 'ready') { onState('live'); delay = 1000; }
          else if (f.t === 'sync' && f.type) void refetch(REFETCH[f.type] ?? []);
          else if (f.t === 'reset') { lastId = undefined; void client.invalidateQueries(); }
          else if (f.t === 'end') {
            if (f.reason === 'token_expired') break;
            stopped = true; onState('offline'); onEnd(f.reason ?? 'ended'); return;
          }
        }
      } catch { /* the reason doesn't matter: try again below */ }
      finally { clearTimeout(watchdog); abort.abort(); }
      if (stopped) return;
      onState(navigator.onLine ? 'reconnecting' : 'offline');
      await wait(delay * (0.75 + Math.random() / 2));
      delay = Math.min(delay * 2, 30_000);
    }
  })();
  return () => { stopped = true; abort.abort(); };
}

import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { apiGet, type GetQuery, type Schemas } from './client.ts';

export type FeedItem = Schemas['FeedItem'];
export type FeedQuery = Omit<GetQuery<'/feed'>, 'after' | 'before' | 'limit'>;
interface Feed { items: FeedItem[]; head: number; before: number | null }
/** More than this and the oldest go; "Older" reads them again. */
const KEEP = 1000;

/** Adds newer items on top, once each, however often the same page is read. */
export function onTop(had: Feed | undefined, newer: FeedItem[], head: number): Feed {
  const seen = new Set(had?.items.map((i) => i.seq)), items = [...newer.filter((i) => !seen.has(i.seq)).reverse(), ...(had?.items ?? [])];
  const cut = items.length > KEEP;
  return { items: cut ? items.slice(0, KEEP) : items, head: Math.max(head, had?.head ?? 0), before: cut ? items[KEEP - 1]!.seq : had?.before ?? null };
}

/** The live feed: the newest page, then only what came after it (the stream's `feed` notice refetches). */
export function useFeed(query: FeedQuery) {
  const client = useQueryClient(), key = ['/feed', null, query];
  const [older, setOlder] = useState<{ busy: boolean; error: unknown }>({ busy: false, error: null });
  const feed = useQuery<Feed, Error>({
    queryKey: key,
    queryFn: async ({ signal }) => {
      let had = client.getQueryData<Feed>(key);
      if (!had) { const p = await apiGet('/feed', undefined, { ...query, limit: 50 }, signal); return { items: p.items, head: p.head, before: p.next?.before ?? null }; }
      for (let after: number | undefined = had.head; after !== undefined;) {
        const p: Schemas['FeedPage'] = await apiGet('/feed', undefined, { ...query, after, limit: 200 }, signal);
        // A page that isn't the last covers only up to its own last item.
        had = onTop(client.getQueryData<Feed>(key) ?? had, p.items, p.next?.after ?? p.head);
        client.setQueryData(key, had);
        after = p.next?.after;
      }
      return had;
    },
  });
  const more = async () => {
    const before = feed.data?.before;
    if (!before) return;
    setOlder({ busy: true, error: null });
    try {
      const p = await apiGet('/feed', undefined, { ...query, before, limit: 50 });
      client.setQueryData<Feed>(key, (f) => f && { ...f, items: [...f.items, ...p.items.filter((i) => i.seq < f.items.at(-1)!.seq)], before: p.next?.before ?? null });
      setOlder({ busy: false, error: null });
    } catch (error) { setOlder({ busy: false, error }); }
  };
  return { feed, more, older };
}

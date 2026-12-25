// MapLibre set up for the appliance: its own worker file, and tiles and basemap read through the signed wrapper.
import * as maplibregl from 'maplibre-gl';
import workerUrl from 'maplibre-gl/dist/maplibre-gl-worker.mjs?worker&url';
import 'maplibre-gl/dist/maplibre-gl.css';
import { PMTiles, Protocol, type RangeResponse, type Source } from 'pmtiles';
import { apiFetch } from '../api/client.ts';

maplibregl.setWorkerUrl(workerUrl);

/** A map file on the server, a byte range at a time. */
class SignedFile implements Source {
  constructor(private key: string, private path: string) {}
  getKey() { return this.key; }
  async getBytes(offset: number, length: number, signal?: AbortSignal): Promise<RangeResponse> {
    const r = await apiFetch(this.path, { signal, quiet: true, headers: { Range: `bytes=${offset}-${offset + length - 1}` } });
    return { data: await r.arrayBuffer(), etag: r.headers.get('ETag') ?? undefined };
  }
}
export const basemap = new PMTiles(new SignedFile('basemap', '/basemap.pmtiles'));
const protocol = new Protocol();
protocol.add(basemap);
const known = new Set<string>();
/** Makes an aerial imagery layer readable as `pmtiles://<id>`. A published layer never changes, so one reader does for good. */
export function imageryUrl(id: string): string {
  if (!known.has(id)) { known.add(id); protocol.add(new PMTiles(new SignedFile(id, `/imagery/${id}.pmtiles`))); }
  return `pmtiles://${id}`;
}
maplibregl.addProtocol('pmtiles', protocol.tile);
maplibregl.addProtocol('rscribe', async ({ url }, abort) => {
  const r = await apiFetch(`/tiles/${url.slice('rscribe://'.length)}.mvt`, { signal: abort.signal, quiet: true });
  return { data: await r.arrayBuffer() };
});
export { maplibregl };

// MapLibre set up for the appliance: its own worker file, and tiles and basemap read through the signed wrapper.
import * as maplibregl from 'maplibre-gl';
import workerUrl from 'maplibre-gl/dist/maplibre-gl-worker.mjs?worker&url';
import 'maplibre-gl/dist/maplibre-gl.css';
import { PMTiles, Protocol, type RangeResponse, type Source } from 'pmtiles';
import { apiFetch } from '../api/client.ts';

maplibregl.setWorkerUrl(workerUrl);

/** The basemap file, a byte range at a time. */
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
maplibregl.addProtocol('pmtiles', protocol.tile);
maplibregl.addProtocol('rscribe', async ({ url }, abort) => {
  const r = await apiFetch(`/tiles/${url.slice('rscribe://'.length)}.mvt`, { signal: abort.signal, quiet: true });
  return { data: await r.arrayBuffer() };
});
export { maplibregl };

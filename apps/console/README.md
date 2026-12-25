# Rscribe web console

The supervisors' and dispatchers' browser console: ops map, crews, storm numbers, reports, closeout, patrol,
area reports. React, Vite, Tailwind and MapLibre; served by the appliance's Caddy at `/console/`.

    npm ci
    npm run build       # icons and API types, type check, then dist/
    npm test            # logic
    npm run e2e         # every screen and flow in a real Chromium (CHROMIUM=/path/to/binary)
    npm run demo        # http://localhost:5190/console/ with an invented storm; ROLE=dispatcher for that view
    npm run dev         # hot reload, against the demo or RSCRIBE_SERVER=http://localhost:8088

Ship it with `birdseye-release build --console apps/console/dist`; on a dev stack set `FV_CONSOLE_DIR` to `dist`.

## Rules

- **Nothing from another origin.** Fonts, icons and the map library are in the bundle; tiles come from the server's
  `/api/v1/tiles`. The page runs under `default-src 'self'` with no inline script or style
  (`deploy/caddy-routes.caddy`). The browser tests serve the build under that same policy and fail on any violation
  or any request elsewhere.
- **No made-up numbers.** Where the server has no source for something, the screen says so (`NoData`).
- **The server decides.** `can('…')` only hides what `/me` says the person may not do; a unit test checks every name
  against `services/api/src/fieldvoice_api/access.py`.
- **Types come from `schemas/openapi.yaml`** (`npm run gen`, not committed). The demo server checks every request and
  answer against the same file, so a drift fails the tests.
- Sign-in is Keycloak's code flow with PKCE. Tokens stay in memory and are bound (DPoP) to a non-extractable key
  that lives in this browser's IndexedDB and is registered with `POST /web-keys`.

`src/screens` has one file per screen, `src/ui` the shared pieces, `src/map` the map, `src/api` the client, live
updates (`/events`) and queries. `demo/serve.mjs` is the demo
server; `demo/more.mjs`, `demo/admin.mjs` and `demo/governance.mjs` add the routes of the screens beyond the mockups. `demo/permissions.json` is copied from `access.py` for the four roles that use the console.

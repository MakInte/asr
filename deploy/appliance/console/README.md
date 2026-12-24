# Console bundle (Rscribe plan T7.35 B3)

Caddy serves this directory at `/console/` (`deploy/caddy-routes.caddy`). What is here is a placeholder; the console
is built in `apps/console` (`npm ci && npm run build`, output `dist/`).
`birdseye-release build --console DIR` replaces it with the built console, and refuses a build that names a
host outside the appliance. For development, point `FV_CONSOLE_DIR` at the console's build output
(e.g. `dist/`) before `docker compose up`.

What the build must look like:

* `index.html` at the top. Any path that is not a file gets it, so the console can route on its own.
* Content-hashed files under `assets/` (Vite's default). They are cached for a year; everything else is
  sent `no-store`.
* Built with base `/console/`.
* Nothing loaded from another origin, and no inline scripts or styles. The CSP (FUR §1.2) blocks both.

# Rscribe web console: frontend UI requirements

Status: rewritten for the Rscribe build, 2026-12-23 (first draft 2026-12-20, as "Birdseye"). Written from
the API as built on `android-app` (`schemas/openapi.yaml`, 194 operations). Terms follow
[GLOSSARY.md](../GLOSSARY.md): field workers who patrol and report are **scouters**; a **dispatch message**
is a short text read aloud on a scouter's phone; a **link** ties two faults (duplicate or related) and a
**group** is the faults merged as one.

**What changed in this rewrite** (plan `docs/rscribe-implementation-plan.md`, T7.36):
- §8 is reversed for the ideas Rscribe built (decision D5): ask-the-worker is now dispatch messages,
  duplicate suggestions and merging exist, scouter positions exist (behind the `live_positions` setting),
  locations come as clouds, and the timeline is aggregated by the server.
- New screens: the live feed (§7.22), the roster and its statistics (§7.23), recommendations and the
  message composer (§7.24), the report analysis page (§7.25) and protocol questions (§7.26).
- New map layers (§7.1): scouters, reports, report clouds, fault density, aerial imagery, public customer
  estimates and outage history; weather pulled from NWS and IEM.
- The backend gaps B1–B4 are built (§3, §9); B5 still needs a decision.
- A fifth role, **dispatcher** (§2).

Each new piece names the plan ticket that built it, as "(T7.n)". **Every ticket named here has landed**,
so nothing in this document waits on the backend unless §9 says so.

This document says what the web console must show and do, and which API operation backs each piece. It
does not repeat request and response shapes: **`schemas/openapi.yaml` is the source of truth**, and every
operation is named here by its `operationId`. Where the console needs something the API doesn't have yet,
it is listed in [§9 Backend gaps](#9-backend-gaps). Section 8 lists
ideas from the 2026-12-10 research (`docs/android-research/04-ux-ui.md` §4, §7.6–7.7) that the API
does **not** support: don't build them.

What is built so far is in [console-status.md](console-status.md).

Who uses the console: dispatchers (the live feed, the roster, recommendations, messages to scouters),
supervisors (dispatch and storm management), admins (setup, access, data) and auditors (read-only
oversight, audit). Scouters and other field workers use the Android app (Rscribe on the phone). The console
refuses them: a web key is only for the four console roles (§3.2).

---

## 1. Hard constraints

These come from the appliance's rules and are not negotiable.

1. **No outbound connections.** The console runs on the utility's own appliance with no internet.
   - Bundle every asset: JavaScript, CSS, fonts, icons, map style, map glyphs (font PBFs) and sprites.
     Don't use Google Fonts, CDNs, unpkg or jsDelivr, and don't load anything at runtime from a URL
     outside the site.
   - No analytics, error reporting (Sentry etc.), feature flags, A/B tools or "check for updates".
   - **MapLibre: set `glyphs` and `sprite` to files on the site.** The default demo styles fetch from
     the internet.
   - No hosted map tiles: the basemap is the appliance's own PMTiles file (`getBasemap`), aerial imagery
     is the appliance's own raster PMTiles (`getImagery`, T7.31), and the data layers are the API's vector
     tiles (`getTile`).
   - Outside data (weather, public customer data, imagery) is fetched by the **server** and served from
     the appliance. The console never calls NWS, Census, EIA or USGS itself.
   - `birdseye-release build --console DIR` refuses a build that names a host outside the appliance, and
     the CI egress check (`tools/check-egress.py`) scans it.
2. **Content-Security-Policy** served with the console:
   `default-src 'self'; connect-src 'self'; img-src 'self' blob: data:; media-src 'self' blob:;
   worker-src 'self' blob:; style-src 'self'; font-src 'self'; frame-ancestors 'none'; base-uri 'none';
   form-action 'self'`. Caddy sends it on every `/console/` response (`deploy/caddy-routes.caddy`), with
   `Permissions-Policy: camera=(), microphone=(), geolocation=(), payment=(), usb=()` and
   `Cross-Origin-Opener-Policy: same-origin`. If the map library needs `'unsafe-eval'` or inline styles,
   say so and we'll decide rather than loosen the policy silently. (Not checked here: whether the MapLibre
   version you pick needs its separate CSP build and worker file.)
3. **Keep personal data in memory only.**
   - Don't put API responses, audio, photos, transcripts or locations in `localStorage`, IndexedDB, the
     Cache API or a service worker cache.
   - Keep only what can't identify anyone: UI preferences such as column widths and the last selected
     storm event id.
   - Sign-out clears all of it.
4. **Same origin.** Caddy serves the console at `/console/` on the site address, next to `/api/v1/` and
   `/auth/`, and `/` redirects there (T7.35 B3). It never calls another origin. How the build must look
   (base `/console/`, hashed files under `assets/`, `index.html` for every other path) is in
   `deploy/appliance/console/README.md`. For development, point `FV_CONSOLE_DIR` at the build output.
5. **Exercise data is always labelled.**
   - A storm event with `exercise: true` (a drill) and everything filed under it must carry a visible
     "EXERCISE" marker wherever it appears: lists, detail pages, KPI pages, map popups, exports.
   - Real KPIs, exports and summaries already leave exercise data out unless you ask for that storm event.
6. **Synthetic data is labelled.** Demo or seed data shown in screenshots, docs or the pitch must say
   "synthetic".
7. **Browsers.** Current Chrome and Edge (managed utility desktops), and Firefox ESR. Desktop first, at
   1280 px wide and above; tablet (1024 px) must work for the map and the queue. No phone layout.
8. **Accessibility.** WCAG 2.2 AA:
   - keyboard reachable;
   - visible focus;
   - colour never the only signal (status markers also differ in shape or pattern);
   - contrast 4.5:1 for text.
9. **Times.**
   - The API sends UTC (RFC 3339).
   - Show times in the browser's time zone with the zone abbreviation, and the absolute time on hover.
   - Durations (time in status, ETR countdown) are computed in the browser.
   - Times typed in by the user go out as RFC 3339 with an offset.

---

## 2. Roles and what each sees

The five roles come from the Keycloak token. Permissions are in `services/api/src/fieldvoice_api/access.py`
(`PERMISSIONS`). The table is **provisional** (the pilot utility hasn't confirmed its roles), so the
console must not hard-code it: build every menu and button from `getMe`'s `permissions` (T7.35 B2), and
the table below is only a guide.

The **dispatcher** role (T7.35) sits between field_worker and supervisor: it watches the live feed and the
roster, reads recommendations and sends dispatch messages, but doesn't manage storms, crews or work
orders, play audio, or read KPIs. Break-glass can grant it.

| Area | field_worker | dispatcher | supervisor | admin | auditor |
|---|---|---|---|---|---|
| Map, faults, assets, critical loads, crew alerts, weather, patrol zones, imagery, public data | read | read | read + manage | read + manage | read |
| Fault queue with priority (`getQueue`), needs-attention list (`getAttention`) | – | yes | yes | yes | yes |
| Fault links and groups (`fault.link`) | yes (phone) | yes | yes | yes | read |
| Reports list and detail | own only (RLS) | all in territory | all in territory | all in territory | all in territory |
| Audio playback (audited) | – | – | yes | yes | yes |
| Storm events, crews, work orders | read | read | manage | manage | read |
| KPIs, materials, fleet health, summaries | – | – | yes | yes | yes |
| **Live feed** (`feed.read`, T7.14) | – | yes | yes | yes | yes |
| Feed items' audio (`feed.audio`) | – | – | yes | yes | – |
| **Roster, statistics, scouter layer** (`roster.read`, T7.13, T7.15) | – | yes | yes | yes | – |
| **Recommendations** (`recommend.read`, T7.19) | – | yes | yes | yes | – |
| **Send dispatch messages** (`message.send`, T7.16) | – | yes | yes | – | – |
| Read dispatch messages (`message.read`) | – | yes | yes | yes | yes |
| **Report analysis** (`analysis.read`, T7.23, T7.24) | – | yes | yes | yes | yes |
| Protocol questions (`guide.read`, T7.26) | own work functions' guides | own work functions' guides | all guides | all guides | all guides |
| Exports | rows by RLS, fewer columns | rows by RLS, columns by role | yes | yes | yes |
| **Trail export** (`trail.export`, T7.34) | – | – | yes, if not territory-limited | yes, if not territory-limited | yes, if not territory-limited |
| GIS keys | – | – | own | everyone's | own |
| Web keys (§3.2) | – | own | own | everyone's | own |
| Mutual aid codes and guests, guides, drills | – | – | manage | manage | – (drills: read) |
| Weather upload and the weather pull's areas (`weather.import`) | – | – | yes | yes | – |
| Setup (lists, materials, templates, boost terms), data imports (public data too), accuracy run | – | – | – | manage | – |
| Accuracy reports | – | – | read | read | read |
| Audit (checkpoints, anchors, SIEM export) | – | – | – | yes | yes |
| Break-glass | request | request | request | request + decide | request + see all |
| Retention, legal holds | – | – | – | manage (step-up) | read |
| Licence | read | read | read | read | read |
| Live updates stream | – | yes | yes | yes | yes |

Admins read the roster and recommendations but don't send dispatch messages: messages come from the
people dispatching.

How the console must handle access:
- **Territories.** Rows outside the user's territories never arrive: the server filters them by
  row-level security. The console doesn't filter by territory itself, and must never show "0 results"
  as "nothing exists". Show "in your territories" when `getMe`'s `territories` is not null. The feed
  also hides items with no place from a territory-limited user, and trail export refuses them (403).
- **Break-glass.** `getMe` lists a live grant's extra actions apart (`break_glass_permissions`). Show
  them, marked as temporary, and refetch `getMe` when the grant ends.
- **Another org's ids** return 404, never 403. Treat 404 as "not found or not yours".
- **A 403 `forbidden`** on an action the console offered means the permission list was stale. Refetch
  `getMe`, hide the action, and show "You no longer have permission to …".

---

## 3. Sign-in, tokens and step-up

### 3.1 Sign-in

- OIDC Authorization Code with PKCE (S256) against Keycloak at `/auth/realms/fieldvoice`. Discovery:
  `/auth/realms/fieldvoice/.well-known/openid-configuration`. The console's client is `fieldvoice-web`
  (T7.35 B1): public, standard flow only (no password grant), PKCE S256, DPoP-bound access tokens,
  redirect and post-logout URIs under `/console/`.
- Use the access token in memory only; refresh with the refresh token before expiry (access tokens last
  10 minutes; the SSO session idles out after 7 days).
- Sign-out: end the Keycloak session (`end_session_endpoint`) and drop everything in memory.

### 3.2 DPoP (proof of possession)

Every org requires DPoP-bound tokens unless an operator turned it off (`fieldvoice-admin require-dpop SLUG
off`). The console must therefore:

- Make a P-256 key pair with WebCrypto, **non-extractable** (`extractable: false`), kept in memory, or in
  IndexedDB as a `CryptoKey` object (the one exception to §1.3: the key can't be read out of the
  browser).
- **Register the key** with `registerWebKey` (`POST /web-keys`, T7.35 B1) right after the first sign-in
  on this browser, with a `label` the user picks ("Chrome on desk 4"). The key registered is the one
  that signed the request's DPoP proof. It needs:
  - a DPoP-bound token (a bearer token gets 400 `dpop_required`);
  - a sign-in within the step-up window (401 `step_up_required`: §3.3);
  - one of the four console roles held for real, not through break-glass (403 `web_key_role`);
  - fewer than 5 live keys (409 `too_many_keys`: offer the list to revoke one).
  The same key again returns it (200). 409 `key_is_a_device`: the key belongs to an enrolled phone; make a
  new one. Registration is audited.
- **People share desks, and a key belongs to one person** (409 `key_in_use` for anyone else). Keep a key per
  person in this browser, named by the ID token's `sub`. If someone else's key was in use when they signed in,
  switch to theirs (or a new one) and go through Keycloak again, which asks for nothing. So a shift change
  neither blocks the next person nor uses up their 5 keys.
- **"This browser" settings:** `listWebKeys` (yours; an admin sees everyone's, newest first, revoked ones
  too, `current` marking the key in use, `last_used_at` to within 5 minutes) and `revokeWebKey`. Revoking
  the current key signs this browser out; plain sign-out keeps the key, for the next sign-in.
- Ask Keycloak for DPoP-bound tokens: a `DPoP` header on the token request (RFC 9449).
- Send every API call as `Authorization: DPoP <access token>` plus a `DPoP` header: a JWT with typ
  `dpop+jwt`, alg ES256, `jwk` (public key), and claims `htm`, `htu` (the URL without query or fragment),
  `iat`, a unique `jti`, `ath` (base64url SHA-256 of the access token) and `nonce`.
- **Nonce:** every response carries `DPoP-Nonce`; use the newest. A 401 with `code: use_dpop_nonce`
  carries a fresh one: retry that request once with it.
- **Requests the browser makes by itself can't carry these headers.** Everything goes through one
  `fetch` wrapper that signs each request:
  - Audio (`getSessionAudio`), photos (`getPhotoContent`), guide files and PDFs: fetch with the wrapper,
    then use `URL.createObjectURL(blob)`, and revoke the URL when the view closes.
  - Map tiles and the PMTiles basemap: give MapLibre a custom protocol (`maplibregl.addProtocol`) and
    PMTiles a custom `Source` whose fetch goes through the wrapper. A synchronous `transformRequest`
    can't, because signing is asynchronous. PMTiles reads with `Range` requests; keep the header.
  - The live stream: `fetch` with a streaming body reader, not `EventSource` (§5).
- `dpop_required`, `invalid_dpop_proof`, `device_key_unknown` and `device_revoked` (401/403) all mean
  the key or token is unusable: sign in again and register a new key. Show "Your sign-in on this browser
  was withdrawn" for `device_revoked` and `web_key_revoked` (403, the key was revoked from `listWebKeys`).

### 3.3 Step-up (a fresh sign-in for sensitive actions)

Registering a web key (`registerWebKey`), approving break-glass (`decideBreakGlass`), changing
retention (`setRetentionRule`), and setting or releasing legal holds (`createLegalHold`,
`releaseLegalHold`) need a sign-in within the last 5 minutes.
Otherwise the API answers:

- **401** with `code: step_up_required` and
  `WWW-Authenticate: Bearer error="insufficient_user_authentication", max_age=300` (RFC 9470).

The console must:
1. Keep the user's input (don't lose the form).
2. Show a dialog: "This action needs you to sign in again."
3. Run an authorization request with `max_age=<value from the header>` and `prompt=login` (a popup, or a
   redirect that restores the form state from memory).
4. Retry the original request once with the new token. If it fails again with `step_up_required`, show
   the error; don't loop.

Before the user opens a step-up action, the console may compare `getMe`'s `signed_in_at` (the token's
`auth_time`) with the max age and warn up front.

---

## 4. Talking to the API

- Base path `/api/v1/`. JSON in and out unless an operation says otherwise. Uploads are
  `application/octet-stream` or the file's own media type, as the contract says.
- **Errors** are `application/problem+json` with a stable `code`, `title`, `detail`, `request_id` and,
  for validation, `errors: [{pointer, message}]`. Map `pointer`s to form fields. **Accept unknown
  codes**: show `title` and `detail`. Always show `request_id` in error details ("Reference: …") so
  support can find the log line.
- **Optimistic concurrency.** Fault transitions, report confirmations and revisions, work-order updates,
  patrol-zone updates, crew-alert clearance and storm closure take `If-Match: "<version>"`, which is the
  `ETag` from the last GET.
  - 428 `precondition_required`: you forgot it.
  - 412 `version_conflict`: someone else changed it. The body carries the current object. Show what
    changed, and let the user reapply their change on the new version or drop it. Never retry silently.
- **Idempotency.** Creates that take `Idempotency-Key` (faults, crew alerts, report confirmations and
  revisions, dispatch messages): send a fresh UUID per user action, and the same one on a retry after a
  network failure. 422 `idempotency_key_reused` means the same key carried a different body (an earlier
  draft of this document said 409; the API has always answered 422). A replayed `sendMessage` answers 200 with `Idempotent-Replayed: true`: show
  the message as sent, once.
- **Retries.**
  - 503 `dependency_unavailable`: retry after `Retry-After`.
  - 429 `rate_limited`: back off as `Retry-After` says.
  - Never retry 4xx otherwise.
- **Pagination** differs by operation; follow each one's contract:
  - `listReports`: `cursor` / `next_cursor`;
  - `listFeed`: `before` (older) or `after` (newer), with `next` holding the next page's query and `head`
    the stream position (§7.22);
  - `listMessages`: `before` (a message id), `next`;
  - assets, critical loads, customer counts: `after`;
  - audit export: `after_seq`;
  - OGC items: `offset`.
  Show "load more", or virtualise long lists.
- **Common codes and what to show:**

| Code | Status | Console behaviour |
|---|---|---|
| `invalid_request`, `schema_invalid_fields` | 400/422 | inline field errors from `errors[].pointer` |
| `unauthenticated`, `invalid_token` | 401 | refresh the token once, else sign in |
| `use_dpop_nonce` | 401 | retry once with the new nonce |
| `step_up_required` | 401 | §3.3 |
| `forbidden` | 403 | §2 |
| `access_expired` | 403 | "Your access has ended" (storm guests) and sign out |
| `web_key_revoked`, `web_key_role` | 403 | §3.2: sign in again; or "The console is for dispatch and oversight roles" |
| `not_found` | 404 | "Not found, or not visible to you" |
| `invalid_transition` | 409 | explain the allowed moves (§7.2) |
| `different_groups`, `group_primary`, `link_merged`, `group_dissolved` | 409 | explain in words (§7.2, links) |
| `fault_closed`, `no_location` | 409 | "This fault is closed" / "This report has no place yet" (§7.24) |
| `too_many_cells`, `too_many_buckets` | 422 | "Too fine for this window": suggest a larger cell or bucket (§7.25) |
| `version_conflict` | 412 | the 412 flow above |
| `payload_too_large`, `export_too_large` | 413 | say the limit and how to narrow it |
| `dependency_unavailable` | 503 | banner "The server is busy, retrying…" with a countdown |

---

## 5. Live updates

`streamDashboardEvents` (`GET /api/v1/events/dashboard`) is a Server-Sent Events stream for the four
console roles (`events.dashboard`). It has two modes:

- **Fetch notices** (the default): every frame is a nudge to refetch, as below.
- **Feed mode** (`feed=1`, or `filter_id=` for a saved filter; needs `feed.read`, T7.14): each live-feed
  item comes whole as `event: feed` with `{"t": "feed", "item": FeedItem}`, already filtered to what the
  caller may see and, with `filter_id`, to that filter (read once, when the stream opens; reopen it when
  the user changes filter). The other types still come as fetch notices. Use feed mode on the live feed
  screen (§7.22); one stream per browser tab is enough for both.

- **Read it with `fetch`** (DPoP headers) and parse `text/event-stream` frames yourself: `EventSource`
  can't send `Authorization`.
- Fetch notices carry **no ids, names, places or text**: `data` is `{"t": "sync", "type": <kind>}`, with
  `"high": true` when something needs review now. The console then refetches over the API. Feed items
  are the one exception, and only in feed mode.
- **Start:** connect first, then do the screen's full fetch (the first frame, `event: ready`, carries the
  current head id). Remember the last `id:` seen.
- **Reconnect:** with `Last-Event-ID: <last id>`, exponential backoff from 1 s to 30 s, and fresh DPoP
  headers each time. A heartbeat comment arrives every 30 s; treat 75 s of silence as a dead connection.
- **`event: reset`:** the server can't replay. Do a full refetch of the open screen.
- **`event: end`:** `reason` says why. `token_expired`: refresh, then reconnect with `Last-Event-ID`.
  `web_key_revoked` or `device_revoked`: this browser's key was revoked; sign in again (§3.2).
- **What to refetch per `type`** (debounce about 1 s, and refetch only what is on screen):

| `type` | Refetch |
|---|---|
| `report` | reports list/detail, queue |
| `hazard_flag` | queue, fault detail, map fault tiles (bump the tile source), KPIs |
| `crew_alert` | crew alerts list, map alert layer |
| `work_order` | work orders list/detail, queue (work order column) |
| `session_result` | report detail if it is the one open (the transcript or extraction arrived) |
| `transcript_verified` (T7.5) | reports list/detail: a scouter checked a transcript, so a report follows |
| `scouter_state` (T7.11) | roster, the `scouters` map layer (bump the tile source); at most one per scouter per 10 s |
| `message` (T7.16) | open message threads and the message list (receipts arrived) |
| `feed` (T7.14) | without feed mode: `listFeed?after=<last seq>` |
| `break_glass` (T7.35 B4) | `listBreakGlass` and the nav badge; `high` when a request waits for a decision |
| `guide` | guides list |

- **`high: true`:** show a non-modal attention indicator ("New urgent report") that opens the queue
  filtered to urgent. Play no sound by default (a setting may enable one).
- Show the stream's state in the header: live, reconnecting or offline. When offline, every list shows
  "may be out of date" and the time of its last fetch.

---

## 6. Global layout

### 6.1 Header (every page)

- Product name (**Rscribe**), the org name (`getMe` `org.name`), and the **storm event selector**: the active storm
  events from `listStormEvents?status=active`, plus "No storm (day-to-day)" and "Closed events…".
  The selected storm scopes the map, queue, KPIs, reports and exports.
- The live-updates state (§5).
- An **attention counter** for things waiting on a dispatcher: urgent feed items not yet seen, link
  suggestions, `dispatch_suggested` items (§7.22). It opens the feed filtered to them.
- User menu: name, roles, "This browser" (web keys, §3.2), "Request temporary access" (break-glass,
  §7.18), Sign out.

### 6.2 Banners, stacked in this order, above the page content

1. **Exercise banner.** Shown while the selected storm event, or any active storm event the user is
   cast in, has `exercise: true`: "EXERCISE: <storm name>. Nothing here is real." Striped, high
   contrast, and it can't be dismissed.
2. **Break-glass banner.** Shown while the user holds an active grant (`getMe` `break_glass`): "Temporary <role> access until <time> (<n> min left). Every action
   is recorded." It has an "End now" button (`revokeBreakGlass`). It counts down, and refetches `/me`
   when it reaches zero.
3. **Licence banner.** From `getLicence`, fetched at sign-in and every 15 minutes:
   - when `banner` is not null, show `banner.message`, styled by `banner.level` (`info` or `warning`);
   - dismissible for the session only, and back after the next sign-in;
   - the licence **never locks anything** (`locked` is always false): don't disable features for it.
4. **Server-busy banner** (503 retries, §4).

### 6.3 Navigation

Left rail, showing only sections the user's permissions allow. A dispatcher lands on the live feed, a
supervisor on the map, an admin or auditor on the map too unless they choose otherwise.

- Dispatch: Live feed (§7.22), Roster (§7.23), Messages (§7.24)
- Operations: Map, Queue, Reports, Work orders, Crews, Patrol, Crew alerts
- Storm: Storm events, KPIs, Drills, Mutual aid
- Insights: Report analysis (§7.25), Summaries, Fleet, Accuracy, Exports & GIS
- Admin: Setup, Data imports (public data too), Weather layers and pull, Imagery, Guides and protocol
  questions
- Governance: Access (break-glass), Retention & legal holds, Audit
- System: Licence, Operations dashboards. The Grafana link (`/grafana/`) is shown to admins only, with
  the note "opens only from the operations network" (Caddy allows it only from `FV_OPS_ALLOW`).

---

## 7. Screens

Each screen lists its operations. "(audited)" means the server writes an audit event; where it says so,
tell the user before they act.

### 7.1 Operations map (home for supervisors)

Operations: `listTileLayers`, `getTile`, `getBasemap`, `listLayers`, `listWeatherLayers`,
`getWeatherLayer`, `listCriticalLoads`, `listCustomerCounts`, `listPatrolZones`, `listCrewAlerts`,
`getFaultSummaryForPolygon`, `getHazardFlag`, `getAsset`, `listAssetFaults`; for Rscribe also
`getRoster` (`format=geojson`), `listImagery`, `getImagery`, `getNewestImagery`, `getPublicData`,
`getWeatherPull` and `getFaultTimeline`.

**Basemap and data layers:**
- MapLibre GL JS with the appliance's PMTiles basemap. `listTileLayers` returns `basemap` (href,
  attribution, bytes). When `basemap` is null, show a plain background and "No offline basemap
  installed (ask the administrator)".
- Show the basemap's attribution and the ODbL attribution for OpenStreetMap-sourced assets (sources come
  from `listLayers`).
- Vector tile layers come from `listTileLayers`: each has a URL template, `minzoom`, `maxzoom` and
  `fields`. Below `minzoom` its tiles are empty: say "zoom in to see <layer>".

**Layer panel:**
- Built from `listLayers` (title, group, count, sources with "as of" dates, categories) and
  `listTileLayers` (the vector layers the caller may read; a layer they can't read isn't listed).
- Each layer is a toggle with its "as of" date.
- Groups and defaults:
  - **Operations:** faults (on), reports (on, T7.30), report clouds (on, T7.29), scouters (on for
    dispatchers, T7.15), crew alerts (on), patrol zones.
  - **Network:** assets (on), critical loads, customer counts (oversight only).
  - **Weather:** each weather layer; pulled ones carry `pull` (T7.32).
  - **Analysis:** fault density (T7.23).
  - **Public data:** public customer estimate and outage history (T7.33).
  - **Imagery:** each aerial imagery layer (T7.31), as a raster under the vector layers.
- Weather layers show source and issue time ("NWS, issued 14:05"); when `valid_to` has passed, mark
  them "expired". A **pulled** layer's `issued_at` is its "as of": show "Weather as of 14:05". When
  `getWeatherPull` (supervisors, admins) says the last pull failed, show "Weather pull failing since
  <time>; showing the last copy" with the error. The pull's on/off switch and its areas are in §7.17.

**Faults:**
- Status-coloured markers with a distinct shape per status (reported, assigned, in_progress, remediated,
  verified; cancelled and duplicate hidden by default).
- Severity shown as size or ring.
- Cluster below zoom 13, each cluster labelled with its count and split by status.
- Click → fault side panel (§7.2).

**Assets:**
- Click → `getAsset` (parent, child count) and `listAssetFaults` (open faults on it or below it).

**Draw a polygon → area summary:**
- `getFaultSummaryForPolygon` gives counts by status and severity plus the newest faults inside.
- Show it in the side panel, with "Export these" (→ `exportLayer` with the polygon's bbox; the
  bbox is wider than the polygon, so say so).

**Customer counts and critical loads:**
- Customer counts only for oversight roles.
- Critical loads show category, source and date.
- Restricted critical loads never arrive for users who can't see them.

**Scouters** (`scouters` tile layer, or `getRoster?format=geojson` for a small org; T7.15; `roster.read`):
- One marker per scouter on shift who has a place, shaped and coloured by `state` (available, reporting,
  verifying, en_route, on_job, unavailable), with a "stale" pattern when `stale` is true.
- **Age ring:** `age_s` is the fix's age in seconds when the tile was made (at most 15 s old: tiles are
  `max-age=15`). Draw a ring whose size or fading grows with age; the bands are the console's choice.
- `position_source` says what the place is: `live` (a fix from the phone, only while the org's
  `live_positions` is on) or `last_report` (where the scouter last reported). Label the marker
  "last report, 40 min ago" for the second. With `live_positions` off (the default, decision D1),
  **every** marker is a last-report place: say so in the legend. `getRoster` carries `live_positions`.
- No trails on the map: a scouter's trail is shown only inside a report (§7.3) or exported (§7.11).
- Click → the roster row (§7.23) with "Message" (§7.24).

**Reports** (`reports` tile layer, T7.30; any role, field workers their own):
- The last 7 days' reports that aren't withdrawn, at their most likely point. Attributes:
  `review_state`, `verification` (`not_required`, `awaiting`, `pending_after`, `timed_out`, `verified`),
  `severity`, `report_type`, `urgent`, `placeholder` (an urgent report whose words haven't arrived),
  `verdict`, `fault_id`/`fault_status`, `group_id`/`group_primary` and `created_at`. A value that is absent is left out of the
  feature (MVT has no null).
- Mark `placeholder` and `urgent` strongly; mark `awaiting` and `timed_out` as "unchecked words".
- Faults and reports are separate layers: a report that filed a fault sits next to its fault. When both
  are on, the console may hide a report's marker behind its fault's and show the report in the fault's
  popup.
- Group members (`group_id` without `group_primary`) can be dimmed or collapsed into the primary.

**Report clouds** (`report_clouds` tile layer, T7.29; from zoom 6):
- Two polygons per report, the 95 % region first and then the 68 % region inside it, each with
  `probability` (0.95, 0.68), `verdict` (`pin` or `cloud`), `severity`, `report_type`, `urgent` and
  `created_at`.
- A cloud can be a band along the road (a scouter said "two spans back" while driving), a ring (a
  distance with no direction), or a disc. Holes are real: a ring's middle is where the hazard is
  **not**. Draw polygon holes as holes.
- Filter `verdict = cloud` to show only uncertain places; pins have small rings too.
- Draw the 95 % lightly and the 68 % stronger. **Not verified:** whether dispatchers read a two-ring
  gradient better than a single halo; test both with them (plan T7.29).
- The report detail (§7.3) explains each cloud in words (`location.explanation`, `location.basis`).

**Fault density** (`fault_density` tile layer, T7.23; `analysis.read`; from zoom 6): faults per km²
on a 32 × 32 grid per tile, for the map's open and remediated faults, unfiltered. Draw it as a heat
layer under the markers. Filtered density and hot spots are on the analysis page (§7.25).

**Aerial imagery** (T7.31; `listImagery`, any role):
- Each layer is a dated raster PMTiles archive (`href`, `captured`, `captured_from`, `attribution`,
  `bounds`, zooms). Read it with the same signed PMTiles source as the basemap (§3.2); a layer never
  changes, so its bytes may be cached in memory.
- **Show each layer's `attribution`** whenever it is on, and its capture date ("Imagery 2024-06-12").
- **Before/after swipe:** pick two layers and swipe between them (two raster sources, one clipped).
  Offer it when there are at least two layers.
- No layer is installed until an admin runs `birdseye imagery import` or `fetch` on the server; with
  none, the Imagery group says so. Fetched USGS imagery stops at zoom 16.

**Public customer data** (T7.33, any role; from zoom 4):
- `public_customer_estimate`: counties below zoom 10, 2020 census blocks (points) from zoom 10, each
  with `housing_units`, `population`, `estimate` and `basis` (`eaglei_modeled`, `housing_units`,
  `housing_scaled_to_modeled`). **Always labelled "public estimate"**, never "customers", and never
  added to or mixed with the utility's own customer counts.
- `outage_history`: each county's EAGLE-I outages over the last 12 months imported (customer-hours,
  peak, hours with anyone out, `hours_per_customer`). Draw as a county choropleth.
- `getPublicData` gives the legend's facts: what is loaded and from which year, the EIA-861 utilities
  serving those counties, and (for `customer_count.read`) the utility's own CIS total beside them, as a
  comparison only. Show `attribution`.

**Timeline brush** (T7.24): a histogram strip under the map from `getFaultTimeline` (`bucket` 15m, 1h or
1d; the storm event selected, or a chosen window). Brushing a span filters the faults, reports and
report clouds layers to it on the client, by each feature's `created_at` (UTC), and refetches nothing. Buckets
are UTC (a "day" is a UTC day; there is no org time zone yet): label them in the browser's zone and say
"days are UTC" at the `1d` setting.

### 7.2 Fault queue and fault detail

**Queue** (`getQueue`): the dispatcher's main list.
- Filters: storm event, territory, status, severity (info, low, medium, high, critical), hazard type,
  crew (`none`, or `silent` for no recent update). Rows carry their `circuit`, for grouping by feeder.
- Sort: priority (default), newest or oldest.
- Columns: priority score, severity, hazard type, status, age, asset, work order (id, crew, ETR),
  identified by.
- Bulk select → "Make work order" (`createWorkOrder` with `flag_ids`).

**Needs attention** (`getAttention`): faults with no crew, silent crews, passed restore times and fault
clusters. Fixed rules; show each item's `reason` and link its `faults`.

**Priority:**
- Each row's `priority.score`, `reasons` (`factor`, `points`, `detail`) and `missing` inputs, shown as a
  breakdown on hover or expand: "+30 critical load within 200 m; +20 severity high; missing: customer
  count".
- Missing inputs are shown, not hidden: they explain a low score.
- `getHazardFlagPriority` for one fault.

**Fault detail** (side panel or page; `getHazardFlag`, `listPhotos?flag_id=`, `listSignOffs?flag_id=`,
`listWorkOrders?flag_id=`):
- Header: hazard type, severity, status, the EXERCISE marker if applicable, and point and asset with a
  mini-map.
- **Status history** (`history`): from → to, actor, time, and the point if the phone sent one.
- **Actions** (`transitionHazardFlag` with `If-Match`):
  - The state machine is `reported → assigned → in_progress → remediated → verified`.
  - Forward steps can be skipped up to `remediated`; `remediated → in_progress` reopens.
  - `cancelled` and `duplicate` (needs `duplicate_of`; choose the fault from a search) are possible
    from any state before `verified`. Marking a duplicate also records a confirmed link and puts both
    faults in one group (T7.21), and `duplicate_of` becomes the group's primary, which may not be the
    fault the user chose: show the answer's `duplicate_of`.
  - Offer only the moves the user's permissions allow. Grey out the rest, with a tooltip saying why.
- **Explain the 409s in words:**
  - `after_photo_required`: "Add an after photo before marking remediated (taken on the phone)."
  - `checklist_required`: "A re-energize checklist must be signed before verifying."
  - `verified` by the person who resolved the fault: "Someone other than the resolver must verify."
- Photos: before/after pairs side by side; drawings shown over their photo, toggleable. Content via
  `getPhotoContent` (blob). Show `trail_check` (whether the photo's place matches the phone's trail) as
  a small badge. A photo whose `content_deleted_at` is set shows "deleted by the retention policy on
  <date>", and `getPhotoContent` returns 410 for it.
- Sign-offs (`getSignOff` for one): template name and version, signer, time, answers (read-only), and the
  supersedes chain.
- Work orders it is on, with links.
- **Messages about it** (`listMessages?ref=<fault id>`, T7.16): who was told what, with each
  recipient's receipts (§7.24).

**Links and groups** (T7.21, T7.22; `listFaultLinks`, `getFaultGroup`, `getFaultLink`; acting needs
`fault.link`):
- A fault's links: `kind` (`duplicate` or `related`), `state` (`suggested`, `confirmed`, `rejected`), the
  `other` fault, `score`, and `reasons` in words ("25 ft apart", "same hazard type", "similar
  descriptions"). Suggestions come from the system (`created_by` null); show them as "Suggested" with
  **Confirm** and **Reject** (`confirmFaultLink`, `rejectFaultLink`, optional note). Nothing is ever
  merged without a person.
- **Confirming a duplicate merges:** the later fault moves to `duplicate` of the group's primary, each
  keeping its own reports and evidence. Say so in the confirm dialog. Explain the 409s:
  - `different_groups`: "These faults are in different groups. Split one first."
  - `group_primary`: "This fault leads a group with members; it can't become a duplicate."
  - `invalid_transition`: "Neither fault can be a duplicate of the other (both verified?)."
- **Rejecting** is remembered: the pair is never suggested again. A confirmed related link can be
  rejected to undo it; a confirmed duplicate is undone only by splitting (409 `link_merged`).
- **Link by hand** (`createFaultLink`): pick the other fault (search or map), kind, note. It is
  confirmed at once; a duplicate merges as above.
- **Group** (`hazard_flag.group_id` on every member, the primary too; `getFaultGroup`): members primary
  first, its links, `state` (`confirmed` when a person made it). **Split** (`splitFaultGroup`, some or
  all members, not the primary): each member returns to its status before the merge; 409
  `group_dissolved` for a group already split up.
- A group counts once in KPIs and summaries, and the queue's default (open faults) leaves its duplicates out.
- Suggestions also arrive as `link_suggested` feed items (§7.22) with both fault ids and the link id.

**Who could take it** (`getFaultCandidates`, T7.19; `recommend.read`): see §7.24. Show the top three in
the fault panel with "More…" and "Message".

### 7.3 Reports review

**List** (`listReports`):
- Filters: storm event, author (`user_id`), review state (machine_draft, pending_review, confirmed,
  auto_accepted, withdrawn), urgent, since/until.
- Newest first; cursor paging.
- An urgent badge, and a "needs review" quick filter (pending_review + urgent).
- A report whose scouter hasn't checked the words yet has no report row: the session waits at
  `stage: verify` (T7.5). The live feed (§7.22) and the roster (`verifying`, §7.23) show those waits.
- **Photo search** (`searchPhotos`, T7.28): a search box over the machine-made photo captions and
  tags ("tree on line", "transformer -pole"). Results are photos the caller may see, each with its
  caption; open the photo's report or fault from it. Only works while the org has `photo_captions` on;
  say "Searches captions written by the model" beside it.

**Detail** (`getReport`). Layout as in research doc 04 §7.7, minus what §8 removes:

- **Header:** report type, severity, review state, author, time, session duration, EXERCISE marker. Under
  the title, `report.fields.dispatcher_headline` (T7.27) when present: the model's one-line summary for
  dispatch, labelled as machine-made.
- **Transcript check** (T7.5): `report.transcript_verification` is `verified` (the scouter checked the
  words before extraction, or after for an urgent report), `unverified` (the check timed out: the report
  was made from the raw transcript) or `pending` (an urgent report not yet checked). Show `unverified`
  prominently: "The scouter didn't check these words." A report the scouter checked with nothing flagged
  may already be `auto_accepted` (T7.8).
- **Verification:** `verification.ok` and `flags` (each with its reason), shown before anything else
  when not ok: "Checks failed: the number heard doesn't match a known asset id…".
- **Audio** (`getSessionAudio` per chunk, audited):
  - Before the first play in a session, say "Playing audio is recorded in the audit log."
  - Chunks play back-to-back as one track; `offset_ms` and `dur_ms` place them.
  - A deleted chunk (410) shows "deleted by the retention policy".
  - Fetch audio only when the user presses play: no prefetch.
- **Transcript:** `transcript.text`, its source and engine. If `body` has word timings, clicking a word
  seeks the audio.
- **Correct the transcript** (`putTranscriptCorrection`, `getTranscriptCorrection`): "What did they
  actually say?" Supervisors and admins can correct anyone's; authors their own. It feeds the accuracy
  report and doesn't change the report's fields.
- **Extracted fields:** shown as a form. Editing creates a **revision** (`reviseReport` with `If-Match`)
  with these ops:
  - `set_field` (JSON pointer under `/fields` or `/title`)
  - `fix_words` (transcript segment and word range)
  - `move_pin`
  - `change_type`
  - severity changes (lowering needs a supervisor; raising is open to anyone)

  The wider fields (T7.27) are part of the form, under `report.fields`:
  - `road_access` (clear, blocked, flooded, unknown), `crew_type_needed`, `equipment_needed[]`;
  - `notes_for_others` (what other scouters should know; it feeds the notify drafts, §7.24);
  - `related_mentions[]` (asset ids, circuits or "the one I reported earlier"; they feed linking);
  - `location_phrases[]` and `location_confidence` (what was said about the place; read-only);
  - `photo_refs[]`: photo **numbers** the scouter mentioned ("the second photo" is 2), counting the
    session's photos in `taken_at` order. Match them to `photos` by that order and highlight them.

  All ops apply or none; map a 422 `/ops/<i>` pointer to the field. A reason is required in the UI
  even though the API allows none.
- **Confirmations** (`confirmReport` with `If-Match`, channel `screen`): confirm, cancel,
  "location OK" or "location wrong".
- **Revisions history:** version, kind, actor, before → after diff, time, and whether it re-ran
  extraction.
- **Location** (T7.29): `report.location` has `verdict` (`pin`, `cloud`, `unresolved`), the point,
  `radius68_m`/`radius95_m`, the regions `region68`/`region95` (GeoJSON polygons, possibly with holes),
  `explanation` (words to show as is) and `basis` (what it rests on; `basis.degraded` says when the
  trail ran out or the direction was guessed). Draw the regions as on the map (§7.1). "Move pin"
  (`move_pin`) replaces the cloud with the chosen point.
- **Trail:** the device's trail around the session (time-coloured line), the report's point, and its
  accuracy. `trail_truncated` → say "trail shortened".
- **Photos:** as in §7.2, plus (T7.7, T7.28):
  - photos taken **during** the recording (`session_id` set), each at its own fix (`point`, `acc_m`);
  - `kept`: true or false once the scouter checked the transcript (they chose which photos go with the
    report), null before. Show left-out photos greyed, "left out by the scouter": they stay in the
    record as evidence;
  - `caption` (when the org has `photo_captions` on): the model's sentence plus `equipment` and `damage`
    tags. **Always labelled machine-made**, never as the scouter's words; it never changes severity.
- **Procedures** (`protocols` on the report, or `getReportProtocols`; T7.26): the sections of the org's
  guides that apply, each with `guide_title`, `version`, `section` and a `quote` that is literally the
  guide's text. Show the quote with "Open guide" (`getGuideContent` for that version; `offset` and
  `length` place the quote in the guide's extracted text, not in the PDF's pages). `protocols` is null
  until looked up (no models yet, or the job hasn't run): show nothing, not "none apply"; an empty
  list means none apply.
- **Who should hear about this** (`suggestNotifications`, T7.19; `recommend.read`): §7.24.
- **Messages about it** (`listMessages?ref=<report id>`).
- **Download for a GPS** (`getReportGpx`, T7.34, audited as `report.gpx`): the pin, the photos with fixes
  and the trail as a GPX file.

### 7.4 Storm events and KPIs

- **List** (`listStormEvents`, active and closed; one event by `getStormEvent`): name, status, exercise
  flag, started, ended.
- **Create** (`createStormEvent`): a name only. The "exercise" checkbox is for drills; normally drills
  are made from §7.14, which sets it.
- **Close** (`closeStormEvent` with `If-Match`): confirm in a dialog.
- **KPIs** (`getStormKpis`):
  - Fault totals, open count, counts by status and open by severity.
  - The funnel, time in each status (per status: `median_seconds`, `p90_seconds` of finished stays,
    `current` faults still in it and `oldest_current_seconds`) and work orders by status.
  - Reports total, urgent and by review state.
  - **Customers out:** always labelled with `customers_out.label` and "estimate", with `missing` listed.
    Never shown as a bare number.
  - **"As of" slider:** `as_of` replays the numbers at a past moment. Default now, or the end of a
    closed event.
  - Charts: a funnel bar, a status stacked bar over time (built by sampling `as_of`; at most 24
    samples), severity bars.
- **Materials** (`getMaterialRollup`): totals, per circuit, per patrol zone. A material with no unit
  cost shows "not priced", never 0.
- **Summary PDF** (`getStormSummaryPdf`, audited): options are time zone (default the browser's) and
  number of photos. Download as a blob. Say "This download is recorded."

### 7.5 Crews and people

- `listCrews` (by storm event, include inactive), `getCrew`, `createCrew` (name; optional storm event,
  work function, territory, mutual-aid flag).
- Members: `putCrewMember` (add, or set lead) and `deleteCrewMember`. Pick people from `listUsers`, which
  shows each person's current crew: warn when moving someone off another crew.
- `getMyCrew` is for field workers and isn't needed in the console.

### 7.6 Work orders

- **List** (`listWorkOrders`): by status (open, assigned, in_progress, complete, cancelled), crew,
  storm event or fault. Most urgent first.
- **Create** (`createWorkOrder`): from selected faults (queue or map), with optional crew, priority,
  ETR and note.
- **Detail** (`getWorkOrder`): its faults (mini-map), crew, priority, ETR with a countdown, note, and
  the **ETR history** (`revisions`: version, actor, changes, time).
- **Update** (`updateWorkOrder` with `If-Match`): assign or move the crew, set or clear the ETR,
  reprioritise, add faults, change status (with a reason).
- **Evidence pack** (`getEvidencePack`, oversight roles, audited):
  - Downloads a zip holding everything about the work order with signatures and inclusion proofs.
  - Before downloading, say "This includes audio and photos and is recorded in the audit log", and show
    the file size when it arrives.
  - It is checked offline with the verifier tool; the console doesn't verify it.

### 7.7 Patrol zones

- `listPatrolZones` (storm event, crew), `getPatrolZone` (with revisions), `createPatrolZone` (draw a
  polygon on the map, name it, pick a crew), `updatePatrolZone` (`If-Match`; rename, redraw, reassign,
  `clear_crew`, close).
- **Coverage** (`getPatrolCoverage`, `buffer_ft` default as in the contract): `share` of the zone's
  spans the crew passed (`spans_patrolled` of `spans`), the trail points used and a `note`. Show it as a
  percentage with the counts; `share` is null when the zone has no spans, so show "no spans in this
  zone". The response has no geometry, so the map can't show which spans were covered.

### 7.8 Crew alerts

- `listCrewAlerts`: active, or include inactive; type (roadblock, flooding); storm event; nearest first
  around the map centre.
- `getCrewAlert`, `clearCrewAlert` (`If-Match`; any operator role).
- Credits (`getCrewAlertCredits`): alerts reported and cleared per person, per storm event.
- `createCrewAlert` is a phone action. A supervisor may also create one from the map (it is allowed for
  operator roles).

### 7.9 Fleet health

`getFleetHealth` (`stale_after_min`, default as in the contract):
- Summary tiles: devices, stale, low battery, sessions receiving, app versions.
- A table per device:
  - user, model, app version, OS SDK, enrolled, last upload (relative time);
  - a stale flag, battery % and charging;
  - the reported upload queue (sessions, chunks, revisions and metrics pending; oldest pending age).
- Say that queue figures come from the phone's latest support ticket and may be old ("reported <time>").

**Devices: revoke and remote wipe** (T8.19). `listDevices` (`device.read`: supervisors, admins,
auditors; filter by `status` and `user_id`), `getDevice`, and `revokeDevice` (`device.manage`: admins).
- The list: user, model, app version, enrolled, `status` as a chip (live, revoked, "wipe pending",
  wiped), and the unsent session count.
- The detail adds who revoked it and why, when a wipe was ordered and when the phone confirmed it, and
  `unsent_session_ids` (link each to its session).
- **Revoke** (step-up, §3.3): a required reason ("Kept on the server; the phone never sees it") and a
  "Also erase the phone" checkbox. Revoking alone stops the phone from uploading or receiving anything.
- **Erase** can't be undone. The confirm dialog says so, and says the phone erases itself the next time
  it reaches the server; a phone that never comes online again is not erased (use the utility's MDM).
- 409 `unsent_sessions`: show "This phone has N recordings the server hasn't received. Erasing loses
  them." with the session list, and resend with `unsent_sessions: N` only after the admin confirms. Nothing
  changed on the 409, not even the revocation.
- A device stays "wipe pending" until the phone confirms; refetch on focus. Wiped devices show
  `sessions_lost_to_wipe`.
- `postWipeAck` is the phone's call; the console never uses it.

### 7.10 Summaries

- By area (`getFaultSummaryByArea`, `by` = zone, territory or circuit; storm event; from/to): a table of
  counts by status and severity, sortable, with a map choropleth where the area has geometry.
- By user (`getFaultSummaryByUser`): identified, resolved and verified per person.
- Polygon summary is on the map (§7.1).

### 7.11 Exports and GIS

- **Exports** (`exportLayer`, audited): layer (faults, assets, critical_loads, patrol_zones, and
  **reports**, T7.34), format (csv, geojson, kml, **gpx**, shapefile), storm event, from/to, bbox (draw
  on a mini-map).
  - **GPX** is for handheld GPS units: points become waypoints, lines tracks, polygons tracks of their
    rings; rows with no place are left out. Say "for a GPS unit" beside it.
  - **Reports** are report pins (withdrawn ones left out); the author's name needs `user.read`.
  - Show `X-Export-Columns` after download ("Columns included: …"), and say that some columns are
    left out for the user's role.
  - 413 `export_too_large` (over 200 000 rows): say how to narrow it.
- **Trails** (`exportTrails`, T7.34, audited; `trail.export`, oversight roles that aren't limited to some
  territories): where scouters' phones were. Window `from`/`to` **required, at most 7 days**; narrow by
  user, device or bbox. GPX gives one track per phone with time and altitude; the other formats one point
  per fix. Before downloading say "Trails show where people were. This download is recorded." and that
  a trail holds only the urgent lead-ins unless the org uploads whole shifts (`shift_trail_upload`).
  403 for a territory-limited user: hide the option for them (`getMe` `territories` not null).
- **GIS keys** (`createGisKey`, `listGisKeys`, `revokeGisKey`): for ArcGIS or QGIS to read the OGC API.
  - **The key is shown once**, in a dialog with copy buttons and "You won't see this again".
  - At most 10 live keys per user; expiry up to 365 days.
  - The dialog also shows the OGC landing URL (`https://<site>/api/v1/ogc`) and short instructions:
    in QGIS, Add WFS / OGC API Features layer, with user any and password the key.
  - Admins see everyone's keys and can revoke them.
- The console does not render OGC pages itself.

### 7.12 Mutual aid

- **Codes** (`createEnrolmentCode`, `listEnrolmentCodes`, `revokeEnrolmentCode`): storm event,
  territory, optional work functions, crew, guest hours (capped by the org setting), valid hours, max
  uses, note.
  - **The code is shown once.**
  - Offer it as text and as a QR code generated in the browser (no external QR service).
  - The list shows uses, validity and revoked status.
- **Guests** (`listGuests`, `endGuest`): name, company, storm event, expires, and "End access now"
  (confirm).
- Redeeming a code (`enrolGuest`) happens on the guest's phone; the console doesn't need it.

### 7.13 Guides

- `listGuides` (all versions, retired too), `createGuide` (title; work functions, or everyone),
  `updateGuide` (rename, change work functions, retire or restore), `putGuideFile` (PDF, PNG, JPEG,
  MP4 or Markdown, up to 100 MB; each upload is a new immutable version).
- Preview a version with `getGuideContent`: PDF and images inline, video in a player, Markdown rendered
  with raw HTML disabled.

### 7.14 Storm drills

- **Create** (`createDrill`):
  - Upload or paste a scenario JSON (validated in the browser against `schemas/drill-scenario.schema.json`
    before sending; the synthetic example is in `schemas/examples/`).
  - Then **cast** each part to an active user (one user per part).
  - Errors: 422 `cast_mismatch` (parts and cast differ); 409 `in_real_crew` (that person is on a real
    storm's crew or a standing crew; name them).
  - The server makes an exercise storm event named `DRILL: <name>`.
- **List and detail** (`listDrills`, `getDrill`): scenario digest, cast, number of calls, its storm
  event and status.
- **Script** (`getDrillScript`): supervisors see every part. Show it as a timeline per part: seconds
  from opening, where to stand (map), what to say, or the clip. It is useful for the exercise
  controller to follow along.
- **Result** (`getDrillResult`, after or during the drill):
  - Per call: the part, what the pipeline made of it (`got`: outcome, report, hazard, severity, asset,
    fault), what was expected, which checks passed, and ok or not.
  - Totals: calls, played, reports, faults, ok, extra sessions.
  - Show `result_sha256`, labelled "result fingerprint": two runs that went the same way have the same
    fingerprint.
- **End the drill:** close its storm event (§7.4).
- The exercise banner (§6.2) shows for everyone while a drill they are in, or are viewing, is active.

### 7.15 Setup (admin)

- **Lists** (`getSetupList`, `putSetupListItem`): code, name, attributes, active, sort. Retire with
  `active: false`; never delete.
- **Materials** (`listMaterials`, `putMaterial`, `uploadMaterials`): code, name, unit, category, unit
  cost, active.
  - The spreadsheet upload (`full` replaces the whole catalogue) is up to 10 MB; show the 422 row
    errors as a table.
- **Templates** (`listTemplates`, `getTemplate` with version, `saveTemplate`): checklist and briefing
  templates.
  - Edit as structured form or JSON, validated in the browser against `schemas/template.schema.json`.
  - Each save is a new version; show the version history and allow viewing old ones.
- **Boost terms** (`listBoostTerms`, `putBoostTerm`, `deleteBoostTerm`): words speech recognition
  favours, with weights. `source` says whether a term is `manual` or came from transcript `correction`s
  (the accuracy loop); only manual terms are edited here.
- **Accuracy** (`listAccuracyReports`: engine, limit; `runAccuracyReport`, admin): weekly WER per
  engine as a line chart, with the number of corrected sessions behind each point. Say that the figures
  come only from sessions someone corrected.

### 7.16 Data imports (admin)

- A two-step wizard. Step 1: describe the file (`createDataImport`):
  - kind;
  - source label (re-imports update rows with the same source and external id);
  - file name (sets the format) or an explicit format;
  - column mapping (a table: file column → Rscribe field);
  - dry run;
  - full (rows missing from the file are retired).
  A 422 `invalid_mapping` points at the bad mapping.
- Step 2: upload (`putDataImportFile`, up to 200 MB) with a progress bar.
- Status (`getDataImport`, poll every 3 s while running): counts and refused rows (show the reasons,
  downloadable as CSV built in the browser).
- History (`listDataImports`): the last 100.
- Asset coverage (`getAssetCoverage`): how much of the register each source supplies.
- **Public data** (T7.33): kinds `census_counties`, `census_blocks` (source `census`, TIGER/Line zips),
  `eia861` (source `eia`, the `f861YYYY.zip`), `eaglei_outages`, `eaglei_customers` (source `eaglei`,
  CSV or `.csv.gz`). Their layouts are fixed: **no column mapping** step for them. Counties must be
  loaded first; rows for counties not loaded are counted (`county_not_loaded`) and shown, not stored.
  EAGLE-I's outage file is over 1 GB, past the upload limit: say "compress it (.csv.gz) or ask the
  administrator to load it on the server". Census and EIA files can also be fetched on the server
  (`fieldvoice-admin public-data-fetch`); show that command. `getPublicData` shows what is loaded.
- **Imagery** (T7.31) is not imported here: it is built on the server (`birdseye imagery import` or
  `fetch`). Show the installed layers (`listImagery`: capture dates, method, attribution, size) and the
  commands.

### 7.17 Weather layers (supervisor, admin)

- Upload (`importWeatherLayer`): name, kind, source, issued at, valid from/to, optional storm event,
  and a GeoJSON file read in the browser.
- Check it in the browser before sending: 1–5000 features, at most 500 000 positions, scalar properties,
  16 MiB. Show the server's 422 `invalid_features` (`features[i]`) against that feature.
- Retire (`retireWeatherLayer`): takes it off the map; it stays readable.
- **Weather pull** (T7.32; `getWeatherPull`, `putWeatherPull`; audited): the server can fetch NWS alerts
  and observations and IEM storm reports every 5 minutes.
  - On/off is the org setting `weather_pull` (`enabled`), set on the server, off by default. Show it
    read-only with the server command.
  - The form sets `nws_areas` (up to 20 two-letter state or marine area codes) and `stations` (up to
    50 observation station ids, e.g. KICT).
  - Show `hosts` (the outside hosts the pull reaches) and what leaves the appliance: "only the area
    codes, station ids and zone ids, with no customer details".
  - Per pull (`nws_alerts`, `nws_observations`, `iem_lsr`): last try, last success, last error. When a
    pull fails the last copy stays on the map; the map says "weather as of" (§7.1).
  - Pulled layers have no author and carry `pull`; their kinds are `nws_alert`, `observation` and
    `storm_report`. New NWS alerts are also `weather_alert` feed items.
  - Uploading files still works beside the pull.

### 7.18 Access: break-glass

- **Request** (any user; `requestBreakGlass`):
  - role (only roles the user lacks), reason (at least 10 characters), minutes (5–240, default 60).
  - It lapses after 60 minutes if nobody decides; say so.
  - 409 `break_glass_open`: "You already have a request or grant open." 409 `has_role`.
- **My requests** (`listBreakGlass`): state (pending, active, expired, denied, revoked, lapsed), times,
  decider and note.
- **Approve or deny** (admins, never their own request; `decideBreakGlass`):
  - A queue of pending requests with requester, role, reason and minutes.
  - Approve or deny with an optional note. **Needs step-up** (§3.3).
  - 403 `own_request`; 409 `not_pending` (someone else decided first: refresh).
  - Show pending requests to admins as a count badge on the nav item. The stream's `break_glass`
    notice (T7.35 B4; `high` when a request waits) says when to refetch `listBreakGlass`: no polling.
    Requests, decisions, revocations and lapses are also `break_glass` feed items for admins and
    auditors (§7.22).
- **Active grant:** the banner (§6.2) and "End now" (`revokeBreakGlass`, holder or admin).
  - While a grant is live, every request is audited as `break_glass.used`.
  - A grant can't decide grants, set legal holds, change retention or register web keys: hide those
    actions while acting under a grant (`getMe` lists a grant's actions apart, in
    `break_glass_permissions`).
- **All grants** (admins, auditors): a history table filterable by state.

### 7.19 Retention and legal holds (admin manages; auditor reads)

- **Rules** (`getRetention`, `setRetentionRule`): one row per data type (audio, transcript, photo,
  trail):
  - days (or "keep forever" = null);
  - whether it is the default or a set rule;
  - who changed it and when.
  - Editing needs **step-up** (§3.3) and the real admin role (not a break-glass grant).
  - Confirm with the consequence: "Audio older than 30 days will be deleted at the next daily run. This
    can't be undone."
- **Deletion receipts** (latest from `getRetention`; `getRetentionRun` for one):
  - cutoff, started and finished;
  - deleted, held (skipped because of a hold), failed;
  - `more` (the run hit its limit and continues tomorrow), `verified`, `org_hold`;
  - the items list, and `items_sha256` labelled "receipt fingerprint".
- **Legal holds** (`listLegalHolds` active/all, `createLegalHold`, `releaseLegalHold`):
  - Scope: org, user, session or work order. Subject: pick a user from `listUsers`, or paste a session
    or work-order id. Reason.
  - Explain what a hold keeps, using the contract's text: "A work order holds its faults' reports'
    sessions and its faults' photos…".
  - Release needs a reason.
  - Both create and release need **step-up**.
  - Show active holds prominently: "Retention is deleting nothing under N holds."

### 7.20 Audit (admins, auditors)

- **Checkpoints** (`listAuditCheckpoints`): the 15-minute checkpoints: `seq`, the event range
  `first_seq`–`last_seq`, `at`, `merkle_root`, and whether it has a time-stamp token (`tst`). Offer the
  local TSA certificate (`tsa_certificate`) as a download.
- **Anchors** (`listAuditAnchors`, `getAuditAnchor`): the signed daily anchor files; download one.
- **SIEM export** (`exportAuditEvents`): after a sequence number, limit, format (jsonl or syslog);
  download.
- The console doesn't verify proofs; it links to the verifier tool's instructions.

### 7.21 Licence and support

- **Licence page** (`getLicence`):
  - state (valid, expiring, expired, missing, invalid, other_install);
  - licensee, id, issued, expires, days left, features, user count.
  - Installing a licence is done on the server (`birdseye licence install FILE`): show that command;
    the console has no upload.
- **Support:**
  - `listSupportTickets` shows only the caller's own tickets and is a phone feature; the console may
    show them read-only.
  - The **support bundle** is made on the server (`birdseye support-bundle OUT.zip`). It shows its
    contents and strips secrets and personal data. The console shows the command and what the bundle
    contains; there is no API for it.

### 7.22 Live feed (dispatchers' home)

Lands after T7.14 (built). Operations: `listFeed`, `streamDashboardEvents` with `feed=1` or
`filter_id`, `createFeedFilter`, `listFeedFilters`, `getFeedFilter`, `updateFeedFilter`,
`deleteFeedFilter`. Needs `feed.read` (every console role).

- **What it is:** one item per thing a dispatcher should see go by, newest at the top. Item `type`s:
  `report_submitted`, `transcript_verified`, `photo_added`, `photo_captioned`, `fault_filed`,
  `fault_changed`, `scouter_state` (at most one per scouter per 10 s), `message_sent`,
  `message_delivered`, `message_spoken`, `message_acknowledged`, `link_suggested`, `weather_alert`,
  `break_glass`, `dispatch_suggested`. Unknown types: show the headline and nothing else.
- **Each row:** time (`at`), a severity chip (`severity`, `info` up to `critical`; may be null), the
  `headline`, the scouter (`user_name`), and buttons for what `refs` names (open the report, the
  fault, the photo, the work order, the weather layer, the storm, the break-glass request, the
  message, the recommendation). A `link_suggested` item names both faults (`refs.flag_id`,
  `refs.other_flag_id`) and the link (`refs.link_id`): open the pair in §7.2's links panel. A
  `dispatch_suggested` item opens the recommendation (`getRecommendation`, §7.24). Items with a
  `geometry` get "Show on map".
- **Headlines are machine-made** from the record (a template, or the report's `dispatcher_headline`).
  Show the record itself one click away; never edit a headline.
- **Audio:** `audio_session_id` is set only for supervisors and admins (`feed.audio`). Show a play
  button for it, which uses the report's audio player (audited, say so first). Dispatchers and
  auditors never get the field; don't show a disabled button.
- **Loading and paging:** first page `listFeed?limit=50` (newest first). "Older" uses `next.before`.
  Keep `head` (the newest seq in the answer).
- **Live:** open the stream with `feed=1` (or `filter_id=<saved filter>`, which implies it). Each item
  arrives whole as `event: feed` with `{"t":"feed","item":FeedItem}`; put it on top. Without
  `feed=1` an item arrives only as a `sync` of type `feed`: fetch `listFeed?after=<head>` (oldest
  first, page with `next.after`) and prepend. After a reconnect, `reset` or `end` (§5), always catch
  up with `listFeed?after=<head>` before showing "live" again.
- **Filters:** types (multi-select), least severity (items with no severity are then hidden), a map
  box (`bbox` min_lon,min_lat,max_lon,max_lat; items with no place are then hidden, say so), a
  scouter (`user`), and text in the headline (`q`, 1–200 characters). The page keeps the current
  filter in the URL.
- **Saved filters:** a user's own, nobody else sees them, at most 50, distinct names. Rule:
  `{types, min_severity, bbox, user_ids, q}`. Save, rename and replace the rule
  (`updateFeedFilter`), delete. 409 `filter_name_taken`: "You already have a filter with that name."
  409 `too_many_filters`: "You have 50 saved filters; delete one first." A saved filter and the
  page's own fields both apply. Switching filters reopens the stream with the new `filter_id`.
- **What each user sees** (the server decides; don't filter on the client):
  - territory-restricted users see their territories' items and any about themselves; an item with
    no place is hidden from them;
  - a guest sees only items about themself;
  - `break_glass` items only reach admins and auditors (others see their own requests);
  - everything else as above.
- **Attention items:** `critical` and `high` items not yet opened by this user count towards the
  header's attention counter (§6.1). Opening the item clears it on this browser only (kept in memory,
  not stored; §10 privacy).
- **Empty and error states:** an empty page says what filter is applied. A 422 on `bbox` or `types`
  shows the server's `detail`.

### 7.23 Roster and statistics

Lands after T7.13 and T7.15 (built). Operations: `getRoster`, `getRosterStats`, `listCrews`. Needs
`roster.read` (dispatchers, supervisors, admins; not auditors).

**Roster** (`getRoster`, filters `crew_id` and `off_shift=false` to hide those off shift):
- Header: `as_of`, a count per state from `summary.by_state`, and whether live positions are on
  (`live_positions`).
- One row per scouter: name, roles, work functions, crews, **state** and how long (`since`; null means
  the phone never reported: show "no word yet"), `reason` when given, where the state came from
  (`source`: `device` or `server`), battery, last heartbeat, app version, the session or work order
  they are on (links).
- States and their labels: `off_shift` "Off shift", `available` "Available", `reporting` "Recording a
  report", `verifying` "Checking a transcript", `en_route` "On the way", `on_job` "On a job",
  `unavailable` "Unavailable". Unknown states show the raw value.
- **Stale:** `stale: true` means on shift with no word from the phone for `stale_after_s`. Grey the
  row and say "No word for N min". Don't hide stale scouters.
- **Positions (D1):** `position_source` is `live` only while the org's `live_positions` setting is on,
  otherwise `last_report` (the place of their latest report) or `none`. Label it every time: "live",
  "last report, 40 min ago" (`last_fix_at`) or "no place". Never show a `last_report` place as if it
  were live.
- Refresh on dashboard events of type `scouter_state` (the stream, §5); the page needs no polling.
- "Show on map" opens §7.1 with the scouters layer, which uses `format=geojson` (age ring from
  `age_s`).
- "Message" opens the composer (§7.24) with the scouter, or with the crew when a crew filter is set.

**Statistics** (`getRosterStats`):
- Window: from/to with a UTC offset, at most 92 days, never past now; or a storm (`storm`, then
  faults count only if they belong to it). Without either it is the last 24 hours. A window past
  92 days is a 422: stop it in the picker.
- Totals, then per scouter: time in each state (`time_in_state_s`), time on shift, reports, reports
  per on-shift hour, shifts; **first report in a shift** (count, median, 90th percentile, and shifts
  with no report); **verify turnaround** (from transcript ready to submit: count, median, 90th
  percentile, and `timed_out`, which is counted, not timed); **messages** received, acknowledged and
  the acknowledged share; faults found and resolved.
- Medians and 90th percentiles are nearest-rank; show "–" when the count is 0 (the value is null).
- Durations in hours and minutes. A table with sort on every column, and CSV download made in the
  browser from the same answer (no extra request).
- Wording: these are activity counts for planning, not performance ratings. Don't rank people by a
  single score.

### 7.24 Recommendations and the message composer

Lands after T7.16 and T7.19 (built). Operations: `getFaultCandidates`, `suggestNotifications`,
`getRecommendation`, `sendMessage`, `listMessages`, `getMessage`. Reading needs `recommend.read`
(dispatchers, supervisors, admins) or `message.read` (every console role); sending needs
`message.send` (**dispatchers and supervisors only**: admins and auditors read messages but get no
send button).

**Who could take it** (`getFaultCandidates`, from the fault panel or a `dispatch_suggested` item):
- `limit` 1–50, default 5. The answer: `recommendation_id`, `routing` (`osrm` road times or
  `estimate` straight-line), how many scouters were `considered`, and `candidates`, best first.
- Each candidate: name, state, drive time (`eta_s`) and distance (`distance_m`), **"approximate"**
  when `approximate` is true (straight-line estimate, or a place from their last report), whether
  their work function is qualified (`qualified`; null when the org hasn't said), open work orders on
  their crews, shift time left, stale, and the `score` in minutes (lower is better).
- Show `reasons` (sentences, e.g. "on a job: +30") as the explanation, and `score_parts` in a details
  disclosure. The score is a ranking aid; label it "estimated minutes to reach, with penalties".
- 409 `fault_closed`: "This fault is no longer open."
- **Nothing is sent or assigned automatically.** The server makes a recommendation by itself when a
  fault is filed (`created_by` null, a `dispatch_suggested` feed item); it is still only a suggestion.
- "Message" on a candidate opens the composer with them as recipient, the fault in `refs`, and
  `source_recommendation_id` set to the answer's `recommendation_id`.

**Who should be told** (`suggestNotifications`, from a report in §7.3):
- `draft=auto` (default; uses the local model when configured) or `template`. The answer: the radius
  used (`radius_m`), and `recipients`, each with distance, `reasons` (near it, patrolling a zone it
  is in, working a job near it) and a draft `text`. `drafted_by` is `template` or `llm:<model>`;
  label model drafts "drafted by the local model, check before sending".
- `message` holds the `refs` and `priority` to send with. 409 `no_location`: "This report has no
  place yet; recommendations need one."
- The dispatcher may untick recipients and edit each text; each recipient whose text differs becomes
  its own `sendMessage` call (all with the same `source_recommendation_id`).

**Recommendation page** (`getRecommendation`): `kind` (`candidates` or `notify`), when, by whom
("automatic" when `created_by` is null), the `body` exactly as it was answered, and the messages sent
from it (`message_ids`, each opening `getMessage`).

**Composer** (`sendMessage`):
- Recipients: people (`to_user_ids`, active users) and/or a crew (`crew_id`, expanded to its active
  members **when sent**: say so). At most 200 recipients.
- Text 1–500 characters with a counter. **The phones read it aloud** (text-to-speech): show a
  "Preview voice" note that plain words work best; no links or markdown.
- Priority `normal` or `urgent`. An urgent message is read out ahead of other spoken lines, but never
  over a recording: during one the phone buzzes and waits. Say so next to the choice.
- Refs: a fault, report or work order (a work order's evidence pack then carries the message).
- Expiry (optional): in the future, at most 7 days ahead. Phones drop it after; it stays in the record.
- Send with an `Idempotency-Key` made when the composer opens; a retry after a network error reuses
  it (200 with `Idempotent-Replayed: true` is success). Editing after a failure makes a new key.
- Errors (422): `unknown_recipient` "One of the people is no longer active", `unknown_crew`,
  `no_recipients` "The crew has no active members", `too_many_recipients`, `unknown_ref` "You can't see
  that fault, report or work order", `bad_expiry`, `idempotency_key_reused` (a bug: make a new key).
- A sent message is never changed or recalled; say so on the send button's confirm when urgent.

**Messages list and receipts** (`listMessages`, `getMessage`; §6.3 "Messages"):
- Filters: to (a recipient), from (the sender), crew, ref (a fault, report or work order). Paged by
  `before`; `next` is the next page's query, or null.
- Each message: when, from, crew, text, priority, refs, expiry (`expired`), the recommendation it came
  from, and `counts`.
- Per recipient: delivered, spoken, acknowledged (with `ack_via`: "by voice" or "by button"), and a
  typed `reply` when there is one. Each step is a time or "not yet". There are no voice replies yet.
- Live: dashboard `message` events and `message_*` feed items update the open message.

### 7.25 Report analysis

Lands after T7.21–T7.24 (built). Operations: `getHotspots`, `getFaultDensity`, `getFaultTimeline`,
`listStormEvents`, and the tile layers `fault_density` and `report_clouds` for the map. Needs
`analysis.read` (every console role). Territory restrictions apply on the server.

- **Shared filters** for the whole page: window (`from`, `to`; default last 30 days), or a storm
  (`storm`), and a hazard type (`hazard`). Faults that are cancelled or marked `duplicate` are never
  counted; say so under the filters ("a group counts once").
- **Hotspots** (`getHotspots`, `cell_m` 50–5000 m, default 500): a map of square cells. Colour by
  `class`: `hot`, `cold`, and `ns` (not significant, drawn faint or not at all). Show `z` and `p` on
  hover; the legend says "Getis-Ord Gi*, `permutations` permutations, significant at p ≤ `alpha`".
  Counts: `faults`, `cells`, `hot`, `cold`. Cells are square in the projected `crs` (a UTM zone):
  they look slightly skewed on a web map; that is expected. `crs` null means no faults in the window.
  422 `too_many_cells`: "Too many cells for this area; use larger cells or a shorter window."
- **Density** (`getFaultDensity`, `cell_m` default 250, `bandwidth_m` optional, default 3 cells):
  faults per km² (`unit`), with `max` for the colour scale. The same 422. The map layer
  `fault_density` is the same thing, unfiltered.
- **Timeline** (`getFaultTimeline`, `bucket` `15m`, `1h` or `1d`): a bar chart, stacked by hazard type
  or by severity (a toggle), every bucket listed (empty ones too). Buckets start on UTC boundaries:
  label the axis "UTC" (there is no org time zone yet). 422 `too_many_buckets` (over 2000): suggest a
  wider bucket. Brushing the chart sets `from`/`to` for the hotspots and density panels and filters the
  map (§7.1, timeline brush).
- **Groups and links:** a list of faults in the window with their link state (from §7.2's
  `listFaultLinks` and `getFaultGroup`), with "suggested, waiting for a person" counted first. There
  is no org-wide links listing; build this list from the faults shown.
- Exports: the hotspot and density answers are GeoJSON; offer "Download GeoJSON" of the answer as
  received (made in the browser).

### 7.26 Protocol questions

Lands after T7.26 (built). Operation: `askProtocols`. Needs `guide.read` (every role). Shown under
Admin › Guides (§6.3) and as "Ask the guides" in report detail next to the procedures (§7.3).

- A question box, 3–500 characters. The server searches the guides the caller can read (their work
  functions', or every guide for supervisors, admins and auditors) and answers only from them.
- **Answer:** `answer` with its `citations`: each a quote, the guide's `title`, `section_path` and
  `version`. Clicking a citation opens the guide at that version with the quote highlighted
  (`offset` and `length` in the guide's extracted text).
- **Not covered:** `covered: false` (`answer` null): "The guides don't answer this." Never show a
  model answer without quotes; the server already drops those. `dropped` (quotes that weren't the
  guide's own words) can be shown as a small note for admins. `refused` is always false here today.
- Label the answer "from your guides, checked against their text; confirm with the guide before
  acting".
- 503: "Protocol answers are not available: the local models are not running." No retry loop.
- Questions are not stored by the console; don't keep a history in browser storage.

---

## 8. Not in the API: don't build these

The first version of this section (from the research wireframes, 04 §4, §7.6–7.7) said the backend had
none of the dispatch features. That is reversed (decision D5 in the Rscribe plan); these are now built
and have screens above:

- Spoken messages to scouters, with receipts (§7.24; was "Ask the worker").
- Duplicate suggestions and merging, by a person only (§7.2 links and groups).
- Scouter positions on the map and the roster (§7.1, §7.23), live only when the org turns
  `live_positions` on, otherwise the place of the latest report, always labelled (D1).
- A timeline histogram that brushes the map (§7.1, §7.25: `getFaultTimeline`).
- Cloud geometry for uncertain report locations (§7.1 report clouds, §7.3 location).
- Dispatch recommendations (§7.24) and a live feed (§7.22).

Still not built; don't design screens for them:

- SLA timers and escalation on new → acknowledged.
- Daily digest settings (email digests are configured on the server).
- Kannada, transliteration and translation (the pilot is US English only).
- User and role administration, device revocation and org settings editing. These are done in Keycloak
  and with `fieldvoice-admin` on the server today (gap B5).
- Voice replies to messages. A recipient acknowledges by voice or button; a `reply` is typed on the
  phone. The console only shows it.
- Planning several faults at once for several scouters (route optimisation). Recommendations are per
  fault.
- Recalling or editing a sent message.
- Refs to other records inside feed headlines (a headline is plain text; `refs` holds the links).
- An org time zone. Times come in UTC; show them in the browser's zone, and label UTC buckets (§7.25).

---

## 9. Backend gaps

The first version listed five gaps. B1–B4 are built (Rscribe plan T7.35); write the console against
them as described in the sections named.

- **B1. Web sign-in — built.** Keycloak client `fieldvoice-web` (Authorization Code + PKCE S256,
  DPoP-bound tokens, redirect `/console/*`), and browser keys registered without attestation:
  `registerWebKey` (fresh sign-in needed, limited per user, audited), `listWebKeys`, `revokeWebKey`.
  Web keys work for the four console roles: dispatcher, supervisor, admin, auditor. A revoked key ends
  its stream (`web_key_revoked`). See §3.
- **Device revoke and remote wipe — built** (T8.19). `listDevices`, `getDevice`, `revokeDevice`. Before
  this, revoking a phone took SQL on the server. See §7.9.
- **B2. `getMe` — built.** Org, user, roles (with any live break-glass grant and its expiry), effective
  `permissions`, `break_glass_permissions`, work functions, territories (null when unrestricted), a
  guest's expiry and `signed_in_at`. The console's menus and buttons come from it (§2, §6).
- **B3. Serving the console — built.** Caddy serves `/console/*` from the release bundle with §1.2's
  CSP, Permissions-Policy and COOP; `index.html` is `no-store`, hashed files under `assets/` are cached
  for a year, a path that is not a file gets `index.html`, and `/` redirects to `/console/`.
  `birdseye-release build --console DIR` takes the built console and refuses one that names an outside
  host. For development, `FV_CONSOLE_DIR` points Caddy at a local build. The build rules are in
  `deploy/appliance/console/README.md`.
- **B4. Break-glass on the stream — built.** The dashboard stream carries `break_glass` (high while a
  request waits for a decision), and the feed has `break_glass` items for admins and auditors (§7.18).

**B5. Still to decide (tell me which you want):**
- user role assignment from the console (needs a Keycloak admin service account);
- device revocation (`fleet` is read-only today);
- editing org settings layers;
- a local inbox for support tickets.

**Known limits to design around:**
- No org time zone: every time is UTC on the wire; analysis buckets are UTC (§7.25).
- Photo captions (`photo_captioned`) exist only where the org turned the caption model on.
- Recommendations use road times only when the local routing service is running (`routing: osrm`);
  otherwise straight-line estimates, marked `approximate`.
- Protocol answers and model-drafted messages need the local models; without them `askProtocols` is
  503 and drafts fall back to the template.
- Public customer counts (§7.1, §7.16) are public estimates, never the utility's own customer data.

---

## 10. Done when

The frontend is done when:

1. **No outbound requests.** With the console open and used on every screen, the browser's network log
   shows requests only to the site's origin (map tiles, imagery and fonts included). A test running the
   console in a headless browser on a network with no outside route passes, like the appliance's
   egress lab (plan 6.7), and `birdseye-release build --console` accepts the build.
2. **CSP.** The page loads and works with §1.2's CSP and no console violations.
3. **Roles.** For each of the five roles (dispatcher, supervisor, admin, auditor, and a field worker who
   must be refused), plus a break-glass grant and a guest, an automated test signs in and checks that
   the nav and actions match `getMe`'s `permissions` and that no hidden action is reachable. The
   dispatcher lands on the live feed; admins and auditors get no message send button; only supervisors
   and admins see feed audio.
4. **Web keys and step-up.** A first sign-in in a new browser registers its key (`registerWebKey`)
   after a forced re-login; revoking the key from another browser ends the first one's stream and
   signs it out. Each of the step-up actions (§3.3) completes after a forced re-login, keeping the
   form's input.
5. **Conflicts.** A 412 on a fault transition, a report revision and a work-order update shows the
   other person's change and lets the user reapply theirs.
6. **Live updates.** Killing and restoring the stream resumes from `Last-Event-ID` with nothing missed;
   `reset` triggers a refetch; `end` triggers a token refresh. In feed mode (§7.22) an item filed while
   the stream was down appears after the `after=<head>` catch-up, exactly once.
7. **Messages.** A message sent from a recommendation (§7.24) carries `source_recommendation_id`; a
   retried send with the same `Idempotency-Key` shows one message; receipts (delivered, spoken,
   acknowledged, reply) appear on the open message without a reload.
8. **Labels that keep people from being misled.** Positions say live or last report (D1); approximate
   drive times say so; model-made headlines, captions and drafts are marked; public customer counts
   say "public estimate"; aerial imagery shows its attribution; UTC charts say UTC.
9. **Banners.** Exercise, break-glass and licence banners appear and clear on the right conditions
   (fixtures for each licence state).
10. **Audited actions** (audio play, exports, trail exports, PDFs, evidence packs) say so before the
    action.
11. **Accessibility.** axe-core finds no serious or critical violations on each screen; the map's
    feature list and the live feed can be used without a mouse.
12. **Privacy.** After sign-out, browser storage holds no API data (checked by a test that inspects
    localStorage, IndexedDB and Cache Storage); the web key (a non-extractable `CryptoKey`, §3.2) is
    the only thing kept, and revoking it from "This browser" deletes it from IndexedDB too.

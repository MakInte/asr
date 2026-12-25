# Web console: what is built

2026-12-23. The console is `apps/console`. Before it, only the server side existed: the API, live events, map tiles
and roles were built, and `/console/` served a placeholder page. This file says, screen by screen, what the console
shows, what it leaves out and why.

"No source" means the server stores nothing that could answer it. The console says so on screen and shows no number.

| Screen | Built, on real data | Not shown, and why |
|---|---|---|
| **Ops map** `/` | Electrical/gas/building switch, layer and overlay toggles, a "Needs attention" list (see below), live fault queue with storm, territory, severity and crew filters (no crew, no recent crew update) and grouping by feeder, crew or status, fault card with history, report clouds (68% and 95% rings), reports with no location, crew pins | Equipment telemetry (voltage, load, temperature): no source. Medical baseline: no source. Streets need an offline basemap on the server (`FV_BASEMAP_PATH`) |
| **Dispatch** (dialog) | Priority score and its reasons, crews with status, travel time and distance, restore time, note; reassigns an existing order | |
| **File fault / duplicate** (dialog) | Click the map to place, the server's duplicate check, link to the existing fault or confirm a new one | |
| **Crews** `/crews` | Derived status, members, current order, zone, last position, phones reporting, message and dispatch | Vehicle, equipment, fuel and certifications: no source. Fleet readiness %: replaced by phones reporting. Setting a crew's status by hand: the server derives it. |
| **Storm KPIs** `/kpis` | Funnel, time in each status, severities, reports, customers-out estimate, work by crew, a point in time, PDF | SLA target: no setting for one |
| **Report** `/reports/:id` | Transcript, audio, extracted fields, location rings and trail, linked fault, supervisor verdict on the fault | "68% confidence" as a score: the 68% and 95% distances are shown instead. Confirming the report itself: only its author can |
| **Closeout** `/faults/:id/closeout` | Before/after photos with drawings, measurements against limits, checklist, signature, verify or send back | Nothing to sign until an administrator adds the `safe_to_reenergize` template; the screen says so |
| **Patrol and hazards** `/patrol` | Zones, coverage, assign, draw a zone, clear alerts | |
| **Area reports** `/areas` | Faults per territory and per scouter, shift state | Customers out and median restore time per territory: no source. Shift schedules: no source |
| **Digest** `/digest` | What is open, what needs attention, what changed in the last 4 to 24 hours and what is due, for a storm or one territory; each line links to its records; copies as text. Where the organization turned it on, an AI draft of it on request | |
| **Search** `/search` | Reports, transcripts, fault notes and assets, in one storm or all; each result says why it matched and marks the words. Only what the person's role and territories allow | Says so when the embedding model isn't answering; it then matches words only |
| **Signed-in browsers** `/browsers` | List and remove (not in the mockups; sign-in needs it) | |

## Needs attention

`GET /attention` applies four fixed rules to the open faults. No model is involved. Every item says why it is listed and links to its faults.

| Rule | Listed when | Setting (default) |
|---|---|---|
| No crew | A critical or high fault has no crew | `attention_unassigned_min` (30) |
| No crew update | The crew has not reported, or changed the fault, since the limit. The reason says whether its phones are connected | `attention_crew_update_min` (120) |
| Restore time passed | The work order's restore time is past and a fault on it is still open | |
| Fault cluster | Several faults were filed on one feeder, or close together when no feeder is known. Not listed when they are already linked or on one work order | `attention_cluster_faults` (4), `attention_cluster_window_min` (60), `attention_cluster_radius_mi` (0.5) |

"No recent crew update" in the queue uses the same limit. A fault's feeder is its asset's circuit in the imported GIS data; without one it is under "No known feeder".

Requirement codes printed on the mockups are left out. Sizes are in feet and miles.

## Digest

`GET /digest` (`services/api/src/fieldvoice_api/situation.py`) writes one sentence for each count, by fixed rules, and
lists the records it counted (the first 20, then how many more). It counts only what the person's territories allow, so
two supervisors can see different numbers. It covers all three trades, whatever the console's trade filter says. A
count of zero is left out, except "No fault is open" and "Nothing was filed...". It refreshes when a fault, report,
order or alert changes, and every minute.

**AI draft** (`/digest/draft`, setting `digest_ai_draft`, off by default). A person asks for it; it never runs by
itself. The local model gets only the digest's lines. Each sentence links to the lines it is made from, and one with
a number or name that is not in them is dropped. It waits while any report is being processed, and is not written
again while the digest says the same. Figures and limits: `evals/digest/README.md`.

## Search

`GET /search` matches a fault or report number, an asset and everything it feeds, words in any form, and meaning
(the embedding model, on this server). Figures: `evals/search/README.md`. A fault filed at the desk has no vector, so
it is found by words, number or asset. Results for a fault link to the ops map, which opens it even when the queue
on screen leaves it out (closed, filtered away, or of another storm).

Speed: the word match reads every report the person may see, so it grows with their number. Measured with Postgres
under amd64 emulation on an M5 Pro laptop, so slower than a native server: 5,000 reports 0.4-0.5 s for a manager and
0.6-0.7 s for a field worker; 20,000 reports 1.8-2.1 s and 2.9-3.4 s. Not yet measured natively. If a real store gets
that large and it is too slow, the next step is an index lookup of candidates ahead of the access check.

## Beyond the mockups

From `frontend-ui-requirements.md`, in the Views menu:

| Screen | What it does | Left out |
| --- | --- | --- |
| Live feed (§7.22) | Everything as it happens, filters in the address, saved filters, recordings in place, links to the records | The header's unread counter |
| Work orders (§7.6) | List, new order, changes with a reason, status moves, history, evidence pack | Checking a pack's signatures (use the verifier tool) |
| Storm events (§7.4) | Open and close | |
| Drills (§7.14) | Script upload, cast, call sheet with map, result by call, end | |
| Phones (§7.9) | Fleet health, enrolled phones, recordings a phone hasn't sent, revoke, erase | A link from an unsent recording: no screen shows one recording |
| Exports and GIS keys (§7.11) | Layers and trails in five formats, read-only keys for ArcGIS and QGIS | |
| Mutual aid (§7.12) | Codes for visiting crews with a QR code drawn in the page, guests, ending access | |
| Weather layers (§7.17) | Upload checked in the page, retire, what the weather pull asks for and when it last worked | Turning the pull on: a server setting |
| Guides and questions (§7.13, §7.26) | Guides by work function, versions, reading in place, answers with the quote marked in its guide | PDFs are downloaded: the CSP lets no page show one |
| Setup (§7.15) | Lists, materials with spreadsheet upload, checklists and briefings with every earlier version, speech words, accuracy by week as a chart or table | Editing a template as JSON: the form covers every field |
| Imports (§7.16) | Column mapping guessed from a CSV's header, trial run, upload with progress, refused rows as CSV, history, where the assets come from, public data and imagery on the server | Reading the columns of a file that isn't a CSV: type their names |
| Temporary access (§7.18) | Ask, approve or deny, end, every request; a count on the menu while one waits for you | |
| Retention (§7.19) | Rules with what each change will delete, legal holds, deletion receipts | |
| Audit (§7.20) | Export for a SIEM, daily anchor files, checkpoints, the time-stamp certificate, how to run the checking tool | Checking the log in the page: the checking tool does that, away from this server |
| License and support (§7.21) | License state, the commands to install one and to make a support bundle | Doing either from the browser: both are server commands |
| Messages (§7.24) | Everything sent and who has read it; write to a crew, a zone, a role or chosen people | |
| Fault links (§7.2) | Settle suggested links, link by hand, split a group, who could take a fault | |
| Reports (§7.3) | List, photo search by caption, edit with a reason, transcript correction, the author's own review, every revision, who should hear about it | |
| Making crews (§7.5) | A crew, its members and its lead | |
| Scouters (§7.23) | Who is doing what now, statistics over a window, each person's place on the map | |
| Fault analysis (§7.25) | Counts over time, hot spots, density, linked reports; each chart also as a table | |
| Area reports, more tabs | Credit for hazard alerts; materials named in reports with their cost, by storm, feeder or patrol zone | Cost of a material with no price in the catalog: the page says what was left out |
| Ops map tools (§7.1) | Click a line, pole or station for its open faults; draw an area and count or export the faults in it; fault density | |
| Ops map layers (§7.1) | Scouters with how old each place is (on by default for a dispatcher); aerial imagery with its date and credit, and a swipe between two pictures; public customer estimates and outage history, never shown as the utility's own counts | Drone pictures as a separate kind: any imported picture is listed the same way |
| Timeline (§7.1) | Faults filed over time; a chosen stretch narrows the map, the queue and the reports, and stays in the address | Moving crews, scouters and alerts back in time: they are shown as they are now |

Support tickets are a phone feature; the console has no page for them.

## How it was checked

- `npm test` and `npm run e2e` in `apps/console`: every screen as supervisor, dispatcher, administrator and auditor, and the main flows, in
  Chromium under the appliance's CSP. Fails on a CSP violation, a request to another host, an answer that breaks
  `openapi.yaml`, a WCAG A/AA finding or sideways scrolling.
- By hand on 2026-12-23 against a real local stack (Caddy, Keycloak, API, Postgres): sign-in, browser registration, a
  fault arriving live, dispatch, duplicate link, checklist sign-off and verify by a second person, drawing a zone,
  clearing an alert. For that run the checklist was written straight into the test database and `after_photo_required`
  was off, because an after photo needs an enrolled phone.
- On 2026-12-24 with `e2e/live.mjs` against a real local stack holding 400 faults, 40 work orders and 8 crews in one storm:
  29 screens as supervisor, dispatcher, administrator and auditor, and one browser handed from a supervisor to a
  dispatcher and back. No page error, CSP violation, failed request or request to another host.
- On 2026-12-24 in Firefox 162 and in WebKit, the engine Safari uses: the whole `npm run e2e` suite, and the 29 live
  screens and handover as supervisor. `BROWSER=firefox` or `BROWSER=webkit` runs them again; CI runs Chromium only.
- Not checked: Safari itself, a screen reader, a real basemap, real aerial imagery, more than 400 faults in one storm.

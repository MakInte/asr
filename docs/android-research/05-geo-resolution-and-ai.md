# 05 — Server-side understanding: spatial-reference resolution, extraction, Q&A and the conditionals framework

Date: 2026-12-09. Scope: everything that happens on the server **after** the user confirms the transcript
(brief steps 5–7). Audio capture, wake words and STT are covered by the other reports.

TL;DR

- **laya is not an extractor.** It is a calibrated *classifier* (it picks from fixed options, gives scores and
  yes/no answers). It cannot return free strings, arrays or nested objects, and numbers only as a bounded
  scale of up to 10 levels. So it can't pull out "5 miles", "the substation on Main" or a list of
  constraints. It may later be useful as a fast, calibrated **triage** gate (question or report, report
  type, severity) once a few hundred labelled rows exist. Do not put it on the critical path in v1.
- **Use an instruction LLM with JSON-schema-constrained decoding** (LM Studio, which `vrec/understand.py`
  already uses, or llama.cpp/Ollama; a hosted model as an opt-in). The LLM only turns words into a typed
  **SpatialQuery**. It **never outputs coordinates**. The schema has no lat/lon field.
- **A deterministic geo engine** turns each extracted phrase into a *soft constraint*, a likelihood field
  on a local metric grid. It multiplies the fields, then returns the most likely point (MAP), the 68%/95%
  highest-density regions as polygons, and a pin-or-cloud decision.
- **"Behind me" means along the travelled track, not a straight line.** The phone must keep a rolling
  location buffer (≥ 60 min / ≥ 50 km) from *before* the wake word.
- **Extensibility**: each *conditional* (a spatial phrase type) and each *report type* is a plugin made of a
  schema, an extractor prompt fragment, a resolver and golden tests. These are found through a registry or
  Python entry points. Three Claude Code skills scaffold and evaluate them (drafts in `skills-draft/`).
- **Q&A**: local hybrid RAG (BM25 + bge-m3) over the user's protocols. Answers must cite a protocol section.
  The system refuses when the protocols don't cover the question. It never answers safety procedure from
  the model's own knowledge.

---

## 1. laya: what it is and whether it fits

### 1.1 Facts (verified 2026-12-09)

| Item | Finding | Source |
|---|---|---|
| What | "Non-autoregressive System 1 decision engine. Typed choice, score and yes/no decisions over any text in a single forward pass, in 100+ languages". Two engines: (a) the classic **ModernBERT/mmBERT encoder checkpoints**, (b) since 0.5, a "vegaml" engine: a **frozen LLM reader** (Qwen3.5-0.8B by default, also 4B, gemma-3-1b, up to 27B) with a small "physics" decision head | [repo](https://github.com/NandhaKishorM/laya), README |
| Licence | Apache-2.0 (code and the `convaiinnovations/*` checkpoints). The vegaml *reader* weights keep their own licences (Qwen: Apache-2.0; **Gemma: Gemma Terms of Use**) | GitHub licence API; HF model card `license: apache-2.0` |
| Size | `convaiinnovations/laya` (English): **421 M params** (F16 safetensors). `laya-multilingual` (mmBERT): **322 M params**. README: "~150M to 421M parameters, 33 ms a decision on a T4" | [HF laya](https://huggingface.co/convaiinnovations/laya), [HF laya-multilingual](https://huggingface.co/convaiinnovations/laya-multilingual) |
| Languages | Multilingual card lists ~50 tags, **including `kn` (Kannada)**, `hi`, `ta`, `te`, `ml` | HF API `cardData.language` |
| Inputs | Text (73,728 tokens on vegaml; 512/1,024 tokens, extendable to 8,192, on encoders). Image, audio and video through optional extras (audio is transcribed internally) | README "Images, speech, video" |
| Outputs | Per question: `choice` / `score` / `noul` (yes-probability), `probabilities`, conformal `prediction_set`, `abstain`, `unbound` (out-of-distribution), `route` (`auto`/`review`) | README Quickstart |
| Schema support | `decide(text, schema=...)` accepts JSON Schema **only** for enums (≤ 32 options), bounded integers (≤ 10 levels) and booleans. It **rejects** `{"type":"string"}` ("a free string cannot be a fixed option set"), arrays, nested objects and unbounded numbers | [`docs/structured.md`](https://github.com/NandhaKishorM/laya/blob/main/docs/structured.md) table of rejected schemas |
| Self-declared limits | "Base checkpoints are near chance on typed-decisions zero-shot … Laya is a fast base to specialise, not a zero-shot decision engine." Negation failures: `cancel_account` chosen for negated requests ([#377](https://github.com/NandhaKishorM/laya/issues/377)). MCP docs: "use it for structured decisions only; not for open Q&A or text generation" | README "Honest limits" |
| Maturity | Repo created 2026-09-18, last push 2026-12-09, about 36k stars. Very new and changing fast (0.5 → 0.6 changed the default engine). Pin versions | GitHub API |

### 1.2 Verdict

**Not a fit for the core task.** Resolving "an electrical transformer broke down about 5 miles behind me"
needs open-ended extraction: a number (5), a unit (miles), a relation (behind), an entity (transformer)
and a hedge (about). With several constraints per utterance it also needs lists. laya by design only
chooses among fixed options. It could output a binned distance ("<100 m / 100 m–1 km / …"), but that throws
away exactly the precision we need. Its documented negation failure ("the transformer is **not**
damaged") is also dangerous for safety reports.

**Where it could help later (phase 2, optional):**

- Fast first-pass triage on the confirmed transcript: `intent ∈ {report, question, both, chit-chat}`,
  `report_type ∈ registry (≤32)`, `severity score 0–4`, `has_spatial_reference: yes/no`. Its
  `route=review` and `abstain` give a calibrated "send to a human" signal, which a generative LLM does not
  give natively.
- Only after `agent.fit()` on a few hundred labelled rows from real crews. The README shows routing accuracy
  going from 0.60 cold to 0.90 after 40 rows, and says a trustworthy route "wants a few hundred rows".
- Even then, check its answer against the LLM's. If they disagree, send to review.

### 1.3 Recommended extractor: general instruction LLM with constrained JSON

| Option | How structured output is enforced | Notes |
|---|---|---|
| **LM Studio** (already used) | OpenAI-compatible `response_format: {type: json_schema, strict: true}` (see `voice-recorder/server/vrec/understand.py:139-147`) | Reuse the existing `LLM` class and its retry-on-broken-JSON loop |
| **llama.cpp server** | GBNF grammars, or a JSON Schema converted to a grammar (`json_schema` field) | [llama.cpp grammars README](https://github.com/ggml-org/llama.cpp/blob/master/grammars/README.md). Best for a Docker/Linux server |
| **Ollama** | `format: <json schema>` | [Ollama structured outputs](https://ollama.com/blog/structured-outputs) |
| **vLLM** | guided decoding (`guided_json`) | for GPU servers with many concurrent crews |
| **Hosted (Claude, etc.)** | tool use / structured outputs | Best zero-shot quality on messy code-mixed speech. Needs customer consent, since transcripts contain locations and possibly personal data. Make it a per-tenant opt-in |

Model choice: a current open-weights instruct model in the **8–32 B** class with good multilingual and
tool-calling ability (Qwen-family, Gemma-family, Mistral-family at time of writing). **Don't pick by
reputation.** Pick by the `eval-geo-resolver` golden set (§5). Extraction runs on the English translation
that `understand.py` already produces, but the evidence spans must point back to the original
(Kannada/English) segment.

---

## 2. End-to-end pipeline (server, after the user confirms)

```
confirmed transcript (segments + word timestamps, original + English)
        │
        ├─► 0. context assembly: session track (pre-roll buffer + recording), fixes w/ accuracy,
        │      course-over-ground, speed, device heading (if any), time of each utterance
        │
        ├─► 1. triage (LLM call #1, or laya later): intent, report_type(s), has_spatial_ref
        │
        ├─► 2. extraction (LLM call #2, JSON schema = union of registered conditionals
        │      + chosen report type's fields) → SpatialQuery + ReportFields, each with evidence spans
        │
        ├─► 3. validation: spans ⊂ transcript, numbers re-parsed deterministically (vrec/numbers.py),
        │      unit whitelist, no coordinates, schema-valid; failures → re-ask once → else review
        │
        ├─► 4. geo engine: each constraint → likelihood field on a local grid (data: track, OSM
        │      Overpass/extract, geocoder, utility GIS); product → posterior
        │
        ├─► 5. summarise: MAP point, 68/95% HPD polygons, modes, pin|cloud|unresolved, confidence
        │
        ├─► 6. Q&A branch (if question): RAG over protocols → cited answer or refusal
        │
        └─► 7. FieldReport JSON (§7) → phone for second confirmation ("Pin placed 8 km back on NH-48,
               ±600 m — correct?") → dashboard
```

The phone confirmation in step 7 is the cheapest accuracy improvement available. The user can drag the pin,
and that correction becomes a golden test case (with consent).

---

## 3. Spatial-reference resolution

### 3.1 Required context (what the phone must send)

| Context | Why | Source on Android |
|---|---|---|
| Fix at **utterance time** (not recording end), lat/lon, `accuracy` | Anchor for every relative reference. Word timestamps from ASR map the phrase to a time; interpolate the track at that time | `Location.getAccuracy()` is the **68% radius** of horizontal error ([Android docs](https://developer.android.com/reference/android/location/Location#getAccuracy())). So σ per axis ≈ accuracy / 1.51 for a circular Gaussian |
| **Course over ground** and speed | "behind/ahead/left/right" for someone moving | `Location.getBearing()`, `getSpeed()`, or derived from the last N fixes. Only trust it when speed > ~1.5 m/s and the fixes are consistent |
| Device/head heading | "to my left" when standing still | Rotation-vector sensor gives the *phone's* heading, not the body's (the phone is in a pocket and earbuds have no compass). Treat as weak (κ small) or unknown |
| **Rolling track buffer before the wake word** | "5 miles behind me" refers to road already driven | Keep ≥ 60 min / ≥ 50 km of fixes at ~1 Hz when moving, thinned with Douglas–Peucker. Upload the slice covering `[t_utt − 90 min, t_utt]` with the session |
| Transport mode (vehicle/foot) | Sets the prior for lateral offset from the road and how plausible the distance is | Activity Recognition API, or speed |
| Locale/units | "5 miles" vs "5 km", Kannada number words | user profile + `vrec/numbers.py` |

### 3.2 Taxonomy of spoken spatial references

Each row is a **conditional** (a plugin, see §4). Every resolver outputs a likelihood field `L(x)` over grid
cells `x`. Hard geometry (polygon, buffer) is just a field with sharp edges.

| # | Class | Examples | Required context | Data sources | Field / geometry |
|---|---|---|---|---|---|
| A1 | **Here** (implicit) | "transformer here is sparking" | fix + accuracy | — | 2-D Gaussian, σ = acc/1.51 (point + radius) |
| A2 | **Vague here** | "around here", "somewhere near" | fix, speed | — | Gaussian with σ = max(acc, 50 m (foot) / 300 m (vehicle)). Always a cloud |
| B1 | **Absolute address / place name** | "at 14 MG Road", "Hebbal substation" | fix (to bias the search) | Nominatim / Photon / Pelias, utility asset register | Point(s) from the geocoder. σ from match type (house number ~20 m, street ~ street-length buffer, locality ~ polygon). Several matches give a **mixture**, weighted by distance from the speaker |
| B2 | **Named infrastructure ID** | "pole 4471", "feeder 11 kV Yelahanka-3" | — | **utility GIS** (best), OSM `ref=*` | exact asset geometry; σ small |
| C1 | **Relative distance + direction** | "10 feet to my left", "200 m north", "half a km ahead" | fix, heading (for egocentric directions), unit | — | distance ~ LogNormal(ln d, σ_d) × bearing ~ von Mises(θ, κ). Gives an annular sector ("cone") |
| C2 | **Relative distance only** | "about 10 feet from me", "a mile away" | fix | — | annulus (ring), LogNormal radial |
| C3 | **Direction only** | "off to the right", "behind me somewhere" | heading | — | cone with a broad radial prior (e.g. half-normal, scale 200 m on foot) |
| D1 | **Route-relative** | "5 miles behind me", "back down the road I came", "2 km ahead on this road" | **track buffer**, current road | track; OSRM/Valhalla map-matching and routing; osmnx graph | distance measured **along the path** (arc length), plus a lateral offset from the path. A buffered polyline segment with density |
| D2 | **Time-relative** | "where I stopped ten minutes ago", "just passed it" | track with timestamps | track | the track position at t − Δt, Δt ~ LogNormal. "Just passed" = Δt ~ 5–60 s |
| E1 | **Near a feature class** | "near a lake", "by the river", "next to the school" | fix (search window) | OSM Overpass: `natural=water`, `water=lake/pond/reservoir`, `waterway=*`, `amenity=school` … | proximity field: L(x) = f(dist(x, features)). "near" = half-normal on distance, scale by feature size and context |
| E2 | **On / under infrastructure** | "on the wires", "under the power line", "at the transformer" | fix | OSM `power=line`, `minor_line`, `cable`, `pole`, `tower`, `transformer`, `substation`; utility GIS; HIFLD (US) | proximity field with a small scale (5–15 m), **mixed with a missing-data term** (see §3.4) |
| E3 | **Named feature + relation** | "by the substation on Main", "the lake behind the temple" | fix | Overpass with name filter + spatial join (substation within 100 m of the way named "Main …") | resolve the named entity first (mixture over candidates), then apply E1/C1 relative to it |
| F1 | **Between / intersection** | "between the bridge and the school", "corner of 5th and Oak" | fix | geocoder + Overpass | segment buffer between two anchors / road intersection node |
| G1 | **Negative / exclusion** | "not on the highway, the side road" | — | Overpass roads | 1 − proximity(highway). Multiplies like any other field |
| Z | **Unresolvable** | "where we were last Tuesday" (no data) | — | — | `status=unresolved` and a human-review flag. Never a made-up pin |

### 3.3 Uncertainty models for spoken quantities (starting defaults, tune on the golden set)

People estimate distances badly, and round numbers mean "roughly". Use a **log-normal** around the spoken
value (relative error), with an absolute floor:

| Spoken | σ_ln (relative) | Rationale |
|---|---|---|
| exact, non-round ("37 metres") | 0.10 | the speaker probably read it off something |
| round number ("10 feet", "5 miles") | 0.25 | estimation |
| hedged ("about", "maybe", "roughly", "ಸುಮಾರು") | +0.10 | explicit hedge |
| vague quantity ("a few hundred feet", "a couple of miles") | 0.45, centred at the geometric mean of the implied range | |
| floor | σ_abs ≥ max(GPS σ, 2 m) | |

Directions use a **von Mises** distribution on bearing: "behind" / "ahead" κ ≈ 4 (≈ ±30° at 1σ). "left/right"
κ ≈ 3. Compass words ("north") κ ≈ 8 when the user plainly knows their compass directions, else 3. If heading
is unknown (stationary, no reliable sensor), set κ = 0: the cone becomes a ring and that degradation is
**recorded in the evidence**.

### 3.4 Constraint fusion

All constraints become log-likelihood rasters on **one local metric grid**:

1. **Projection**: an azimuthal-equidistant CRS centred on the anchor fix (`pyproj`:
   `+proj=aeqd +lat_0=… +lon_0=… +units=m`). Distances are true in metres near the centre, and this needs
   no UTM-zone logic.
2. **Extent and resolution**: extent = support of the widest constraint (e.g. 3σ of the distance prior + 500 m).
   Resolution chosen so the grid is ≤ ~1–4 M cells: 1 m for a 10 ft reference, 10–25 m for "5 miles". For
   very large areas, or to aggregate on the dashboard, use **H3** cells (`h3-py` v4; res 12 ≈ 300 m² …
   res 9 ≈ 0.1 km²).
3. **Fields**: `log L_i(x)` for each constraint. Hard constraints (e.g. "on the road") are `0` / `-inf`. Use
   `log(ε)` instead of `-inf` so one wrong constraint cannot wipe everything out.
4. **Missing-data mixture** for map-derived constraints. OSM coverage of distribution lines, poles and
   transformers is patchy (especially outside Europe/US), so
   `L(x) = w·prox(x) + (1−w)·1`, where `w` = how complete the source is believed to be for this area
   (utility GIS: 0.95; OSM `power=line` transmission: 0.8; OSM `minor_line`: 0.3–0.5; unknown: 0.5).
5. **Fuse**: `log P(x) = Σ_i log L_i(x) + log prior(x)`. The prior can down-weight water bodies for
   "transformer", or follow land cover. Normalise with log-sum-exp.
6. **Summarise**:
   - **MAP** = argmax cell (optionally refined by a local quadratic fit). Also run connected-component labelling
     on the 95% region to find **modes** (e.g. two lakes, so two clouds).
   - **HPD regions**: sort cells by P descending, take the cumulative sum, threshold at 0.68 and 0.95, and
     polygonise (`rasterio.features.shapes`, or `contourpy` on the cumulative map). Then go to WGS84 via pyproj.
   - **Pin vs cloud**: `pin` if the 95% region is a single component and its equivalent radius
     `r95 = sqrt(area/π) ≤ max(25 m, 2·acc)`. `cloud` otherwise. `multi` if > 1 component holds ≥ 10% mass.
     `unresolved` if no constraint has a geometric anchor.
   - **Confidence** (0–1, for sorting and routing, not a probability of "correct"):
     `extraction_conf × (1 − ambiguity_penalty) × exp(−r95 / scale_for_report_type)`. The calibrated version
     comes later from logistic regression on the golden set (target: truth inside the 95% region).
7. **Consistency check**: if the constraints barely overlap (max of the fused posterior ≪ the product of
   individual maxima, i.e. a large KL), flag `conflict=true` (e.g. "near a lake" but no water within 5 km).
   Then return the result without the conflicting soft constraint, list which one was dropped, and ask the
   user.

### 3.5 Data sources

| Source | Use | Policy / notes |
|---|---|---|
| **OSM via Overpass API** | features near a point or along a polyline: `around:R,lat,lon` and also `around:R,lat1,lon1,lat2,lon2,…` (linestring) | public instances have fair-use limits ([wiki](https://wiki.openstreetmap.org/wiki/Overpass_API#Public_Overpass_API_instances)). For production, **self-host Overpass** or load a Geofabrik regional extract into PostGIS / DuckDB-spatial (`osmium`) for the service territory, refreshed weekly |
| **Nominatim** | forward/reverse geocoding | Public instance: **max 1 req/s, must cache, identify the app via User-Agent, bulk discouraged** ([policy](https://operations.osmfoundation.org/policies/nominatim/)). Self-host for production |
| **Photon** (komoot) | typo-tolerant, location-biased geocoding (`lat`/`lon` bias), good for spoken names | self-hostable, OSM data ([github.com/komoot/photon](https://github.com/komoot/photon)) |
| **OSRM / Valhalla** | map matching of the track (OSRM `match`, Valhalla `trace_route`/Meili), routing back along roads when the track buffer is too short | [OSRM API](https://project-osrm.org/docs/v5.24.0/api/), [Valhalla map matching](https://valhalla.github.io/valhalla/api/map-matching/api-reference/) |
| **osmnx** | build a drivable graph offline; route-relative fallback; nearest edges | [osmnx docs](https://osmnx.readthedocs.io/) |
| **Utility / customer GIS** | poles, transformers, feeders with IDs: **far better than OSM** for B2/E2 | a `DataSource` plugin (§4). Customers export GeoPackage/Shapefile or expose an ArcGIS FeatureServer |
| **HIFLD** (US) | transmission lines, substations | **Unverified status**: search results indicate HIFLD-Open layers moved to HIFLD-Secure (HSIN login). Archived copies exist ([Data Rescue Project](https://portal.datarescueproject.org/datasets/hifld-open-transmission-lines/), [catalog.data.gov](https://catalog.data.gov/dataset/electric-substations)). Don't rely on it as a live API |

Overpass query used by E1/E2 (one round-trip, cache by `(bbox-tile, tag-set, day)`):

```overpassql
[out:json][timeout:25];
(
  way["power"~"^(line|minor_line|cable)$"](around:{R_power},{lat},{lon});
  node["power"~"^(pole|tower|transformer)$"](around:{R_power},{lat},{lon});
  nwr["power"="substation"](around:{R_sub},{lat},{lon});
  nwr["natural"="water"](around:{R_water},{lat},{lon});
  way["waterway"~"^(river|stream|canal)$"](around:{R_water},{lat},{lon});
);
out geom;
```

Python stack: **Shapely 2** (vectorised geometry, `buffer`, `distance`, STRtree), **pyproj** (AEQD), **GeoPandas**
(I/O, spatial joins), **numpy/scipy** (`scipy.stats.lognorm`, `vonmises`, `scipy.ndimage.distance_transform_edt`
for proximity rasters, `ndimage.label` for modes), **rasterio.features** (rasterise/polygonise), **h3**,
**osmnx**, `httpx` + `hishel`/SQLite cache for Overpass/Nominatim.

### 3.6 Worked example 1: "an electrical transformer broke down about 5 miles behind me"

Extraction (LLM output, validated):

```json
{
  "report_type": "equipment_failure",
  "subject": {"text": "electrical transformer", "asset_class": "power.transformer"},
  "constraints": [
    {"kind": "along_route", "direction": "behind",
     "distance": {"value": 5, "unit": "mi", "hedge": "about"},
     "evidence": {"segment": 3, "text": "about 5 miles behind me"}},
    {"kind": "near_asset_class", "asset_class": "power.transformer", "relation": "at",
     "evidence": {"segment": 3, "text": "electrical transformer"}}
  ]
}
```

Resolution:

```python
def resolve_along_route(c, ctx) -> Field:
    d   = to_metres(c.distance)                      # 8047 m
    sig = sigma_ln(c.distance)                       # round + "about" -> 0.35
    path = ctx.track.before(ctx.t_utt)               # pre-roll buffer, newest -> oldest
    path = map_match(path) if ctx.speed > 5 else path   # OSRM/Valhalla; snaps to road geometry
    if path.length < d * exp(2 * sig):               # buffer too short for the 95% upper bound
        path = path.extend_backwards_by_routing(     # continue along the same road backwards
            graph=osmnx_graph(ctx.region), until=d * exp(2.5 * sig))
        c.degraded("track extended by routing beyond recorded buffer")
    # density along arc length s (measured backwards from the speaker)
    s_pdf = lognorm(s=sig, scale=d)
    # lateral offset from the road: transformer seen from a vehicle ~ half-normal 30 m
    lat_sigma = 30 if ctx.mode == "vehicle" else 15
    return Field.from_polyline_density(path, s_pdf, lateral=halfnormal(lat_sigma), grid=ctx.grid)

def resolve_near_asset_class(c, ctx) -> Field:
    feats = ctx.data.query(c.asset_class, within=ctx.grid.bounds)   # utility GIS first, then OSM
    w = ctx.data.completeness(c.asset_class, ctx.region)              # e.g. 0.4 for OSM transformers in IN
    prox = ctx.grid.proximity(feats, scale_m=15)                       # exp(-0.5 (dist/15)^2)
    return Field.mixture(w, prox, 1 - w, Field.uniform(ctx.grid))

post = fuse([resolve_along_route(c1, ctx), resolve_near_asset_class(c2, ctx)], prior=land_prior(ctx))
result = summarise(post)   # MAP, HPD68/95, modes, pin|cloud
```

Expected behaviour: at σ_ln = 0.35 the 95% arc interval is ~4.0–16 km back along the road. If OSM or the GIS
has a transformer node inside that band, the mixture term makes a sharp mode there. The result is
`pin` with r95 ≈ 20 m if there is one candidate, or `multi` if there are several. With no asset data the
result is a **cloud**: a road-following sausage ~12 km long and ~60 m wide. The dashboard draws it as a
shaded corridor with the MAP at 8 km. Crucially, the corridor follows the road's curves. A straight-line
"8 km at bearing 180°" could land kilometres off a winding road.

### 3.7 Worked example 2: "a tree fell on some wires about 10 feet from me, near a lake"

```json
{
  "report_type": "vegetation_contact",
  "subject": {"text": "tree fell on some wires", "asset_class": "power.line_any"},
  "constraints": [
    {"kind": "relative_offset", "distance": {"value": 10, "unit": "ft", "hedge": "about"},
     "direction": null, "evidence": {"segment": 1, "text": "about 10 feet from me"}},
    {"kind": "near_asset_class", "asset_class": "power.line_any", "relation": "on",
     "evidence": {"segment": 1, "text": "on some wires"}},
    {"kind": "near_feature_class", "feature_class": "water.standing", "relation": "near",
     "applies_to": "scene", "evidence": {"segment": 1, "text": "near a lake"}}
  ]
}
```

```python
anchor = gaussian(ctx.fix, sigma=ctx.fix.accuracy / 1.51)            # e.g. acc 6 m -> σ 4 m
ring   = annulus_lognormal(r=3.05, sig_ln=0.35)                       # 10 ft; tiny vs GPS error
here   = convolve(anchor, ring)                                       # ≈ Gaussian σ ≈ 5 m
lines  = mixture(w=ctx.data.completeness("power.line_any"),           # OSM minor_line weak -> 0.4
                 a=proximity(power_lines, scale_m=5), b=uniform)
lake   = proximity_soft(water_polys, scale_m=max(100, 0.5 * sqrt(area)))  # "near" is loose
post   = fuse([here, lines, lake])
```

Expected behaviour: the 10 ft is smaller than the GPS error, so the fix dominates. The power-line term snaps
the MAP onto the nearest mapped line if one lies within ~10 m. The lake term is nearly flat at this scale. It
mainly **validates** the location: if no water lies within ~1 km, raise `conflict` so the user can say
whether the GPS or the transcript is wrong. Output: `pin`, r95 ≈ 10–15 m, snapped to the line ID when
available, which is useful for outage management systems.

---

## 4. LLM's role, validation and the conditionals framework

### 4.1 Rules for the LLM

1. **Words in, typed slots out.** The schema has *no* numeric coordinate fields. Coordinates the user speaks
   ("twelve point nine seven, seventy-seven point five nine") go into a `spoken_coordinates` string slot and
   are parsed deterministically.
2. Every slot carries `evidence: {segment, text}`. The validator checks that `text` is a fuzzy substring
   (rapidfuzz partial ratio ≥ 90) of the confirmed segment. If not, the slot is dropped.
3. Numbers are cross-checked: `numbers.numbers(evidence.text)` from `vrec/numbers.py` (which already handles
   Kannada digits and number words) must contain `distance.value`. This is the same idea as the existing
   `check_amount()`.
4. Units come from an enum (`m, km, ft, yd, mi, steps, poles, blocks, minutes_drive, minutes_walk`).
   `poles` (span ≈ 40–60 m distribution, ≈ 100–400 m transmission) and `blocks` are converted with wide σ.
5. Prompt with few-shot examples taken from each registered conditional (§4.3), plus an explicit instruction
   to output `constraints: []` rather than guess.
6. **Self-consistency**: run extraction at T=0.1 and T=0.7 (or 3 samples). If the `kind`/`value` sets differ,
   set `extraction_conf` low and route to review. This gives a cheap uncertainty signal without logprobs.

### 4.2 Core interfaces (Python)

```python
# fieldai/core/types.py
from __future__ import annotations
from dataclasses import dataclass, field
from typing import Protocol, ClassVar, Literal, Any
from pydantic import BaseModel, Field as PField
import numpy as np

class Evidence(BaseModel):
    segment: int
    text: str                                   # must be a substring of the confirmed transcript

class Distance(BaseModel):
    value: float = PField(gt=0)
    unit: Literal["m","km","ft","yd","mi","steps","poles","blocks","minutes_drive","minutes_walk"]
    hedge: Literal["none","about","vague"] = "none"

class ConstraintBase(BaseModel):
    kind: str                                   # discriminator; set by each conditional
    applies_to: Literal["subject","scene"] = "subject"
    evidence: Evidence

@dataclass
class GeoContext:
    t_utt: float                                # epoch s of the phrase (from word timestamps)
    fix: "Fix"                                  # interpolated at t_utt, with accuracy_m
    track: "Track"                              # pre-roll + session, timestamped
    heading_deg: float | None; heading_kappa: float
    speed_mps: float | None; mode: Literal["foot","vehicle","unknown"]
    grid: "Grid"                                # local AEQD grid chosen by the engine
    data: "DataRegistry"                        # OSM, geocoder, utility GIS, routing
    notes: list[str] = field(default_factory=list)   # degradations, for the evidence log

class LikelihoodField:
    """log-likelihood raster on ctx.grid; helpers: from_points, from_polyline_density, proximity,
    mixture, annulus, sector, convolve, uniform."""
    logp: np.ndarray

class Conditional(Protocol):
    """A spatial phrase type, e.g. 'along_route', 'near_feature_class'."""
    kind: ClassVar[str]
    version: ClassVar[str]
    Schema: ClassVar[type[ConstraintBase]]       # pydantic model -> JSON schema branch
    prompt_fragment: ClassVar[str]              # when to emit this kind, field meanings
    examples: ClassVar[list[tuple[str, dict]]]  # (utterance, expected constraint JSON) few-shots
    required_context: ClassVar[set[str]]        # e.g. {"track"} or {"heading"}
    def extent_m(self, c: ConstraintBase, ctx: GeoContext) -> float: ...   # grid sizing hint
    def resolve(self, c: ConstraintBase, ctx: GeoContext) -> LikelihoodField: ...

class ReportType(Protocol):
    """A kind of field report, e.g. 'vegetation_contact', 'construction_task_completed'."""
    name: ClassVar[str]
    version: ClassVar[str]
    Fields: ClassVar[type[BaseModel]]            # report-specific slots (asset, damage, quantities…)
    prompt_fragment: ClassVar[str]
    examples: ClassVar[list[tuple[str, dict]]]
    default_subject_asset_class: ClassVar[str | None]   # feeds an implicit near_asset_class constraint
    pin_radius_target_m: ClassVar[float]         # what counts as "good enough" for this report
    def severity(self, fields: BaseModel, text: str) -> Literal["info","low","medium","high","critical"]: ...
    def notify(self, report: dict) -> list[str]: ...    # routing keys for the dashboard/alerts

class DataSource(Protocol):
    name: ClassVar[str]
    provides: ClassVar[set[str]]                 # e.g. {"power.transformer","power.line_any"}
    def query(self, cls: str, bounds_wgs84, *, name: str | None = None) -> "gpd.GeoDataFrame": ...
    def completeness(self, cls: str, region) -> float: ...
```

### 4.3 Registry and schema composition

```python
# fieldai/core/registry.py
from importlib.metadata import entry_points
CONDITIONALS: dict[str, Conditional] = {}
REPORTS: dict[str, ReportType] = {}
SOURCES: dict[str, DataSource] = {}

def conditional(cls):  CONDITIONALS[cls.kind] = cls(); return cls     # decorator
def report_type(cls):  REPORTS[cls.name] = cls(); return cls
def data_source(cls):  SOURCES[cls.name] = cls(); return cls

def load_plugins():                         # third-party packages register via pyproject:
    for g in ("fieldai.conditionals", "fieldai.reports", "fieldai.sources"):
        for ep in entry_points(group=g):    # [project.entry-points."fieldai.conditionals"]
            ep.load()                       # import triggers the decorator

def extraction_schema(report_names: list[str]) -> dict:
    """One JSON schema for the LLM: report fields + constraints as a discriminated union."""
    constraint = {"oneOf": [c.Schema.model_json_schema() for c in CONDITIONALS.values()]}
    ...
```

Two-stage extraction keeps the grammar small. Grammar-constrained decoding gets slower and less accurate with a
huge `oneOf`. Call #1 (triage) picks the report types and the *candidate* conditional kinds (cheap enum).
Call #2 gets a schema containing only those branches.

### 4.4 Plugin layout and tests

```
server/fieldai/
  core/           types.py registry.py grid.py fields.py fuse.py summarise.py validate.py llm.py
  conditionals/   here.py vague_here.py relative_offset.py along_route.py time_relative.py
                  near_feature_class.py near_asset_class.py named_place.py between.py exclude.py
  reports/        equipment_failure.py vegetation_contact.py pole_damage.py
                  construction_task_completed.py generic_observation.py
  sources/        osm_overpass.py osm_extract.py nominatim.py photon.py utility_gis.py routing.py
  qa/             ingest.py retrieve.py answer.py
  eval/           geo_eval.py extract_eval.py
tests/golden/
  conditionals/<kind>/*.yaml        # one utterance per file
  reports/<name>/*.yaml
  fixtures/osm/<area>.geojson       # frozen OSM snapshot: tests never hit the network
  fixtures/tracks/<name>.gpx
```

Golden case format:

```yaml
id: along_route/behind_5mi_nh48
utterance: "an electrical transformer broke down about 5 miles behind me"
lang: en
context:
  track: fixtures/tracks/nh48_southbound.gpx
  t_utt: "2026-11-30T09:14:05Z"
  osm: fixtures/osm/nh48_corridor.geojson
expect:
  extraction:                       # compared structurally, order-insensitive
    constraints: [{kind: along_route, direction: behind, distance: {value: 5, unit: mi}}]
  geometry:
    truth: [13.1234, 77.5678]       # where the thing actually was (from field visit)
    max_error_m: 800                # MAP error budget
    truth_in_hpd95: true
    status_in: [pin, cloud]
```

Three levels of tests per plugin: (1) a **resolver unit test** with a hand-built constraint (no LLM);
(2) an **extraction test** (LLM, recorded responses cached by prompt hash so CI is deterministic; live mode for
evals); (3) an **end-to-end golden** test scored by `eval-geo-resolver`.

---

## 5. Claude Code skills

Drafted under `docs/android-research/skills-draft/`. When the package exists they move to
`.claude/skills/<name>/SKILL.md`:

| Skill | Purpose |
|---|---|
| [`add-spatial-conditional`](skills-draft/add-spatial-conditional/SKILL.md) | scaffold the schema, prompt fragment, resolver, unit tests and ≥ 8 golden utterances for a new phrase type, then run the evaluation |
| [`add-report-type`](skills-draft/add-report-type/SKILL.md) | scaffold a report type (fields, severity rules, implied asset class, dashboard routing, goldens) |
| [`eval-geo-resolver`](skills-draft/eval-geo-resolver/SKILL.md) | run the golden set, report MAP error (m), HPD-95 coverage, area, extraction F1 and status accuracy, per conditional, against a baseline |

---

## 6. Question answering over user protocols (RAG)

**Ingest**

- Formats: Markdown, DOCX, PDF. Extract with `docling` or `pymupdf4llm`, which keep the heading hierarchy and
  tables. Every chunk keeps `doc_id`, `doc_version`, `section_path` ("4 Isolation › 4.2 LOTO › step 3"),
  page and a stable anchor.
- Chunking: split by heading. Target 200–600 tokens, never across a numbered procedure (steps stay together),
  with 1-sentence overlap. Also index a short "parent" summary per section for recall.
- Embeddings (local): **BAAI/bge-m3** (multilingual, including Indic languages, dense + sparse in one model, MIT,
  [HF](https://huggingface.co/BAAI/bge-m3)), or **intfloat/multilingual-e5-large** (MIT). For English-only
  tenants, `nomic-embed-text-v1.5` (Apache-2.0) is lighter. Store in SQLite + `sqlite-vec`, or LanceDB. Both are
  embedded, fit the single-box Mac/Docker server, and need no separate service.
- Retrieval: hybrid BM25 (SQLite FTS5) + dense, fused with reciprocal-rank fusion, then reranked by
  **bge-reranker-v2-m3** (cross-encoder, local).

**Answer**

- The LLM gets the question and the top-k chunks *only*, with an instruction to answer from them and output JSON:
  `{answer, citations:[{doc_id, section_path, quote}], covered: bool}`.
- Validator: each `quote` must be a verbatim substring of the cited chunk, or the citation is dropped. With
  `covered=false`, or zero valid citations, or a top rerank score below the threshold (tuned on a held-out
  set of covered and uncovered questions), the system **refuses**: "Your protocols don't cover this. Contact
  your supervisor / control room." Never fall back to the model's general knowledge for procedures.
- Safety: for chunks tagged `safety_critical` (LOTO, live-line work, confined space, fall protection), quote
  the protocol steps **verbatim**. Don't paraphrase. Show the doc version and date. Log question, chunks and
  answer for audit. A spoken question is read back ("You asked: …") before answering, because ASR errors on
  numbers (kV ratings, distances) are dangerous.
- Evaluation: a golden Q/A set per tenant with expected sections plus "must refuse" questions. Metrics:
  citation precision, refusal precision/recall, and answer faithfulness via an LLM-as-judge spot check.

---

## 7. Field report schema (generic across utilities and construction)

JSON Schema 2020-12. Report-type fields go in `details`, validated against the registered `ReportType.Fields`
schema named by `type` + `type_version`.

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "$id": "https://example.invalid/schemas/field-report/1.0.json",
  "title": "FieldReport",
  "type": "object",
  "required": ["id", "schema_version", "tenant_id", "session", "created_at", "author",
               "type", "type_version", "status", "transcript", "location"],
  "properties": {
    "id": {"type": "string", "format": "uuid"},
    "schema_version": {"const": "1.0"},
    "tenant_id": {"type": "string"},
    "session": {
      "type": "object", "required": ["id", "device_id", "started_at"],
      "properties": {
        "id": {"type": "string"}, "device_id": {"type": "string"},
        "started_at": {"type": "string", "format": "date-time"},
        "ended_at": {"type": "string", "format": "date-time"},
        "app_version": {"type": "string"}
      }
    },
    "created_at": {"type": "string", "format": "date-time"},
    "updated_at": {"type": "string", "format": "date-time"},
    "author": {"type": "object", "required": ["user_id"],
               "properties": {"user_id": {"type": "string"}, "crew_id": {"type": "string"},
                              "role": {"type": "string"}}},
    "audio": {
      "type": "array",
      "items": {"type": "object", "required": ["uri", "sha256", "start_offset_s", "end_offset_s"],
        "properties": {
          "uri": {"type": "string"}, "sha256": {"type": "string"},
          "codec": {"type": "string"}, "sample_rate_hz": {"type": "integer"},
          "variant": {"enum": ["raw", "denoised"]},
          "start_offset_s": {"type": "number", "minimum": 0},
          "end_offset_s": {"type": "number", "minimum": 0},
          "recording_started_at": {"type": "string", "format": "date-time"}
        }}
    },
    "transcript": {
      "type": "object", "required": ["segments", "confirmed"],
      "properties": {
        "confirmed": {"type": "boolean"},
        "confirmed_at": {"type": "string", "format": "date-time"},
        "asr_model": {"type": "string"},
        "segments": {"type": "array", "items": {
          "type": "object", "required": ["idx", "start_s", "end_s", "text"],
          "properties": {
            "idx": {"type": "integer"}, "start_s": {"type": "number"}, "end_s": {"type": "number"},
            "speaker": {"type": "string"}, "lang": {"type": "string"},
            "text": {"type": "string"}, "text_en": {"type": "string"},
            "edited_by_user": {"type": "boolean"},
            "asr_confidence": {"type": "number", "minimum": 0, "maximum": 1}
          }}}
      }
    },
    "type": {"type": "string", "description": "registered ReportType.name, e.g. vegetation_contact"},
    "type_version": {"type": "string"},
    "type_confidence": {"type": "number", "minimum": 0, "maximum": 1},
    "title": {"type": "string"},
    "summary": {"type": "string"},
    "severity": {"enum": ["info", "low", "medium", "high", "critical"]},
    "status": {"enum": ["draft", "submitted", "needs_review", "acknowledged",
                        "assigned", "in_progress", "resolved", "closed", "rejected", "duplicate"]},
    "details": {"type": "object", "description": "validated against ReportType.Fields for type/type_version"},
    "location": {
      "type": "object", "required": ["status", "evidence"],
      "properties": {
        "status": {"enum": ["pin", "cloud", "multi", "unresolved"]},
        "point": {"$ref": "#/$defs/geojsonPoint", "description": "MAP estimate, WGS84"},
        "radius95_m": {"type": "number"},
        "hpd68": {"$ref": "#/$defs/geojsonPolygonal"},
        "hpd95": {"$ref": "#/$defs/geojsonPolygonal"},
        "modes": {"type": "array", "items": {"type": "object",
                  "properties": {"point": {"$ref": "#/$defs/geojsonPoint"}, "mass": {"type": "number"}}}},
        "h3": {"type": "array", "items": {"type": "string"}, "description": "cells covering hpd95 for indexing"},
        "snapped_asset": {"type": "object", "properties": {
            "source": {"type": "string"}, "asset_id": {"type": "string"}, "class": {"type": "string"},
            "distance_m": {"type": "number"}}},
        "confidence": {"type": "number", "minimum": 0, "maximum": 1},
        "conflict": {"type": "boolean"},
        "evidence": {
          "type": "object",
          "properties": {
            "anchor_fix": {"type": "object", "properties": {
                "lat": {"type": "number"}, "lon": {"type": "number"},
                "accuracy_m": {"type": "number"}, "time": {"type": "string", "format": "date-time"},
                "provider": {"type": "string"}, "heading_deg": {"type": ["number", "null"]},
                "speed_mps": {"type": ["number", "null"]}}},
            "track_ref": {"type": "string", "description": "URI of the GeoJSON/GPX slice used"},
            "constraints": {"type": "array", "items": {"type": "object",
                "required": ["kind", "conditional_version", "evidence"],
                "properties": {
                  "kind": {"type": "string"}, "conditional_version": {"type": "string"},
                  "params": {"type": "object"},
                  "evidence": {"type": "object", "properties": {
                      "segment": {"type": "integer"}, "text": {"type": "string"},
                      "audio_offset_s": {"type": "number"}}},
                  "data_sources": {"type": "array", "items": {"type": "string"}},
                  "weight": {"type": "number"}, "dropped": {"type": "boolean"},
                  "notes": {"type": "array", "items": {"type": "string"}}}}},
            "engine_version": {"type": "string"},
            "osm_snapshot": {"type": "string"}
          }
        },
        "user_override": {"type": "object", "properties": {
            "point": {"$ref": "#/$defs/geojsonPoint"}, "by": {"type": "string"},
            "at": {"type": "string", "format": "date-time"}}}
      }
    },
    "attachments": {"type": "array", "items": {"type": "object",
        "properties": {"uri": {"type": "string"}, "kind": {"enum": ["photo", "video", "file"]},
                       "taken_at": {"type": "string", "format": "date-time"}}}},
    "confirmations": {"type": "array", "items": {"type": "object",
        "required": ["by", "at", "action"],
        "properties": {"by": {"type": "string"}, "at": {"type": "string", "format": "date-time"},
                       "action": {"enum": ["transcript_confirmed", "location_confirmed", "location_moved",
                                           "type_changed", "duplicate_of", "acknowledged", "resolved"]},
                       "note": {"type": "string"}, "ref": {"type": "string"}}}},
    "links": {"type": "object", "properties": {
        "duplicate_of": {"type": "string"}, "related": {"type": "array", "items": {"type": "string"}},
        "external_ticket": {"type": "string"}}},
    "provenance": {"type": "object", "properties": {
        "extractor_model": {"type": "string"}, "extractor_prompt_hash": {"type": "string"},
        "extraction_confidence": {"type": "number"}, "review_reasons": {"type": "array", "items": {"type": "string"}}}}
  },
  "$defs": {
    "geojsonPoint": {"type": "object", "required": ["type", "coordinates"],
      "properties": {"type": {"const": "Point"},
                     "coordinates": {"type": "array", "minItems": 2, "maxItems": 3, "items": {"type": "number"}}}},
    "geojsonPolygonal": {"type": "object", "required": ["type", "coordinates"],
      "properties": {"type": {"enum": ["Polygon", "MultiPolygon"]}, "coordinates": {"type": "array"}}}
  }
}
```

Notes: `audio_offset_s` in each constraint's evidence lets the dashboard play the exact phrase that put the pin
there. `user_override` never overwrites the computed geometry: both are kept, so disagreements become training
and evaluation data. Duplicate detection is a cheap `h3` overlap + same `type` + time window, confirmed by a human.

---

## 8. Risks and open questions

- **Track buffer before the wake word** is the biggest dependency for route-relative references. It has
  battery and privacy costs and needs the right foreground-service and location-permission design (see the
  Android reports). Without it, "5 miles behind me" falls back to routing backwards along the current road,
  which is plausible only on roads without branches.
- **OSM completeness** for distribution assets in India is poor (not measured here; treat as an assumption to
  test). Utility GIS integration matters more than any model choice.
- **Code-mixed Kannada-English** distance phrases ("ಸುಮಾರು 5 mile ಹಿಂದೆ") need goldens in the original language,
  not just English.
- laya facts above come from its README/docs and HF API on 2026-12-09. They were **not** run locally or benchmarked
  on our data.
- HIFLD-Open status is **unverified** (it appears to have moved behind HSIN login).
- Uncertainty parameters in §3.3 are engineering defaults, not measured. The golden set must calibrate them.

# GIS, Map-Serving and Utility-Integration Layer for the Birdseye Storm-Restoration Server

Scope: US only. Research date 2026-12-17. Sources were collected with web search/fetch. Claims marked **[unverified]** come from background knowledge and were **not** confirmed by a source fetched in this session. Treat them as hypotheses to check.

---

## 1. Which OMS, GIS and CIS/work-management systems do US co-ops and municipal utilities run? Market shares?

### Takeaway
No public source gives per-vendor market shares for co-ops or municipals. The co-op market is clustered around NISC (CIS/billing, OMS, mapping), Meridian/SEDC (Futura mapping), Milsoft (DisSPatch OMS, WindMil engineering) and Esri ArcGIS as the base GIS. NISC and Meridian announced a merger in May 2026 and are moving their mapping to ArcGIS Pro. **Practical implication:** if Birdseye can read and write Esri feature services and has adapters for NISC and Milsoft over MultiSpeak, it covers most of the first-buyer segment.

### Cited Findings
- Newton-Evans (Nov 2025, updated Dec 2025) says "at least 11 OMS suppliers have a minimum of 3% market shares". It names AspenTech OSI, ETAP, GE Vernova, Hitachi Energy, Hexagon, Milsoft, Minsait ACS, Oracle, Schneider Electric, Siemens Energy and Survalent. It gives no individual percentages and no co-op/muni breakout. — [Newton-Evans, "A Look at Modern Electric Power OT/IT Systems Part 2"](https://www.newton-evans.com/a-look-at-modern-electric-power-ot-it-systems-part-2/)
- Same source, GIS: core providers are Esri, Autodesk, Hexagon, GE Vernova (Smallworld), and Oracle. VARs include Schneider Electric, Milsoft/WindMil and Trimble. CIS vendors for mid-size and smaller utilities include NISC Meridian, Milsoft, Cogsdale, CSA Utilitrak, Vertex One, AUS Infinity and InHance. — [Newton-Evans](https://www.newton-evans.com/a-look-at-modern-electric-power-ot-it-systems-part-2/)
- NISC and Meridian Cooperative (formerly SEDC) announced a proposed merger on May 12, 2026, subject to a membership vote by both organizations. — [Holy Cross Energy board minutes, May 21 2026](https://www.holycross.com/wp-content/uploads/2026/06/4a-Holy-Cross-Board-Meeting-Minutes-5-21-2026-DRAFT.pdf) (via search snippet; outcome of the vote not found)
- "NISC and Meridian (Futura) are already well underway in redeveloping Mapping and Staking applications using Esri ArcGIS Pro." NISC plans to use Esri as the foundational visualization across its applications, including OMS and mobile. — [Holy Cross minutes](https://www.holycross.com/wp-content/uploads/2026/06/4a-Holy-Cross-Board-Meeting-Minutes-5-21-2026-DRAFT.pdf); [Esri partner listing: iVUE Connect – Mapping ("ESRI-native GIS")](https://www.esri.com/partners/national-information-a2T70000000TNZcEAO/ivue-connect-mapping-a2dUU000008KAbJYAW); [NISC MapWise on Esri partner site](https://www.esri.com/partners/national-information-a2T70000000TNZcEAO/nisc-mapwise-a2d70000000UZWgAAO)
- Example co-op stack: Vermont Electric Co-op has used NISC OMS since Feb 2008, with its GIS connectivity feeding that OMS. — [VEC 2022 IRP §6](https://vermontelectric.coop/client_media/files/2022_IRP_Section_6_Data_and_Technology.pdf)
- Example: a 2026 Delaware co-op GRIP grant Q&A lists NISC iVUE for billing (5 co-ops) and Milsoft DisSPatch for OMS. — [DCE GRIP RFQ Q&A 2026-07-28](https://dce.coop/sites/default/files/PDF/Grants/GRIP%20RFQ%20-%20Grant%20Compliance/Questions%20%26%20Answers%20-%202026-07-28.pdf)
- Milsoft says it serves more than 1,000 utilities and institutions. This is a vendor customer count, not a share. — [yespress profile of Milsoft](https://yespress.io/milsoft-utility-solutions)
- "NISC serves 750+ utility and telecom member organizations" comes from a third-party pricing page and is **[unverified]**. — [rfp.wiki NISC MapWise](https://www.rfp.wiki/design-multimedia/geographic-information-system-gis-software/nisc-mapwise)
- Survalent is described as a fit for municipal and mid-sized utilities with ADMS/OMS. These are low-quality market-report sources. — [researchandmarkets OMS summary](https://www.researchandmarkets.com/reports/6266448/outage-management-systems-market-share)
- AI-answer "brand mention" percentages (Survalent 21%, Milsoft 11%) are **not** market share and should not be cited. — [parse.gl](https://parse.gl/markets/utility-grid-management-software)

### Inferences
- First integration targets for co-ops, in priority order: (1) **Esri ArcGIS** (feature services / File GDB export) as the GIS of record; (2) **NISC** (iVUE/OMS) and **Milsoft DisSPatch** OMS via MultiSpeak; (3) **Futura** (Meridian) mapping data via Esri/File GDB. Survalent matters more for munis.
- Schneider ArcFM and the Esri Utility Network matter more for larger munis and IOUs. GE Smallworld, Oracle NMS and AspenTech OSI are IOU-tier and belong later.
- **[unverified]** Partner Software (Partner GIS/field apps) has a meaningful share among small co-ops and munis for mobile mapping and inspections. If so, it is a likely competitor or complement, not an integration target.

### Gaps
- No co-op-specific market-share survey was found (possible sources: NRECA/CFC technology surveys, Newton-Evans paid OMS report, APPA surveys).
- Outcome of the NISC–Meridian membership vote was not found.
- Futura Systems and Partner Software customer counts were not verified.

---

## 2. Integration standards: MultiSpeak vs IEC CIM vs OpenADR — which would a co-op OMS speak for outage events and damage assessment?

### Takeaway
For co-ops, **MultiSpeak** is the de facto standard. It is NRECA-funded. Version 5.0 (2015) is still the latest listed release. It is SOAP/WSDL + XML, with the outage interfaces split into **OD (Outage Detection)** and **OA (Outage Analysis)**. NISC and Milsoft both have published MultiSpeak OD/OA interoperability tests, mostly on v3/v4.1. **IEC CIM 61968/61970** is the IOU/ADMS-tier equivalent. **OpenADR** is demand response and not relevant here. Expect real co-op deployments to run **MultiSpeak v3 or v4.1 SOAP**, not v5. Plan a SOAP adapter that maps to Birdseye's internal REST/JSON event model.

### Cited Findings
- MultiSpeak 5.0 was first released 2/18/2015. The standard is funded by NRECA. — [Wikipedia: MultiSpeak](https://en.wikipedia.org/wiki/MultiSpeak)
- The official spec page lists MultiSpeak 5.0 as the latest version: UML models, XML schemas, and WSDLs for 40 web-service endpoints with 670+ messages. V5 streamlined endpoints and enhanced work-management interfaces. — [multispeak.org specification](https://www.multispeak.org/multispeak-specification/)
- No official REST/JSON MultiSpeak binding was found. A CIGRE-US paper proposes reverse-engineering the XSD into JSON for CIM and MultiSpeak, as an exploratory idea. — [CIGRE-USNC 2022 paper](https://cigre-usnc.org/wp-content/uploads/2022/10/2F-1_Mullenmaster2.pdf)
- The MultiSpeak V5 interoperability chart lists Outage Detection (OD) and Outage Analysis (OA) as separate interfaces. — [MS V5 interoperability chart](https://www.multispeak.org/wp-content/uploads/2017/02/MS-V5-Interoperability-chart.pdf)
- Example OD/OA methods from interoperability assertions: `ODEventNotification` (change in outage-detection events), `GetActiveOutages` (IDs for all active outage events), `GetOutageDetectionDevicesByMeterNo`. — [Milsoft/OpMoSys OD-OA assertion 2013](https://www.multispeak.org/wp-content/uploads/2016/11/OpMoSys_Milsoft_OD_OA_MultiSpeak_assertion_20130809-1-3.pdf); [Cannon–NISC OD/OA](https://www.multispeak.org/wp-content/uploads/2016/11/Cannon-NISC_OD_OA_MultiSpeak.pdf); [TWACS–NISC OMS interoperability](https://www.multispeak.org/wp-content/uploads/2016/11/TWACS-NISC_OMS_InteroperabilityRev1.pdf)
- Milsoft DisSPatch MultiSpeak 4.1.6 assertion (CRC-Link): third parties register with the "Milsoft MultiSpeak Notification Server", sync crew lists from DisSPatch, and exchange outage events and crew assignments in both directions. — [CRC-Link–Milsoft DisSPatch 4.1.6 assertion](https://www.multispeak.org/wp-content/uploads/2016/11/CRC-Link-Milsoft-DisSPatch-MultiSpeak-4-1-6-Assertion.pdf)
- Other DisSPatch MultiSpeak integrations: AVL from Wireless Matrix and Clevest mobile workforce (OA), ~2009–2010. — [WirelessMatrix–Milsoft](https://www.multispeak.org/wp-content/uploads/2016/11/WirelessMatrix-MilsoftMultiSpeakAssertion20100724.pdf); [Clevest–Milsoft OA](https://www.multispeak.org/wp-content/uploads/2016/11/Clevest-MilsoftDGV-OA.pdf)
- Damage-assessment precedent: NISC and ARCOS used MultiSpeak web services to pass outage data that triggers callouts of damage assessors, with assessor data flowing back from the field. — via search snippet (source page: [sensorsandsystems.com](https://sensorsandsystems.com/?p=59919)) **[snippet only, not fetched]**
- The DOE/ORNL ODIN outage-data project references MultiSpeak and aims to work with any utility OMS version. — [ODIN FAQ](https://odin.ornl.gov/pages/faq.html); [ODIN Developer Guide](https://odin.ornl.gov/downloadables/ODIN_Developer_Guide.pdf)
- Milsoft's OMS brochure lists AVL integration, SCADA integration and a mobile outage app. — [Milsoft OMS brochure 2020](https://www.milsoft.com/wp-content/uploads/2020/10/2020-Brochure_OMS_V3.pdf)

### Inferences
- **Inbound outage events from a co-op OMS:** implement a MultiSpeak OA/OD **client and notification receiver** (SOAP, v3/v4.1 first; v5 later). Wrap it in an adapter that emits Birdseye-native JSON events. A generic signed-JSON webhook endpoint can serve modern OMSs and middleware.
- **Damage assessment has no well-known dedicated MultiSpeak message.** Damage reports would most likely go back as work requests/work orders (the WM interfaces, which v5 enhanced) or as OMS outage-event annotations. This needs confirmation against the v5 WSDLs.
- **IEC CIM 61968-3 (network operations), -9 (meter reading/control) and -6 (maintenance/construction)** are the IOU equivalents. **[unverified]** Defer until IOU customers appear.
- **OpenADR** covers demand-response signalling and has no role in outage or damage exchange. **[inference from standard's scope; not re-verified]**
- Joining MultiSpeak / NRECA interoperability testing may be needed for credibility with co-ops. Membership cost was not researched.

### Gaps
- Exact v5 OA/OD message list and any damage-assessment-specific objects. The WSDLs are behind multispeak.org download (membership may be needed).
- Which MultiSpeak version current NISC and Milsoft releases expose (v4.1 vs v5) was not found in 2023–2026 sources.
- MultiSpeak membership/certification fees.

---

## 3. Esri integration: ArcGIS REST/feature services, OGC API Features, WMS/WFS, partner program cost, how competitors push into ArcGIS

### Takeaway
Most co-ops, and NISC/Meridian's new mapping, run on Esri, so Birdseye must interoperate both ways. **Read** asset registers from ArcGIS feature services and File GDB. **Expose** Birdseye damage/fault data in a form ArcGIS Online/Enterprise can consume with auto-refresh: OGC API Features, WMS, GeoJSON/CSV URL, or KML. **Optionally push** to a customer's hosted feature layer through the ArcGIS REST `applyEdits` API. The Esri Partner Network entry tiers are cheap (Startup: free; Member: US$2,000/yr).

### Cited Findings
- ArcGIS Online Map Viewer supports automatic refresh for hosted feature layers (30 s – 1 day). It also supports OGC WMS, OGC WMTS, **OGC feature layers**, tile layers, GeoRSS, CSV-from-web and KML (6 s – 1 day). A max cache age on the layer sets the floor. Layers refresh only when visible in scale range. — [ArcGIS Online: Set refresh interval](https://doc.arcgis.com/en/arcgis-online/create-maps/set-refresh-interval-mv.htm)
- Map Viewer Classic was retired with the Q1 2026 ArcGIS Online update. — [ArcGIS Online docs](https://doc.arcgis.com/en/arcgis-online/reference/set-refresh-interval.htm) (via search summary)
- Esri Partner Network annual fees: **Startup — no cost; Member — US$2,000**. — [Esri: Become a Partner](https://www.esri.com/en-us/about/esri-partner-network/partner-esri/become-partner). Gold is shown as US$10,000/yr in a startup-graduation guide. — [Esri startup graduation guide](https://www.esri.com/content/dam/esrisites/en-us/media/pdf/private/startup-graduation-epn-program-requirement-guide.pdf). EPN policies effective Jan 6, 2026 list Technology, Startup, Member, Gold and Platinum programs. — [EPN policies](https://www.esri.com/content/dam/esrisites/en-us/media/pdf/esri-partner-network-policies.pdf)
- NISC itself is an Esri partner listing ArcGIS-based products (iVUE Connect – Mapping, MapWise). — [Esri partner: NISC](https://www.esri.com/partners/national-information-a2T70000000TNZcEAO)

### Inferences
- Recommended Esri surface, in priority order:
  1. **Import:** `ogr2ogr` from File GDB (OpenFileGDB driver) and from ArcGIS REST FeatureServer (GDAL ESRIJSON/OAPIF drivers), plus Shapefile/GeoJSON/CSV. **[GDAL driver names unverified this session]**
  2. **Expose read-only OGC API Features** (pygeoapi, or a FastAPI endpoint, or **[unverified]** pg_featureserv over PostGIS) and **GeoJSON/KML URLs**. A utility's GIS staff can then add live Birdseye damage/fault layers to ArcGIS Online with a 1-minute refresh and no partnership needed.
  3. **Push mode (later):** the customer grants an ArcGIS OAuth app, and Birdseye calls `applyEdits` on a hosted feature layer the customer owns. This is the pattern most SaaS field tools use (**[unverified]** — no competitor doc fetched).
- Join EPN at Startup/Member tier for credibility and the marketplace listing. Cost is trivial relative to the sales benefit.
- WMS/WFS via GeoServer is heavier than needed. OGC API Features plus vector tiles cover the modern clients, and WMS can be added only if a customer asks.

### Gaps
- How competitors push into ArcGIS was not verified: Clevest, ARCOS, iRestore, NISC/Partner damage-assessment tools, and Esri's own ArcGIS Field Maps/Survey123 "damage assessment" solution templates. **[gap]** Note that Esri's free Survey123/Field Maps damage-assessment templates are probably the strongest incumbent alternative at Esri-licensed co-ops. **[unverified]**
- Whether ArcGIS Online "OGC feature layer" requires OGC API Features Part 1 conformance classes beyond core (e.g. GeoJSON, paging). Test it.
- Current Member/Gold fees in the 2026 policy document (excerpt didn't show them).

---

## 4. Vector tile serving from PostGIS (Martin, pg_tileserv, Tegola, ST_AsMVT), PMTiles generation, performance at 100k–1M features, MapLibre clustering

### Takeaway
Use **Martin** (Rust, MapLibre org) in front of PostGIS for live asset/fault layers. In available comparisons it is the fastest PostGIS tile server, and it can also serve PMTiles/MBTiles files, so one server handles both. All three servers wrap `ST_AsMVT`. Generate offline PMTiles packs per territory with **Planetiler** (basemap, Protomaps profile) and **tippecanoe** (asset layers), or cut from the Protomaps daily build with `pmtiles extract`. For thousands of live fault pins, use MapLibre GeoJSON-source clustering. Vector tiles pay off for the 100k+ static asset layers, not for pins.

### Cited Findings
- MIERUNE comparison against the same PostGIS DB: Martin is clearly faster than pg_tileserv, likely due to the Actix web server. Conclusion: "martin is the fastest PostGIS-backend vectortile server. pg_tileserv is second but easy config and rich functions." — [DEV.to/MIERUNE](https://dev.to/mierune/comparing-postgis-backend-vectortile-servers-tegolamartinpgtileserv-5c6n)
- FOSS4G 2023 slides from the same author, ~120k polygons (Japanese admin boundaries): not strict metrics, but z10 average latency of ~600 ms for Martin vs ≥2 s for pg_tileserv. Both use `ST_AsMVT`, which is much faster than native conversion. — [FOSS4G 2023 slides (Google Slides export)](https://docs.google.com/presentation/d/1_94vez5hCU7n9ZFlCXfqiugOmix3G2puL_DtvqphU94/export?format=pdf) (via search summary)
- A systematic JMeter benchmark of Martin, pg_tileserv and others exists. Its results were not retrieved. — [vector-tiles-benchmark (FabianRechsteiner)](https://awesome.ecosyste.ms/projects/github.com%2FFabianRechsteiner%2Fvector-tiles-benchmark)
- Martin is described as the more mature project that served as a model for pg_tileserv. — [Medium, F. Rodrigo](https://medium.com/@frederic.rodrigo/web-mapping-comparing-vector-tile-servers-from-postgres-postgis-405055e69084)
- `pmtiles extract` can cut a region from the Protomaps planet build by `--bbox`, `--maxzoom` or an arbitrary GeoJSON multipolygon. The Protomaps basemap Planetiler profile can build a single area (e.g. `--area=us/virginia`) and needs Java 21+. — [Protomaps docs: Getting started](https://docs.protomaps.com/guide/getting-started); [Protomaps: Building a custom basemap](https://docs.protomaps.com/basemaps/build); [Protomaps: Downloads](https://docs.protomaps.com/basemaps/downloads)
- tippecanoe converts GeoJSON to PMTiles, e.g. `tippecanoe -zg --projection=EPSG:4326 -o out.pmtiles -l layer` after `ogr2ogr`. — [Protomaps: Creating PMTiles](https://docs.protomaps.com/pmtiles/create)
- **[unverified]** Martin can serve PMTiles and MBTiles files as well as PostGIS tables/functions, and can compose sources. MapLibre GL JS GeoJSON sources support `cluster: true` (supercluster), which handles tens of thousands of points client-side. tippecanoe has `--drop-densest-as-needed` / `--cluster-densest-as-needed` for large point sets.

### Inferences
- **Architecture:**
  - Static and semi-static asset layers (poles, spans, transformers; 100k–1M features): Martin serving a PostGIS **function source** that filters by tenant/utility, with `ST_AsMVT`, a GIST index and simplified geometry at low zooms. Put a CDN or nginx cache in front, and invalidate on import.
  - Live fault pins (thousands): send as GeoJSON over REST/websocket (or SSE) and cluster in MapLibre. Switch to Martin tiles only past ~50k live points. **[inference]**
  - Offline phone packs: a nightly or per-import job builds a territory PMTiles from (a) `pmtiles extract` of the Protomaps build, clipped to the service-territory polygon plus a buffer, and (b) tippecanoe of the asset register. Serve with HTTP range requests from object storage. Phones read PMTiles locally.
- pg_tileserv is a good zero-config dev tool but slower. Tegola needs config-file layer definitions and is not compelling for a two-person team.
- At 1M poles, a z0–z14 tippecanoe build is minutes on a laptop. **[unverified estimate]** Benchmark this.

### Gaps
- No rigorous 2024–2026 benchmark at 1M features was retrieved.
- Martin's current PMTiles/auth/multi-tenant features were not verified against 2026 docs.

---

## 5. Basemap sources and licensing for a commercial product; satellite imagery

### Takeaway
**Self-host a Protomaps/Planetiler OSM build as PMTiles.** It is ODbL data with attribution and BSD code; the hosted Protomaps API needs GitHub sponsorship for commercial use. OpenFreeMap is a free hosted alternative with no explicit commercial-use clause found. **Never** use tile.openstreetmap.org: offline/prefetch is explicitly prohibited. For imagery, **USGS/USDA NAIP** is public domain and the USGS Imagery Only tile cache allows tile export. Sentinel-2 is free but 10 m, which is too coarse for pole-level work.

### Cited Findings
- OSMF tile policy: features like "Download city/country for offline use" or "Save area for later" rely on bulk prefetch and are **prohibited** on tile.openstreetmap.org. The policy recommends self-hosted tiles or a provider that explicitly allows offline use. The vector tile policy also prohibits bulk downloading. — [OSMF Tile Usage Policy](https://operations.osmfoundation.org/policies/tiles/); [OSMF Vector Tile Usage Policy](https://operations.osmfoundation.org/policies/vector/)
- Protomaps basemap tilesets are Produced Works of OSM under ODbL and may be used commercially with attribution and share-alike compliance. Code is BSD-3. Forks or tile APIs must use a different name than "Protomaps". The hosted API is free for non-commercial use; commercial use requires GitHub Sponsorship, with a soft cap of ~1M tile requests/month. — [Protomaps Terms](https://protomaps.com/terms); [Protomaps API](https://protomaps.com/api); [Protomaps FAQ](https://protomaps.com/faq)
- OpenFreeMap: MIT-licensed code, OSM data, free "as-is" service. Attribution to OpenFreeMap itself is optional. No explicit commercial-use clause was found. — [OpenFreeMap](https://openfreemap.org); [OpenFreeMap ToS](https://openfreemap.org/tos/)
- NAIP: free public-domain orthoimagery (GeoTIFF via EarthExplorer, JP2 via National Map Downloader). The USGS Imagery Only service is a Web Mercator 256-px tile cache with `exportTilesAllowed: true`. The copyright credit is USDA/USGS. Alaska 10 m data is license-restricted. — [USGS NAIP Imagery Index](https://index.nationalmap.gov/arcgis/rest/services/USGSNAIPImageryIndex/MapServer/info/iteminfo); [USGS Imagery Only MapServer](https://basemap.nationalmap.gov/arcgis/rest/services/USGSImageryOnly/MapServer?f=pjson); [USGS NAIP ImageServer](https://imagery.nationalmap.gov/arcgis/rest/services/USGSNAIPImagery/ImageServer)
- **[unverified]** Mapbox GL JS v2+ is under a proprietary license and Mapbox tiles bar offline caching beyond its SDK terms. The Esri basemap ToS ties use to ArcGIS accounts/location-platform keys and limits offline export. Sentinel-2 data is free and open under Copernicus terms with attribution. NAIP resolution is 0.6–1 m with a ~2–3-year refresh cycle per state.

### Inferences
- Default online basemap for the dashboard: self-hosted Protomaps PMTiles (US extract, ~tens of GB **[unverified size]**) on object storage/CDN, styled with `@protomaps/basemaps` styles. Show OSM attribution. Use OpenFreeMap only as a dev or fallback source.
- Offline phone packs: territory extract of the same PMTiles. Add NAIP raster tiles per territory only at z≤16–17, because raster packs get large.
- An Esri basemap is acceptable only inside the customer's own ArcGIS context, not baked into Birdseye.

### Gaps
- Current Mapbox and Esri basemap terms were not fetched.
- US Protomaps extract size and build time were not measured.
- OpenFreeMap commercial/SLA posture: email info@openfreemap.org.

---

## 6. Import tooling: GDAL/ogr2ogr, osmium for OSM power data, per-customer schema mapping; critical-load data after HIFLD Open

### Takeaway
GDAL/ogr2ogr is the universal ingest path (GeoJSON, Shapefile, CSV, File GDB, ArcGIS REST). Load into per-tenant staging tables, then run a declarative per-customer field-mapping step into the canonical substation→feeder→span→pole model. For OSM seeding, filter a Geofabrik US-state PBF with `osmium tags-filter` for `power=*`. For critical loads, HIFLD Open layers now survive only as mirrors (DataLumos, Data Rescue Project, NASA NCCS, Rearc). OSM `amenity=hospital|fire_station|police`, `man_made=wastewater_plant|water_works` and `amenity=prison` can be a supplementary source.

### Cited Findings
- HIFLD Open archived copies:
  - DataLumos hosts Fire/EMS Stations as GeoJSON and Shapefile (files dated Oct 23, 2025). — [DataLumos project 239161](https://www.datalumos.org/datalumos/project/239161)
  - Data Rescue Project lists HIFLD Open Hospitals (last modified 2025-11-09) and Fire/EMS. — [Data Rescue: Hospitals](https://portal.datarescueproject.org/datasets/hifld-open-hospitals/); [Data Rescue: Fire/EMS](https://portal.datarescueproject.org/datasets/hifld-open-fire-and-emergency-medical-service-ems-stations/)
  - Rearc publishes HIFLD hospitals (GeoJSON/CSV, free on AWS). — [rearc-data/hospitals-hifld](https://github.com/rearc-data/hospitals-hifld)
  - NASA NCCS mirrors HIFLD Open emergency_services and public_health as ArcGIS REST services. The fire stations layer is a 2019 partial dataset. — [NCCS emergency_services](https://maps.nccs.nasa.gov/mapping/rest/services/hifld_open/emergency_services/FeatureServer); [NCCS public_health](https://maps.nccs.nasa.gov/mapping/rest/services/hifld_open/public_health/FeatureServer)
  - Commentary on the HIFLD Open shutdown. — [Project Geospatial](https://projectgeospatial.squarespace.com/geospatial-frontiers/the-rise-power-and-uncertain-future-of-americas-open-infrastructure-data)
- The OSM wiki tracks HIFLD comparisons for emergency and public-health tagging. — [OSM wiki HIFLD/Emergency](https://wiki.openstreetmap.org/wiki/HIFLD/Emergency); [OSM wiki HIFLD/Public Health](https://wiki.openstreetmap.org/wiki/HIFLD/Public_Health)
- Planetiler and Protomaps can take Geofabrik extracts via `--area=` or `--osm-path`. — [Protomaps build docs](https://docs.protomaps.com/basemaps/build)
- **[unverified]** Commands:
  - `osmium tags-filter us-latest.osm.pbf nwr/power=line,minor_line,pole,tower,substation,transformer -o power.pbf`, then `ogr2ogr -f PostgreSQL PG:... power.pbf`. The GDAL OSM driver needs a custom `osmconf.ini` to keep `power`, `voltage`, `operator` and `ref` tags.
  - OSM distribution coverage (`power=minor_line`/`pole`) is sparse in most rural co-op territories, while transmission (`power=line`/`tower`/`substation`) is good.
  - GDAL's OpenFileGDB driver reads (and since GDAL 3.6, writes) File GDB without the Esri SDK.

### Inferences
- **Schema mapping design:**
  1. `ogr2ogr` raw import into `staging_<tenant>_<upload>` with the original columns.
  2. A saved **mapping profile** per tenant (JSON: source layer → target entity, column → field, value maps such as phase codes and voltage, ID keys, parent-link rules like `feeder_id` or spatial snap pole↔span) that is re-applied on every re-import.
  3. Validation report (orphans, duplicate IDs, unsnapped spans).
  4. Upsert on a stable external ID.
- **Inferring the hierarchy** when the customer lacks explicit feeder IDs: a network trace from substation breakers over span connectivity (pgRouting, or recursive CTE on endpoint snapping). This is common because many co-op GIS exports have connectivity only via geometry. **[inference]**
- Prison and water/wastewater layers previously in HIFLD Open now need OSM, state agency data, or EPA (SDWIS/FRS) sources. **[unverified]**
- Most valuable "critical load" data comes from the utility itself: the medical-necessity/critical customer flags in CIS (NISC/Meridian). That makes CIS integration more valuable than public datasets. **[inference]**

### Gaps
- No fetched source on osmium/GDAL OSM-driver specifics or on OSM power-distribution completeness in the US.
- Replacement sources for prisons and water/wastewater facilities after HIFLD Open were not confirmed.

---

## 7. Weather: NWS API alerts, MRMS/nowCOAST radar tiles; terms and rate limits

### Takeaway
NWS `api.weather.gov` alerts are free and open for any use. They require a `User-Agent` header and have an unpublished but generous rate limit. Poll `/alerts/active?area=XX` (or by zone or point) with backoff, server-side, once per tenant region rather than per browser. Radar comes from NWS `mapservices.weather.noaa.gov` (Esri ImageServer/MapServer with WMS: base reflectivity updated every 10 min, MRMS QPE), nowCOAST GeoServer WMS, or Iowa State IEM's TMS tile cache (easiest for MapLibre raster sources).

### Cited Findings
- NWS API: a User-Agent is required, and requests without one are blocked. The rate limit is not public but "generous for typical use". Exceeding it returns an error, retryable typically within 5 s. — [NWS API documentation](https://www.weather.gov/documentation/services-web-API)
- The data is described as open and free to use for any purpose (as quoted from NWS docs by a university cookbook), which suggests ~1 req/s max. — [UA Libraries NWS cookbook](https://ua-libraries-research-data-services.github.io/UALIB_ScholarlyAPI_Cookbook/overview/nws.html)
- NWS alerts documentation. — [NWS alerts web service](https://www.weather.gov/documentation/services-web-alerts)
- NWS mapservices radar base reflectivity (time-enabled ImageServer): 4-hour moving window, CONUS/AK/HI/PR/Guam, updates every 10 min, WMS capable. Hosted on AWS and monitored 24×7. — [radar_base_reflectivity_time ImageServer](https://mapservices.weather.noaa.gov/eventdriven/rest/services/radar/radar_base_reflectivity_time/ImageServer); [NWS cloud GIS web services](https://www.weather.gov/gis/cloudgiswebservices)
- MRMS QPE is offered as an ImageServer + WMS since Nov 2023. — [NWS IDP-GIS status Nov 2023](https://www.lstsrv.ncep.noaa.gov/pipermail/ncep.list.idp-gis-status/2023-November/000120.html)
- nowCOAST v6.5.0 (Mar 2024) restored the OGC WMS and MRMS QPE mosaics. — [nowCOAST status Mar 2024](https://www.lstsrv.ncep.noaa.gov/pipermail/ncep.list.nos-nowcoast-status/2024-March/000514.html)
- Iowa Environmental Mesonet offers WMS/TMS for NEXRAD/MRMS. — [IEM OGC services](https://mesonet.agron.iastate.edu/ogc/)
- NCEP OpenGeo hosts MRMS composite layers as WMS. — [opengeo.ncep.noaa.gov](https://opengeo.ncep.noaa.gov/)

### Inferences
- Server: a poller every 60 s for `/alerts/active` filtered to tenant states/zones. Store alert polygons in PostGIS (some alerts reference zones only, so cache zone geometries from `/zones`). Intersect with feeders and patrol zones, and push to the dashboard.
- Radar: MapLibre raster source pointed at the NWS ImageServer `exportImage`/WMS (bbox-per-tile URL template) or the IEM TMS. Proxy and cache through the Birdseye server to set the User-Agent and protect against outages. IEM is a university service, so check its acceptable-use terms before heavy commercial use. **[unverified]**
- Weather is online-only for phones. Don't bundle radar into offline packs.

### Gaps
- Formal NWS API terms page text and the IEM commercial-use policy were not fetched.
- The claim "≤1 alerts request per 30 s" is from a weak source and unconfirmed.

---

## 8. Webhook design norms (Standard Webhooks, HMAC, retries) and inbound outage-event patterns

### Takeaway
Adopt the **Standard Webhooks** spec verbatim for outbound webhooks. It defines `webhook-id`/`webhook-timestamp`/`webhook-signature` headers, `v1` HMAC-SHA256 over `id.timestamp.body` with a `whsec_` secret, a 5-minute replay tolerance, multi-signature rotation, and a ~3-day exponential retry schedule. Libraries exist, so receivers can verify with off-the-shelf code. Inbound OMS events should be accepted through (a) the same Standard Webhooks format, (b) a MultiSpeak SOAP adapter, and (c) a polling adapter for OMSs that only expose pull APIs. Make all three idempotent on the source event ID.

### Cited Findings
- **Headers:** `webhook-id`, `webhook-timestamp` (Unix seconds), `webhook-signature`. The signature header can carry multiple space-delimited signatures for zero-downtime key rotation. — [Standard Webhooks spec](https://raw.githubusercontent.com/standard-webhooks/standard-webhooks/main/spec/standard-webhooks.md)
- **Signing:**
  - Symmetric `v1` = HMAC-SHA256 over `msg_id.timestamp.payload`, with a 24–64-byte secret prefixed `whsec_`.
  - Asymmetric `v2a` = ed25519 over the SHA-256 of `endpoint_id.msg_id.timestamp.payload`. `v1a` is deprecated.
  - Use constant-time comparison and a timestamp tolerance check.

  — [Standard Webhooks spec](https://raw.githubusercontent.com/standard-webhooks/standard-webhooks/main/spec/standard-webhooks.md). A 300 s tolerance is recommended. — [Hookdeck changelog](https://hookdeck.com/changelog/standard-webhooks)
- **Payload:** `type` (dot-delimited, e.g. `contact.created`), `timestamp` (ISO 8601 event time), and `data`. Thin payloads (IDs only) vs full payloads are both acceptable, and can be mixed. — [spec](https://raw.githubusercontent.com/standard-webhooks/standard-webhooks/main/spec/standard-webhooks.md)
- **Retries:** exponential backoff with jitter over multiple days. Example schedule: immediately, 5 s, 5 min, 30 min, 2 h, 5 h, 10 h, 14 h, 20 h, 24 h (~75 h total). — [spec](https://raw.githubusercontent.com/standard-webhooks/standard-webhooks/main/spec/standard-webhooks.md)
- **Timeouts and status handling:**
  - Request timeout 15–30 s, and any 2xx counts as success.
  - `410 Gone` disables the endpoint.
  - Do not follow 3xx.
  - Throttle on 429/502/504.
  - On long-term failure, notify the consumer out-of-band and disable.
  - Receivers deduplicate on `webhook-id`.

  — [spec](https://raw.githubusercontent.com/standard-webhooks/standard-webhooks/main/spec/standard-webhooks.md)
- OWASP Webhook Security Cheat Sheet covers HMAC, replay and SSRF guidance for senders. — [OWASP](https://cheatsheetseries.owasp.org/cheatsheets/Webhook_Security_Cheat_Sheet.html)

### Inferences
- **Outbound event types:** `damage_report.created|updated`, `fault.created|cleared`, `work_order.created|updated|completed`, `patrol_zone.assigned`, `storm.opened|closed`, and `export.ready`. Default to thin payloads plus a fetch URL. Utility security teams prefer that because it limits data in transit.
- **Implementation:**
  - A Postgres outbox table and a worker with the retry schedule (no extra infrastructure for two developers).
  - Per-endpoint secrets with rotation.
  - SSRF protection: block private IPs unless explicitly allowed for on-prem customers.
  - A delivery log UI.
  - Managed alternatives (Svix, Hookdeck Outpost) implement the same spec. **[pricing not researched]**
- **Inbound OMS events:**
  - Upsert keyed on `(source_system, source_event_id)` and store raw payloads.
  - Handle out-of-order delivery with `event_time` or a version number.
  - Many co-op OMSs are on-prem behind firewalls. Expect either a small **on-prem connector agent** that polls the OMS (MultiSpeak `GetActiveOutages`) and pushes outbound over HTTPS, or inbound SOAP notifications through a VPN. **[inference]**

### Gaps
- No sources found on how specific OMS vendors (NISC, Milsoft, Survalent) emit modern REST webhooks, if at all.

---

## 9. Storm summary / regulatory reporting: FEMA PA damage inventory, state PUC storm reports, DOE/OE-417 — required data fields

### Takeaway
Three reporting audiences need overlapping fields:
- **DOE-417** (federal, emergency incident; formerly OE-417): event type and time, area affected (county/state), customers affected, demand lost (MW), assets impacted, and estimated restoration.
- **FEMA Public Assistance** (co-ops and munis are eligible applicants; investor-owned utilities generally are not — **[unverified]**, from background knowledge; check against PAPPG v5): a **Damage Inventory** spreadsheet per damaged site with location/GPS, category of work (Category F: Utilities), description, cost estimate and % complete, backed by photos and inspection detail.
- **State PUC storm reports:** customers interrupted over time, restoration curve, storm duration and restoration days, crews and mutual aid, costs, and communications.

Birdseye's storm summary should capture per-asset damage with GPS, photos, labor/equipment/materials, and timestamps so all three can be generated.

### Cited Findings
- DOE-417 (renamed from OE-417) fields include:
  - Estimated number of customers affected (with Zero/Unknown options)
  - Estimated restoration date for all affected customers who can receive power
  - Geographic area(s) affected (county, state)
  - Estimated demand involved (peak MW)
  - Name of assets impacted
  - Submission types: Emergency Alert, Normal Report, System Report, Update

  — [DOE-417 form (PNNL)](https://doe417.pnnl.gov/files/DOE-417_Form.pdf); [DOE-417 instructions](https://doe417.pnnl.gov/files/DOE417_Form_Instructions.pdf); [OE-417 online form](https://www.oe.netl.doe.gov/OE417/Form/Home.aspx); [OE-417 FAQ](https://www.oe.netl.doe.gov/oe417/Faq.aspx)
- A 2026 Federal Register notice proposes a three-year extension of DOE-417 with changes that clarify reporting criteria and entity types. — [Federal Register 2026-24504](https://public-inspection.federalregister.gov/2026-24504.pdf) (not read in full)
- ORNL (Feb 2024) notes that OE-417 "Demand Loss" and "Number of customers affected" are often incomplete. — [ORNL Pub211176](https://info.ornl.gov/sites/publications/Files/Pub211176.pdf)
- FEMA PA Damage Inventory:
  - It is an Excel template from Grants Portal that allows multiple damages at once. Some columns, such as Category of Work, are drop-downs. — [FEMA IS-1002 "Filling the Template"](https://emilms.fema.gov/is_1002/groups/636.html); [Maine EMA Applicant Quick Guide – Developing a Damage Inventory](https://www.maine.gov/mema/sites/maine.gov.mema/files/inline-files/Applicant%20Quick%20Guide%20-%20Developing%20a%20Damage%20Inventory.pdf)
  - Category F (Utilities) includes power transmission and distribution, generation, substations and SCADA. — [FEMA IS-1000 Category F](https://emilms.fema.gov/is_1000/groups/165.html); [Cal OES Category F handout](https://www.caloes.ca.gov/wp-content/uploads/Recovery/Documents/Cal-OES-406-Mitigation-Handout_Category-F_Utilities-1.pdf)
  - Kentucky's Category F site-inspection form records facility purpose (incl. power T&D, SCADA), damaged component, material/model/type/capacity, sketch/notes, hazmat presence, GPS coordinates and physical address. — [KYEM Cat F](https://kyem.ky.gov/recovery/Documents/Cat%20F%20-%20Utilties.pdf)
  - Maine also asks whether work is DEP-permitted and for materials and amounts used. — [Maine EMA Form Instructions](https://maine.gov/mema/sites/maine.gov.mema/files/inline-files/Form%20Instructions.pdf)
  - The applicant must have legal responsibility for the facility. PAPPG v5 Category F pages are cited as 202–205. — [Cal OES handout](https://www.caloes.ca.gov/wp-content/uploads/Recovery/Documents/Cal-OES-406-Mitigation-Handout_Category-F_Utilities-1.pdf)
- State PUC examples:
  - **Michigan** storm data: storm type, customers interrupted, storm duration and restoration days, dollars spent, outage credits, mutual aid. Proposed restoration standards: 90% within 8 h if <10% of customers are out, otherwise 60 h (2020 AG comment, so verify the final rule). — [MPSC AG comments](https://www.michigan.gov/documents/mpsc/SQ_-_AG_Comments_702678_7.pdf); [Multi-state rules comparison](https://www.michigan.gov/documents/mpsc/Multi-State_Electric_Rules_Comparison_FINAL_670594_7.pdf)
  - **Pennsylvania** PUC post-storm reports cover preparation, staffing/mutual aid, restoration, emergency coordination and customer communications. — [PA PUC EDC Service Outage Response Reports](https://www.puc.pa.gov/filing-resources/issues-laws-regulations/edc-service-outage-response-reports/); [PA PUC Jan 2026 storm report release](https://www.puc.pa.gov/press-release/2026/puc-issues-report-on-pittsburgh-area-storm-event-to-strengthen-electric-utility-preparedness-and-resilience-across-pennsylvania-1-6-26)
  - **New Jersey** BPU staff storm reports. — [NJ BPU Isaias report](https://nj.gov/bpu/pdf/boardorders/2020/20201118/6A%20-%202020%20Tropical%20Storm%20Isaias%20BPU%20Staff%20Report.pdf)
  - **Wisconsin** PSC 113.0603. — [Wis. Admin. Code PSC 113.0603](https://docs.legis.wisconsin.gov/document/administrativecode/PSC%20113.0603(2))
  - **Oregon** OAR 860-023-0081..0161. — [Oregon PUC reliability](https://www.oregon.gov/puc/safety/pages/reliability-resilience.aspx)

### Inferences
- Most state PUCs regulate only IOUs for storm reporting. Many co-ops and munis are exempt or lightly regulated, depending on the state. **[unverified, varies by state]** For the first buyers, **FEMA PA documentation and DOE-417 matter more than PUC reports**, and FEMA PA reimbursement is a strong value proposition: co-ops and munis are PA-eligible.
- The data model should therefore capture, per damage record:
  - asset ID and type
  - GPS and address/county
  - damage component and quantity (poles broken, spans down, transformers)
  - material/size/class
  - photos with timestamps
  - repair work order, with labor hours (crew members, equipment hours) and materials used
  - cost
  - date found and date repaired

  Per storm, it should capture the customers-out time series (from OMS), peak customers out, counties affected, MW lost, mutual-aid crews, and restoration ETA history.
- Exports to build: a FEMA damage inventory CSV/XLSX matching template columns, a DOE-417 prefill summary, and a PUC-style storm narrative PDF with restoration curve and maps.

### Gaps
- The exact column list of the current FEMA Grants Portal damage inventory template was not retrieved (needs Grants Portal or PAPPG v5).
- DOE-417 2026 revision field changes were not read.
- Which states require storm reports from co-ops and munis specifically was not surveyed.

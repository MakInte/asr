# 33–34. Public data layers and weather overlay

Desk research for feature ideas 33 (weather overlay) and 34 (public data layers) in `docs/feature-list.md`. It also covers the Part 1 rows "Critical-load overlays" (section G) and "Snap to mapped assets" (section F). It settles the HIFLD status that `docs/android-research/05-geo-resolution-and-ai.md` §3.5 and §8 left unverified. Checked 2026-12-14. US sources only.

Markers: **[V]** means confirmed in the linked primary source. **[U]** means unverified, inferred, or only from a secondary source.

## Summary

- **HIFLD Open is gone.** DHS shut it down in August 2025 **[V]** ([HSDL](https://www.hsdl.org/hifld/), [FGDC](https://www.fgdc.gov/organization/working-groups-subcommittees/hifld/index_html)). HIFLD Secure is still running, but it needs a GII account and an approved Data Use Agreement **[V]** ([HSDL](https://www.hsdl.org/hifld/)). That is not something we can resell as map tiles. Only frozen copies of the August 2025 snapshot remain public.
- **No live, open, national substation layer exists from the US government.** EIA says "EIA and HIFLD do not publish the location of electric substations" **[V]** ([EIA FAQ 567](https://www.eia.gov/tools/faqs/faq.php?id=567&t=3)). OpenStreetMap is the only open national source.
- **PHMSA NPMS pipeline data cannot be downloaded by us.** The public can only view one county at a time. GIS downloads go to government officials and operators **[V]** ([NPMS access](https://www.npms.phmsa.dot.gov/DataMayAccess.aspx)). Positional accuracy is only ±500 ft **[V]** ([NPMS data](https://www.npms.phmsa.dot.gov/PipelineData.aspx)).
- **OSM is the backbone for the pilot.** It covers transmission lines, substations, towers and critical-load sites well. It covers distribution poles and lines poorly (roughly 3% of US distribution mileage, see §3). Its ODbL licence lets us serve map tiles. If we keep OSM tables separate from customer data, share-alike stays limited to the OSM part.
- **Federal public-domain layers fill the gaps.** Use EIA-860M for power plants (monthly), NCES EDGE for schools (yearly), and USGS National Structures for fire stations, hospitals and prisons. CMS hospital data has no coordinates, so we only use it for its attributes.
- **Weather is easy and free.** NWS alerts come from `api.weather.gov` (needs a User-Agent, public domain). nowCOAST serves an MRMS radar mosaic over WMS, updated about every 4 minutes. The Iowa Environmental Mesonet (IEM) is a public-domain fallback.
- **Recommendation:** a nightly job loads OSM state extracts plus the federal layers into PostGIS, one table per source. HIFLD transmission lines and prison boundaries go in once, as a frozen archive with a visible "as of Aug 2025" label. Weather is a live passthrough plus a 2-minute alert poller, not a nightly import. Avoid NPMS, HIFLD Secure, Esri-mirrored copies and the public Overpass API in production.

## 1. Dataset table

One row per dataset. "Redistribute as tiles?" asks whether a commercial SaaS can show it to paying customers as map tiles.

| Dataset | Access (URL / API) | Licence and terms | Update cadence | Format | Verdict |
|---|---|---|---|---|---|
| **HIFLD Open** (all layers) | Shut down August 2025 **[V]** ([HSDL](https://www.hsdl.org/hifld/)). Updates stopped 26 June 2025, shutdown 26 Aug 2025 **[U]** ([Project Geospatial](https://projectgeospatial.org/geospatial-frontiers/the-rise-power-and-uncertain-future-of-americas-open-infrastructure-data)) | Was described as public-domain data **[U]** (same source) | None. Frozen | — | **Dead. Do not link to it.** |
| **HIFLD Secure** (DHS GII) | GII account, profile and approved DUA **[V]** ([HSDL](https://www.hsdl.org/hifld/)). Limited to DHS partners and homeland-security missions **[U]** ([At These Coordinates](https://atcoordinates.info/2025/08/08/hifld-open-gis-portal-shuts-down-aug-26-2025/)) | Holds commercially licensed and CUI data **[V]** (HSDL) | Unknown | Esri services | **Avoid.** We would not qualify, and redistribution is not allowed. |
| **HIFLD transmission lines** (archive copy) | Data Rescue Project → DataLumos project 240591 **[V]** ([DRP portal](https://portal.datarescueproject.org/datasets/hifld-open-transmission-lines/), [DataLumos](https://www.datalumos.org/datalumos/project/240591/version/V1/view)). Also in HIFLD Next (GeoParquet, PMTiles) **[V]** ([hifld.publicenvirodata.org](https://hifld.publicenvirodata.org/)) and HSDL **[V]** ([HSDL](https://www.hsdl.org/hifld/)) | No licence stated on the DRP page or HIFLD Next **[V]**. US-government origin, so probably public domain, but the original sources varied **[U]** | Frozen at the Aug 2025 snapshot **[V]** (DRP). Esri's mirror says "Last Data Update: 09/30/2024" and "archived" **[V]** ([ArcGIS item](https://www.arcgis.com/home/item.html?id=d4090758322c4d32a4cd002ffaa0aa12)) | Shapefile / GeoJSON, 69–765 kV **[V]** (DRP) | **One-time import, labelled "frozen".** Use it to cross-check OSM voltages. |
| **HIFLD Next** (community successor) | [hifld.publicenvirodata.org](https://hifld.publicenvirodata.org/). Run by Public Environmental Data Partners and Fulton Ring **[V]** ([DRP post, 2026-03-17](https://www.datarescueproject.org/hifld-next/)) | No licence text **[V]** | 400+ layers. A third party says nearly all are the Aug 2025 snapshot, and only Hospitals was updated (v1.1.0) **[U]** ([GitHub issue](https://github.com/fulton-ring/agent-content-demos/issues/40)) | GeoParquet, PMTiles, geodatabase **[V]** | Good place to fetch archive copies. Not a live feed. |
| **EIA transmission lines** | EIA's FAQ still sends readers to HIFLD for transmission lines **[V]** ([EIA FAQ 567](https://www.eia.gov/tools/faqs/faq.php?id=567&t=3)). I found no live EIA-hosted transmission layer **[U]** | EIA content is public domain **[V]** ([EIA copyright](https://www.eia.gov/about/copyrights_reuse.php)) | — | — | **No live source. Use OSM.** |
| **Electric substations** (federal) | EIA and HIFLD do not publish them **[V]** ([EIA FAQ 567](https://www.eia.gov/tools/faqs/faq.php?id=567&t=3)). The data.gov HIFLD record is "restricted public" **[U]** ([search snippet](https://catalog.data.gov/harvest_record/637d2507-b605-499f-9387-2ff8faaa07d9/raw)). The `catalog.data.gov/dataset/electric-substations` link in research 05 is a **DC government** dataset (CC BY 4.0), not HIFLD **[V]** ([catalog.data.gov](https://catalog.data.gov/dataset/electric-substations)) | — | — | — | **None at national level. Use OSM.** |
| **EIA-860M power plants** | [eia.gov/electricity/data/eia860m](https://www.eia.gov/electricity/data/eia860m/) | Public domain. Attribution "Source: U.S. Energy Information Administration (date)" requested **[V]** ([EIA copyright](https://www.eia.gov/about/copyrights_reuse.php)) | Monthly. Latest file is October 2026, next release 23 Dec 2026 **[V]** | XLSX per month, with coordinates **[V]** ([EIA FAQ 567](https://www.eia.gov/tools/faqs/faq.php?id=567&t=3)) | **Import monthly.** Plants ≥ 1 MW. |
| **EIA natural-gas pipelines** | The layer the Energy Atlas lists points to an Esri Federal User Community service **[V]** ([ArcGIS item](https://www.arcgis.com/home/item.html?id=9833ca6c8103490b8ad145a30f0522ee)) | The EIA data is public domain, but the Esri item says "licensed under the Esri Master License Agreement" **[V]** (same item) | "Checked monthly for updates" **[V]** | Feature service | **Optional, low priority.** Only take it from an EIA-hosted download, not the Esri mirror. Small scale, so it only suits regional context. |
| **PHMSA NPMS** (pipelines) | Public Map Viewer, one county at a time **[V]** ([NPMS access](https://www.npms.phmsa.dot.gov/DataMayAccess.aspx)). Public downloads are limited to county mileage spreadsheets and HCA/USA GIS layers **[V]** ([NPMS public](https://www.npms.phmsa.dot.gov/generalpublic.aspx)) | GIS data requests are limited to the requester's jurisdiction or operation **[V]** ([viewer page](https://www.npms.phmsa.dot.gov/AboutPublicViewer.aspx)). Operators see only their own pipes **[V]** | Operators submit yearly: gas by 15 March, liquids by 15 June, as of 31 Dec of the prior year **[V]** ([NPMS data](https://www.npms.phmsa.dot.gov/PipelineData.aspx)) | Viewer only. Shown down to about 1:24,000 **[V]** | **Avoid.** Accuracy ±500 ft **[V]**. No distribution or gas gathering lines **[V]**. Link out to the viewer instead. |
| **OSM `power=*`** | [Geofabrik US extracts](https://download.geofabrik.de/north-america/us.html): `us-latest.osm.pbf` is 11.5 GB, and states run 3 MB–1.2 GB **[V]** | ODbL 1.0 **[V]** (Geofabrik). Tiles are a Produced Work. Separate layers form a Collective Database (§3) | Daily, with `.osc.gz` diffs **[V]** (Geofabrik) | `.osm.pbf` (GeoPackage for most states) **[V]** | **Import nightly.** This is our main asset layer. |
| **OSM Overpass (public)** | `overpass-api.de` | Guideline is about 10,000 requests and under 1 GB per day. An app whose backend is the public instance is called out as a problem case **[V]** ([Overpass commons](https://dev.overpass-api.de/overpass-doc/en/preface/commons.html)) | Minutes | JSON / XML | **Dev only.** Self-host it, or use the PostGIS import. |
| **CMS Hospital General Information** | data.cms.gov dataset `xubh-q36u`, CSV and API **[V]** ([API metadata](https://data.cms.gov/provider-data/api/1/metastore/schemas/dataset/items/xubh-q36u)) | Federal open data. No licence field in the metadata **[V]** (same) | Last modified 2026-10-26. Cadence not stated **[V]** | CSV with address and `emergency_services` but **no lat/lon** **[V]** (fields checked by API) | **Join for attributes only.** Match it to OSM / USGS points by name and address. |
| **HIFLD Hospitals** (archive) | HIFLD Next, which says it is updated to v1.1.0 **[U]** ([GitHub issue](https://github.com/fulton-ring/agent-content-demos/issues/40)) | Not stated **[U]** | Unclear **[U]** | GeoParquet | Optional cross-check. |
| **USGS National Structures** (fire/EMS, hospitals, prisons, schools) | The National Map download, ScienceBase (national FileGDB published 2024-01-30) **[U]** ([data.gov](https://catalog.data.gov/dataset/usgs-national-structures-dataset-usgs-national-map-downloadable-data-collection), [ScienceBase](https://www.sciencebase.gov/catalog/item/4f70b240e4b058caae3f8e1b)). Live service: [cartowfs.nationalmap.gov structures](https://cartowfs.nationalmap.gov/arcgis/rest/services/structures/MapServer) | USGS data, public domain **[U]** | Irregular. Volunteer-edited (TNMCorps) **[U]** | FileGDB, Shapefile **[U]** | **Import.** Best open national fire-station layer. "Fire and EMS Stations" is reported as the one migrated HIFLD layer that still answers **[U]** ([GitHub issue](https://github.com/fulton-ring/agent-content-demos/issues/40)) |
| **NCES EDGE school geocodes** | [nces.ed.gov/programs/edge/Geographic/SchoolLocations](https://nces.ed.gov/programs/edge/Geographic/SchoolLocations). `EDGE_GEOCODE_PUBLICSCH_2526.zip` and `..._PRIVATESCH_2526.zip` are listed **[V]** | US government work, public domain **[U]** | Yearly (school year) **[V]** | Shapefile / CSV in ZIP **[V]** ([data.gov 2024-25](https://catalog.data.gov/dataset/public-school-locations-2024-25)) | **Import yearly.** |
| **Prisons** | HIFLD "Prison Boundaries" is dead and has no named substitute **[U]** ([GitHub issue](https://github.com/fulton-ring/agent-content-demos/issues/40)). A FEMA copy ("Prison Boundaries RAPT", modified 2025-12-04) is on ArcGIS Online **[U]** ([item](https://www.arcgis.com/home/item.html?id=70dfcdeedf5243c29738d8c338d55e3f)). OSM `amenity=prison` | Archive: not stated. OSM: ODbL | Frozen / OSM daily | Polygons | **OSM plus the archive, one-time.** |
| **NWS alerts** | `https://api.weather.gov/alerts/active?area=XX` **[V]** ([NWS API docs](https://www.weather.gov/documentation/services-web-api)) | "Free to use for any purpose" **[V]** (same). Public domain. Do not imply NWS endorsement or use the NWS logo **[V]** ([NWS disclaimer](https://www.weather.gov/disclaimer)) | Live. `/alerts` keeps 7 days **[V]**. Response has `cache-control: max-age=4` (tested 2026-12-14) **[V]** | GeoJSON (CAP fields) **[V]** | **Use.** Poll every 1–2 min. |
| **nowCOAST radar** (MRMS mosaic) | WMS `https://nowcoast.noaa.gov/geoserver/weather_radar/ows`, layer `conus_base_reflectivity_mosaic` **[V]** (GetCapabilities, 2026-12-14) | AccessConstraints "NONE", Fees "NONE" **[V]** (same) | "Updated approximately every 4 minutes", 1 km, source MRMS **[V]** (layer abstract) | WMS PNG | **Use as a passthrough raster layer.** |
| **IEM radar tiles** | TMS `https://mesonet.agron.iastate.edu/cache/tile.py/1.0.0/nexrad-n0q-900913/{z}/{x}/{y}.png`. 5-minute cache **[V]** ([IEM OGC](https://mesonet.agron.iastate.edu/ogc/)) | Public domain. Attribution "appreciated" **[V]** ([IEM disclaimer](https://mesonet.agron.iastate.edu/disclaimer.php)) | ~5 min **[V]** | XYZ PNG | **Fallback.** University service with no SLA, so cache it through our tile proxy. |
| **MRMS raw grids** | AWS Open Data bucket `noaa-mrms-pds` (listing works) **[V]** | NOAA open data **[U]** | ~2 min **[U]** | GRIB2 | Later. Only needed for "rain rate at the report point". |

## 2. HIFLD: what happened and what replaces it

- DHS notified users on 24 June 2025 that HIFLD Open would close by 30 Sept 2025. It then moved the date forward to 26 Aug 2025 **[U]** ([Data Rescue Project](https://portal.datarescueproject.org/datasets/hifld-open-transmission-lines/), [At These Coordinates](https://atcoordinates.info/2025/08/08/hifld-open-gis-portal-shuts-down-aug-26-2025/)).
- HSDL (Naval Postgraduate School) says: "In August 2025, HIFLD Open … was shut down" **[V]** ([HSDL](https://www.hsdl.org/hifld/)).
- FGDC says "The HIFLD Open part of the program has been decommissioned." The HIFLD Subcommittee was retired in March 2026. A HIFLD Program now sits in the DHS Geospatial Management Office **[V]** ([FGDC](https://www.fgdc.gov/organization/working-groups-subcommittees/hifld/index_html)).
- DHS published a crosswalk from each layer to its source agency **[U]** (At These Coordinates). The crosswalk is archived on DataLumos (project 241367) **[U]**. I could not open it (HTTP 403). A third-party audit (Oct 2026) says all 72 HIFLD-hosted services are dead, and 45 of the 51 layers that moved to Secure have no public pointer. That group includes transmission lines and power plants **[U]** ([GitHub issue](https://github.com/fulton-ring/agent-content-demos/issues/40)).
- Copies of the archive: DataLumos (Data Rescue Project, about 415 layers) **[U]**, HSDL **[V]**, HIFLD Next **[V]**, and a PASDA HIFLD_FEMA service **[U]**.
- **What this means for us:** HIFLD transmission lines are now a frozen 2024–2025 snapshot. New lines and upgrades built after that date will be missing. OSM is edited every day. So OSM is the live layer, and HIFLD is a one-time cross-check (voltage, owner fields).

## 3. OSM: licence, extracts and US coverage

**Licence (ODbL 1.0).**
- Map tiles: "any raster image" is normally a Produced Work. The test is whether the output is "intended for the extraction of the original data". If it is, it counts as a database **[V]** ([Produced Work guideline](https://osmfoundation.org/wiki/Licence/Community_Guidelines/Produced_Work_-_Guideline)). Vector tiles are not named. Vector tiles carry the geometry, so treat them as close to a database **[U]**.
- Produced Works need the attribution "© OpenStreetMap contributors" (ODbL 4.3) **[U]** (licence text not fetched here).
- Mixing with our data: a **Collective Database** is fine "so long as the data used for a particular data type is either all OSM or all non-OSM within the same regional cut". Share-alike then only covers the OSM part **[V]** ([Collective Database guideline](https://osmfoundation.org/wiki/Licence/Community_Guidelines/Collective_Database_Guideline_Guideline), board-endorsed 17 June 2016).
- Practical rule: keep `osm_power_*` tables separate from `customer_gis_*` tables. Do not merge OSM poles and customer poles into one de-duplicated table that a customer can export. The guideline says merging with duplicates removed is "not covered", so share-alike may apply **[V]** (same page).
- Snapping a Report to an OSM pole stores an OSM ID and coordinates on our Report. That is like geocoding: single results are "insubstantial" and do not trigger share-alike. Systematic aggregation would, though **[V]** ([Geocoding guideline](https://osmfoundation.org/wiki/Licence/Community_Guidelines/Geocoding_-_Guideline), endorsed 2017-08-24).
- If a customer wants a bulk export of OSM-derived assets, it has to go out under ODbL **[U]** (inference).

**Overpass.** The public instance's guideline is about 10,000 requests and under 1 GB per day. "Setting up an app for more than just OSM mappers and relying on the public instances as backend" is the case where "only running your own instance sustainably serves your mission" **[V]** ([Overpass commons](https://dev.overpass-api.de/overpass-doc/en/preface/commons.html)). This confirms research 06: don't call public Overpass from production.

**Geofabrik.** Daily `.osm.pbf` builds with `.osc.gz` diffs. The US file is 11.5 GB. State files run from 3 MB to 1.2 GB (California) **[V]** ([Geofabrik US](https://download.geofabrik.de/north-america/us.html)).

**US coverage** (OpenInfraMap, data as of 2026-12-14) **[V]** ([OpenInfraMap US stats](https://openinframap.org/stats/area/United%20States)):

| Voltage band | Mapped length |
|---|---|
| 0–51 kV (mostly distribution) | ~268,000 km (22%) |
| 52 kV and up (transmission and subtransmission) | ~812,000 km (67%) |
| No voltage tag | ~140,000 km (11.5%) |
| Power plants | 16,338 |

- The US has about 5.5–6.3 million miles (8.9–10.1 million km) of distribution line ([DOE QER 2015](https://www.energy.gov/sites/prod/files/2015/04/f22/QER%20ch1%20final_1.pdf), [ASCE 2021](https://infrastructurereportcard.org/wp-content/uploads/2020/12/Energy-2021.pdf)). OSM therefore holds only about **3% of US distribution mileage** (268,000 km of 8.9–10.1 million km) **[U]** (my estimate from the two figures).
- Transmission is well mapped. Distribution poles and transformers are spotty and vary by county.
- This backs the weights in research 05 §3.4 (`power=line` 0.8, `minor_line` 0.3–0.5). For the US, 0.3 for `minor_line` is closer to right. A customer's utility GIS is still the real answer for "snap to pole".
- I could not get US counts for `power=pole` and `power=transformer`, because Geofabrik taginfo returned HTTP 429 **[U]**. Worldwide there are 21.5 M `power=pole` nodes **[V]** ([taginfo](https://taginfo.openstreetmap.org/tags/power=pole)).

## 4. Critical loads (section G)

| Load | Best open source | Notes |
|---|---|---|
| Hospitals | OSM `amenity=hospital` plus CMS attributes. HIFLD Next Hospitals as a cross-check | CMS has `emergency_services` and `hospital_type`, but no coordinates **[V]**. Geocode the address, or match it to OSM. |
| Schools | NCES EDGE 2025-26 public and private geocodes **[V]** | Yearly. Postsecondary files are also there **[V]**. |
| Fire / EMS stations | USGS National Structures **[U]** | Volunteer-edited, so freshness varies. Add OSM `amenity=fire_station`. |
| Prisons | OSM `amenity=prison` plus the frozen HIFLD Prison Boundaries | No live federal open layer found **[U]**. |
| Power plants | EIA-860M **[V]** | Monthly, public domain. |
| Substations | OSM `power=substation` | No federal open source **[V]**. Substation locations are security-sensitive **[V]** ([CISA spotlight](https://www.cisa.gov/sites/default/files/2023-02/Sector%20Spotlight%20Electricity%20Substation%20Physical%20Security_508.pdf)). Show them only to authenticated tenant users and never on a public share link. |

Medical-baseline and life-support customers are the critical loads that matter most to a utility. They are in no public dataset. They only come from the customer's CIS, so treat that as a customer-GIS `DataSource` later **[U]**.

## 5. Weather (idea 33)

- **Alerts.** Poll `GET /alerts/active?area=<state>` every 1–2 min per tenant state. The `User-Agent` must name the app and give a contact, e.g. `(ourapp.example, ops@ourapp.example)` **[V]** ([NWS API](https://www.weather.gov/documentation/services-web-api)). The exact rate limit is not published. Requests over it get an error that clears in about 5 s **[V]** (same).
- Many alerts have `geometry: null` and only list `affectedZones` (verified on a live TX response, 2026-12-14) **[V]**. Cache the zone polygons (`/zones/forecast/{id}` and `/zones/county/{id}`) in PostGIS, and join to them **[U]**. The zone endpoints were not checked here.
- **Radar.** Proxy the nowCOAST WMS (`conus_base_reflectivity_mosaic`, about 4 min, 1 km, MRMS) into MapLibre as a raster source. Cache it for 2–4 minutes in our tile proxy **[V]** (abstract). IEM `nexrad-n0q` TMS is the fallback **[V]**.
- **Conditions on each Report.** At report time, call `/points/{lat},{lon}` to get the grid and nearest stations. Then fetch `/stations/{id}/observations/latest` (wind, gusts, precipitation) and store a snapshot on the Report. Cache `/points` results by grid cell, as the docs suggest **[V]** ([NWS API](https://www.weather.gov/documentation/services-web-api)). This uses about one call per Report, well under any rate limit **[U]**.
- **Terms.** NWS content is public domain. We must not alter it and present it as official, and we must not use the NWS logo to imply endorsement **[V]** ([NWS disclaimer](https://www.weather.gov/disclaimer)). Show the alert text unedited, with "Source: NWS".
- Esri "USA Short-Term Weather Warnings" also exists, but it is under the Esri Master License Agreement. Skip it.

## 6. Recommendation for the pilot

**Import into PostGIS** (schema `ref`, one table per source, each row tagged `source`, `source_version`, `fetched_at`, `licence`):

| Job | Cadence | What it loads | How |
|---|---|---|---|
| `osm_refresh` | Nightly | Per tenant state: `power=line, minor_line, cable, tower, pole, portal, substation, transformer, plant, generator`; `amenity=hospital, clinic, fire_station, police, prison, school`; `emergency=*` | Download the state `.osm.pbf` from Geofabrik (or apply daily `.osc.gz` with `osmium`/`pyosmium`). Filter with `osmium tags-filter`. Load with `osm2pgsql --output=flex` into `ref.osm_*`. Swap tables in one transaction. |
| `eia860m` | Monthly (check nightly for a new file) | Power plants ≥ 1 MW | Download the XLSX, parse lat/lon, upsert by plant ID. |
| `nces_edge` | Yearly (check monthly) | Public, private and postsecondary schools | ZIP → shapefile → `ogr2ogr`. |
| `usgs_structures` | Quarterly | Fire/EMS, hospitals, prisons | National FileGDB → `ogr2ogr` with a feature-type filter. |
| `cms_hospitals` | Monthly | Hospital attributes | CSV → join to OSM/USGS points by normalised name + ZIP code. Keep unmatched rows in a review queue. |
| `hifld_archive` | **Once** | Transmission lines (69–765 kV), Prison Boundaries | From HIFLD Next GeoParquet or DataLumos. Label it `as_of=2025-08` in the UI. Never present it as current. |
| `nws_alerts` | Every 1–2 min (worker, not nightly) | Active alerts for tenant states plus zone polygons | Poll the API with a User-Agent and keep the `Last-Modified`/ETag. Upsert by alert `id`, and expire by `expires`/`ends`. |
| radar | Live | — | Tile proxy in front of nowCOAST WMS, IEM as fallback. Nothing stored. |

Serve all of these as vector tiles (e.g. `pg_tileserv`/Martin, or a nightly PMTiles build), with "© OpenStreetMap contributors" and "Source: EIA / NCES / USGS / NWS" in the attribution. Keep OSM and customer GIS in separate tables and layers (§3).

**Avoid:**
- PHMSA NPMS. It has no download for us, ±500 ft accuracy, and the county-at-a-time viewer is not meant for scraping. A "View pipelines in NPMS" link-out is fine.
- HIFLD Secure. We don't qualify, and redistribution is not allowed.
- Esri Federal User Community mirrors (Esri MLA terms). Take the agency original instead.
- The public Overpass API in production. Keep it for dev and ad-hoc queries.
- Treating OSM `minor_line`/`pole` as complete for the US. Show a coverage note, and keep the missing-data term from 05 §3.4.
- Showing substations on public or unauthenticated views.

## 7. Open points

- The DHS crosswalk (DataLumos 241367) could not be read (HTTP 403). It might list a live agency source for a layer I marked "dead" **[U]**.
- HIFLD Next has no licence text. Ask `hello@publicenvirodata.org` before relying on it commercially. The fallback is the DataLumos copy, which comes from US-government originals **[U]**.
- USGS National Structures freshness and the exact feature-class names were not checked against the data model page **[U]**.
- US OSM pole and transformer counts are still to be measured from a Geofabrik extract (`osmium tags-count`). Measure them per pilot county, against the customer's GIS if one is available.

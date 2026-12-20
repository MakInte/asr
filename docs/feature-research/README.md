# Feature research

2026-12-14. Desk research for the ideas in [feature-list.md](../feature-list.md) Part 2 that the list says need research before they are built or promised. Each note puts its verdict first, cites a source for each claim, and marks claims [V] (checked against a primary source) or [U] (not confirmed). Legal findings are written as questions for counsel, to feed gate G5.0. None of this is legal advice.

| Idea | Note | Verdict |
|---|---|---|
| 2, 15 | [02-15-photo-attach-and-redaction.md](02-15-photo-attach-and-redaction.md) | **In the pilot, minimal.** In-app capture, at most 5 photos per Session, EXIF stripped, encrypted with the Session key, no face or plate detection. Redaction is a display and export filter that never masks the Report's location. The manifest change is additive (`photos[]`, a `photo` event); add the fields before G5.0 closes. |
| 10 | [10-lone-worker-safety.md](10-lone-worker-safety.md) | **Out of the pilot.** No OSHA rule requires it, commercial products already exist, and it breaks three current rules (no trail upload on its own, Pause stops location, no server-initiated action). Liability is the main risk. A minimum version is described if a customer insists; a webhook to the customer's existing lone-worker product is cheaper. |
| 12, 14 | [12-14-biometric-and-consent.md](12-14-biometric-and-consent.md) | **Neither conflicts with ADR-0001 if built as described.** Idea 12 stays outside BIPA, WA, CO and CCPA if it stores only coarse thresholds on the device and erases the enrolment audio; Texas CUBI is least certain. Idea 14 is not biometric with level and direction only; it becomes biometric if it compares voices. Ends with 16 questions for counsel. |
| 26 | [26-tamper-evident-audit-log.md](26-tamper-evident-audit-log.md) | **Garage has no Object Lock** (answers research 12, open question 4). Keep the Postgres hash chain; every hour sign and timestamp each org's chain head and write it to an AWS S3 Object Lock compliance bucket in a separate account (about $0.05 a year). |
| 33, 34 | [33-34-public-data-layers.md](33-34-public-data-layers.md) | **HIFLD Open shut down in August 2025** and PHMSA NPMS can't be redistributed. OSM state extracts are the main source for power assets; EIA, NCES, USGS and CMS for critical loads; NWS alerts and nowCOAST radar for weather. |
| 42 | [42-ios-app.md](42-ios-app.md) | **Feasible, with a weaker promise than Android.** The mic keeps listening in the background once started in the foreground, and iOS itself forbids background start. After a call, Siri or a crash, the worker must tap to resume. App Review and battery need device tests. |

## Not covered here

- The STT bake-off (research 06) and Porcupine vs sherpa-onnx need real field audio and phones (M1 data).
- Which integration the pilot customer runs (ideas 30 and 31) is a customer question, not desk research.

## Follow-ups the research raised

- ADR-0001 would benefit from a one-line definition of "speaker identification" (12-14 note, §ADR-0001).
- The legacy `vrec` server loads a WeSpeaker speaker model (`legacy/*/server/vrec/models.py`). It must not reach the pilot server.
- Research 05 cites a `catalog.data.gov` substations dataset as HIFLD; it is a Washington, DC dataset.
- Docs 09 and 11 disagree on the audit anchor cadence (nightly vs hourly) and the append mechanism; the 26 note picks hourly and leaves the mechanism open.

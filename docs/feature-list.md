# Feature list

2026-12-11. Everything the field-voice product does or could do, grouped by area. Terms follow [GLOSSARY.md](../GLOSSARY.md). Scope follows [ADR-0001](adr/0001-us-only-english-pilot.md): US only, US English only, no speaker identification.

**Status key**

| Mark | Meaning |
|---|---|
| ✅ | Built (a commit on `android-app` lands it) |
| 📋 | Planned in [13-implementation-plan.md](android-research/13-implementation-plan.md) (ticket in brackets) |
| 🔭 | Planned as scope only, or named in the research but not ticketed |
| 💡 | New idea, not in any plan yet |

---

## Part 1 — The feature list

### A. Shift and capture (phone)

| Feature | Status |
|---|---|
| Visible "Start shift" / "Stop shift"; listening never starts from the background, at boot or remotely | ✅ T1.7, 📋 T2.7 |
| Foreground service (`microphone\|location`) with an ongoing notification and Stop action | ✅ T1.7 |
| Record from an app button or a notification action | ✅ T1.7 |
| 16 kHz mono capture (`VOICE_RECOGNITION`), one `AudioRecord` per audio epoch, with clock anchors | ✅ T1.3 |
| RAM-only pre-roll ring buffer (8.19 s ring, at most 2 s ever saved, 0.5 s by default) | ✅ T1.2 |
| Zero-run, route-change and silencing detection | ✅ T1.3 |
| 30 s FLAC chunks with crash recovery (MediaCodec backend, encoder self-test) | ✅ T1.4 |
| Session package on disk: manifest, chunks, `events.jsonl`, trail slice; idempotent sealer | ✅ T1.6 |
| Full state machine: Off / IdleListening / Recording / Finalizing / Paused, table-driven | 📋 T2.1 |
| Recording length cap (5 min default, 15 min compiled maximum) | 📋 T2.1 |
| Wake phrase starts a Session, with pre-roll | 📋 T3.2 |
| Layered stop: end phrase + short silence, silence timeout with warning tone, length cap, button | 📋 T3.3 |
| Earcons and haptics for start, stop, confirm, error | 📋 T3.4 |
| Interruptions: phone call, other app taking the mic, headset unplugged | 📋 T3.5 |
| Earbud mic option (opens SCO on trigger, tags the route in the manifest) | 📋 T1.8 [HW] |
| Headset media-button trigger (off until the security test passes) | 🔭 M5 |
| Process death, reboot and airplane-mode recovery | 📋 T2.9 |

### B. Wake word and end word

| Feature | Status |
|---|---|
| Pluggable keyword engine (`wakeword-api`) | ✅ T1.9 |
| sherpa-onnx keyword spotter that logs detections only (timestamp, keyword, score), never audio | ✅ T1.9 |
| Host replay of WAV fixtures, with a false-accepts-per-hour report | ✅ T1.9 |
| Keyword sets per Tool (wake, end, "urgent", "confirm", "cancel", "change") | 📋 T3.1 |
| Silero VAD for end-of-speech | 📋 T3.3 |
| Fixture replay suite as a release gate | 📋 T3.7 |
| Porcupine as an alternative engine, chosen from M1 data | 🔭 M1 review |

### C. Context logged with each Session

| Feature | Status |
|---|---|
| Rolling location trail with odometer, Douglas–Peucker thinning, boot-boundary slicing | ✅ T1.5 |
| 30–60 s fixes while idle, 1 Hz while recording; keeps max(90 min, 50 km) | ✅ T1.5 |
| Time anchors so audio, trail and events share one monotonic clock | ✅ T1.1 |
| Trail upload in batches | 📋 T2.6 |
| Heading, speed, motion state (driving / walking / stopped) for "behind me" | 🔭 research 05 |
| Barometer and activity recognition as extra location context | 💡 |

### D. Sync and storage

| Feature | Status |
|---|---|
| Encryption at rest (Keystore → Tink keyset → key per Session), SQLCipher database | 📋 T2.2 |
| Room storage with compare-and-set Session lifecycle and migration tests | 📋 T2.3 |
| Enrolment and auth | 📋 T2.5 |
| Resumable chunk uploader, runs in the service during a shift, WorkManager as fallback | 📋 T2.6 |
| Hazard fast path: urgent Sessions upload first | 📋 T3.6 |
| Seven-day local retention until signed receipts exist | 📋 P4 |
| Signed finalize receipt, then crypto-shred of local audio | 🔭 M5 |

### E. Review and confirmation

| Feature | Status |
|---|---|
| Stub report endpoint returning canned `ReportDraft` fixtures | ✅ T4.1 |
| Confirmations and revisions endpoints (history is kept, never overwritten) | ✅ T4.1 |
| Result fetch plus FCM push | 📋 T4.2 |
| Voice review dialog: confirm, change, cancel | 📋 T4.3 |
| Text-to-speech read-back | 📋 T4.4 |
| Revision outbox that works offline | 📋 T4.5 |
| On-screen review and edit | 📋 T4.6 |
| Hands-free end-to-end flow | 📋 T4.7 |
| Batch low-stakes reviews for later; read back aloud only when unsure | 🔭 research 04 |

### F. Server and AI (separate server plan)

| Feature | Status |
|---|---|
| FastAPI, Postgres 18 + PostGIS with row-level security, Garage object store | ✅ T2.4 |
| OpenAPI v1 with a contract test that no operation can start capture | ✅ T0.7 |
| Schemas for events, trail, manifest, session-open, review bundle | ✅ T0.5 |
| Speech-to-text engine chosen from a bake-off on real earbud audio | 🔭 research 06 |
| Draft on-device transcript (sherpa-onnx), uploaded as `draft.json` | 🔭 M5 |
| Schema-constrained extraction (type, severity, distance, direction, landmarks) | 🔭 research 05 |
| Deterministic geo engine: pin, cloud with 68% / 95% regions, several candidates, or "unresolved" | 🔭 research 05 |
| "Behind me" resolved along the GPS trail, not a straight line | 🔭 research 05 |
| Snap to mapped assets (OSM, utility GIS) | 🔭 research 05 |
| Severity can be raised by the AI, never lowered | 🔭 research 01 |
| Question answering over the customer's own protocols (RAG, mandatory citations, refuses when not covered) | 🔭 research 05 |
| Optional denoised copy for human listening only; raw audio goes to STT | 🔭 research 06 |

### G. Manager dashboard (not started)

| Feature | Status |
|---|---|
| Live map of Reports with pins and uncertainty clouds | 🔭 research 04 |
| Report list with status workflow (new → acknowledged → dispatched → resolved) | 🔭 |
| Critical-load overlays (hospitals, prisons, substations) | 🔭 research 05 |
| Playback of the audio with transcript and trail | 🔭 |
| Revision history per Report | 🔭 |
| Export: CSV, GeoJSON, KML, GPX | 🔭 (existing map writers in `legacy/`) |
| Push to Esri Field Maps / ArcGIS or a work-order system | 🔭 research 01 |

### H. Security, privacy and compliance

| Feature | Status |
|---|---|
| Structural baseline: pre-roll never serialisable, no remote start | ✅ T1.2, T0.7 |
| Logging hygiene and screen policy | 📋 T2.10 |
| DPoP or mTLS, key attestation, Play Integrity as a signal | 🔭 M5 |
| Hardened upload mode (API 35+) | 🔭 M5 |
| App lock on content screens | 🔭 M5 |
| Private distribution via Managed Google Play | 🔭 M5 |
| Consent notice and location notice shown in onboarding | 🔭 gated by legal (P11) |
| Per-state all-party-consent behaviour (extra cue or disabled) | 🔭 M5 gate |
| Retention policy per organization, with automatic deletion | 🔭 |

### I. Platform and developer features

| Feature | Status |
|---|---|
| Tool configuration (trigger phrases, Report types, extra context) | 📋 08 |
| Pack on the server (Report types, spatial phrases, map data, exporters) | 🔭 |
| Claude skills: `add-spatial-conditional`, `add-report-type`, `eval-geo-resolver` | 🔭 `skills-draft/` |
| Battery bench sampler and export | 📋 T1.10 |
| Observability (end-of-speech → draft latency, queue lag, battery per shift) | 🔭 M5 |
| Samsung and Pixel battery-killer onboarding | 🔭 M5 |

---

## Part 2 — Ideas for more features

Each idea notes what it builds on and what to watch out for. Ordered roughly from cheapest and safest to biggest and riskiest within each group.

### Field worker experience

1. **Quick tags by voice.** After a Report, say "tag it: downed line, road blocked" to add structured tags without a full dialog. Builds on the Tool keyword sets (T3.1). Cheap.
2. **Photo attach.** One tap, or "take photo", attaches a picture to the open Session and stamps it with the same clock and location. Likely the single biggest gain in report quality for crews. Needs a policy for faces and licence plates (see idea 15).
3. **"Same as last" and duplicate hints.** If a Report lands within a few hundred feet of an open one, offer "add to existing" instead of creating a second one. Server-side check, one spoken yes/no.
4. **Dictated follow-ups.** "Update the last report: crew on site" appends a Revision without a new Session.
5. **Shift handoff note.** At "Stop shift", the app reads back a short summary (Reports filed, anything still unconfirmed) and offers to record a handoff note for the next crew.
6. **Glove and loud-truck modes.** Large-target UI, volume and earcon profiles for loud cabs, and an automatic "listen on the wired headset" preference when one is plugged in.
7. **Quiet mode.** Haptic-only feedback for places where beeps are unwelcome (inside a customer's property, a night call-out).
8. **Wear OS companion.** A watch tile with Start/Stop, the open-Report count, and a confirm/cancel tap for the review dialog. Avoids reaching for the phone. Large work, so after the pilot.
9. **"Where I've been" map.** A small map of the shift trail and Report pins so crews can see what they've already covered. Reuses the stored trail.
10. **Safety check-in.** If a worker is silent and stationary longer than a set time during a hazard job, prompt with an earcon, then escalate to a supervisor if there's no answer. Strong selling point, but it is a location-tracking feature, so it needs its own notice, an opt-in and legal review.

### Capture quality

11. **Noise-profile selection.** Choose gain and VAD sensitivity from a short ambient-noise probe at shift start. Test with the fixture suite before enabling.
12. **Per-device wake-word tuning.** A 30-second enrolment to adjust keyword thresholds. This is not speaker identification and keeps no voiceprint, but check with legal that it can't be read as biometric data before building.
13. **Spoken-number guard.** Read numbers, distances and units back ("fifteen feet, one five?") whenever extraction is unsure, because the research flags number accuracy as the main STT risk.
14. **Bystander-safe capture.** Detect speech that isn't from the person nearest the mic (level and direction cues only, no speaker ID) and trim or flag it for review. Lowers the all-party-consent risk.
15. **Automatic redaction.** Mask phone numbers, names and addresses of private individuals in transcripts and exports unless the Report type needs them.

### Reports and intelligence

16. **Report templates per Tool.** A utility crew gets storm-damage, pole, transformer, vegetation and wire-down templates; a construction vertical gets daily-log, delay, safety-observation and RFI templates. The questions the dialog asks come from the template.
17. **Auto-severity with explanation.** Show managers why a Report got its severity (matched phrase, nearby critical load, wire down plus road). Makes the "AI may only raise severity" rule visible.
18. **Cluster and storm view.** Group Reports that look like one event (same circuit, same tree line) into a merged incident with a count. Also feeds restoration planning.
19. **Daily digest.** An end-of-shift summary per crew and region, emailed or posted to chat, built from confirmed Reports only.
20. **Trend and recurrence.** Flag locations with repeated Reports (the same pole three times in a month). Needs history, so after the pilot.
21. **Natural-language dashboard search.** "Show wire-downs near hospitals since Tuesday." Constrain the model to a query builder over a fixed schema so it can't invent data.
22. **Offline protocol Q&A.** Cache the customer's protocols on the device so "what's the clearance for a 12 kV line?" works with no signal. Always cites the section, otherwise says "not covered".
23. **Pre-job briefing.** At shift start, read out open hazards near the day's job sites. Read-only, so it doesn't conflict with the no-remote-start rule.
24. **Voice work-order lookup.** "What's the next job?" reads from the customer's work-order system. Needs the integration first.

### Evidence and compliance

25. **Evidence pack export.** One signed zip per Report: audio, transcript, Revision history, trail, photos, hashes and the signed receipt. Useful for insurance, regulators and disputes.
26. **Tamper-evident audit log.** Hash-chain the server's audit events and anchor the head in an Object Lock bucket (research 12, open question 4).
27. **Consent receipts.** Record, per worker, which notice version they accepted and when.
28. **Retention dashboard.** For admins: what's stored, for how long, and what auto-deletes next week, with a legal-hold flag that suspends deletion.
29. **Data subject requests.** An admin tool to find, export and delete everything about one person.

### Integrations

30. **Esri ArcGIS / Field Maps writer.** First integration to build, because the research names it as what customers already run.
31. **Work-order and outage systems.** Create a ticket from a confirmed Report (ServiceNow, Maximo, a utility OMS). Provide a generic webhook first.
32. **Chat alerts.** Post hazard Reports to Slack or Teams with a map snapshot and an acknowledge button.
33. **Weather overlay.** NWS alerts and radar behind the Report map, with conditions (wind, rain) attached to each Report automatically.
34. **Public data layers.** Transmission lines and substations (HIFLD, with the availability caveat in the research), PHMSA pipelines, OSM power assets.
35. **Webhooks and an export API.** Let customers pull confirmed Reports into their own tools without a custom integration each time.

### Platform and business

36. **Second vertical: construction daily log.** Already the reason for the 15 minute cap. The first proof that the Tool/Pack split works.
37. **Admin console.** Manage Tools, keyword sets, Report types, devices, enrolment and a kill-switch for lost devices, without a developer.
38. **Fleet health.** Per-device battery use, last upload, queue depth and app version, with a "needs attention" list for supervisors.
39. **Staged keyword rollouts.** Ship a new wake-phrase set to 5% of devices first and watch false accepts and misses before wider release.
40. **Learning from corrections.** Use confirmed transcript corrections to improve domain vocabulary (equipment names, local street names). Start with a custom vocabulary list, not fine-tuning. Needs consent and a retention rule.
41. **Other locales.** Out of the pilot per ADR-0001, but keep locale as data in the keyword and TTS layers so adding Spanish later isn't a rewrite.
42. **iOS app.** Background microphone limits are much stricter on iOS, so the visible-start wake-word approach is harder. Research it separately before promising anything.

### Highest-value picks

If only a few ideas make it in, these move the pilot most for the least risk:

1. **Photo attach (2)**, because a Report with a picture is far more useful to a manager.
2. **Report templates per Tool (16)**, because it makes the second vertical a configuration change.
3. **Evidence pack export (25)** and **consent receipts (27)**, because they make the legal gate easier to pass.
4. **Spoken-number guard (13)**, because it addresses the known weak spot in the pipeline.
5. **Esri and webhook integration (30, 35)**, because adoption depends on fitting the tools customers already run.

---

## Open questions that decide scope

- Is photo attach in or out of the pilot? It touches the manifest schema, so decide before M4.
- Does the pilot customer want lone-worker safety (idea 10)? It changes the legal and notice work.
- Which integration does the first pilot customer actually use? That decides idea 30 versus 31.
- Do any ideas conflict with ADR-0001 (no speaker identification)? Ideas 12 and 14 are written to stay inside it, but legal should confirm.

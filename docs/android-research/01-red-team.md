# 01 — Red-team review of the Android field-voice product idea

Date: 2026-12-09. Input: `00-brief.md` plus a skim of `project-alpha/` and `voice-recorder/`.
Stance: skeptical on purpose. Each hole has a **severity** (Critical / High / Medium / Low), **evidence**
(with URLs where the claim is factual), and a **better alternative**. Claims marked *[unverified]* could
not be confirmed from a primary source in this pass.

---

## TL;DR

The brief describes a pipeline (wake word -> record -> denoise -> server STT -> phone review -> server AI
-> map pin / RAG answer -> library) rather than a product. The riskiest parts are not the ML. They are:

1. **Always-on listening through a Bluetooth earbud is physically and platform-hostile.** It keeps the
   HFP/SCO voice link open all day, which degrades music to call quality, drains the earbuds, and runs into
   Android 14/15 rules on microphone foreground services.
2. **Speech-derived pins for safety hazards are dangerous unless the system shows its uncertainty and
   escalates by default.** "5 miles behind me" has no well-defined answer.
3. **The "model candidate" in the brief is the wrong kind of model.** `NandhaKishorM/laya` is a text
   classification/decision engine, not a spatial or geo-reasoning model.
4. **The legal surface is large.** It covers all-party-consent recording of bystanders, employee location
   tracking, and voiceprints (BIPA/CUBI). The repo already enrols voices and names speakers, which is a
   biometric identifier under BIPA.
5. **Scope.** Utilities, construction, "anyone with busy hands", a library, Claude skills, RAG, dashboards,
   HIFLD/PHMSA overlays and Kannada-English ASR at once is several companies' worth of work.

---

## 1. Hands-free wake word / end word in real field conditions

### 1.1 Wake-word listening through earbuds keeps a voice call open all day — **Critical**
- **Evidence.** A classic Bluetooth earbud mic only works over HFP, using the CVSD (8 kHz) or mSBC (16 kHz)
  codecs. Android's docs say Bluetooth classic lowers audio quality whenever the Bluetooth mic is in use
  ([Android BLE Audio overview](https://developer.android.com/develop/connectivity/bluetooth/ble-audio/overview);
  [Microchip HFP codecs](https://onlinedocs.microchip.com/oxy/GUID-8A8101C4-6FEF-463A-8D5E-D83C5A884302-en-US-1/GUID-CDCE1885-DC15-4484-9C65-C0AF1EB8B14E.html)).
  Microsoft describes headset audio with the mic active as "closer to an AM radio"
  ([Windows LE Audio blog](https://techcommunity.microsoft.com/blog/windowsosplatform/cutting-the-wire-wethout-cutting-the-audio-quality/4447942)).
  Routing the mic means calling `setCommunicationDevice()`, which switches the headset from A2DP to SCO
  ([Android Audio Manager guide](https://developer.android.com/develop/connectivity/bluetooth/ble-audio/audio-manager);
  [AOSP SCO management](https://source.android.com/docs/core/audio/sco-audio-mgmt)).
  So a continuously listening wake word on the earbud mic means the user's music and podcasts are in "phone
  call mode" for the whole shift. The earbud battery drain from a permanent SCO link is plausible but was not
  measured here *[unverified]*.
- **Better.** Make the **headset/phone button the primary trigger** and the wake word optional:
  - Microsoft Teams Walkie Talkie already does push/toggle-to-talk from the play/pause or answer button on
    ordinary wired headsets ([Microsoft Learn](https://learn.microsoft.com/MicrosoftTeams/walkie-talkie);
    [setup guide](https://support.microsoft.com/en-us/teams/calling/set-up-and-use-a-wired-headset-with-walkie-talkie-in-teams)).
  - Rugged phones (Samsung XCover, Sonim, Kyocera) expose programmable PTT keys
    ([Samsung](https://insights.samsung.com/?p=17703)).
  - If a wake word is used, run it on the **phone's own mic** (no SCO). Open SCO only after the trigger,
    accepting roughly 300–1000 ms of route-switch latency *[unverified figure]*, and pre-roll from a ring
    buffer.
  - Test LE Audio (LC3, up to 32 kHz capture) headsets as a later premium path.

### 1.2 Android will not let you start (or restart) listening from the background — **High**
- **Evidence.** On Android 14+, a microphone-type foreground service cannot be created while the app is in
  the background, even if the app qualifies for a background-start exemption
  ([FGS background-start restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start);
  [FGS types](https://developer.android.com/develop/background-work/services/fgs/service-types)).
  Android 15 also stops `BOOT_COMPLETED` receivers from launching microphone FGS
  ([Android 15 behaviour changes](https://developer.android.com/about/versions/15/behavior-changes-15) — *verify wording*).
  OEM battery managers kill long-running services (see dontkillmyapp.com) *[not re-verified]*.
  Play policy requires a prominent disclosure before permission prompts and treats unexpected background
  collection as a violation ([Play User Data policy](https://support.google.com/googleplay/android-developer/answer/10144311);
  [Spyware policy](https://support.google.com/googleplay/android-developer/answer/14745000)).
- **Better.** Use a "shift on / shift off" model. The user opens the app at start of shift, which starts the
  FGS with a persistent notification, and listening survives only while that service lives. Show the user
  when listening was lost. For fleets, distribute through managed Google Play / Android Enterprise with
  battery-optimisation exemptions set by MDM, rather than relying on consumer installs.

### 1.3 False accepts, false rejects, other people, radios — **High**
- **Evidence.** Vendor benchmarks are optimistic and depend on the sensitivity setting. Picovoice reports
  97.3% acceptance at 1 false alarm per 10 h at 10 dB SNR on its own test set
  ([Picovoice benchmark](https://picovoice.ai/docs/benchmark/wake-word/)).
  openWakeWord targets <5% false reject and <0.5 false accepts/hour, calls those "subjective", and ships
  pre-trained models under **CC BY-NC-SA 4.0 (non-commercial)** ([openWakeWord](https://github.com/dscripka/openWakeWord)).
  Porcupine custom wake words trained in the free console are for non-commercial use, and commercial plans
  are paid ([Porcupine repo](https://github.com/Picovoice/porcupine); [pricing](https://picovoice.ai/pricing)).
  Wind degrades wake-word detectors as well as ASR, and earbud mics are especially exposed
  ([USPTO 12126957 "Detecting wind events"](https://image-ppubs.uspto.gov/dirsearch-public/print/downloadPdf/12126957);
  [hearing-aid wind study, PMC8463128](https://pmc.ncbi.nlm.nih.gov/articles/PMC8463128/): a 6 m/s breeze
  produces wind noise above the long-term speech spectrum).
  Crews also work beside two-way radios, which play other people's voices, and beside co-workers who will
  learn the wake word and say it, sometimes as a joke.
- **Better.**
  - Budget for false accepts. At 0.5/h over a 10 h shift, that is ~5 spurious recordings per worker per
    day. Make a false accept cheap: auto-discard clips with no ASR content and never auto-file them.
  - Gate on speaker verification (on-device, enrolled template) only if the legal work in §5 is done. A
    simpler gate is a two-step trigger (wake word + short "report"/"question" intent word).
  - Use a 3-syllable, phonetically rare phrase. Test it with the actual crew, in Kannada-accented English
    if that is the market, before committing.
  - Do not use the commercial openWakeWord pre-trained models. Train your own or license Porcupine.

### 1.4 The end word will be forgotten, misheard, or said mid-sentence — **High**
- **Evidence.** This is a design argument rather than a measured result. People trail off, get interrupted
  by a hazard, or say "stop" in normal speech ("the truck didn't stop"). If the end word is missed, the clip
  keeps recording conversations that were never meant to be captured, which makes §5 worse.
- **Better.** Make the end word one of several ways to end a recording:
  1. VAD endpointing (e.g. 2–3 s trailing silence) with an adaptive threshold for wind.
  2. Hard max duration (e.g. 60–90 s), followed by a spoken prompt ("still recording, say 'continue'").
  3. Button tap.
  4. The end word, matched only at the end of an utterance, and stripped from the transcript.

  Then tell the user what happened ("Saved, 23 seconds").

### 1.5 Earbud mic quality and "denoise before STT" — **Medium**
- **Evidence.** HFP caps capture at 8/16 kHz (above). Aggressive denoising can *hurt* modern ASR because
  models like Whisper are trained on noisy audio. Separately, Whisper hallucinates on silence and long
  pauses: ~1% of transcripts contained invented content, and 38% of those hallucinations were harmful
  ([Careless Whisper, arXiv 2402.08021](https://arxiv.org/abs/2402.08021);
  [Cornell news](https://news.cornell.edu/stories/2024/06/ai-speech-text-can-hallucinate-violent-language)).
  Wind-heavy field clips with gaps are the worst case. The repo's own README already warns that amounts
  must be "checked by ear" (`project-alpha/README.md` ~L366–382).
- **Better.**
  - A/B test denoise vs. raw audio on the existing `testset/` (20 clips) plus a new **field** set recorded on
    the target earbuds in wind and traffic. Only keep denoising that improves WER.
  - Trim silence with VAD before ASR, and keep the raw audio as the evidence of record.
  - Recommend specific headsets (wired or boom-mic) to customers instead of supporting "any earbud".

---

## 2. The review/confirm step breaks "hands-free" — **High**

- **Evidence.** Step 4 requires the user to look at the phone and read a transcript. That is exactly what
  someone with busy hands, gloves, a ladder or a steering wheel cannot do. Using a phone while driving is
  restricted in many jurisdictions. Fulcrum's voice product still starts with a tap, and its page does not
  describe a review step ([Fulcrum Audio FastFill](https://www.fulcrumapp.com/voice-fastfill/)).
- **Better.** Use a tiered confirmation scheme:
  1. **Voice read-back for structured fields only.** The app says "Downed line, tree on wires, about 10 feet
     from you, near a lake. Say 'yes' to send, 'fix' to redo." Read back the extracted *fields*, not the
     transcript.
  2. **Confidence-gated auto-confirm** for low-stakes types (daily log notes, mileage). If ASR and
     extraction confidence are high and the type is non-safety, auto-file it and mark it "unreviewed".
  3. **Deferred batch review** at end of shift or in the truck: a list of the day's items with audio
     playback, edits tracked.
  4. **Hazard reports are never held** waiting for confirmation. They are sent immediately as "unconfirmed",
     with the raw audio attached, and confirmation upgrades them (see §7).

---

## 3. Server STT before review vs. on-device STT — **High**

- **Evidence.**
  - *Connectivity.* The FCC's own drive tests found rural 4G coverage maps overstated. Measured datasets
    disagree with carrier-reported coverage by up to 15% in rural blocks
    ([FCC mobile map](https://www.fcc.gov/BroadbandData/MobileMaps/mobile-map);
    [ACM "Tale of three datasets"](https://cacmb4.acm.org/magazines/2022/3/258911-a-tale-of-three-datasets);
    [Benton on FCC rural testing](https://www.benton.org/headlines/how-good-rural-cellular-coverage-%E2%80%93-part-i)).
    Storm work, where utility crews are busiest, is also when cell sites lose power.
  - *On-device is feasible now.* Examples:
    - Android `createOnDeviceSpeechRecognizer` (API 31+) with per-language model download
      ([SpeechRecognizer](https://developer.android.com/reference/android/speech/SpeechRecognizer);
      [RecognitionSupport](https://developer.android.com/reference/android/speech/RecognitionSupport)).
    - sherpa-onnx ships Whisper, Moonshine and Parakeet models for Android
      ([sherpa_onnx docs](https://pub.dev/documentation/sherpa_onnx/latest/)).
    - Arm hosts int8 Whisper for Android via ExecuTorch
      ([Arm AI Portal](https://developer.arm.com/ai/models/hugging-face/Arm/whisper-small-int8-xnnpack-executorch/whisper-small-int8-pte)).
    - Picovoice sells on-device voice inspection specifically for field technicians
      ([Picovoice](https://picovoice.ai/use-cases/voice-inspection-and-maintenance/)).
  - *Caveat.* Kannada-English code-switching on-device is weak or unknown. The repo uses Whisper large-v3,
    which will not run comfortably on a phone. Whether the Android on-device recognizer supports Kannada was
    *[unverified]*.
  - *Privacy.* Uploading every clip of raw audio before the user has approved it maximises the amount of
    bystander audio held on a server (§5).
- **Better.** **Do not put server STT on the critical path before review.**
  - Run a small on-device ASR (Moonshine/Whisper-small/Parakeet via sherpa-onnx, or the OS recognizer)
    for an immediate draft used in read-back and review.
  - Store audio, draft and context offline-first in a queue. Upload when the network returns.
  - Optionally re-transcribe on the server with a large model and **surface only the differences** that
    change extracted fields.
  - The server is for heavy extraction, geo-resolution, dashboards and RAG, not for the first transcript.

---

## 4. Relative location from speech ("5 miles behind me") — **Critical** for hazards

### 4.1 "Behind" is ambiguous and the reference frame is unknown
- **Evidence.** "Behind" can mean opposite to the direction the speaker is facing, opposite to travel
  direction, "back along the road I came on", or just "somewhere I already passed". These differ at
  junctions and on winding roads. Phone heading is unreliable when stationary or slow. Android reports
  bearing accuracy as a 68% radius and returns 0.0 when it is unknown
  ([Location API diff](https://developer.android.com/sdk/api_diff/26/changes/android.location.Location)).
  Research benchmarks show multimodal and language models confuse egocentric and allocentric frames
  ([m2sv arXiv 2601.19099](https://arxiv.org/html/2601.19099);
  [SpatialBench arXiv 2511.21471](https://arxiv.org/pdf/2511.21471);
  [grid frames arXiv 2603.17333](https://arxiv.org/html/2603.17333)).
- **Better.** Interpret "behind" as **"along the path I already travelled"**. The app has the GPS track
  (the repo already logs it), so walk back 5 miles *along the recorded track* rather than projecting a
  straight line. "In front of me" becomes a cone along current course if speed is above about 5 km/h;
  otherwise it is unknown.

### 4.2 Distances in speech are rough, and GPS is coarser than "10 feet"
- **Evidence.** Smartphone GPS is typically good to about 4.9 m (16 ft) under open sky and worse under trees
  or near buildings ([GPS.gov accuracy](https://www.gps.gov/systems/gps/performance/accuracy/)). "About 10
  feet" is therefore below the noise floor, and "about 5 miles" probably means somewhere between 3 and 8.
  The speaker may also have been moving at 100 km/h during a 10-second utterance (about 280 m), so the
  anchor timestamp matters.
- **Better.**
  - Always produce a **distribution, not a pin**: an along-track interval (e.g. 3.5–6.5 mi) widened by GPS
    error, drawn as a corridor or region.
  - Anchor to the timestamp of the distance phrase (word-level ASR timestamps), not the clip start.
  - Snap to the **utility's asset network** (feeder and pole GIS layers) where the customer provides it.
    Most real reports are about an asset on that network.
  - Ask for a **pole tag or asset ID** by voice. Linemen already use pole numbers, and they remove most of
    the ambiguity.

### 4.3 The named model is the wrong tool
- **Evidence.** `NandhaKishorM/laya` is an Apache-2.0 "non-autoregressive System 1 decision engine" for
  typed choice/score/yes-no decisions over text (ModernBERT-based, ~150–421M params). It does no
  geo-reasoning, and its README admits confidence stays high when it is wrong on some scripts
  ([github.com/NandhaKishorM/laya](https://github.com/NandhaKishorM/laya)).
- **Better.** Use laya-like classifiers only for **intent/type routing** (report vs. question, hazard
  class). Do the geometry with **deterministic code**: an LLM or regex grammar extracts
  `{direction_ref, distance, unit, landmark}`, then a geometry module computes the region. Landmarks ("near
  a lake") come from OSM/Overpass with explicit candidate lists. Your "conditionals" framework belongs here:
  each new spatial phrase is a parser rule plus a geometry function plus tests, not a prompt.

### 4.4 Safety implications
- A wrong pin on a downed line sends a crew to the wrong place and can leave the real hazard unattended or
  unbarricaded. OSHA guidance is to treat every downed conductor as energized, and ground-gradient hazards
  extend around the contact point
  ([OSHA downed wires](https://www.osha.gov/sites/default/files/downed_electrical_wires.pdf)).
- **Better.**
  - Never render a single confident pin for a speech-derived hazard location. Show the region, and label
    it "approximate, from speech".
  - Require a human dispatcher to acknowledge it before it enters an OMS or work order.
  - Prompt the reporter ("Are you at the hazard now? Say 'here' to pin your current location").
    "Here" plus a GPS fix beats any relative parse.

---

## 5. Legal and privacy — **Critical**

### 5.1 Recording bystanders in all-party-consent jurisdictions
- **Evidence.** California Penal Code §632 requires all-party consent for confidential communications,
  with $5,000 civil damages per violation ([Justia §632](https://law.justia.com/codes/california/code-pen/part-1/title-15/chapter-1-5/section-632);
  [RCFP California](https://www.rcfp.org/reporters-recording-guide/california/)). About a dozen states are
  all-party or partially so, including FL, IL, MD, MA, MT, NH, PA and WA
  ([Kilpatrick wiretap chart 2024](https://ktslaw.com/-/media/2024/kilpatrick-wiretap-laws-chart-july-2024.pdf);
  [RCFP guide](https://www.rcfp.org/introduction-to-reporters-recording-guide/)).
  A field worker who forgets the end word records homeowners and co-workers. Otter.ai faces consolidated
  wiretap and privacy class actions over exactly this "non-user participants never consented" theory
  ([NPR](https://www.npr.org/2025/08/15/g-s1-83087/otter-ai-transcription-class-action-lawsuit);
  *In re Otter.ai Privacy Litigation*, 5:25-cv-06911, N.D. Cal.).
- **Better.**
  - Short, bounded clips (§1.4), with an audible start/stop tone so others nearby are on notice.
  - No continuous buffering to the server. Keep the wake-word ring buffer in RAM only, a few seconds long.
  - A per-tenant policy for retaining raw audio: delete after transcript confirmation by default, or keep
    for N days for safety-critical types.
  - A legal review per state and country before launch.

### 5.2 Voiceprints — the repo already creates them
- **Evidence.** `project-alpha/server/vrec` uses a WeSpeaker embedding model and a `speakers.json`
  registry, with `vrec enroll` and `vrec speakers rename` (`vrec/models.py`, `vrec/cli.py`,
  `README.md` ~L270–276). That is a persistent voice template tied to a name.
  - **BIPA** lists "voiceprint" as a biometric identifier and requires written release. The 2024 amendment
    limits damages to one recovery per person but did not remove liability
    ([Fisher Phillips](https://www.fisherphillips.com/en/insights/insights/breaking-bipa-news-illinois-curtails-massive-damage-awards-in-biometric-cases);
    [Seyfarth](https://seyfarth.com/news-insights/bipa-legislative-update-governor-pritzker-signs-amendment-limiting-damages-to-a-single-recovery-1.html)).
  - Voiceprint suits are active against call-centre AI and AI meeting notetakers, including Otter
    ([ABA](https://www.americanbar.org/groups/litigation/resources/newsletters/class-actions-derivative-suits/voiceprints-ai-bipa-new-trends-biometric-privacy-litigation/);
    [Bloomberg Law on Otter BIPA](https://news.bloomberglaw.com/artificial-intelligence/otter-ai-hit-with-bipa-class-suit-over-voice-print-collection);
    [Fisher Phillips on meeting tools](https://www.fisherphillips.com/en/insights/insights/ai-meeting-tools-are-the-latest-target-of-illinois-bipa-class-actions)).
  - Texas CUBI (AG-enforced) produced a $1.4B Meta settlement that covered voiceprints among other
    identifiers ([Texas AG](https://www.texasattorneygeneral.gov/news/releases/attorney-general-ken-paxton-secures-14-billion-settlement-meta-over-its-unauthorized-capture)).
- **Better.** **Turn off speaker identification by default in the product.** Diarization without
  persistent templates (anonymous Speaker A/B per clip) is lower risk. Whether it is exempt is
  *unsettled*. Enrolment should be opt-in, employee-only, with written/electronic release, a retention
  schedule and a deletion API. Never enrol bystanders.

### 5.3 Employee location tracking
- **Evidence.**
  - **US.** CPRA employee data has been in scope since 1 Jan 2023, and precise geolocation is "sensitive
    personal information" with a right to limit
    ([Morgan Lewis](https://www.morganlewis.com/pubs/2022/10/california-consumer-privacy-act-employee-and-b2b-exemptions-expire-january-1-2023)).
    New York requires written notice and acknowledgment of electronic monitoring
    ([NY Civ. Rights §52-c](https://www.nysenate.gov/legislation/laws/CVR/52-C*2)). Whether that covers GPS
    is *[unverified]*.
  - **EU/UK.** Employee consent is rarely a valid basis. Legitimate interest requires proportionality, and
    tracking during breaks or commutes is "almost certainly unlawful"
    ([Irish DPC vehicle tracking](https://www.dataprotection.ie/sites/default/files/uploads/2020-09/Employer%20Vehicle%20Tracking_May2020.pdf);
    [Law Society Gazette 2026](https://lawsociety.ie/gazette/top-stories/2026/march/hard-limits-on-a-bosss-right-to-track-workers);
    [EDPB national news](https://www.edpb.europa.eu/news/national-news/2022/safety-property-can-be-legitimate-interest-gps-tracking-measure-must-be_fi)).
    A DPIA is effectively mandatory.
  - **India** (relevant given the Kannada focus). DPDP Rules were notified Nov 2025, with full obligations
    by May 2027. "Legitimate uses" covers core employment processing but not unrelated uses, and there is
    no "legitimate interests" ground
    ([Hogan Lovells](https://www.hoganlovells.com/en/publications/indias-digital-personal-data-protection-act-2023-brought-into-force-);
    [Fisher Phillips](https://www.fisherphillips.com/en/news-insights/indias-new-data-privacy-rules-are-here)).
- **Better.** **Collect location per event, not continuously.** Record position only during a recording
  window, plus the breadcrumb needed for "behind me" (e.g. the last 10 miles, held on-device and discarded
  unless a report references it). The "device tracker" live-position feature in Project Alpha should
  become a separate, explicitly opt-in module with off-shift auto-disable. Keep the manager dashboard
  aggregate by default.

---

## 6. Business — **High**

### 6.1 Who buys, and the competitors that already exist
| Segment | Incumbents / adjacent tools | What they already do |
|---|---|---|
| Utility damage assessment | Esri Outage Damage Assessment (Field Maps + Survey123 + Workforce + Dashboards) | Map-first damage capture, offline, dashboards; used by Avista, Lakeland, NES ([Esri docs](https://doc.arcgis.com/en/arcgis-solutions/reference/introduction-to-outage-damage-assessment.htm); [NES](https://www.esri.com/en-us/industries/blog/articles/faster-fixes-smarter-apps-nes-transforms-storm-damage-workflow)) |
| Voice-to-form field inspection | Fulcrum Audio FastFill | Speech becomes structured utility inspection fields ([Fulcrum](https://www.fulcrumapp.com/voice-fastfill/); [T&D post](https://www.fulcrumapp.com/blog/ai-powered-inspections-the-future-of-td-fieldwork/)) |
| Field service platforms | Salesforce Field Service Voice to Form; IBM utility voicebots | Voice to work-order forms ([Salesforce](https://www.salesforce.com/blog/voice-to-form/); [IBM](https://www.ibm.com/think/insights/ai-powered-field-utility-service)) |
| On-device voice SDK | Picovoice | Wake word + on-device ASR/intent for inspections ([Picovoice](https://picovoice.ai/use-cases/voice-inspection-and-maintenance/)) |
| Frontline PTT | Teams Walkie Talkie; Zello (with transcription and a 2-year message vault) | Headset-button PTT, transcripts ([Teams](https://learn.microsoft.com/MicrosoftTeams/walkie-talkie); [Zello](https://zello.com/fr/press-releases/push-to-talk-app-zello-launches-instant-transcriptions-for-faster-searchable-frontline-worker-communication/)) |
| Construction daily logs | Raken voice-to-text, Procore AI Go / Daily Log Agent, HCSS HeavyJob, ConstructLog, FieldLog | Voice notes turned into daily reports ([Raken](https://www.rakenapp.com/daily-report-software-ppc); [Procore Daily Log agent](https://www.procore.com/en-ca/ai/agents/daily-log)) |
| Meeting/ambient notes | Otter.ai | Transcription and summaries (and the lawsuits above) |

- **Hole.** Voice capture and transcription are commodity features. Every incumbent above already owns the
  system of record (GIS, OMS, work orders, project management) that the buyer actually cares about. A
  standalone app that doesn't write into Esri, Maximo/SAP or the OMS is a second inbox.
- **What is plausibly differentiated:**
  1. Speech-to-*geometry*, with honest uncertainty regions snapped to the asset network.
  2. True offline operation during storms.
  3. Code-switched Indian-language ASR (Kannada-English) for a market the US incumbents ignore.
- **Better.** Choose **one** of those wedges. Ship it as a plugin or integration into the incumbent: an
  Esri Field Maps / Survey123 companion that creates features, or a Teams/Zello add-on, rather than a
  parallel platform.

### 6.2 Why a library?
- **Hole.** A "reusable library + Claude skills for new conditionals" is a developer product. Its buyer is
  an engineering team, not a utility ops manager. It means doing SDK documentation, versioning and support
  before any customer has validated the core workflow. Libraries extracted before a second real use case
  usually get the abstraction wrong.
- **Better.** Build one vertical app. Keep a clean internal module boundary (capture, ASR, extraction,
  geo-resolve, sink), and extract the library after the *second* customer or vertical. The
  "conditionals" framework should start as a tested rule table inside the app.

---

## 7. Reliability and safety when the AI misinterprets a hazard — **Critical**

- **Failure modes:**
  - ASR hallucination or mishearing ("line down" heard as "line done").
  - The extractor downgrades severity.
  - Geo-resolution picks the wrong direction.
  - The report sits unconfirmed in a review queue while the user is busy.
  - It does not upload in a dead zone.
  - The RAG answers a safety-procedure question from an outdated or wrong protocol.
- **Evidence.** Whisper hallucination rates and harms ([arXiv 2402.08021](https://arxiv.org/abs/2402.08021)).
  laya's README says its confidence stays high when it is wrong on some inputs
  ([laya](https://github.com/NandhaKishorM/laya)). OSHA's downed-line guidance is above.
- **Better:**
  1. **Asymmetric policy.** AI may *raise* severity but never lower it, and anything matching a hazard
     lexicon is treated as a hazard.
  2. **Fail loud.** If a hazard report cannot upload, show a persistent notification and play an audio
     prompt ("Hazard not sent, no signal"). Never fail silently.
  3. **The raw audio travels with every hazard report.** The dispatcher can always listen.
  4. **The product is not the emergency channel.** For public-safety hazards the app tells the user to call
     911 or dispatch, and says so in onboarding and terms.
  5. **RAG answers on procedures cite the document and section,** read the source text verbatim rather than
     a paraphrase, and refuse when retrieval confidence is low. Protocols are versioned, owned by the
     customer, and show an "as of" date. No free-generation answers for lockout/tagout, minimum approach
     distances or switching.
  6. **Evaluation before launch:** a labelled hazard-utterance test set, with recall on hazard
     classification as the gating metric.

---

## 8. Scope risk — **High**

- **Hole.** The brief lists, at once:
  - Android capture, wake/end words and denoise.
  - Server ASR in Kannada-English plus English.
  - Review UX.
  - LLM extraction and spatial reasoning.
  - Map uncertainty regions.
  - RAG over protocols.
  - A dashboard backend with RBAC.
  - HIFLD/PHMSA/critical-load overlays.
  - A Docker stack.
  - A reusable library and Claude skills.
  - Utilities, construction and "anyone with busy hands".

  It also mixes a US regulatory and data context (HIFLD, PHMSA, OSHA, US utilities) with an Indian-language
  ASR stack. These are different buyers, laws and languages.
- **Better.** Choose one country, one vertical and one report type for the MVP. For example, "storm damage
  report for distribution linemen", with English only (or Kannada-English only, in India), offline,
  button-triggered, read-back confirmed, and exporting to GeoJSON/Esri. Defer RAG, the library and
  overlays.

---

## 9. Smaller holes — **Medium/Low**

- **Time alignment.** The brief wants context "time-aligned to audio", but phone audio clocks and GPS
  timestamps drift. Use `elapsedRealtimeNanos` for both and record the offset. *Medium.*
- **Battery.** GPS at 1 Hz, on-device ASR and wake word over a 10–12 h shift means a power bank or vehicle
  charging is an assumption. Measure it on a mid-range phone. *Medium.*
- **Gloves and PPE.** Hard hats with hearing protection or ear muffs over earbuds change mic acoustics.
  Include them in the field test. *Medium.*
- **Multi-tenant RAG data.** Customer protocols are confidential, and the "local LLM" in the brief is LM
  Studio on a Mac, which is not a deployable server. *Medium.*
- **Licensing hygiene.** openWakeWord pre-trained models are NC, and the Porcupine free tier is limited.
  Check model licences for any ASR or diarization model before shipping. *Low–Medium.*

---

## Top 10 changes to the plan (ranked)

1. **Narrow the MVP to one vertical, one region and one report type** (e.g. storm damage / hazard
   reporting for distribution crews, in one country), and drop "library" until a second customer exists.
2. **Make a headset/rugged-phone button the primary trigger.** Treat the wake word as optional and run it
   on the phone mic, opening the Bluetooth SCO link only after the trigger.
3. **End a recording by VAD silence + max duration + button + end word,** and use start/stop tones so
   bystanders are on notice.
4. **Move first-pass STT on-device and make the app offline-first.** Server re-transcription is optional
   and highlights only differences that change extracted fields.
5. **Replace screen review with spoken read-back of extracted fields** for reports. Use deferred batch
   review for low-stakes items. Send hazard reports immediately as "unconfirmed".
6. **Do spatial resolution with deterministic geometry, not a model.** Treat "behind" as distance back
   along the recorded GPS track, output uncertainty corridors, snap to the asset network, and prompt for
   pole/asset IDs or "here". Use `laya`-type models only for intent routing.
7. **Adopt a hazard safety policy.** AI may only raise severity, raw audio travels with every report, a
   dispatcher must acknowledge, failures are loud, and the app is not the 911 path. Gate launch on hazard
   recall over a labelled test set.
8. **Disable speaker identification/voiceprints in the product by default.** If it is kept, require opt-in
   written release, retention limits and deletion (BIPA/CUBI). Separate the live "device tracker" into an
   opt-in, on-shift-only module.
9. **Commission a legal/privacy review before field pilots.** Cover all-party-consent states, CPRA
   sensitive data, NY §52-c, GDPR DPIA and India DPDP (if targeting India). Set default retention so raw
   audio is deleted after confirmation.
10. **Integrate rather than compete.** Write into Esri Field Maps/Survey123 features, OMS/work orders, or
    Teams/Zello, and position on the three wedges incumbents lack: speech-to-geometry with honest
    uncertainty, storm-grade offline operation, and Indian code-switched ASR.

---

### Not verified in this pass
- Exact SCO route-switch latency and the earbud battery cost of a permanent SCO link.
- Android on-device recognizer support for Kannada.
- Exact Android 15 `BOOT_COMPLETED` FGS wording (link given; re-check).
- Whether NY §52-c covers GPS.
- Whether anonymous per-clip diarization (no stored template) falls under BIPA.
- dontkillmyapp.com OEM behaviours (not re-fetched).

# Ideas 2 and 15: photo attach and automatic redaction

2026-12-14. Desk research for two ideas in [feature-list.md](../feature-list.md): idea 2 (photo attach) and idea 15 (automatic redaction). It also covers the open question "Is photo attach in or out of the pilot?". Scope follows [ADR-0001](../adr/0001-us-only-english-pilot.md): US only, US English, no speaker identification. Terms follow [GLOSSARY.md](../../GLOSSARY.md).

**Marks.** [V] means I read the claim in the primary source linked. [U] means it is unverified: a secondary source, a source I couldn't open, or my own estimate. **None of this is legal advice.** The legal sections are written as questions for counsel at G5.0.

---

## Summary

- **Recommendation: put photo attach in the pilot, in a minimum version with no automatic image analysis.** The photo is stored and shown to people. No software looks for faces, reads plates or sends the photo to a vision model. Each photo is a JPEG with its EXIF metadata removed, capped at about 2 MP and up to 5 per Session. Its time and location go into the signed manifest. The phone encrypts it in the Session store, it uploads like a chunk, and retention deletes it on the same schedule as the audio.
- **Why this version is the low-risk one.** Under Illinois BIPA a photograph is not itself a "biometric identifier" [V]. The two newer state laws we checked go further. Washington excludes photos and data generated from them [V]. Colorado excludes them unless they are used for identification [V]. The legal risk starts when software *measures* faces in the photo. Federal courts now mostly say a face scan is covered only if it can identify someone (*Zellmer v. Meta*, 9th Cir. 2024) [V]. That rule doesn't bind Illinois state courts, and earlier rulings read "scan of face geometry" broadly (*Monroy v. Shutterfly*, *Rivera v. Google*) [V/U]. Texas CUBI has no photo exclusion, and the Texas AG has settled two CUBI cases for about $1.4 B each [U]. **Automatic face blurring is therefore not free.** Face *detection* with landmarks is a weaker version of the same thing the lawsuits are about. Counsel should rule on it before we build it.
- **Licence plates.** The ALPR laws we checked define a *system* of cameras plus algorithms that turns plate images into computer-readable data (Cal. Civ. Code 1798.90.5, Utah 41-6a-2002) [V/U]. A photo nobody runs OCR on is probably out of scope, which is a question for counsel. Arkansas bans ALPR use by private parties [U]. So **never run OCR or plate reading on photos**, and keep plates out of the extraction pipeline.
- **Redaction of transcripts (idea 15).** Do it as a **display and export filter, not a destructive change**, and not on the location fields. Every vendor and open-source tool says it misses some PII (AWS, Presidio, NVIDIA GLiNER-PII) [V]. None has a measured score on short spoken field reports [U]. Street addresses are often *the hazard location*, so masking them would break the product. Phone numbers and private names are safe to mask. Addresses are masked only in free text that isn't the Report's location, and only once our own eval shows we can tell the two apart. For the pilot, access control (`pii:read`, already in research 11 §7.8) is the main control, and redaction is a second layer.
- **Schema.** Adding photos is additive. We add an optional `photos` array to `session-manifest.schema.json`, a new `photo` event type in `session-event.schema.json`, one upload operation, and a `missing_photos` result from finalize. The server already hashes the manifest as received (JCS of the raw body) and keeps unknown properties, so an older server won't break the signature check [V, code]. **Even if the feature ships later, adding the optional schema fields before G5.0 closes is cheap and avoids a second contract change.**

---

## What the repo already says

| Where | What it says |
|---|---|
| [feature-list.md](../feature-list.md) idea 2 | "One tap, or 'take photo'" attaches a picture to the open Session with the same clock and location. Needs a face and licence-plate policy (idea 15). |
| idea 15 | Mask phone numbers, names and addresses of private individuals in transcripts and exports "unless the Report type needs them". |
| idea 25 | The evidence pack includes photos and hashes, so photo hashes must be in a signed document. |
| "Highest-value picks" | Photo attach is pick 1. |
| Open questions | M4 shipped without photos. Adding them changes the manifest schema on phone and server. Decide before G5.0 closes. |
| [ADR-0001](../adr/0001-us-only-english-pilot.md) | BIPA and CUBI are in scope from the start. No speaker identification of any kind. The same logic extends to faces (see recommendation). |
| [ADR-0002](../adr/0002-two-tier-phone-security.md) | Tink StreamingAead for audio; crypto-shred after a verified finalize receipt. Photos must follow the same path. |
| [04-ux-ui.md](../android-research/04-ux-ui.md) §7.2, §7.3, Q12 | The recording screen already has an "Add photo" button and the manager view has a PHOTOS strip. Open question: voice "take photo" versus a photo afterwards ("How often do crews really have a free hand?"). |
| [05-geo-resolution-and-ai.md](../android-research/05-geo-resolution-and-ai.md) | The draft Report schema has `attachments[]` with `kind: photo` and `taken_at`. |
| [06-audio-stt-backend.md](../android-research/06-audio-stt-backend.md) §3, §5 | A `ContextEvent` kind `photo` on the Session's audio clock, plus a `Report ─< Attachment` relation. PII redaction is a regex pass, then Presidio or a local LLM. The redacted text goes to dashboards, and only `pii:read` sees the original. |
| [11-server-security.md](../android-research/11-server-security.md) §7.1, §7.8, SR-39 | Unredacted transcripts are Restricted. Redaction is "defence in depth; access control is the primary control". SR-39 is a SHOULD. |
| [08-android-app-model.md](../android-research/08-android-app-model.md) F11 | Camera FGS can't be created from the background. |
| `schemas/` | No photo, attachment or image field exists anywhere in the schemas today. |

---

## 1. Legal questions for counsel

### 1.1 Biometric laws and photos with faces

| Law | Does a plain photo count? | What would bring us in | Source |
|---|---|---|---|
| **Illinois BIPA** (740 ILCS 14/10) | No. "Biometric identifiers do not include ... photographs" | A "scan of ... face geometry" taken from the photo. "Biometric information" excludes information derived from excluded items, but courts have still applied BIPA to face scans *of* photos | [V] statute text as quoted in *Zellmer*, 104 F.4th 1117, 1119–20 ([opinion PDF](https://cdn.ca9.uscourts.gov/datastore/opinions/2024/06/17/22-16925.pdf)) |
| **Texas CUBI** (Bus. & Com. Code 503.001) | No photo exclusion is written in the statute | A "record of hand or face geometry" captured for a commercial purpose without notice and consent. AG-only enforcement, up to $25,000 per violation | [U] secondary: [Bracewell](https://www.bracewell.com/resources/billion-dollar-liability-understanding-your-obligations-under-the-texas-capture-or-use-of-biometric-identifier-act/) |
| **Washington** (RCW 19.375.010) | No. "does not include a physical or digital photograph, video or audio recording or data generated therefrom" | Enrolling an identifier for a commercial purpose | [V] search excerpt of [RCW 19.375.010](https://app.leg.wa.gov/RCW/default.aspx?cite=19.375.010). I did not check the Washington My Health My Data Act separately [U] |
| **Colorado** (HB24-1130, C.R.S. 6-1-1303) | No, "unless the biometric data is used for identification purposes": "(I) a digital or physical photograph ... (III) any data generated from a digital or physical photograph" | A biometric identifier "can be processed for the purpose of uniquely identifying an individual". Effective July 1, 2025, with employee rules [U] | [V] [enrolled bill](https://content.leg.colorado.gov/sites/default/files/2024a_1130_signed.pdf) §(2.2), §(2.4) |

**Case law on faces in photos.**

| Case | Holding that matters to us | Mark |
|---|---|---|
| *Zellmer v. Meta Platforms*, 104 F.4th 1117 (9th Cir. June 17, 2024) | Facebook's pipeline ran "Detection Stage", then alignment, then a "face signature", then comparison. The court held "scans of face geometry fall within BIPA's list, but are not covered by BIPA if they cannot identify a person." The panel noted it was joining "the other courts to have considered this issue". It also noted that photographs are excluded | [V] [opinion](https://cdn.ca9.uscourts.gov/datastore/opinions/2024/06/17/22-16925.pdf) |
| *Patel v. Facebook*, 932 F.3d 1264 (9th Cir. 2019) | Creating a face *template* from uploaded photos is "the very substantive harm targeted by BIPA" (standing) | [V] as quoted in *Zellmer* |
| *Rivera v. Google*, 238 F. Supp. 3d 1088 (N.D. Ill. 2017) | Face templates made from photos can be biometric identifiers. Identifiers are measurements that "can be used to identify a person" | [V] as quoted in *Zellmer* fn. 2. The rest of the holding is [U] |
| *Monroy v. Shutterfly*, No. 16 C 10984 (N.D. Ill. Sept. 15, 2017) | Denied dismissal. "Scan of face geometry" is not limited to in-person scans | [U] secondary: [Hunton](https://www.huntonprivacyblog.com/2017/10/04/facing-privacy-suits-about-facial-recognition-bipa-cases-move-forward-as-more-states-consider-passing-biometric-data-laws/), [docket](https://docs.justia.com/cases/federal/district-courts/illinois/ilndce/1:2016cv10984/334068/39) |
| *Martell v. X Corp.*, 2024 WL 3011353 (N.D. Ill. June 13, 2024) | PhotoDNA hashing of photos isn't shown to be a face-geometry scan. A biometric identifier must be able to identify | [U] secondary: [Covington](https://www.insideprivacy.com/privacy-and-data-security/illinois-federal-court-dismisses-bipa-suit-against-x-holding-biometric-identifiers-must-identify-individuals/) |
| *G.T. v. Samsung* (N.D. Ill. 2024) | Gallery app face grouping dismissed. Only scans that can identify count | [U] secondary: [Duane Morris](https://blogs.duanemorris.com/classactiondefense/2024/07/28/illinois-federal-court-dismisses-class-action-privacy-claims-involving-use-of-samsungs-gallery-app/) |
| *In re Clearview AI* (N.D. Ill.) | Final approval on Mar 20, 2025 of a settlement giving the class a 23% equity stake (about $51.75 M) | [U] secondary: [Bloomberg Law](https://news.bloomberglaw.com/litigation/clearview-ai-gets-settlement-approved-in-face-scan-privacy-case), [order PDF](https://cases.justia.com/federal/district-courts/illinois/ilndce/1:2021cv00135/395030/647/0.pdf) |
| Texas v. Meta (2024), Texas v. Google (2025) | CUBI settlements of $1.4 B (Meta, tag suggestions) and $1.375 B (Google, including Google Photos face claims) | [U] [Texas AG, Meta](https://www.texasattorneygeneral.gov/news/releases/attorney-general-ken-paxton-secures-14-billion-settlement-meta-over-its-unauthorized-capture), [Texas AG, Google](https://texasattorneygeneral.gov/news/releases/attorney-general-ken-paxton-secures-historic-1375-billion-settlement-google-related-texans-data) |
| BIPA amendment, P.A. 103-0769 (Aug 2, 2024) | Repeated collection from the same person is one violation, and e-signature counts as a written release | [U] [ILGA](https://ilga.gov/Legislation/publicacts/view/103-0769) |

**What this means for us.** Storing and showing photos is the activity every statute carves out or doesn't name. The lawsuits are all about software that measures faces. Face *blurring* needs face *detection*. ML Kit face detection "detects faces, it does not recognize people" [V] ([ML Kit](https://developers.google.com/ml-kit/vision/face-detection)), but the same API also returns "key facial features" and "contours" [V]. *Zellmer* treated detection as an early stage that it did not rule on separately. Its holding turned on whether the output could identify a person. A plaintiff could argue that landmarks and contours are "face geometry". The federal trend says they aren't covered if they can't identify, but Illinois state courts aren't bound by that trend [U].

**Questions for counsel**

1. If the app stores and displays photos that may contain faces, but no software processes the faces, is any BIPA, CUBI, Washington or Colorado duty triggered? (Our reading is no.)
2. If we add automatic face *blurring* using bounding-box-only detection, with no landmarks or contours, the output discarded after blurring and nothing stored, is that a "scan of face geometry" under BIPA or a "record of face geometry" under CUBI? Does the answer change if the detector also computes landmarks internally?
3. Would a manual blur tool (the worker or a manager paints over a face) avoid the question entirely?
4. Should photos ever go to a hosted vision model (for example, an LLM that describes the hazard)? Those models can read plates and may describe people. Our recommendation is no for the pilot.
5. Should the onboarding notice (T2.8, still a draft until G5.0) say that photos may incidentally capture bystanders, vehicles and property, and how long they're kept?
6. ADR-0001 bans speaker identification. Should we add a parallel ADR line: "no face recognition, face grouping or face search, ever, without legal review"?

### 1.2 Licence plates (ALPR laws)

| State | What the law regulates | Do incidental plates in a photo count? | Mark |
|---|---|---|---|
| California, Civ. Code 1798.90.5–.55 | "ALPR system": "a searchable computerized database resulting from the operation of one or more mobile or fixed cameras combined with computer algorithms to read and convert images of registration plates" into computer-readable data. Operators need a usage and privacy policy and security measures, and there is a private right of action | Probably not, if nothing reads or converts the plate and nothing is searchable by plate | [U] text via [public.law](https://california.public.law/codes/ca_civ_code_section_1798.90.5) and [CA AG guidance](https://oag.ca.gov/system/files/media/2023-dle-06.pdf). leginfo returned 403 to me |
| Utah, 41-6a-2002 and -2003 | "Automatic license plate reader system": "automated high-speed cameras used in combination with computer algorithms to convert an image of a license plate into computer-readable data". The current -2003 (effective Oct 14, 2025) restricts *governmental entities* | Same reading. The current text restricts government users, not private ones | [V] [41-6a-2002 (2018 text)](https://le.utah.gov/xcode/Title41/Chapter6A/C41-6a-S2002_2018050820180508.pdf), [41-6a-2003 (2025 text)](https://le.utah.gov/xcode/Title41/Chapter6a/C41-6a-S2003_2025101420251206.pdf). The current definition section is [U] |
| Arkansas, 12-12-1801 et seq. | Makes ALPR use unlawful for individuals and companies, with exceptions. Data from permitted private use is kept at most 60 days. Private right of action | Same reading, but this is the strictest state | [U] [NCSL, updated Sept 28, 2026](https://www.ncsl.org/technology-and-communication/automated-license-plate-readers-state-statutes). *Digital Recognition Network v. Hutchinson*, 803 F.3d 952 (8th Cir. 2015), went off on standing [U] ([Justia](https://law.justia.com/cases/federal/appellate-courts/ca8/14-3084/14-3084-2015-10-13.html)) |
| Others: GA, IA, KY, ME, MD, NE, NM, OR, VA, CT (2026) | Mostly government users and vendors, plus data sale and sharing limits | Not checked one by one | [U] NCSL |

**What this means for us.** Every definition we read is about a *system* that converts plate images to data. A photo of a downed line with a car in it isn't that, as long as we never run OCR on it, never extract plate text into a Report, and never let anyone search by plate. Plate blurring would need a plate *detector*, not a reader, so it is less risky than OCR. No good on-device plate detector with a clean licence turned up (§2.4).

**Questions for counsel**

7. Is a stored photo that incidentally shows a plate "ALPR information" in California or Arkansas, given that we never read it by machine?
8. If a worker *says* a plate number ("blue truck, plate 7ABC123, blocking the crew"), the transcript then contains a plate. Does that create any ALPR duty? (Probably not, since no camera is involved.) Should the extraction pipeline still drop plate numbers?

### 1.3 Consent and privacy of the place

- **All-party consent doesn't apply to photos.** The wiretap and eavesdropping statutes cover communications. California Penal Code 632, for example, covers recording a "confidential communication" by an "electronic amplifying or recording device". A still photo records no communication [U] ([leginfo 632](https://leginfo.legislature.ca.gov/faces/codes_displaySection.xhtml?lawCode=PEN&sectionNum=632); 403 when I fetched it). Photo attach adds no new all-party-consent rule. It doesn't remove the existing audio one either.
- **Photos inside customer property.** Utility and construction crews enter yards, basements and meter rooms. The risks are intrusion upon seclusion (common law), California Civil Code 1708.8 (capturing a "visual image" of "private, personal, or familial activity" where there is a reasonable expectation of privacy), and state video-voyeurism laws for places like bathrooms [U] ([leginfo 1708.8](https://leginfo.legislature.ca.gov/faces/codes_displaySection.xhtml?lawCode=CIV&sectionNum=1708.8); 403). The worker's employer and the customer's service agreement usually govern this, not the app.
- **CCPA/CPRA (California).** Photos of identifiable people and precise geolocation are personal information, and precise geolocation is "sensitive personal information". Employee data has been in scope since 2023 [U]. The existing location notice already covers geolocation. Photos need to be added to the notice and the retention schedule.

**Questions for counsel**

9. Should the app block or warn about photos while the Session is tagged "inside customer property" (idea 7, quiet mode)? Or is a policy line in the notice enough ("photograph the hazard and equipment, not people or home interiors")?
10. Which retention class applies to photos: the audio's (receipt-driven crypto-shred, 24 h default, G5.0 item) or the Report's (per contract)? A manager probably wants the photo as long as the Report.
11. Must a customer or bystander be able to request deletion of a photo? This ties to idea 29, data subject requests.

---

## 2. Technical options on Android

### 2.1 Capture API

| Option | Keeps the photo out of the gallery? | Lets us encrypt before it touches disk? | Control | Notes |
|---|---|---|---|---|
| **CameraX `ImageCapture`, in-memory** (`takePicture(Executor, OnImageCapturedCallback)`) | Yes, nothing is written | Yes. Downscale, re-encode, then stream into Tink StreamingAead | Full: resolution, flash, UI, timing | **Recommended.** [V] [CameraX take photo](https://developer.android.com/media/camera/camerax/take-photo) |
| CameraX `OutputFileOptions.Builder(OutputStream)` | Yes | Yes. Pass the Tink encrypting stream | Full | Also fine. `setMetadata` writes the location into EXIF ("For JPEG this will be included in the EXIF"), so don't set it [V] ([reference](https://developer.android.com/reference/androidx/camera/core/ImageCapture.OutputFileOptions.Builder)) |
| CameraX `OutputFileOptions` with MediaStore | **No**, the photo goes to the shared gallery | No | Full | Don't use. |
| `ACTION_IMAGE_CAPTURE` intent | **Not guaranteed.** The system camera app writes the photo. Since Android 11 only pre-installed system camera apps answer this intent [V] ([Android 11 changes](https://developer.android.com/about/versions/11/behavior-changes-11#media-capture)). Some OEM camera apps also keep a copy [U] | No. A plaintext JPEG lands in our FileProvider file first | Little: UI, EXIF and resolution vary by OEM | Simple, but breaks ADR-0002's "content never leaves our encrypted store" design. **Not recommended.** |

**Camera access needs a visible app.** CAMERA is a while-in-use permission. A `camera` FGS "cannot [be created] while your app is in the background" [V] ([FGS types](https://developer.android.com/develop/background-work/services/fgs/service-types)). Starting an activity from the background is blocked unless "the app has a visible window", among a few other exceptions [V] ([background starts](https://developer.android.com/guide/components/activities/background-starts)). We don't need a camera FGS at all: the photo is taken inside a foreground activity.

### 2.2 Hands-free "take photo"

- While a Session records, the recording screen is usually visible ([04 §7.2](../android-research/04-ux-ui.md); the driving view is minimal). A `command` keyword "take photo" can then open an in-app viewfinder, because the app has a visible window.
- From the lock screen or the background (pocket, holster), it can't. The phone must be unlocked and on screen, and the user must aim it. "Hands-free" really means "no tap to open the camera". It doesn't mean no hands.
- Shutter options once the viewfinder is open: the on-screen button, the volume key, a voice "snap" (the recogniser is already running in the Session), or a 3-second countdown. All of these are [U] until tested with gloves on (idea 6).
- Schema impact: `command.role` is a closed enum (`confirm`, `change`, ... `pause`), so it needs a `photo` role, and `start.trigger` is unchanged. See §4.
- **Do not allow photos while driving.** 04 §7.2 already hides the UI when driving, and the `activity` event tells us when that is. It is a safety rule, not a legal one.

### 2.3 EXIF: strip or keep

- **Strip all EXIF.** Put time and location in the signed manifest and in the `photo` event, both on the Session clock. Why:
  - EXIF GPS isn't signed. The manifest is (`manifest_jws`, T5.4), so the manifest is the evidence-grade copy (idea 25).
  - A file that leaves the system (export, email) shouldn't carry a precise location the recipient can't see.
  - EXIF also carries device make, model, serial-like fields and the software version.
- In-memory capture plus our own `Bitmap.compress` writes no EXIF block [U: test it, and confirm with `ExifInterface` in a JVM or emulator test]. Keep the orientation by rotating the pixels before encoding.
- The location stored is the fused fix nearest the shutter time, taken from the trail and `location` events the Session already records. That fix is "where the worker stood", not "where the hazard is". The geo engine (05) still decides the hazard location. Store `acc_m`, and if available `bearing_deg` from the `heading` event, so a manager can see which way the camera pointed.

### 2.4 On-device blur (detection only)

| Tool | What it does | Licence | Use for us | Mark |
|---|---|---|---|---|
| ML Kit face detection | Faces, landmarks, contours, classification (smiling, eyes open). "The API detects faces, it does not recognize people". On-device | ML Kit Terms on top of the Google APIs ToS. Closed source. **Sends API usage metrics to Google, and we must tell users** | Can be set to bounding boxes only (no landmarks or contours) [U: check the options class] | [V] [ML Kit face](https://developers.google.com/ml-kit/vision/face-detection), [ML Kit terms](https://developers.google.com/ml-kit/terms) |
| MediaPipe Face Detector (BlazeFace short, full and sparse-full range) | Boxes plus 6 keypoints. Android Tasks API. Full-range model for back-camera photos. Pixel 6 short-range CPU about 2.9 ms | Framework Apache-2.0 ([LICENSE](https://github.com/google-ai-edge/mediapipe/blob/master/LICENSE)). Model cards Apache-2.0 ([HF](https://huggingface.co/litert-community/MediaPipe-FaceDetector-BlazeFace-Full-Range)) | Open licence, no metrics to Google. Still outputs keypoints (eyes, nose, ears), which counsel must weigh (Q2) | [V] [MediaPipe face detector](https://developers.google.com/edge/mediapipe/solutions/vision/face_detector) |
| Plate detection | ML Kit has no plate detector. Ultralytics YOLO-based plate models are common, but the framework is **AGPL-3.0** ([LICENSE](https://github.com/ultralytics/ultralytics/blob/main/LICENSE)), which we can't ship in a closed app | — | Would need a custom detector with a clean licence. Not worth it for the pilot | [V] licence; options [U] |
| ML Kit text recognition (OCR) | Reads text in images | — | **Don't use on photos.** Reading plates is what the ALPR laws define | — |

Even a good face detector misses small, side-on and partly hidden faces. Auto-blur cuts exposure but doesn't remove it, so policy and access control are still needed [U, no measured recall on field photos].

### 2.5 Size and upload cost

| Item | Size | Mark |
|---|---|---|
| Audio, 16 kHz × 16 bit × mono PCM | 32 KB/s = 1.92 MB per minute raw ([03](../android-research/03-android-and-wake-word.md) "about 32 KB/s"). FLAC lowers that by an unmeasured ratio, perhaps 40–60% for speech | raw [V], FLAC ratio [U] |
| A Session at the 15-minute cap | ≤ 28.8 MB raw | [V] arithmetic |
| Typical Report Session (30–90 s) | about 0.5–3 MB raw | [U] |
| Full-resolution 12 MP JPEG | about 3–5 MB | [U] |
| **Recommended**: about 2 MP (for example 1920×1440), JPEG quality about 80 | about 0.3–0.6 MB, roughly the same as 10–20 s of FLAC speech | [U] — measure on the Pixel and the Samsung |
| Chunk upload limit today | 8 MiB per `putChunk` ([openapi.yaml](../../schemas/openapi.yaml)) | [V] |

Five 2 MP photos add about 1.5–3 MB, about the same as one more 90-second Session. They fit the existing limits. Upload photos *after* the audio chunks so the transcript isn't delayed.

---

## 3. Redaction of transcripts (idea 15)

### 3.1 What the tools do

| Tool | Approach | Entities of interest | Caveat in its own docs | Licence | Mark |
|---|---|---|---|---|---|
| Microsoft Presidio (now community-owned, "Data Privacy Stack") | "Named Entity Recognition, regular expressions, rule based logic and checksum ... with relevant context". spaCy NER by default | PERSON, LOCATION, PHONE_NUMBER, plus US IDs | "there is no guarantee that Presidio will find all sensitive information" | MIT ([LICENSE](https://github.com/microsoft/presidio/blob/main/LICENSE)) | [V] [docs](https://presidio.dataprivacystack.org/) |
| spaCy NER (`en_core_web_*`) | Statistical NER, used inside Presidio | PERSON, GPE, LOC, FAC | Trained mostly on written text. Speech transcripts lack the cues it relies on, such as capitals and punctuation, which depends on the STT engine | MIT ([LICENSE](https://github.com/explosion/spaCy/blob/master/LICENSE)) | licence [V], accuracy on speech [U] |
| NVIDIA GLiNER-PII | Zero-shot span NER, 55+ PII categories | person, location, phone, email ... | Strict F1 0.70 (Argilla PII), 0.64 (AI4Privacy), 0.87 (Nemotron-PII, which looks like its own training set). "validation and human review are recommended for high-stakes deployments" | NVIDIA Open Model License (commercial use allowed) | [V] [model card](https://huggingface.co/nvidia/gliner-PII) |
| Fastino GLiNER2-PII and others | Same family | — | Vendor-reported span F1 about 0.48 on the SPY benchmark, against 0.40 for NVIDIA's | Apache-2.0 | [U] [card](https://huggingface.co/mateoopa/gliner2-privacy-filter-PII-multi) |
| AWS Transcribe PII redaction | Built into STT. Batch supports en-US. Replaces with `[PII]`. Per-type selection, including NAME, ADDRESS, PHONE, LICENSE_PLATE | You choose which types. **ADDRESS can be left out** | "may not identify and remove all instances of sensitive data ... We strongly recommend that you review any redacted output". Not HIPAA de-identification | Commercial | [V] [overview](https://docs.aws.amazon.com/transcribe/latest/dg/pii-redaction.html), [batch types](https://docs.aws.amazon.com/transcribe/latest/dg/pii-redaction-batch.html) |
| Deepgram redaction | `redact=pii`, `pci`, `phi`, `numbers`, or a specific entity type. Tags like `[NAME_1]` | "Specific entity types rely on entity recognition and are available for English only" | Indexes are "best-effort" | Commercial | [V] [docs](https://developers.deepgram.com/docs/redaction) |

**Industry pattern [V for AWS, Deepgram].** Redaction runs as part of transcription, is selectable per entity type, keeps an unredacted copy available on request (AWS stores both), and always comes with a "review it, we miss some" disclaimer. No tool claims it is complete.

**Accuracy on our input [U].** None of the published numbers cover short, noisy, spoken field reports. Our input has these features:
- Few person names.
- Many place words that look like names ("Miller Road", "Johnson substation", "the Patel house").
- Numbers spoken as words ("five five five, two one two ...").
- STT casing and punctuation that depend on the engine. The pipeline engine isn't chosen yet.

Research 11 §7.8 already says redaction recall "is unmeasured **[U]**; add it to evals".

### 3.2 The address problem

The hazard location is often a street address or a landmark named after a person ("wire down in front of 1412 Oak Street", "tree on the Hendersons' garage"). The geo engine (05 §B1) uses exactly these strings to geocode. If redaction removes them:

- the pipeline loses its best location signal, if redaction runs before extraction;
- the manager loses the location in the transcript view.

Rules that follow:

1. **Never redact before extraction.** The pipeline reads the unredacted transcript. Redaction is a *view* (dashboard, export) applied afterwards. This matches 06 §5 and 11 §7.8.
2. **Never redact the Report's location fields** or the text span the geo engine used for the location. Those spans are known: the geo engine records which phrase it resolved. AWS already treats "Jane Doe Street" as an ADDRESS, not a NAME [V], which shows the two entities can be told apart.
3. **Mask by default:** phone numbers, emails, payment and ID numbers (regex plus checksum, high precision), and person names outside the location span.
4. **Leave addresses unmasked in the pilot**, except in exports leaving the org, where an address outside the Report's location span is masked. This is per Report type, as idea 15 says ("unless the Report type needs them").
5. **Audio.** Bleeping redacted spans uses the word timestamps (06 §5). Leave it out of the pilot. Access control already covers audio.

### 3.3 Minimum redaction for the pilot

- A deterministic regex pass for phone numbers, emails and long digit runs, including spoken-digit forms. It is cheap, high precision, and easy to test.
- Presidio (MIT) on the server for PERSON, with a protect list that excludes the geo engine's location span.
- Show the redacted view to roles without `pii:read`. Exports apply the same filter (idea 25 can include both, with the unredacted copy under step-up auth, per 11 SR table).
- Add an eval: 100–200 synthetic and real en-US field reports labelled for names, phones and addresses, with the location span marked. Measure recall *and* "location span damaged" (should be zero) before enabling masking by default.

---

## 4. Schema change (high level)

The files in question: [`session-manifest.schema.json`](../../schemas/session-manifest.schema.json), [`session-event.schema.json`](../../schemas/session-event.schema.json), [`openapi.yaml`](../../schemas/openapi.yaml), and [`review-bundle.schema.json`](../../schemas/review-bundle.schema.json) (not needed for the minimum version).

**Why the change is safe to add now [V, from the repo]:**
- The manifest has no top-level `additionalProperties: false`, and `schema_version` is `const "1.0"`.
- The server computes `manifest_sha` as `jcs(body.manifest)` over the raw JSON body (`services/api/src/fieldvoice_api/sessions.py`, the finalize path). The Python models use `extra="allow"` (`packages/fieldvoice-core/.../session.py`), so unknown properties survive.
- The event schema says "Unknown types and properties are allowed and must be ignored by readers".
- So an optional `photos` array and a new `photo` event don't break an older phone or server. Keep `schema_version` "1.0", or move to "1.1" if the conformance tests want a marker.

**Manifest: a new optional top-level `photos` array** (one entry per photo):

| Field | Type | Why |
|---|---|---|
| `seq` | integer ≥ 1 | Upload key, like a chunk's `seq` |
| `file` | string, pattern `^photos/[0-9]{4}\.jpg$` | Package path, like `audio/0001.flac` |
| `media_type` | const `image/jpeg` | Only one format |
| `bytes`, `sha256` | as `$defs/file` | The digest goes into the signed manifest, and from there into the receipt and evidence pack (idea 25). In hardened mode it is the plaintext digest, as for chunks |
| `width`, `height` | integer | Checks the 2 MP cap |
| `t_mono_ns`, `boot` | integer | **The Session clock anchor**: the same clock as every event and audio frame |
| `t_utc_ms` | integer | Wall time from the nearest `clock_anchor` |
| `event_seq` | integer | Points to the `photo` event in `events.jsonl` |
| `location` | object: `lat`, `lon`, `acc_m`, `fix_utc_ms`, `provider`, optional `bearing_deg` | Copied from the nearest `location` event. Same field definitions as the event schema's `$defs/location` |
| `capture` | object: `trigger` enum `button` / `voice_command`, `camera` enum `back` / `front` | Lets us answer 04 Q12 with data |
| `exif` | const `stripped` | Records the promise |
| `redaction` | object: `status` enum `none` / `manual` / `auto_faces` / `auto_plates`, optional `method`, optional `original_sha256` | Pilot ships with `none` only. The other values are reserved so that adding blur later isn't another contract change. If a blurred copy replaces the original, `original_sha256` keeps the chain of custody |

**Event schema: a new `photo` type** in `allOf` and `$defs`, with body `{photo_seq, width, height, trigger}`, on the envelope's `t_mono_ns`, `boot` and `t_utc_ms`. It is the "same clock" stamp from idea 2. Also add `photo` to `command.role`.

**OpenAPI:**
- `PUT /sessions/{sid}/photos/{seq}`, `image/jpeg` or FVE1 in hardened mode, with `Repr-Digest`, maximum 8 MiB, the same 200 `duplicate` and 409 `photo_digest_mismatch` rules as `putChunk`, and the upload-only scope.
- `finalizeSession` reports `missing_photos` (202), like `missing_event_parts`.
- `FinalizeReceipt` lists photo digests.
- Optionally, `GET` for the manager dashboard, behind media-origin presigned URLs (11 SR-24).

**Phone (Room and storage):**
- A `photo` table keyed by `(session_id, seq)`.
- Files under `sessions/<ulid>/photos/` encrypted with the Session's StreamingAead key.
- T5.5 crypto-shred already deletes per-Session keys, so photos are covered if they use the same key.
- The un-acked rule from ADR-0002 applies unchanged.

**Contract tests to update** (per [schemas/README.md](../../schemas/README.md)):
- Add a photo to the example Session package (`schemas/examples/session-01JF3Z8Q4K7M2N5P8R1S3T6V9W/`).
- Update the Kotlin `core-model` and Python `fieldvoice-core` models.
- Make the event-type coverage test aware of `photo`.

---

## 5. Recommendation

**In the pilot, as a minimum safe version.** Add the optional schema fields before G5.0 closes even if the UI ships later.

| Decision | Minimum safe version |
|---|---|
| Capture | CameraX in-memory capture in an in-app viewfinder. Start from the "Add photo" button or the voice "take photo" command while the recording screen is visible. Never from the background, never while driving |
| Count and size | At most 5 per Session, about 2 MP, JPEG quality about 80 |
| Storage | Never in the gallery or MediaStore. Encrypted with the Session key. Same receipt-driven crypto-shred as audio. Uploaded after the audio |
| Metadata | EXIF stripped. Time and location only in the signed manifest and the `photo` event |
| Image analysis | **None in the pilot**: no face detection, plate detection, OCR or hosted vision model. Recorded as an ADR line next to ADR-0001's "no speaker identification" |
| Faces and plates policy | Notice text and in-app hint: "Photograph the hazard and equipment. Avoid people, plates and home interiors." Manager-only access. Manual blur or delete for managers can follow (the schema already has `redaction.status`) |
| Transcript redaction | Pilot: regex for phones and emails plus Presidio PERSON in the dashboard and export view only, never on the Report location span, never before extraction. Addresses unmasked internally. Masking off by default until the eval passes |
| Legal sign-off | Questions 1–11 above go into the G5.0 packet |

**When to keep it out instead:**
- counsel says even plain photos need a separate consent in some pilot state;
- the pilot customer bans cameras on its sites (some utilities restrict photos at substations) [U];
- G5.0 can't absorb another notice change.

Even then, ship the optional schema fields so turning photos on later is a phone and server build, not a contract change.

---

## 6. Open items for the team (not legal)

- Measure JPEG size at 2 MP on the Pixel and the Samsung, and the FLAC ratio on real field audio, to replace the [U] numbers in §2.5.
- Glove test of the shutter options (button, volume key, voice "snap", countdown).
- Confirm in a test that `Bitmap.compress` output has no EXIF, and that orientation survives.
- Build the 100–200 report PII eval described in §3.3 before turning masking on by default.
- Ask the pilot customer whether its site rules restrict photography.

## Sources

Primary sources opened during this research:
- [Zellmer v. Meta, 9th Cir. opinion](https://cdn.ca9.uscourts.gov/datastore/opinions/2024/06/17/22-16925.pdf)
- [Colorado HB24-1130 enrolled](https://content.leg.colorado.gov/sites/default/files/2024a_1130_signed.pdf)
- [Utah 41-6a-2002](https://le.utah.gov/xcode/Title41/Chapter6A/C41-6a-S2002_2018050820180508.pdf), [Utah 41-6a-2003](https://le.utah.gov/xcode/Title41/Chapter6a/C41-6a-S2003_2025101420251206.pdf)
- [NCSL ALPR statutes](https://www.ncsl.org/technology-and-communication/automated-license-plate-readers-state-statutes)
- [ML Kit face detection](https://developers.google.com/ml-kit/vision/face-detection), [ML Kit terms](https://developers.google.com/ml-kit/terms)
- [MediaPipe face detector](https://developers.google.com/edge/mediapipe/solutions/vision/face_detector)
- [CameraX take photo](https://developer.android.com/media/camera/camerax/take-photo), [OutputFileOptions.Builder](https://developer.android.com/reference/androidx/camera/core/ImageCapture.OutputFileOptions.Builder), [ImageCapture.Metadata](https://developer.android.com/reference/androidx/camera/core/ImageCapture.Metadata)
- [Camera intents](https://developer.android.com/media/camera/camera-intents), [Android 11 behaviour changes](https://developer.android.com/about/versions/11/behavior-changes-11#media-capture)
- [FGS types](https://developer.android.com/develop/background-work/services/fgs/service-types), [background activity starts](https://developer.android.com/guide/components/activities/background-starts)
- [AWS Transcribe PII](https://docs.aws.amazon.com/transcribe/latest/dg/pii-redaction.html), [AWS batch PII types](https://docs.aws.amazon.com/transcribe/latest/dg/pii-redaction-batch.html)
- [Deepgram redaction](https://developers.deepgram.com/docs/redaction)
- [Presidio](https://presidio.dataprivacystack.org/), [NVIDIA GLiNER-PII](https://huggingface.co/nvidia/gliner-PII)

Secondary sources, marked [U] where used: Hunton, Covington Inside Privacy, Duane Morris, Bloomberg Law, Bracewell, the Texas AG press releases, and public.law for Cal. Civ. Code 1798.90.5. leginfo.legislature.ca.gov and the ILGA site refused automated fetches (403 and a certificate error), so the California statute texts are [U]. The BIPA definitions are quoted from *Zellmer*.

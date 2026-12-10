# 04: UX/UI for the field app (earbuds, busy hands) and the manager dashboard

Date: 2026-12-09. Input: `00-brief.md`. Scope: interaction design, phone UI, map uncertainty,
manager dashboard, onboarding/trust, accessibility and Kannada-English, plus wireframes and a
prioritised decision list.

Citation convention: **[V]** means I checked the source for this document. **[K]** means it comes
from background knowledge and I did not re-check it today, so check it before quoting it as fact.
Design recommendations without a tag are my own proposals for user testing. They are not findings.

---

## 0. Design stance in one page

1. **Voice is the main way in, the screen is optional, and audio is the main feedback.** Every
   state change must be audible in the earbud, because the phone is in a pocket, a holster or a
   dashboard mount. The screen is where the worker reviews and corrects things after the fact. It
   is not part of the capture loop.
2. **Capture never blocks on confirmation.** Audio, GPS and time are saved locally the moment
   recording stops. Confirmation is a separate step that can happen now (by voice), later (on the
   screen) or never (the report reaches the manager marked *unconfirmed*). A worker up a pole must
   never lose a report because they could not answer a prompt.
3. **Ask only when unsure.** Confirmation depth scales with ASR and geo-resolution confidence and
   with how costly a mistake would be (severity). This follows the Google and Amazon confirmation
   guidance (section 1.4).
4. **Show uncertainty honestly on every map.** A resolved pin must never look more precise than the
   evidence allows (section 3).
5. **Listening is something the worker can always see and always stop.** It is scoped to a shift,
   one gesture pauses it, and the OS privacy indicator is visible anyway. Trust is a feature here
   (section 5).
6. **The manager sees the big picture first.** Default to map plus "what needs action" (new,
   unacknowledged, high severity), with the raw evidence (audio, transcript, track) one click
   away.

### A platform constraint that shapes the UX

On Android 12+ an app cannot start a foreground service from the background. A service that needs a
while-in-use permission such as the microphone is stricter: the app cannot create it from the
background even when it holds the permission. On Android 14+, a `microphone`-type foreground service
needs `FOREGROUND_SERVICE_MICROPHONE` plus `RECORD_AUDIO`.
[V] https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start ,
https://developer.android.com/develop/background-work/services/fgs/service-types

**UX consequence:** the app needs an explicit **"Start shift / Start listening"** moment while the
app is on screen. The service then stays alive in the foreground with an ongoing notification. This
is good for trust anyway: listening has a visible start, a visible notification while it runs, and
a visible end. Design the home screen around it. Do not try to hide it.

### A Bluetooth constraint that shapes the UX ([K], verify on target devices)

To use a classic Bluetooth earbud's mic, the phone must open an HFP/SCO "call" link. While it is
open, most earbuds drop out of high-quality A2DP media playback, so music and podcasts sound like a
phone call. SCO also takes roughly 0.3 to 1 s to come up, which can clip the first syllables and
any earcon played at that moment. Holding SCO open all shift for wake-word detection also drains
earbud batteries faster. LE Audio earbuds may avoid this, but few are in the field yet.

**UX consequence:** offer three trigger modes and let the pilot data decide the default:

| Mode | How it starts | Trade-off |
|---|---|---|
| A. Wake word on the **earbud mic** (SCO held open) | "Hey Field…" | Truly hands-free. Degrades music, costs earbud battery |
| B. Wake word on the **phone mic**, record on earbud mic | "Hey Field…" | Music stays clean. Fails when the phone is in a pocket in wind |
| C. **Earbud button** (media button) starts and stops | Long-press the stem | Most reliable. Not hands-free with gloves, but a one-touch gesture works through most gloves on stem or bud controls |

Media buttons arrive through a `MediaSession` callback. Exact press mappings vary by earbud. For
example, one report says a double tap arrives as `KEYCODE_MEDIA_NEXT` rather than repeated
`HEADSETHOOK` events.
[V] https://developer.android.com/media/legacy/media-buttons , https://github.com/androidx/media/issues/2768
Earbud gestures need testing on each device, and the app needs a "press your button now" calibration
step during onboarding (section 5).

---

## 1. Voice-first interaction design

### 1.1 Evidence base

- **Google conversation design: confirmations.** Use implicit confirmation for most parameters.
  Keep explicit confirmation for high-stakes or hard-to-undo actions. Skip confirmation when
  recognition is reliable. Expect corrections, and let users fix a single slot in one turn ("no,
  *ten* feet"). [V] https://developers.google.com/assistant/conversation-design/confirmations
- **Amazon Alexa design guide.** Explicit confirmation adds a turn but guards against high-cost
  failures. Implicit confirmation restates without asking and lets the user interrupt to correct.
  Contextual confirmation shows understanding without echoing. Situational design (design for the
  user's situation rather than a flowchart) maps well to this product.
  [V] https://developer.amazon.com/en-US/blogs/alexa/alexa-skills-kit/2019/05/how-to-write-great-dialogs-for-alexa-skills ,
  https://developer.amazon.com/en-US/alexa/alexa-haus/design-principles
- **Apple HIG (Siri).** Keep follow-up questions to a minimum and make flows feel natural.
  [V] https://developer.apple.com/design/human-interface-guidelines/siri
- **Nielsen Norman Group.** In their study, assistants handled only simple, short requests well.
  Non-native speakers with strong accents "had to repeat themselves often". People still use voice
  mainly when their hands are busy (driving, cooking).
  [V] https://www.nngroup.com/articles/intelligent-assistant-usability/ ,
  https://www.nngroup.com/articles/intelligent-assistants-poor-usability-high-adoption/
  **Implication:** keep the dialog to a closed, tiny command set. Put the open-ended speech into the
  *report body*, which is never parsed live as a command.
- **Earcons.** Brewster, Wright & Edwards (1993) showed that structured earcons (rhythm, pitch and
  timbre families) are learnable and distinguishable. [K] Brewster et al., "An evaluation of
  earcons for use in auditory human-computer interfaces", INTERCHI '93.
- **Situational impairments.** Cold, gloves, vibration, divided attention and diverted gaze all
  degrade touch interaction. Touchscreen gloves are not widely adopted because they conduct poorly.
  [V] Sarsenbayeva et al., UbiComp 2016, https://zhannina.github.io/papers/ubicomp16a.pdf ;
  Wobbrock, SIIDs chapter, https://faculty.washington.edu/wobbrock/pubs/siids-19.pdf

### 1.2 Earcon set

Design rules:

- Keep each earcon at 400 ms or less.
- Distinguish them by pitch contour, not just pitch, so they survive cheap earbuds and wind.
- Use the same timbre family for everything (brand), and a different timbre for errors.
- Prepend about 300 ms of silence when SCO has just opened, so the earcon is not clipped.
- Respect the media volume stream, with a minimum floor so the cue is never inaudible.
- Earbuds cannot vibrate. **Phone haptics** mirror each earcon for the phone-in-hand case.

| Event | Earcon | Haptic (phone) | Optional voice (verbose mode) |
|---|---|---|---|
| Listening armed (shift start) | soft two-note rise | short tick | "Listening on." |
| Wake word detected → recording | **rising 3-note chirp** (C-E-G) | 1 firm pulse | (none: speech would get in the way of recording) |
| Recording heartbeat (optional) | very quiet tick every 30 s | none | none |
| Silence warning (end word not heard) | two soft "knocks" | 2 pulses | "Still recording. Say 'done' to finish." |
| End word → stopped and saved locally | **falling 3-note** (G-E-C) | 2 short pulses | "Saved." |
| Uploaded / processed | brief bright "ding" (deferred, only if the user is not mid-recording) | none | none by default |
| Needs your confirmation | question-shaped two notes (low then high) | 1 long pulse | the read-back (1.3) |
| Confirmed | warm single chord | 1 pulse | "Sent to [manager/channel]." |
| Error / not saved | low, buzzy two-note fall, different timbre | 3 pulses | Plain reason: "Mic lost. Recording saved up to 2 minutes." |
| Listening paused | descending two-note | 1 pulse | "Listening paused." |
| Offline, queued | muted "thunk" | none | "Saved. Will send when online." |

Rules:

- **Never** play the "uploaded" sound while the user is recording or listening to read-back. Queue
  it.
- Error cues must always be followed by speech. A sound alone cannot explain what went wrong.
- Give users a "quiet mode" (earcons only) and a "verbose mode" (earcons plus short speech).
  Default to verbose for the first 2 weeks, then offer quiet ("You know the sounds now. Switch to
  quiet mode?").

### 1.3 Read-back and confirmation dialog

**What to read back:** read the **structured interpretation**, not the verbatim transcript. Reading
a 40-second transcript back costs 40 seconds and makes code-mixed TTS mispronounce things (section
6). The interpretation is short and exposes the slots most likely to be wrong:

> "Transformer down. About 5 miles back on Hosur Road. High severity. Say confirm, change, or cancel."

Kannada-preferring users would hear the same in Kannada, with English for technical nouns that
crews say in English anyway ("transformer", "line", "pole").

**Command vocabulary:** a closed set recognised by a small on-device grammar or keyword spotter, not
the full ASR. This makes it fast, works offline and copes with accents better.

| Intent | English | Kannada (proposed, to validate with users) |
|---|---|---|
| Confirm | "confirm", "yes", "send it" | "haudu", "sari", "kalisu" |
| Change | "change", "no" | "beda", "badalisu" |
| Cancel/discard | "cancel", "delete" | "rad maadu", "beda bidu" |
| Repeat | "repeat", "again" | "innondsala" |
| Later | "later", "skip" | "aamele" |
| Done (end word) | "done", "over", "end report" | "mugithu" |

The Kannada words are a proposal. They must be validated with real crews, because regional usage
varies.

**Barge-in:** the user can say a command at any point during the read-back, and TTS stops
immediately. Earbuds reduce echo, but the app should still enable acoustic echo cancellation
(`AcousticEchoCanceler`, [K]) and, while TTS is playing, require higher keyword-spotter confidence.

**Timeouts:** if there is no answer within 6 s, re-prompt once with a shorter prompt ("Confirm or
change?"). After another 6 s with no answer, play the "Later" behaviour: the earcon "Saved for
review" and a notification. **Never** auto-confirm silence. **Never** discard on silence.

### 1.4 Confidence-gated confirmation

Combine three signals:

- ASR confidence: mean word confidence plus the share of low-confidence words.
- Geo-resolution confidence: whether the location resolved to a pin, a corridor or a cloud, and the
  radius in metres.
- Severity or cost of error: which report type it is, and whether it is life-safety, like "wire
  down".

| Case | Example | Behaviour |
|---|---|---|
| High ASR conf, precise location, low/medium severity | "Pole 1432 leaning slightly, at my location" | **Implicit:** earcon plus "Logged: pole leaning, here." The report sends after a 5 s undo window ("say cancel to undo") |
| Any **life-safety** keyword (live wire, fire, injury, gas) | "Wire down on the road" | **Explicit, regardless of confidence**, plus an offer to escalate: "Wire down, Hosur Road. Confirm and alert dispatch?" |
| Low ASR conf on a *slot* | location word low-confidence | **Targeted question about that slot only:** "Where was that? I heard 'near the lake'." (Google: correct one parameter in one step) |
| Location unresolved (cloud > threshold) | "about 5 miles behind me" while walking | Confirm the cloud, offer refinement: "I've marked an area about 5 miles south-west. Say a landmark to narrow it, or confirm." |
| Low overall ASR conf | wind or noise | Don't read garbage back. Say "I didn't catch that clearly. Saved for review on your phone." |
| Question, not report (pipeline step 6) | "What's the clearance for 11 kV?" | Answer aloud with a source: "Per Protocol 4.2: 3 metres." Offer "Say 'details' to save this to your phone." Never confirm a question as a report |

Thresholds should be tuned from pilot data. Log every confirm/change decision with confidences so a
calibration curve can be fitted later.

### 1.5 Missed end word

1. Run a VAD (voice activity detector) all the time during recording.
2. After **8 s** of no speech, play the "still recording?" knock earcon. In verbose mode, also say
   "Say done to finish".
3. After **20 s** more of silence, **auto-stop and save**, then play the stop earcon plus "Saved,
   I stopped after a pause".
4. Hard cap at **5 min**, configurable per report type (a daily-log dictation might allow 15 min).
   Warn with an earcon at cap minus 30 s.
5. **Trim** the trailing silence and the end word from the audio and transcript. Keep the raw file
   for audit.
6. Treat speech that resumes after the warning as a continuation of the same report.
7. A false end word (the user says "done" mid-sentence: "the job is done but…") is the riskier
   case. Require the end word to be followed by about 1 s of silence, and let "continue" within
   3 s of the stop earcon re-open the same report.

### 1.6 Voice corrections

- **Slot-level corrections:** "Change location to near the substation" or "No, ten feet". Parse
  the correction against the slot that was just read back, the way Google's guidance recommends.
- **Append:** "Add: two spans affected". The added text is appended to the transcript with a
  marker.
- **Re-record:** "Start over" discards the draft, but keeps it in the trash for 24 h.
- **Never** require a voice correction to fix a single *word* in the transcript. That is a screen
  task (section 2.3). Voice is for fixing slots.

### 1.7 Dialog state machine

```
           ┌────────── pause (button/voice/notification) ──────────┐
           v                                                        │
 [PAUSED] ──resume──> [ARMED/listening for wake] ──wake──> [RECORDING]
                          ^                                   │  │
                          │                    end word / VAD timeout / cap / button
                          │                                   v
                          │                             [SAVED LOCALLY] ──(offline)──> [QUEUED]
                          │                                   │ upload + ASR + extract
                          │                                   v
                          │      high conf + low sev     [INTERPRETED]
                          ├──── implicit + 5 s undo ◄────────┤
                          │                                   │ otherwise
                          │                                   v
                          │                             [READ-BACK] ─change─> [SLOT QUESTION] ─┐
                          │                                   │  │                             │
                          ├──────────── confirm ◄────────────┘  └─ timeout/later ─> [NEEDS REVIEW]
                          │                                                         (screen)
                          └──── [SENT/CONFIRMED] ◄── confirm ───────────────────────────────┘
```

Server round-trip latency matters. If interpretation takes more than about 4 s, do **not** hold the
user in a silent wait. Play "Saved", let them carry on, and do the read-back as a *notification
interrupt* when it is ready ("Ding. About your transformer report: …"). This interrupt must never
fire while the user is recording.

---

## 2. Phone UI

### 2.1 Principles for gloves and glances

- **Touch targets:** Android's minimum is 48 × 48 dp, with 8 dp spacing.
  [V] https://support.google.com/accessibility/android/answer/7101858 . For **gloves**, use
  **at least 72 dp** for primary actions and 56 dp for secondary ones. Moffatt and Findlater
  recommend at least 18 mm (about 110 dp at typical densities) for users with motor impairments.
  [V] https://faculty.washington.edu/leahkf/pubs/CHI2017-TouchscreenAccess.pdf . Gloves are not a
  motor impairment, but the error mechanics (a large contact patch, low precision) are similar, so
  treat 18 mm as the target for the single primary button.
- **Bottom-anchored actions** (thumb zone). Avoid edge swipes, long-press-only actions,
  double-taps and small chips as the *only* way to do something.
- **No precision gestures** on the critical path. Scrubbing gets ±10 s buttons as well as a
  scrubber.
- Offer a **glove mode** setting (or auto-enable it from the touch-sensitivity system setting):
  bigger targets, swipe-to-confirm replaced by press-and-hold, increased spacing.
- **Glanceable states:** one dominant colour plus icon plus word per state, readable at arm's
  length in sunlight. Never rely on colour alone (WCAG 1.4.1).
- **Sunlight:** a high-contrast theme by default outdoors. Aim for 7:1 contrast (WCAG AAA) on state
  text, not 4.5:1.
- **Dark theme** for night crews, with a red-tinted "night" variant optional.

### 2.2 Lock screen and notification controls

The ongoing foreground-service notification **is** the main control surface for many users:

- **Collapsed:** the state word ("Listening", "Recording 0:23", "Paused", "3 queued") with a
  coloured icon.
- **Actions (max 3):** `Pause` / `Resume` · `Record now` (manual trigger) · `Review (2)`.
- **While recording:** `Stop & save` · `Discard`.
- Make actions visible on the lock screen. *Stop* and *Pause* run without unlocking. *Review* needs
  unlock, because transcripts are sensitive.
- **Android 16 Live Updates:** a progress-style ongoing notification can be promoted to a
  status-bar chip with short text, for example "REC 0:23". Live Updates must represent an activity
  that is actively in progress, with a distinct start and end. A recording fits this. A shift-long
  "listening" state probably does not.
  [V] https://developer.android.com/develop/ui/views/notifications/live-update ,
  https://developer.android.com/about/versions/16/features/progress-centric-notifications
  Rollout and default state on stable Android 16 are [unverified]. Treat it as a progressive
  enhancement.
- **Quick Settings tile:** "Field listening" on/off. It is the fastest pause, and it works with
  gloves from the shade.
- **Home-screen widget (optional):** one big button plus the queue count.
- **OS privacy indicator:** Android 12+ shows a mic indicator whenever an app uses the mic, and
  users can kill all mic access with a global toggle. When the toggle is off, the app receives
  silent audio. [V] https://developer.android.com/training/permissions/explaining-access ,
  https://source.android.com/docs/core/permissions/privacy-indicators
  **Design implication:** detect the global mic toggle (`SensorPrivacyManager`) and *silent audio*,
  and say so loudly ("Microphone is blocked in system settings"). Otherwise the worker thinks they
  are reporting while the app records silence. This is a nasty failure that happens in practice.

### 2.3 Review screen: what goes on it

1. **Header:** the report type icon plus the *what* chip, the time, a confidence badge, and the
   state (Needs review / Confirmed / Sent).
2. **Extracted fields as large editable chips:** What · Where · Severity · Asset ID · (type-specific
   fields from the schema). Tap a chip to open a picker, or tap its mic to **re-speak only that
   field**.
3. **Mini-map:** the resolved geometry (pin, corridor or cloud, see section 3) plus the worker's
   GPS track during the recording. "Adjust" opens a full-screen map where the worker drags the pin
   or reshapes the circle.
4. **Transcript:** words with low confidence (for example below 0.6) get a dotted underline and a
   tinted background, plus a ⚠ glyph so the cue does not rely on colour alone. Tap a word to jump
   the audio to its timestamp and play from 1 s before. Long-press offers alternatives (n-best) or
   "type correction".
   Words spoken in Kannada are shown in Kannada script, with a per-report toggle for Latin
   transliteration (section 6).
5. **Audio bar:** play/pause (72 dp), ±10 s, playback speed 1×/1.5×, and the scrubber. The waveform
   is tied to the words: the current word is highlighted during playback, the way karaoke does it.
6. **Context strip:** the GPS track length, speed while recording (for example "driving 42 km/h"),
   heading, weather and battery. This is what makes relative references like "behind me"
   explainable.
7. **Primary actions:** `Confirm & send` (full-width, 72 dp) · `Discard` (secondary, with undo).
   Use press-and-hold to confirm for **high severity** to avoid pocket or glove mis-taps.

### 2.4 Offline queue status

- Everything is local first. States per item: `Recorded` → `Uploading` → `Transcribed` →
  `Needs review` / `Auto-confirmed` → `Sent` → `Acknowledged by manager`. Also `Failed (retrying)`.
- Show the queue **count** in the notification and on the home screen. Show a per-item pipeline
  dots indicator (●●○○).
- Show **"Last synced 14 min ago"** and the network type. Offer "Send over mobile data" if Wi-Fi-only
  upload is set.
- The *manager acknowledged* state comes back to the worker as a subtle earcon or notification.
  Closing the loop motivates people to keep reporting (Raken-style real-time dashboard feedback,
  section 4).

### 2.5 Privacy indicator and "listening paused" states

| State | Colour (plus icon and word) | Meaning |
|---|---|---|
| Off (no shift) | grey, mic-slash | Not listening. No audio processed |
| Listening (armed) | **blue**, ear icon, slow pulse | Wake-word detector on-device only. Nothing stored |
| Recording | **red**, filled dot, timer | Audio plus location being stored |
| Paused | amber, pause icon, "resumes in 15 min" | Temporary pause with auto-resume option |
| Blocked | red outline, ⚠ | System mic toggle off, permission revoked or headset lost |

Pause options: 15 min / 1 h / until I resume / **until I leave this place** (a geofence, for
example toilets or home). Add an automatic pause for phone calls, and **optionally** for private
locations the user defines.

### 2.6 Driving and Android Auto

- Android for Cars quality rules: an app's UI must not be visible while driving, its audio must
  stop when driving starts, notifications must be relevant to driving, and actions that are not
  allowed while driving must point the user to the phone "only when it's safe". Voice input is
  encouraged, but mic access needs permission and recording should stop when input stops. Messaging
  apps must be short-form. App buttons must respond within 2 s.
  [V] https://developer.android.com/docs/quality-guidelines/car-app-quality
- Android Auto only accepts specific app categories (media, messaging, navigation, POI, IoT and so
  on). A field reporting app does not obviously fit. **Messaging** (reports as short messages,
  read-back via the car's TTS) is the closest category, but it would have to behave like a
  messaging app. [K, unverified that a reporting app would be approved under Messaging]
- **Recommendation for v1: no Android Auto app.** Instead, add **in-vehicle mode** to the phone
  app:
  - Detect driving (Activity Recognition `IN_VEHICLE` [K], car Bluetooth connection, or speed above
    15 km/h).
  - **Suppress all review screens.** Confirmation is voice-only. Anything that needs the screen is
    deferred to `Needs review` and announced as "Review when parked".
  - Use short read-backs, and no question that requires more than confirm/change/later.
  - Driving is where "5 miles behind me" utterances happen. Capture the route track at high
    frequency so the "behind me" corridor (section 3) can be computed.
  - When the car's Bluetooth is connected, the car mic is the headset. The earbud assumptions
    change (better mic, louder cabin), so test this case explicitly.
- Never show a visual "Confirm" prompt to a driver. If the phone is in a mount and the screen is on
  while moving, show only the state word and a "Parked? Tap to review" message, disabled until the
  speed is below 5 km/h.

---

## 3. Representing location uncertainty on a map

### 3.1 Evidence

- **MacEachren et al. 2012 (IEEE TVCG):** an empirical study of which visual variables people find
  intuitive for uncertainty. Abstract variables such as **fuzziness**, **location** and
  **value/lightness** were rated most intuitive for spatial uncertainty. Iconic signs (for example
  "?" marks) also work.
  [V] https://geography.wisc.edu/cartography/projects/publications/MacEachrenEtAl_2012_TVCG.pdf
  (The exact rankings come from my memory of the paper [K]. Re-read the result table before quoting
  them.)
- **MacEachren et al. 2005 (CaGIS 32(3)):** review of geospatial uncertainty visualisation. Users
  can use uncertainty displays for decisions, but the effect depends heavily on the task.
  [V] https://pure.psu.edu/en/publications/visualizing-geospatial-information-uncertainty-what-we-know-and-w/
- **Kinkeldey, MacEachren & Schiewe 2014 (Cartographic Journal 51(4)):** a systematic review of user
  studies. It recommends **task-centred evaluation**, because no single technique wins everywhere.
  [V] https://repos.hcu-hamburg.de/handle/hcu/758
- **Google Maps blue dot:** the light-blue circle means "you could be anywhere within the light blue
  circle", and a smaller circle means more certainty. This is the most familiar uncertainty glyph
  for mobile users. [V] https://support.google.com/maps/answer/2839911
- **The hurricane "cone of uncertainty" is widely misread.** Non-experts read the cone as the size
  of the storm or the damage area. [K] Ruginski et al. 2016, *Spatial Cognition & Computation*
  16(2). Padilla et al. have related work on ensemble displays. **Implication:** avoid a crisp-edged
  cone for "behind me ~5 miles". People will read the edge as the extent of the incident.
- **Crisp-edged circles produce threshold reading** (inside = yes, outside = no). Gradients or blurs
  communicate the probability falloff better. [K] McKenzie et al. 2016, IJGIS, "Assessing the
  effectiveness of different visualizations for judgments of positional uncertainty". Verify the
  findings before citing them.

### 3.2 Which geometry for which utterance

The main insight is that **"behind me" while driving is not a cone. It is a stretch of the road
already driven.** The track log (time-aligned to audio, per the brief) lets the app put the
uncertainty *along the polyline* rather than smearing it over a 2D wedge. That is far more precise
and far more useful for dispatch.

| Utterance class | Resolved geometry | Render as |
|---|---|---|
| "Here", "at my location", "this pole" (and GPS accurate) | Point ± GPS accuracy | **Pin** with a small blue-dot-style halo equal to GPS accuracy |
| "10 feet from me, near a lake" | Point ± small radius, constrained by the feature (lake shoreline) | **Pin** plus translucent halo. If the feature constrains it, clip the halo to the plausible zone (the land side of the shoreline) |
| "~5 miles behind me" while **driving** on a road | **Corridor** along the travelled track, from 4 to 6 miles back (distance tolerance scales with the hedge word: "about" = ±20%, "exactly" = ±5%) | **Highlighted road segment** with a gradient: densest at 5 mi, fading toward the ends. A dashed outline marks the tolerance |
| "~5 miles behind me" while **walking or off-road**, or no track | Annular sector: bearing = reverse of heading over the last N minutes ± heading uncertainty, distance band ± tolerance | **Fuzzy annular wedge** (blurred edges, no crisp outline), with a centroid marker labelled "approx." |
| "Somewhere near the substation" | Buffer around a named feature | **Feature highlight** plus fuzzy buffer. Name the anchor in the label: "Near Substation 4 (±300 m)" |
| Unresolvable ("over there", no anchor) | Region = user's position ± large radius | **Cloud** (heat-style blur) with a "Location unclear, tap to set" call to action. Never a pin |
| Multiple candidate places ("near the lake" with 2 lakes) | Multi-modal | **Two or more ghost pins** with probabilities ("A 70% / B 30%"). Ask the user to pick one |

### 3.3 Rendering rules

1. **Encode three things separately:** the *best estimate* (a marker), the *extent* (a fuzzy fill)
   and the *confidence level* (fill opacity, and a label such as "±1.2 km"). Always print the
   number. Readers misjudge visual size, so do not rely on it alone.
2. **No crisp outlines on probabilistic areas.** Use a radial or linear gradient with a faint
   dotted 95% contour only on hover or tap.
3. **Pins mean certain.** Change the marker style as precision drops: a solid pin, then a hollow
   pin, then a diamond labelled "approx.", then no marker and the cloud only. Managers learn to read
   "solid = go there".
4. **Show the provenance on tap:** "Resolved from: '5 miles behind me' + your heading (NE, driving)
   + route track." This builds trust and helps debugging.
5. **Heatmaps are for aggregates only** (the manager's density view, section 4). They are never for
   a single report's uncertainty. A heatmap of one report looks like many reports.
6. **User correction beats the model.** Once a worker drags the pin, mark it "user-set" and record
   the model's original estimate for evaluation.
7. **Accessibility:** the uncertainty radius is also available as text for screen readers ("within
   about 1.2 km of…").

---

## 4. Manager dashboard

### 4.1 What comparable products do well

| Product | Worth copying | Source |
|---|---|---|
| **Esri ArcGIS Field Maps** | One app for map viewing, markup, collection, asset inspection and location tracking. Offline maps. High-accuracy GNSS capture. Managers see crew tracks next to data. Users report that offline area downloads break at scale | [V] https://www.esri.com/content/dam/esrisites/en-us/events/conferences/2021/fedgis-conference/12295-arcgis-apps-for-the-field-an-introduction.pdf , https://community.esri.com/t5/arcgis-field-maps-questions/looking-for-offline-data-collection-advice-and-best-practices/m-p/1040407 |
| **Esri Survey123** | Form-centric, works disconnected, generates .docx/.pdf reports. A user review complains about the lack of report templates | [V] https://doc.arcgis.com/en/survey123/faq/faqgeneral.htm , https://www.g2.com/products/survey123-for-arcgis/reviews |
| **Esri QuickCapture** | One-tap capture buttons designed for use from moving vehicles. This is the closest analogue to "report while driving" | [K] https://www.esri.com/en-us/arcgis/products/arcgis-quickcapture/overview |
| **Esri Dashboards** | Map plus list plus indicator (KPI) plus filter widgets, cross-linked: selecting on the map filters the list | [K] https://doc.arcgis.com/en/dashboards/ |
| **Raken** | Voice-to-text notes on daily reports. Photos attach to that day's report automatically and appear in a searchable gallery. Submissions update a **real-time dashboard** | [V] https://www.rakenapp.com/features/daily-reports , https://play.google.com/store/apps/details?id=com.raken |
| **Procore** daily log | A structured daily log by section (manpower, weather, notes, delays, safety), auto weather, and distribution of the log as a daily email | [K] https://www.procore.com/ (verify the current Daily Log feature set) |
| **Fulcrum** | Custom forms with an app builder, geotagged photos, a map plus table data view, and a workflow or status field with colour-coded markers | [K] https://www.fulcrumapp.com/ (verify) |

What to take from them: (a) **map-list-KPI linked brushing** (Esri Dashboards), (b) **status
colours on markers** (Fulcrum), (c) **a daily digest by email** (Procore), (d) **real-time feed
plus photo gallery** (Raken), (e) **crew tracks beside reports** (Field Maps), (f) **one-tap
capture for vehicles** (QuickCapture).

Where this product differs: none of these products treat **audio as the main evidence**, and none
show **uncertainty-aware geometry**. Those are the two things that make it distinct, so give them
pride of place in report detail.

### 4.2 Information architecture

```
Dashboard (default: Today, my region)
 ├─ Map (centre)      reports as status-coloured markers, clustered; crew live positions; overlays
 ├─ Feed (right)      "needs action" first: New + high-severity + unconfirmed-uncertain
 ├─ Timeline (bottom) 24 h histogram by type; brush to filter
 ├─ Filters (top)     type · severity · status · crew · confidence · date range · saved views
 └─ KPI strip         New 7 · Ack'd 12 · Dispatched 5 · Resolved 31 · Median time-to-ack 14m
Report detail (side panel or full page)
Crews (list, live status, last report, battery/connectivity of their phone)
Digest (daily/weekly, email + in-app)
Admin (report types/schemas, protocols for RAG, users/RBAC, overlays)
```

### 4.3 Clustering and density

- **Use cluster markers up to zoom about 13.** Label each cluster with its count and split it like
  a pie or donut by status colour, so "3 of 12 are new" shows at a glance. Supercluster (the engine
  behind Mapbox GL JS clustering) handles millions of points quickly.
  [V] https://blog.mapbox.com/clustering-millions-of-points-on-a-map-with-supercluster-272046ec5c97
- **Toggle a density view** (hexbin, or H3 via deck.gl) for longer time windows ("where do
  vegetation-contact reports concentrate this quarter?").
  [V] https://deck.gl/docs/api-reference/carto/cluster-tile-layer
- **Uncertain reports are clustered by their centroid but drawn with their cloud when expanded.**
  Never let 40 fuzzy clouds overlap into mush. At low zoom, show only centroids with a "≈" glyph.
- **Overlays** (from the known gaps list): critical loads (hospitals, prisons via Overpass), assets,
  feeders, HIFLD/PHMSA layers, and live weather. Default all of them off except the assets the crew
  maintains.

### 4.4 Status workflow

```
NEW ──ack──> ACKNOWLEDGED ──assign──> DISPATCHED ──> RESOLVED
 │                │                        │             │
 └─ duplicate/merge ─┴── needs-info (ask worker) ──┘     └─ reopen
```

- **Unconfirmed** is a flag, not a status. Show unconfirmed reports with a hatched marker so
  managers know the worker never verified the AI interpretation.
- **Merge duplicates:** auto-suggest when two reports of the same type have overlapping uncertainty
  regions within 30 minutes. Three linemen reporting the same fallen tree should become one
  incident with three pieces of evidence.
- **Ask the worker:** the manager types or speaks a question. The worker gets it as a notification,
  or as a TTS prompt in their earbud when they are listening and not recording ("Manager asks: which
  side of the road?"). Their spoken answer attaches to the report.
- **SLA timers** on New → Ack, with severity-based thresholds, escalation, and a red marker pulse
  when a threshold is breached.
- Every transition is audit-logged (who, when, from where).

### 4.5 Daily digest

Send at end of shift, by email plus in-app:

- KPI line, then **open high-severity items** (each with mini-map thumbnail, one-line summary and a
  "listen 0:23" link).
- Per crew: report count, areas covered (a track thumbnail), and unconfirmed items.
- "Patterns": the AI summary of the day ("4 vegetation reports along Feeder 12 near Kengeri").
  Mark it clearly as AI-generated, and link each claim to its reports.
- Attach a PDF/KML/GeoJSON export. The vrec server already produces KML/GPX/GeoJSON.
- Delivery in Kannada or English per recipient.

---

## 5. Onboarding and trust

### 5.1 Permission sequence

Ask for each permission **in context**, with the rationale first. Android requires foreground
location before background location, and lets apps give a rationale that the system shows in the
Privacy Dashboard. [V] https://developer.android.com/training/permissions/explaining-access

| Step | Permission | Rationale screen copy (draft) |
|---|---|---|
| 1 | Microphone (`RECORD_AUDIO`) | "To hear your wake word and record reports. The wake word is detected on your phone. Nothing leaves it until you start a report." |
| 2 | Notifications (Android 13+) | "So you can always see when the app is listening, and pause it from the lock screen." |
| 3 | Bluetooth connect | "To use your earbud's mic and button." |
| 4 | Location (while in use, precise) | "Reports need to know where you were. Location is saved only with reports and during your shift." |
| 5 | Location **all the time** (only if the product needs shift tracking when the app is not on screen) | Show *why* with a small map animation of a "5 miles behind me" report resolving from the track. Explain that the system settings page will open, and which option to pick ("Allow all the time"). Make it skippable. The app still works without it, but with lower-quality "behind me" resolution |
| 6 | Battery optimisation exemption | Open the system battery-optimisation list rather than asking for `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` directly. Google Play restricts that permission to certain app categories. [K, the third-party summaries I found disagree. Check the Play policy: https://support.google.com/googleplay/android-developer/answer/9888170] Also link to OEM-specific guidance (Xiaomi, Samsung, Oppo, Vivo are common in Karnataka; see https://dontkillmyapp.com [K]) |

The foreground-service microphone requirement (section 0) means shift start must happen with the
app visible. Onboarding should end on the home screen with **"Start shift"** highlighted.

### 5.2 Wake word and end word training and test

1. **"Say it 3 times"** enrolment. This is optional and depends on the wake-word engine (see the ASR
   research docs). Even without per-user training, it gives you a **test**.
2. **Live meter:** a big ear icon fills as the detector score rises, and turns green with the
   earcon when it triggers. This teaches the worker how loudly and clearly to speak.
3. **Noise test:** "Now say it with your usual background (truck idling, wind)". Report "Good",
   "Okay" or "Poor: try the button instead".
4. **Button calibration:** "Press and hold your earbud button now". Record which key event arrives
   and map it. If nothing arrives, explain that this earbud can't be used as a button.
5. **End word test**, plus a demonstration of the silence timeout ("If you forget, I'll stop after a
   pause. Listen…" then the knock earcon).
6. **Practice report** that is never sent: say a sample, hear the read-back, say "change", fix it,
   say "confirm". It ends with "That's it. Real reports go to [manager name]."
7. Re-run the test from Settings at any time. Prompt it automatically when false-wake or
   missed-wake rates look high. Also track a "Didn't mean to" discard rate.

### 5.3 Showing what is recorded

- A **"What we store" screen** in plain language with a diagram:
  `wake detector (on phone, nothing kept) → recording (audio + location + time) → server (transcribe) → your manager`.
- A **per-shift privacy log:** "Today: listening 7 h 12 m, 6 recordings (4 min total), location
  saved only during recordings [or: during shift]". This makes the claim auditable by the worker.
- **The worker owns their own data:** play or delete any of their recordings before it is
  confirmed. After confirmation, deletion follows the organisation's policy, and the screen says
  which.
- **No hidden recording ever.** No "pre-roll" buffer is uploaded unless it is disclosed. If the wake
  detector keeps a 1 to 2 s ring buffer so the first word isn't lost, say so and keep it on-device.
- Manager-side: **RBAC** (a known gap) decides who can hear audio and who sees only text and map.
  Show "Visible to: Your supervisor, Dispatch" on the worker's confirmed report.

### 5.4 Easy pause

Pause from: a voice command ("Pause listening" / "kelisuvudu nillisu", proposed), the earbud
gesture (for example a triple-press, if available), the notification action, the Quick Settings
tile, and the home button. All of them give the same earcon and spoken confirmation. Auto-resume
options are in section 2.5.

---

## 6. Accessibility and multilingual (Kannada-English code-mixing)

### 6.1 Language behaviour

- **Code-mixing is normal, not an error.** Crews say things like "transformer full burst aagide,
  line mele tree bidditu". The ASR pipeline (Whisper large-v3 per the brief; commercial options
  such as Sarvam's Saaras/Saarika claim code-mixed Kannada support
  [V] https://docs.sarvam.ai/api-reference-docs/getting-started/models/saarika.md) returns mixed
  text. The UI must render it faithfully:
  - **Default transcript display: native script for Kannada words, Latin for English words**
    ("transformer ಫುಲ್ burst ಆಗಿದೆ"). Offer a toggle for **all-Latin transliteration** (many younger
    crews read and type Kannada in Latin) and for **English translation** (useful for managers).
  - Store the canonical transcript plus a transliteration plus a translation. The manager dashboard
    defaults to translation with "show original" one click away.
- **The read-back language follows the user's setting, not the utterance language.** Read back the
  *structured* summary (section 1.3). This avoids code-mixed TTS, which is poor on most engines.
  Kannada TTS availability on the Google TTS engine and voice quality on target devices are
  [unverified]. Test on the pilot handsets, and fall back to English read-back with Kannada
  on-screen text.
- **Numbers and units:** accept "5 miles", "8 km", "aidu kilometre" and "100 metre". Display in the
  organisation's unit with the spoken form preserved: "~5 mi (said: 'aidu mile')". India commonly
  uses km. The brief's "miles" examples suggest supporting both units with a setting.
- **Command words in both languages** (table in 1.3), active at the same time. Don't make users
  switch modes.
- **Keyboard fallback:** Gboard Kannada plus transliteration input for typed corrections.
  [K]

### 6.2 Accessibility

- **TalkBack:** every state has a content description. The transcript is navigable word by word,
  and low-confidence words are announced ("uncertain: lake"). The map has a text alternative (the
  location summary plus uncertainty radius).
- **Dynamic type:** layouts survive 200% font scale. Chips wrap, and the primary button never
  scrolls off screen.
- **Colour:** status colours are always paired with an icon and a word. Pick a palette that stays
  distinguishable under deuteranopia (blue, orange, grey, red plus shape).
- **Hearing:** every earcon has a visual and haptic twin, and captions show for TTS prompts when the
  screen is on.
- **Literacy and low-text:** icon-first chips with symbols for report types (tree, transformer,
  pole, wire). Literacy levels vary across field crews. Validate the symbols with users.
- **Motor:** glove mode (section 2.1) also helps users with tremor.

---

## 7. Wireframes

All phone wireframes assume about 400 × 860 dp. `[[ ]]` marks a ≥72 dp target and `[ ]` a
≥56 dp target.

### 7.1 Home / Listening (armed)

```
┌──────────────────────────────────────┐
│ ≡  Field Voice           ● Online  🔋│
│──────────────────────────────────────│
│                                      │
│            ╭──────────────╮          │
│            │   👂  (pulse) │          │
│            │  LISTENING    │          │   blue state, slow pulse
│            ╰──────────────╯          │
│      Say "Hey Field" or hold earbud  │
│                                      │
│  Earbud: Boat Airdopes · mic OK      │   headset + mic health
│  Shift: 3h 12m · 5 reports today     │
│──────────────────────────────────────│
│  NEEDS REVIEW (2)                    │
│  ┌──────────────────────────────────┐│
│  │⚡ Transformer down · ~5 mi back   ││
│  │  10:42 · ⚠ location approx  ›    ││
│  ├──────────────────────────────────┤│
│  │🌳 Tree on wires · near lake      ││
│  │  11:05 · ⚠ 2 unclear words  ›    ││
│  └──────────────────────────────────┘│
│  Queue: 1 uploading ●●○○  synced 2m  │
│──────────────────────────────────────│
│ [[  ⏸  PAUSE  ]]   [[ 🎙 RECORD NOW ]]│   bottom thumb zone
│   History      Ask a protocol  ⚙     │
└──────────────────────────────────────┘
```

The off state replaces the hero with `[[ ▶ START SHIFT ]]` (the FGS start must happen in the
foreground). The paused state turns the hero amber: "PAUSED · resumes 11:45 · [[Resume now]]".

### 7.2 Recording

```
┌──────────────────────────────────────┐
│ ● REC                         02:14  │   red bar, full width
│──────────────────────────────────────│
│                                      │
│     ▁▃▅▇▅▃▁▁▃▆▇▆▃▁  (live level)     │
│                                      │
│  "…transformer near the temple has   │   live partial transcript
│   burst, about five miles behind…"   │   (optional, if on-device ASR)
│                                      │
│  📍 Logging location · heading NE    │
│     42 km/h · accuracy ±8 m          │
│                                      │
│  Say "done" to finish                │
│  Auto-stops after 20 s of silence    │
│──────────────────────────────────────│
│ [[   ■  STOP & SAVE   ]]             │
│ [  ✕ Discard  ]   [ 📷 Add photo ]   │
└──────────────────────────────────────┘
```

When driving, this screen is replaced by a minimal "● REC 02:14" with no text.

### 7.3 Review / Confirm

```
┌──────────────────────────────────────┐
│ ‹ Back       Needs review    10:42   │
│──────────────────────────────────────│
│ ┌──────────────────────────────────┐ │
│ │      (mini-map)                  │ │
│ │   ~~~~░░▓▓▓▓░░~~~~  ← road       │ │   highlighted corridor 4–6 mi back
│ │          ◇ approx                │ │   hollow marker = approximate
│ │   ──────────────────● you        │ │   track to current position
│ │  "~5 mi back on Hosur Rd ±1 mi"  │ │
│ └───────────────────[ Adjust ⤢ ]───┘ │
│                                      │
│ WHAT   [ ⚡ Transformer failure  ✎🎙]│   editable chips; 🎙 = re-speak
│ WHERE  [ Hosur Rd, ~5 mi SW    ✎🎙]  │
│ SEV    [ ● High ▾ ]  ASSET [ — 🎙 ]  │
│                                      │
│ TRANSCRIPT              [ಕ | Aa | EN]│   script / translit / translation
│ transformer near the ┄temple┄ has    │   ┄ ┄ = low confidence (+⚠ for TalkBack)
│ burst, about five miles behind me,   │
│ smoke coming out                     │
│                                      │
│ ◀10  [[ ▶ ]]  10▶   ━━━●━━━━  0:14/0:38│  tap word → seek
│──────────────────────────────────────│
│ [[    HOLD TO CONFIRM & SEND    ]]   │   hold because severity = High
│ [ Discard ]          [ Later ]       │
└──────────────────────────────────────┘
```

### 7.4 Queue / History

```
┌──────────────────────────────────────┐
│ ‹  History & queue      [Today ▾]    │
│──────────────────────────────────────│
│ Queue: 1 uploading · last sync 2 min │
│ [ Send now over mobile data ]        │
│──────────────────────────────────────│
│ 11:05 🌳 Tree on wires     ●●●○ Review│
│ 10:42 ⚡ Transformer       ●●●○ Review│
│ 09:58 🪵 Pole leaning      ●●●● Ack'd✓│   manager acknowledged
│ 09:20 ❓ "11 kV clearance?" Answered  │   questions shown distinctly
│ 08:47 🎙 (unclear)         ⚠ Failed ↻ │   retrying
│──────────────────────────────────────│
│ Filters: [All] [Needs review] [Sent] │
│ Privacy log for today ›              │
└──────────────────────────────────────┘
```

### 7.5 Settings

```
┌──────────────────────────────────────┐
│ ‹  Settings                          │
│──────────────────────────────────────│
│ TRIGGER                               │
│  Start with  (•) Wake word  ( ) Button│
│  Wake word mic (•) Earbud ( ) Phone   │  explains music trade-off
│  End word   "done" / "mugithu"   ›   │
│  Silence auto-stop        [ 20 s ▾ ] │
│  Max length               [ 5 min ▾] │
│  Test wake & end words              ›│
│ FEEDBACK                              │
│  Mode        ( ) Quiet (•) Verbose    │
│  Read-back language  [ ಕನ್ನಡ ▾ ]      │
│  Confirm     (•) Only when unsure     │
│              ( ) Always  ( ) Never    │
│ DISPLAY                               │
│  Glove mode                  [ ON ]  │
│  Transcript script [Kannada+Latin ▾] │
│  Units                     [ km ▾ ]  │
│ PRIVACY                               │
│  Auto-pause places               ›   │
│  Pause during calls          [ ON ]  │
│  What we store               ›       │
│  Location: during recordings only ▾  │
│ SYNC                                  │
│  Upload over mobile data     [ ON ]  │
│  Battery optimisation: ⚠ restricted ›│
└──────────────────────────────────────┘
```

### 7.6 Manager map dashboard (desktop, about 1440 px)

```
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ ◆ FieldVoice  Region: Bengaluru South ▾  [Today ▾]  Type▾ Severity▾ Status▾ Crew▾  🔍   │
│ NEW 7 ▲2 │ ACK 12 │ DISPATCHED 5 │ RESOLVED 31 │ median ack 14 m │ ⚠ 2 SLA breaches   │
├───────────────────────────────────────────────────────────┬──────────────────────────────┤
│                                                           │ NEEDS ACTION (9)    sort: sev│
│        (map)                                              │ ┌──────────────────────────┐ │
│    ⑫◔ cluster (pie by status)                             │ │● HIGH ⚡ Transformer fail.│ │
│              ◇~~░░▓▓░░~~ corridor (selected)              │ │ Crew 3 · Ravi · 10:42    │ │
│                                                           │ │ ~5 mi back, Hosur Rd ±1mi│ │
│     ● new   ◐ ack   ▲ dispatched   ✓ resolved             │ │ ▶ 0:38  · unconfirmed ▨  │ │
│     ▨ hatched = unconfirmed                               │ │ [Ack] [Dispatch ▾] [Ask] │ │
│                                                           │ ├──────────────────────────┤ │
│   🚚 Crew 3 (live, 4 min ago)   🚚 Crew 7                 │ │● HIGH 🔥 Wire sparking   │ │
│                                                           │ │ ...                      │ │
│ Layers: [✓Assets] [ Hospitals] [ Feeders] [ Weather]      │ │ ⧉ Possible duplicate (2) │ │
│ View: (•) Markers ( ) Density hexbin                      │ └──────────────────────────┘ │
├───────────────────────────────────────────────────────────┴──────────────────────────────┤
│ Timeline  06 ▁▂▃▅▂▁▃▇▅▂▁▁ 18   ⚡▇ 🌳▅ 🪵▂   [brush to filter ◀━━━━▶]                       │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

Map, feed and timeline are linked: brushing the timeline filters both, and selecting a marker
highlights the feed card. On a tablet or phone, the feed becomes a bottom sheet over the map.

### 7.7 Report detail (manager)

```
┌──────────────────────────────────────────────────────────────────────────────────────────┐
│ ‹ All   ⚡ Transformer failure · HIGH · NEW · unconfirmed ▨          [Ack] [Dispatch ▾] │
│ Ravi K. (Crew 3) · 9 Dec 10:42:13 · 38 s · ASR conf 0.81 · geo: corridor ±1 mi           │
├──────────────────────────────────────────┬───────────────────────────────────────────────┤
│ MAP                                      │ AUDIO  ▶ ━━━━●━━━━━━ 0:14/0:38  1× 1.5×       │
│  worker track (time-coloured) ───●       │  ▁▃▅▇▅▃▁▁▃▆▇▆▃▁▁▃▅  (waveform, word ticks)    │
│  position at "five miles behind" ⊙       │ TRANSCRIPT   [Original | Translit | English]  │
│  resolved corridor ░░▓▓▓▓░░              │  transformer near the ┄temple┄ has burst,     │
│  nearby assets: TX-0441 ◆ TX-0452 ◆      │  about five miles behind me, smoke coming out │
│  "Why here?" ▸ heading NE @42 km/h;      │                                               │
│   'behind' → reverse along track; 5 mi   │ EXTRACTED                                     │
│   ±20% ('about')                          │  what: transformer failure  sev: high         │
│  [Set exact location]                    │  where: Hosur Rd km 14–16   asset: TX-0441?   │
│                                          │  hazards: smoke                               │
├──────────────────────────────────────────┤ PHOTOS  [img] [img]                           │
│ STATUS HISTORY                           │ CONTEXT  weather: rain 4 mm/h · battery 61%   │
│  10:42 created (auto) · 10:43 uploaded   │ RELATED  ⧉ 1 possible duplicate (Crew 7 10:51)│
│  ─ awaiting ack (SLA 15 m, 3 m left) ─   │ ASK WORKER [ type or 🎙 a question …    ] [➤] │
│ Assign to [ Crew 7 ▾ ]  Note [ … ]       │ Audit · Export (PDF/GeoJSON/KML)              │
└──────────────────────────────────────────┴───────────────────────────────────────────────┘
```

---

## 8. Prioritised UX decisions

**P0: must be in the pilot build**

1. **Shift-scoped listening** with an explicit "Start shift" while in the foreground, an ongoing
   notification with Pause/Record/Stop, and a Quick Settings tile. (This is required by the Android
   FGS rules anyway.)
2. **Local-first capture that never blocks on confirmation.** Every recording is saved before any
   dialog starts. Silence never confirms and never discards.
3. **Earcon set v1** (wake, stop/saved, error, paused, needs-confirm) with haptic twins and an
   SCO-warm-up pad.
4. **Missed end word:** VAD knock at 8 s, auto-stop at 28 s total silence, hard cap, and a
   "continue" grace period.
5. **Confidence-gated read-back of the structured summary** with a closed bilingual command set and
   barge-in. Always confirm explicitly for life-safety types.
6. **Review screen:** editable chips, a transcript with low-confidence highlighting, words tied to
   audio, and a mini-map with honest geometry.
7. **Uncertainty rendering rules:** pin vs hollow/approx vs corridor vs cloud. "Behind me" while
   driving resolves along the track.
8. **Detect a blocked mic or silent audio** and the global privacy toggle, and announce it.
9. **Manager map plus needs-action feed plus status workflow** (New/Ack/Dispatched/Resolved), with
   an unconfirmed hatch.

**P1: soon after the pilot**

10. Glove mode, high-contrast sunlight theme, dynamic type to 200%.
11. Driving mode (voice-only, review deferred), detected by speed, Activity Recognition or car
    Bluetooth.
12. Duplicate merge suggestions, Ask the worker (round-trip in the earbud), SLA timers.
13. Daily digest by email plus in-app with AI patterns linked to their evidence.
14. Onboarding test flows (wake meter, noise test, button calibration, practice report).
15. Privacy log per shift, and auto-pause places.

**P2: later**

16. Density hexbin view, overlays (critical loads, HIFLD/PHMSA), saved views.
17. Android 16 Live Updates chip for recording.
18. Android Auto (only if a fitting category exists. Otherwise keep driving mode on the phone).
19. Per-user wake-word enrolment, if the engine supports it.

## 9. Open questions to test with real users

1. **Trigger:** will crews accept degraded music when the earbud mic is held open (mode A)? Or is
   the phone mic (mode B) or the button (mode C) the real-world winner? Measure missed wakes, false
   wakes per hour, and earbud battery per shift.
2. **Wake and end words:** which phrases are short, unlikely to occur in normal speech, and easy to
   say in Kannada-English? (Collect candidate phrases from crews, then false-trigger test them
   against a day of ambient recording.)
3. **Read-back:** do workers want the read-back immediately, batched ("you have 3 to confirm"), or
   only at end of shift? How much server latency will they tolerate before they'd rather defer?
4. **Read-back language:** Kannada TTS, English TTS, or mixed? Does a Kannada summary sound natural
   to them, or "bookish"?
5. **Confirmation threshold:** at what auto-confirm error rate do managers stop trusting the feed?
   What rate of being asked do workers find annoying? (Run a Wizard-of-Oz study first.)
6. **Uncertainty comprehension:** shown a corridor, a fuzzy wedge and a cloud, do managers send
   crews to the right place? Do they read the edge as the incident's extent? (Run a task-centred
   evaluation as Kinkeldey et al. recommend: "which asset would you inspect first?")
7. **"Behind me" semantics:** when driving, do workers mean road distance or straight-line
   distance? Do they mean "behind" along the road or relative to where they are facing?
8. **Gloves:** with the gloves crews actually wear (insulated lineman gloves, which do not conduct
   at all), is *any* touch interaction realistic, or must everything be earbud button plus voice?
9. **Privacy:** do workers trust "on-device wake word"? Does the privacy log change how they feel?
   Will unions or crews object to location tracking for the whole shift versus only during
   recordings?
10. **Manager workflow:** is the four-status model enough, or do utilities need "made safe" vs
    "repaired" distinctions? Who acknowledges: supervisor or dispatch?
11. **Questions vs reports:** can workers reliably tell the app they are asking (RAG) rather than
    reporting, or does the app need a separate wake phrase ("Hey Field, question…")?
12. **Photos:** a voice command ("take photo") versus a manual photo afterwards. How often do crews
    really have a free hand?

---

### Sources consulted (verified today)

- Android FGS background-start restrictions: https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start
- Android FGS types: https://developer.android.com/develop/background-work/services/fgs/service-types
- Android media buttons: https://developer.android.com/media/legacy/media-buttons ; HEADSETHOOK report: https://github.com/androidx/media/issues/2768
- Android permissions rationale / privacy toggles: https://developer.android.com/training/permissions/explaining-access ; https://source.android.com/docs/core/permissions/privacy-indicators
- Android touch target size: https://support.google.com/accessibility/android/answer/7101858
- Android 16 Live Updates: https://developer.android.com/develop/ui/views/notifications/live-update ; https://developer.android.com/about/versions/16/features/progress-centric-notifications
- Android for Cars app quality: https://developer.android.com/docs/quality-guidelines/car-app-quality
- Google conversation design, confirmations: https://developers.google.com/assistant/conversation-design/confirmations
- Alexa dialog and design principles: https://developer.amazon.com/en-US/blogs/alexa/alexa-skills-kit/2019/05/how-to-write-great-dialogs-for-alexa-skills ; https://developer.amazon.com/en-US/alexa/alexa-haus/design-principles
- Apple HIG Siri: https://developer.apple.com/design/human-interface-guidelines/siri
- NN/g intelligent assistants: https://www.nngroup.com/articles/intelligent-assistant-usability/ ; https://www.nngroup.com/articles/intelligent-assistants-poor-usability-high-adoption/
- Situational impairments: https://zhannina.github.io/papers/ubicomp16a.pdf ; https://faculty.washington.edu/wobbrock/pubs/siids-19.pdf ; https://faculty.washington.edu/leahkf/pubs/CHI2017-TouchscreenAccess.pdf
- Uncertainty visualisation: https://geography.wisc.edu/cartography/projects/publications/MacEachrenEtAl_2012_TVCG.pdf ; https://pure.psu.edu/en/publications/visualizing-geospatial-information-uncertainty-what-we-know-and-w/ ; https://repos.hcu-hamburg.de/handle/hcu/758 ; https://support.google.com/maps/answer/2839911
- Clustering: https://blog.mapbox.com/clustering-millions-of-points-on-a-map-with-supercluster-272046ec5c97 ; https://deck.gl/docs/api-reference/carto/cluster-tile-layer
- Comparable products: Esri Field Maps/Survey123 (links in 4.1), Raken https://www.rakenapp.com/features/daily-reports
- Sarvam code-mixed Kannada ASR: https://docs.sarvam.ai/api-reference-docs/getting-started/models/saarika.md

### Not verified (check before relying on them)

- Bluetooth SCO behaviour, latency and battery effect on specific earbuds.
- Exact rankings in MacEachren 2012. Ruginski 2016 and McKenzie 2016 findings.
- Google Play acceptable uses for `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`.
- Whether a reporting app qualifies for an Android Auto category.
- Procore, Fulcrum and QuickCapture feature details.
- Google TTS Kannada voice quality.
- Default state of Live Updates on stable Android 16.
- The Kannada command words, which are proposals to validate with crews.

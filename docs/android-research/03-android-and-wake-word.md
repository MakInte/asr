# 03: Android app and the wake-word pipeline

Research date: 2026-12-09. Scope: how to build the hands-free Android capture app (wake word starts a
recording, end word stops it, context logged alongside, upload, review) and how wake-word detection
works on phones and earbuds.

Status tags used below:
- **[verified]**: read in a primary source linked next to the claim.
- **[secondary]**: from a third-party page; confirm before relying on it.
- **[unverified]**: from general knowledge, or an engineering estimate. Measure before relying on it.

---

## 0. TL;DR

1. **The user is right.** "Hey Siri" and "OK Google" run a first-stage detector on a low-power
   always-on processor or DSP while the main CPU sleeps, then wake the main CPU to verify. Android
   exposes this path (Sound Trigger HAL, `HotwordDetectionService`, `AlwaysOnHotwordDetector`) only
   to the system or preinstalled assistant. **A Play Store app cannot use the DSP.** Our wake word has
   to run on the main CPU, inside a `microphone` foreground service, using the ordinary `AudioRecord`
   API.
2. **Start word:** use **Picovoice Porcupine** if a commercial licence fits the budget. It is the
   most accurate, lowest-CPU option, you create a custom word by typing it, and it ships a maintained
   Android SDK. The no-cost fallback is **sherpa-onnx open-vocabulary KWS** (Apache-2.0, no
   training) or a custom-trained **openWakeWord** model. Put every engine behind one
   `WakeWordEngine` interface so you can switch.
3. **End word:** run a **second, open-vocabulary keyword spotter (sherpa-onnx KWS) only while
   recording**, listening for a distinctive end phrase. Confirm it with **Silero VAD** (the end
   phrase must be followed by about 0.7 s of silence). Back that up with a **silence timeout**, a
   **maximum duration**, and the **notification or headset button**.
4. **Listen on the phone's built-in mic (or a wired headset), not the Bluetooth earbud mic.** A
   Bluetooth earbud mic needs an HFP/SCO "call" link. That link is narrowband (8 or 16 kHz),
   interrupts A2DP music, puts the phone in communication mode, and drains earbuds much faster than
   music playback. You can switch to the earbud mic after the wake word for the recording itself, as
   an option to test. You cannot reach the hotword hardware inside AirPods, Galaxy Buds or Pixel
   Buds.
5. **The platform allows always-listening only when the user starts it.** The `microphone`
   foreground service has to be started while the app is visible (for example, a "Start shift"
   button). Android 14+ throws if you create it from the background, and it cannot start from
   `BOOT_COMPLETED`. Add the `location` service type to the same service. Then no background-location
   permission is needed.
6. **Battery:** expect roughly **8 to 15 % of a 5000 mAh phone battery over a 9-hour shift** for
   always-on listening on the phone mic, plus about 1 to 3 % for recordings, GPS and uploads
   [unverified estimate; method in §6]. Keeping SCO open all day would empty most earbuds before
   the shift ends.

---

## 1. How "Hey Siri" and "OK Google" actually work, and what a third-party app can use

### 1.1 Dedicated low-power hardware: yes

- **Apple.** Apple's own write-up says the iPhone's **Always On Processor (AOP)**, a small low-power
  auxiliary processor, "has access to the microphone signal (on 6S and later)". It runs "a small
  version of the acoustic model (DNN)". When the score crosses a threshold, it wakes the main
  processor, which runs a larger DNN to check the phrase. The stated purpose is to avoid "running the
  main processor all day just to listen for the trigger phrase". Apple Watch uses a single-pass
  detector that runs only after a wrist raise. [verified]
  https://machinelearning.apple.com/research/hey-siri
- **Android.** AOSP defines a **Sound Trigger HAL (STHAL)**. Vendor "engines" listen for "acoustic
  events, like hotwords, in a low-power and privacy-sensitive manner". The HAL delivers a trigger
  event and then stops. After that, the app can read the audio "surrounding the time of the events"
  (the buffered preamble) through `AudioRecord`. AOSP states plainly: "apps using Sound Trigger are
  intended to be vendor provided rather than by independent developers." [verified]
  https://source.android.com/docs/core/audio/sound-trigger
  On Qualcomm phones the engine runs on the Hexagon/aDSP low-power island. On Pixel it runs on
  Tensor's always-on block. [unverified: vendor specifics are not in public docs]

### 1.2 The framework APIs on top of the DSP are system-only

| API | What it is | Third-party usable? |
|---|---|---|
| `SoundTrigger` / `SoundTriggerManager` | Framework access to the STHAL | No. Vendor/system only, per the AOSP quote above. [verified] |
| `VoiceInteractionService` | The "digital assistant" app component. Needs `BIND_VOICE_INTERACTION`. Only the **one user-selected default assistant** is active (`isActiveService()`). [verified] https://developer.android.com/reference/android/service/voice/VoiceInteractionService | Partly. Any app *can* declare one, and the user can choose it under Settings > Default apps > Digital assistant app. That gives you the assist gesture and possibly earbud assistant buttons (§3.6), but not the DSP. |
| `AlwaysOnHotwordDetector` (from `VoiceInteractionService.createAlwaysOnHotwordDetector`) | DSP keyphrase detector | Effectively no. It needs a vendor sound model and keyphrase enrollment through the system enrollment app. In practice only the preinstalled assistant has these. [unverified in detail] |
| `HotwordDetectionService` | Sandboxed second-stage verifier the system binds after a DSP or software trigger | No. The class is annotated `@SystemApi @hide` and requires `BIND_HOTWORD_DETECTION_SERVICE`. [verified] https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/android/service/voice/HotwordDetectionService.java |
| `CAPTURE_AUDIO_HOTWORD` permission and the `HOTWORD` audio source | Lets a hotword app share the mic | No. Protection level `signature\|system`, "Not for use by third-party applications" (seen in an AOSP commit mirror) [secondary]. Android's audio-sharing docs say only "a privileged app (like Google Assistant or an accessibility service)" holds it [verified]. https://developer.android.com/media/platform/sharing-audio-input |

**What a Play Store app can actually do:** open an ordinary `AudioRecord` (16 kHz mono PCM) inside a
foreground service of type `microphone` and run a software keyword spotter on the main CPU. The main
CPU cannot fully suspend while the mic is open, and that is the battery cost (§6).

Enterprise path [unverified, worth exploring later]: on a fleet of **dedicated, MDM-managed phones**
the app could be set as the default digital assistant. That would let earbud "assistant" gestures
and the assist gesture launch our capture flow. It still would not give DSP hotword access.

### 1.3 Audio-input sharing rules that affect us (Android 10+) [verified]

From https://developer.android.com/media/platform/sharing-audio-input:
- Two ordinary apps can never capture at the same time; one of them gets **silence**. A
  privacy-sensitive source (`VOICE_COMMUNICATION`, `CAMCORDER`, or `setPrivacySensitive(true)`)
  wins. Otherwise the app with visible UI wins, and between background apps the most recent starter
  wins.
- The Assistant (holder of `ROLE_ASSISTANT`) can keep listening alongside us unless we are
  privacy-sensitive.
- **During a voice call (`MODE_IN_CALL` or `MODE_IN_COMMUNICATION`) the call always gets the mic.**
  The wake word goes deaf during calls and Meet/Teams/WhatsApp calls.
- Register `AudioRecord.registerAudioRecordingCallback()` and watch
  `AudioRecordingConfiguration.isClientSilenced()`. Show a "paused (mic in use)" state instead of
  failing silently.

Design consequence: while **Idle-listening**, do *not* set privacy-sensitive, so we don't silence
the user's camera or dictation apps. While **Recording**, set `setPrivacySensitive(true)` so the
Assistant and other apps cannot cut into a report.

---

## 2. Wake-word engines a third-party app can use

### 2.1 Comparison

| Engine | Licence / cost | Custom word | Android | Accuracy / CPU (claims) | Notes |
|---|---|---|---|---|---|
| **Picovoice Porcupine** | SDK repo Apache-2.0, but every run needs a Picovoice **AccessKey** and usage is licensed per **monthly active user** [verified: https://github.com/Picovoice/porcupine, https://picovoice.ai/docs/faq/general/]. Plans: Free (limits not read), **Foundation about $6,000/yr** (startups under 5 years old with at most 20 staff), **Enterprise from about $30,000/yr** [secondary: https://www.activepieces.com/blog/picovoice-pricing-2026-free-foundation-enterprise, https://picovoice.ai/checkout]. Whether the Free plan allows commercial use is contested between sources; **confirm on picovoice.ai/pricing**. A third-party summary lists the Porcupine Foundation quota as about 100 users/month [secondary]. | Type the phrase in Picovoice Console and it trains in seconds. Models are platform-specific `.ppn` files. [verified: https://picovoice.ai/docs/porcupine/] | Maven Central; `PorcupineManager` (owns capture) or low-level `Porcupine` (feed your own frames); has a long-running service demo. [verified] | Vendor benchmark: "11.0x more accurate, 6.5x faster" than PocketSphinx/Snowboy on a Raspberry Pi 3. Vendor-published, not independent. [verified as a claim] | Languages: EN, FR, DE, IT, JA, KO, PT, ES (plus ZH on the selector). **No Hindi or Kannada**, but an English wake phrase works for Indian-English speakers. [verified] Multiple keywords add no runtime cost. |
| **openWakeWord** | Code Apache-2.0. **Pre-trained models CC BY-NC-SA 4.0 (non-commercial)** [verified: https://github.com/dscripka/openWakeWord]. A model you train yourself is yours. Check the licence of the shared Google speech-embedding backbone [unverified]. | Train on **synthetic TTS speech**: "several thousand" positive examples plus negative audio; a Colab gives a basic model in under an hour. [verified] | Upstream is Python only. Community Kotlin/ONNX port `xyz.rementia:openwakeword` (Apache-2.0, SDK 23+, onnxruntime-android 1.18) [secondary: https://github.com/Re-MENTIA/openwakeword-android-kt]; maintenance status unknown. | Target "<5 % false-reject, <0.5/h false-accept". One Raspberry Pi 3 core runs 15 to 20 models in real time. [verified] | Needs 16 kHz 16-bit PCM in 80 ms frames. CPU cost is higher than Porcupine because a shared embedding model runs every frame. [unverified magnitude] |
| **sherpa-onnx KWS** | Apache-2.0 [verified: https://github.com/k2-fsa/sherpa-onnx] | **Open vocabulary, no training.** Keywords are written as tokens in a text file, each with a per-keyword boosting score and a 0..1 trigger threshold. [verified: https://k2-fsa.github.io/sherpa/onnx/kws/index.html] | Kotlin API and prebuilt APKs. The same library also provides Silero VAD, streaming ASR and speech enhancement. [verified] | Small streaming Zipformer transducers (about 3.3M params: gigaspeech EN, wenetspeech ZH, zh-en 3M). No published FAR/FRR found. [verified models; accuracy unverified] | Best fit for the **end phrase** and for prototyping. Change phrases without retraining. Fewer libraries if we also use its VAD and enhancement. |
| **microWakeWord** | Licence file present; type not shown on the README (believed Apache-2.0) [unverified] https://github.com/kahrendt/microWakeWord | Train with Piper synthetic samples. The author warns the starter notebook "will likely" not give a usable model without much experimenting. [verified] | Targets TFLite **Micro**. On Android it would run through TFLite/LiteRT [unverified]. | Streaming MixConv, 40 features every 10 ms, inference every 30 ms, quantised. Very cheap. [verified] | "Early release". Relevant because the repo's **ESP32-S3 wearable** could run the *same* wake model (ESPHome uses it). |
| **Vosk** (grammar-restricted ASR) | Apache-2.0 [unverified from page; known from the repo] https://alphacephei.com/vosk/ | Any phrase via a restricted grammar. | Yes. Models about 50 MB; Indian English and Hindi models exist; no Kannada. [verified] | A full ASR decoder, so heavier than a dedicated KWS. Not ideal for always-on use. | Fine for offline command grammars and drafts. |
| **TensorFlow Lite KWS** (speech_commands-style) | Apache-2.0 | Fixed vocabulary; you collect or synthesise data and train. | LiteRT. | Depends on your training. | Do-it-yourself. Only worth it with an ML engineer. |
| **Sensory TrulyHandsfree / VoiceHub** | Commercial, contact sales. VoiceHub portal tools are free to try; no public pricing. [secondary: https://sensory.com/voicehub/] | VoiceHub builds custom wake words; also supports user-enrolled words. [secondary] | SDKs for Android/iOS/Linux and DSP targets. [secondary] | Industry incumbent in OEM hotwords. [unverified] | Consider only at enterprise scale. |
| Snowboy, PocketSphinx | Snowboy is discontinued; PocketSphinx accuracy is poor. | | | | Do not use. |

### 2.2 Recommendation: start word

1. **Production default: Porcupine.** It has the best accuracy-per-milliwatt, a maintained Android SDK,
   and type-to-train custom words, which fits "build custom tools" (each tool or customer gets its own
   word quickly). Budget for the Foundation or Enterprise tier and read the AccessKey terms. The SDK
   validates the key online, so check the offline-grace behaviour before relying on it in
   no-coverage field areas [unverified].
2. **Licence-free path:** sherpa-onnx KWS for the start word, or a **self-trained openWakeWord**
   model, which avoids the NC pre-trained models.
3. **Decide with our own measurements, not vendor claims.** Record about 2 h of real field audio
   (truck cab, wind, rain, generator, crew chatter) plus about 200 wake utterances from 10 or more
   speakers with Indian-English and Kannada accents. Measure false accepts per hour and false-reject
   rate for each engine. The existing `testset/` tooling can be extended for this.
4. **Phrase design:** pick 3 to 4 syllables with uncommon phonemes and no everyday words. For example
   "Hey Fieldnote" or "Okay Lineman", not "start", "record" or "hey phone". Avoid phrases a radio,
   or a colleague talking to the user, might say.

### 2.3 Recommendation: end word (layered)

During **Recording** only (not all day):
1. **sherpa-onnx open-vocabulary KWS** with a short list of distinctive end phrases, for example
   "end report", "over and out", "that's all". Use a high trigger threshold.
2. **VAD confirmation.** Accept the end phrase only if Silero VAD then sees at least about 700 ms of
   non-speech. This stops "…the end report from yesterday…" from cutting the dictation. Trim the end
   phrase from the audio using the KWS timestamp.
3. **Silence timeout fallback.** Stop after N seconds of no speech (default 8 s, configurable), with
   an earcon warning at N-3 s.
4. **Hard cap** (for example 5 minutes), plus the **notification "Stop" action** and the **headset
   button** (§3.6).

Porcupine could also detect the end word (extra keywords cost nothing), but an open-vocabulary end
list is easier to localise and change per tool.

Silero VAD: MIT (README badge text is inconsistent, so check `LICENSE`), about 2 MB, under 1 ms per
30 ms chunk on one CPU thread, 8 or 16 kHz [verified: https://github.com/snakers4/silero-vad].
Available through sherpa-onnx. WebRTC VAD is lighter but noisier on wind and rain; use it only as a
first gate if CPU is tight.

---

## 3. Bluetooth earbuds, wired headsets and button triggers

### 3.1 Why the earbud mic is a poor always-on source

- Ordinary (Classic) Bluetooth earbuds expose their mic **only through HFP**, which opens a
  **SCO/eSCO "call" link**. Codecs: **CVSD 8 kHz** narrowband (mandatory), **mSBC 16 kHz** wideband
  (if both sides support it), and in HFP 1.9 **LC3-SWB 32 kHz** [secondary:
  https://learn.microsoft.com/en-us/windows-hardware/design/accessory-guidelines/bluetooth-accessory-guidelines/bluetooth-accessory-guidelines-classic-audio,
  https://www.bluetooth.com/blog/a-technical-overview-of-lc3/]. Some phones fall back to CVSD even
  when mSBC is available [secondary].
- While SCO is up, the headset renders the HFP stream, not A2DP. **Music drops to call quality or
  pauses** [secondary: Microsoft accessory guideline]. Google's docs state that "Bluetooth classic
  lowers audio quality when using Bluetooth microphones" [verified:
  https://developer.android.com/develop/connectivity/bluetooth/ble-audio/overview].
- **LE Audio** (Android 13+) uses LC3 for both media and voice, supports input and output sampling
  "up to 32 kHz", and stereo mics. Select it the same way (`AudioDeviceInfo.TYPE_BLE_HEADSET`,
  `setCommunicationDevice`, `AudioRecord.setPreferredDevice`) [verified, same page]. Few business
  earbuds support LE Audio on the phone side yet. Most LE Audio headsets are dual-mode [verified].
- Routing API: `AudioManager.setCommunicationDevice(AudioDeviceInfo)` (API 31+) replaces
  `startBluetoothSco()` and `stopBluetoothSco()`, which are deprecated in API 34. The SCO state
  broadcasts are deprecated in favour of `addOnCommunicationDeviceChangedListener`. Call
  `clearCommunicationDevice()` when done [verified:
  https://developer.android.com/reference/android/media/AudioManager]. In practice you set
  `MODE_IN_COMMUNICATION` first, which changes system-wide audio behaviour (the volume keys control
  call volume, and other apps see a "call").
- **Battery.** Holding a SCO link keeps the earbud's radio and DSP in call mode the whole time. Earbud
  talk time is typically well below music listening time; Pixel Buds Pro 2 is rated 8 h listening
  with ANC on [verified: https://blog.google/products/pixel/google-pixel-buds-pro-2/], and its talk
  time figure was not retrieved. An all-day SCO link would very likely empty the buds before a 9 to
  10 h shift ends [unverified, must measure]. The phone side also pays for the radio, perhaps 10 to
  25 mA [unverified].
- **Latency** to bring SCO up after a trigger is typically several hundred ms to about 2 s,
  device-dependent [unverified; measure with `OnCommunicationDeviceChangedListener` timestamps]. The
  first words would be lost unless the user waits for an earcon.

### 3.2 On-bud hotwords (AirPods, Galaxy Buds, Pixel Buds)

- AirPods support "Hey Siri" (or "Siri") hands-free, and Apple describes its voice-trigger systems as
  running on-device across its devices, including AirPods [secondary:
  https://machinelearning.apple.com/research/voice-trigger]. Whether detection runs on the bud's
  H-series chip or partly on the iPhone is not documented publicly [unverified].
- Galaxy Buds (Buds Pro, 2 Pro, 3, 3 Pro, Live…) offer **Bixby voice wake-up**, configured in the
  Galaxy Wearable app [verified: https://www.samsung.com/us/support/answer/ANS10003614/].
- Pixel Buds Pro support hands-free "Hey Google", enabled from the phone's Assistant settings [verified:
  https://support.google.com/googlepixelbuds/answer/7560032].
- **None of these offers a third-party API.** The hotword is bound to the vendor assistant. Our app
  can neither register a phrase on the bud nor receive its trigger, except possibly by being the
  phone's default digital assistant (§1.2, §3.6) [unverified per model].

### 3.3 Wired headsets

A wired or USB-C headset mic is an ordinary input device (`TYPE_WIRED_HEADSET` / `TYPE_USB_HEADSET`).
It needs no SCO and doesn't change call mode, and keeping it open all day costs about the same as the
built-in mic. It is the **best always-on source** for users who accept a wire: close-talk SNR at the
mouth with no Bluetooth penalties.

### 3.4 Recommended mic architecture

| Phase | Default source | Why |
|---|---|---|
| Idle-listening | **Phone built-in mic** (or wired headset if present). `VOICE_RECOGNITION` source, 16 kHz mono. | No SCO, music unaffected, earbuds last the shift. Works best with the phone in a chest pocket, holster or lanyard; trouser pockets muffle badly. |
| Recording | Same mic by default. **Optional setting "record via earbud mic"**: on wake, call `setCommunicationDevice(BT device)`, play an earcon once routing is confirmed, then record from the earbud. On end, clear it. | The earbud mic is at the mouth with beamforming, which may beat a pocketed phone in wind. Costs: narrowband or wideband quality, music interruption, setup delay. **A/B test on real hardware**; record both mics in parallel during the pilot when possible. |

### 3.5 Feedback without a screen

Play short **earcons** (wake detected, recording, stopped, uploaded, transcript ready) through the
normal media route (A2DP) with `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`. Optionally use TTS to read the
transcript back, and accept "confirm" or "cancel" with the same open-vocabulary KWS. That makes
review hands-free too (step 4 of the target pipeline).

### 3.6 Non-voice triggers

- **Headset media button.** Our foreground service can hold an active `MediaSession` (androidx
  `media3` `MediaSession` or `MediaSessionCompat`) and receive `KEYCODE_HEADSETHOOK` and
  `KEYCODE_MEDIA_PLAY_PAUSE` presses. Android routes media buttons to the *most recently active*
  playing session, so if the user plays Spotify, Spotify gets the press [unverified detail; well-known
  behaviour]. Long-press is often consumed by earbud firmware or the OS for the assistant. Treat the
  button as a best-effort secondary trigger, mainly on wired headsets.
- **Default digital assistant role** on managed devices (see §1.2): the earbud assistant gesture and
  long-press power would open our `VoiceInteractionService` session. A `VoiceInteractionService`
  provider is also on the list of apps exempt from while-in-use FGS restrictions [verified:
  https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start]. This is
  worth a spike for MDM fleets.
- A **notification action**, **home-screen widget** and **Quick Settings tile** cover Start/Stop.
  Notification and widget interactions are listed FGS-start exemptions [verified, same page].

---

## 4. Android platform constraints (Android 14, 15 and 16)

### 4.1 Foreground service types [verified]

Source: https://developer.android.com/develop/background-work/services/fgs/service-types

| Type | Manifest permission | Runtime prerequisite | Note |
|---|---|---|---|
| `microphone` | `FOREGROUND_SERVICE_MICROPHONE` | `RECORD_AUDIO` granted | `RECORD_AUDIO` is **while-in-use**. You "cannot create a `microphone` foreground service while your app is in the background" and cannot launch it from `BOOT_COMPLETED`, apart from a few listed exemptions. |
| `location` | `FOREGROUND_SERVICE_LOCATION` | Location services on and COARSE or FINE granted | Also while-in-use. You cannot create it from the background unless you hold `ACCESS_BACKGROUND_LOCATION`. |
| `dataSync` | `FOREGROUND_SERVICE_DATA_SYNC` | none | Android 15: 6 h/24 h timeout, and no start from `BOOT_COMPLETED`. Don't use it; use WorkManager instead. |

Declare one service with `android:foregroundServiceType="microphone|location"`. Start it from the
**visible** activity ("Start shift") or from a notification or widget tap. Then it can keep mic and
location access all shift without `ACCESS_BACKGROUND_LOCATION`. That avoids the much stricter
background-location Play review (§4.4).

### 4.2 Starting from the background [verified]

Source: https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start
- Since Android 12, apps can't start an FGS from the background except in listed cases (notification,
  widget or bubble interaction, exact alarm, FCM high-priority message, battery-optimisation
  exemption, Companion Device Manager, and others).
- **However**, for types that need while-in-use permissions (mic, location, camera), "it cannot
  *create* the service while the app is in the background, **even if the app falls into one of the
  exemptions**", except for these: started by a system component, by widget or notification
  interaction, by a `PendingIntent` from a visible app, by a device-owner DPC, **by the
  `VoiceInteractionService` provider**, or with `START_ACTIVITIES_FROM_BACKGROUND`. On Android 14+,
  violating this throws `SecurityException` immediately.
- Consequence: **if the OS or an OEM killer kills the process, the app cannot silently restart
  listening.** Post a high-priority notification ("Listening stopped — tap to resume"). The tap is an
  allowed restart path. `START_STICKY` restarts happen from the background and will not regain the
  mic [unverified edge case; test].
- Android 15: `BOOT_COMPLETED` receivers cannot launch `microphone`, `dataSync`, `mediaPlayback`,
  `phoneCall` or `mediaProjection` FGS, and `SYSTEM_ALERT_WINDOW` only helps if an overlay is
  actually visible [verified: https://developer.android.com/about/versions/15/behavior-changes-15].

### 4.3 Doze, App Standby, Android 16 job quotas, OEM killers

- **Doze** suspends network, ignores wakelocks, and defers alarms, jobs and WorkManager. **App
  Standby** doesn't apply while the app has a foreground service [verified:
  https://developer.android.com/training/monitoring-device-state/doze-standby]. Continuous audio
  capture keeps the device effectively out of deep idle in practice [unverified]. Still, design uploads
  for deferral.
- The battery-optimisation exemption (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`) is restricted by
  Play policy to apps whose core function would otherwise break. Most apps should send the user to
  `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` instead [verified, same page]. Our case (a safety or
  field workforce tool) is arguable, so justify it in the Play declaration, or push it through MDM
  for managed fleets.
- **Android 16**: WorkManager and JobScheduler jobs that run **while an FGS is running** now count
  against the job runtime quota. Use **expedited work** for user-confirmed uploads, or
  **user-initiated data transfer jobs** for large ones [verified:
  https://developer.android.com/about/versions/16/behavior-changes-all].
- **OEM battery killers.** dontkillmyapp.com ranks Huawei, Xiaomi, OnePlus and **Samsung** worst
  (5/5), then Meizu, Asus, Oppo and others. AOSP/Pixel, Nokia and HTC are best [verified:
  https://dontkillmyapp.com/]. Ship an onboarding checklist with per-OEM deep links (Samsung "Never
  sleeping apps", Xiaomi "Autostart" and "No restrictions") and a **self-test** that detects being
  killed (heartbeat gaps in the session log).

### 4.4 Privacy indicator and Play policy

- **Mic indicator.** On Android 12+ the status bar shows a green mic dot whenever a non-system app
  captures audio (active = running or used in the last 5 s) [verified:
  https://source.android.com/docs/core/permissions/privacy-indicators]. It is **always on** while we
  listen, and that cannot be hidden. Explain it in onboarding as a feature. If the user flips the
  global mic toggle, we receive silence, which `isClientSilenced` reports, so detect it.
- **Play FGS declaration.** Apps targeting 14+ declare each FGS type in Play Console (App content).
  For the microphone type: describe the feature and its user impact, and give a video link that shows
  the user starting mic recording or voice commands. Usage must also meet the Device and Network
  Abuse policy [verified: https://support.google.com/googleplay/android-developer/answer/13392821].
  No Play policy names "always-on wake word" explicitly [unverified gap]. Mitigate with explicit
  user-started shifts, a persistent notification, a visible Stop control, and an auto-stop at
  shift end.
- **Background location** (only if we ever need it) requires a prominent in-app disclosure containing
  "location" and "when the app is closed", shown before the permission prompt, plus a declaration form
  and a video of 30 s or less. "Background location may only be used when it provides a significant
  benefit" [verified: https://support.google.com/googleplay/android-developer/answer/9799150]. **Avoid
  it** by using the FGS `location` type started in the foreground.
- **Enterprise distribution** (Managed Google Play private app or MDM sideload) avoids most of the
  consumer review friction, and device-owner status unlocks FGS start exemptions (§4.2).

---

## 5. On-device audio capture and processing

### 5.1 Capture

- **`AudioRecord` (Kotlin) is enough.** Latency doesn't matter for KWS, and 16 kHz mono 16-bit
  needs about 32 KB/s. Use **Oboe/AAudio** (https://github.com/google/oboe) only if the wake-word,
  VAD or denoise chain moves fully into C++ and you want to avoid JNI copies.
- **Source: `VOICE_RECOGNITION`** ("tuned for voice recognition") or `UNPROCESSED` if
  `AudioManager.getProperty(PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)` is true. Avoid
  `VOICE_COMMUNICATION` while idle: it is privacy-sensitive (it would block other apps) and applies
  heavy AEC/NS that changes from device to device [verified definitions:
  https://developer.android.com/reference/android/media/MediaRecorder.AudioSource;
  sharing rules in §1.3].
- **Sample rate: 16 kHz mono PCM16** for everything. Porcupine, openWakeWord, sherpa-onnx, Silero
  and Whisper all consume 16 kHz. Capture at 48 kHz only if a 48 kHz denoiser such as DeepFilterNet
  or RNNoise runs on the phone; otherwise denoise on the server.
- **Pre-roll ring buffer.** Keep the last 2 s of audio in memory. On wake, start the session file
  from the wake-word *end* timestamp (so the wake word is excluded) and keep the ring as context.
- **Timestamps.** Use `AudioRecord.getTimestamp(ts, AudioTimestamp.TIMEBASE_BOOTTIME)` (API 24+). It
  maps a frame position to `elapsedRealtimeNanos`, the same clock as `Location.getElapsedRealtimeNanos()`
  and sensor timestamps (§5.5).

### 5.2 Denoise: server-side, keep the raw audio

| Option | Licence | Rate | Fit |
|---|---|---|---|
| Android `NoiseSuppressor` effect | platform | device | Quality and availability vary by device (`isAvailable()`). Some devices already insert NS by source. "Mostly used by voice communication applications". [verified: https://developer.android.com/reference/android/media/audiofx/NoiseSuppressor] Don't rely on it. |
| RNNoise | BSD-3-Clause | 48 kHz | Tiny, CPU-friendly, mediocre on wind. [verified licence and rate: https://github.com/xiph/rnnoise] |
| DeepFilterNet 2/3 | MIT or Apache-2.0 | 48 kHz full-band | Strong quality and real-time on a desktop CPU. No official mobile build. [verified: https://github.com/Rikorose/DeepFilterNet] |
| sherpa-onnx speech enhancement (GTCRN, DPDFNet) | Apache-2.0 | 16 kHz | Easiest on-device option if needed. [verified listing: https://github.com/k2-fsa/sherpa-onnx] |

**Recommendation:** upload the **unprocessed 16 kHz original**. Denoise on the server (DeepFilterNet
at 48 kHz can still clean 16 kHz audio after resampling), then run STT on both the raw and the
denoised audio during evaluation. Speech enhancement can *raise* ASR word error on robust models like
Whisper because of artefacts [unverified for this dataset; well documented in the literature]. So
measure it on `testset/` before making it the default. The server keeps the option to re-process
later. On the phone, denoise only for (a) the optional earbud review playback or (b) a hint that the
SNR is too low ("too windy, move to shelter").

### 5.3 On-device STT for offline drafts (optional)

| Option | Notes |
|---|---|
| **sherpa-onnx streaming Zipformer** (Apache-2.0) | Real-time streaming English partial transcripts; it is already the KWS/VAD library. Indic coverage is not listed on the README [unverified]. |
| **whisper.cpp** (MIT) | The official Android example recommends **tiny or base** models on phones [verified: https://github.com/ggml-org/whisper.cpp/tree/master/examples/whisper.android]. Kannada quality from tiny/base is likely poor [unverified]. Useful as an English-only offline draft. |
| Android `SpeechRecognizer.createOnDeviceSpeechRecognizer` | API 31+, but now marked **"Deprecated in API level 10000"** (a pending deprecation in preview SDK docs). The class doc warns it is "not intended to be used for continuous recognition". Language availability depends on the device's recognition service, and it captures audio itself [verified: https://developer.android.com/reference/android/speech/SpeechRecognizer]. **Don't build on it.** |

The server STT (Whisper large-v3, already in `*/server/vrec/`) stays authoritative. The on-device
draft only shows "you said…" when offline and is replaced when the server transcript arrives.

### 5.4 Context sensors

- **Location.** Use `FusedLocationProviderClient`: **PRIORITY_HIGH_ACCURACY at 1 s while Recording**,
  and **PRIORITY_BALANCED_POWER_ACCURACY every 30 to 60 s while Idle-listening**. The idle
  breadcrumb trail is essential. "5 miles **behind me**" can only be resolved by back-projecting
  along the **path already travelled**, so keep a rolling 60-minute trail in memory or Room and
  attach it to each session.
- **Heading.** Use `Sensor.TYPE_ROTATION_VECTOR`, then `SensorManager.getRotationMatrixFromVector` and
  `getOrientation` to get the azimuth (magnetic). Add `GeomagneticField` declination to get true
  north. **Caveat:** a phone in a pocket or holster doesn't point where the user faces. Log three
  candidates with a `heading_source` field: (1) GNSS **course over ground**
  (`Location.getBearing()`, valid when speed is above about 1 m/s); (2) device azimuth; (3) the
  vector from the trail (position now minus position 30 s ago). The server-side resolver picks among
  them and widens the uncertainty "cloud" when they disagree.
- Optionally log speed, activity recognition (in vehicle or on foot), barometric altitude, battery,
  and network type. Each is just another JSONL event type.

### 5.5 Time alignment

- **Monotonic master clock:** `SystemClock.elapsedRealtimeNanos()`. It is monotonic and keeps
  counting in deep sleep. `Location.getElapsedRealtimeNanos()` uses the same clock and "can be
  compared with `SystemClock.elapsedRealtimeNanos()` to reliably order or compare locations".
  `getTime()` is not monotonic ("can jump forwards or backwards") [verified:
  https://developer.android.com/reference/android/location/Location].
- **UTC anchors:** at session start and every 60 s, write a pair
  `{mono_ns, utc_ms (System.currentTimeMillis), gnss_utc_ms (Location.getTime of a GPS fix, if
  available)}`. The server fits mono→UTC and flags clock skew.
- **Audio:** write `audio_anchor` events `{mono_ns, frame_pos}` from `AudioRecord.getTimestamp`
  every few seconds. Sample index → mono_ns is then a linear fit, which absorbs drift.
- Sensor `SensorEvent.timestamp` is in elapsedRealtime nanoseconds on modern devices [unverified for
  all OEMs]. Sanity-check it against `elapsedRealtimeNanos()` at the first event.

### 5.6 Session file format

```
sessions/<session_uuid>/
  manifest.json      # schema_version, app/sdk version, device, tool_id/report_type, mic route,
                     # codec, sample_rate, wake engine + model id, start/end reasons, user id
  audio.flac         # 16 kHz mono 16-bit (FLAC is lossless and about 50 % of WAV); WAV while recording
  events.jsonl       # one JSON object per line, append-only, fsync on state changes
  draft.txt          # optional on-device draft transcript
```

`events.jsonl` (every line has `t_mono_ns` and `type`; `t_utc_ms` is derived and optional):
```json
{"t_mono_ns":81234567890123,"type":"clock_anchor","utc_ms":1765267200123,"gnss_utc_ms":1765267200119}
{"t_mono_ns":81234567990000,"type":"wake","engine":"porcupine","keyword":"hey_fieldnote","score":0.91}
{"t_mono_ns":81234568000000,"type":"audio_anchor","frame_pos":0,"sample_rate":16000}
{"t_mono_ns":81234569000000,"type":"location","lat":12.9716,"lon":77.5946,"acc_m":4.1,"speed_mps":13.2,"bearing_deg":182.0,"provider":"fused"}
{"t_mono_ns":81234569100000,"type":"heading","azimuth_true_deg":175.4,"source":"rotation_vector","accuracy":3}
{"t_mono_ns":81234590000000,"type":"vad","speech":false,"dur_ms":900}
{"t_mono_ns":81234590500000,"type":"end","reason":"end_phrase","phrase":"end report"}
```
Publish the event schema as **JSON Schema** in a shared `schemas/` directory, used by the Kotlin SDK
(kotlinx.serialization) and the Python server (pydantic). New "conditionals" or sensors are new
`type` values. Consumers ignore unknown types, so the format can grow without breaking readers.

---

## 6. Battery budget for an 8 to 10 h shift [unverified estimate; measure]

Assumptions: a 5000 mAh, 3.85 V phone (about 19 Wh); screen off most of the shift; 20 reports of
about 1 min each; LTE. A baseline idle phone with no app in deep sleep draws about 10 to 20 mA.

| Component | Estimated average draw | 9 h total | % of 5000 mAh |
|---|---|---|---|
| Mic path open continuously (audio HAL and codec active, AP kept out of suspend, little cores at low frequency) | 30–60 mA | 270–540 mAh | 5–11 % |
| Wake-word inference: Porcupine (lower) to openWakeWord (higher) | 3–15 mA | 27–135 mAh | 0.5–3 % |
| Idle location breadcrumb (balanced, 30–60 s) | 2–5 mA | 18–45 mAh | 0.4–1 % |
| Recording: 20 min of high-accuracy GNSS, sensors, KWS and VAD | ~100 mA × 0.33 h | ~35 mAh | 0.7 % |
| Uploads (20 × ~0.5 MB FLAC) and transcript round-trips | — | ~10–20 mAh | 0.3 % |
| Optional on-device draft STT (whisper base, ~20 s of big-core CPU per report) | — | ~50 mAh | 1 % |
| **Total (phone mic, no SCO)** | | **~400–800 mAh** | **~8–16 %** |
| *If SCO were held all day*: phone radio | +10–25 mA | +90–225 mAh | +2–5 % phone. **Earbuds likely empty mid-shift.** |

How to replace these estimates with measurements: run 3 phones (a Pixel, a Samsung, and a budget
Xiaomi or Redmi) through a scripted 9 h day. Use `adb shell dumpsys batterystats` and Battery
Historian, plus on-device power rails where available (Pixel ODPM in Perfetto), comparing "listening
on" and "listening off". If the measured cost goes over about 15 %, mitigations are: gate the KWS with
an energy or VAD pre-filter; pause listening while the phone is face-down or charging-off-shift;
schedule shift hours; or use a hardware trigger (button or the existing ESP32-S3 wearable running
microWakeWord, sending a BLE "start" event).

---

## 7. Recommended app architecture

### 7.1 Stack

Kotlin, Jetpack Compose (Material 3), coroutines and Flow, Hilt (or Koin) for DI, Room, DataStore,
WorkManager, Play Services Location, kotlinx.serialization, OkHttp/Retrofit (or Ktor client), and
native engines through AAR dependencies (Porcupine, sherpa-onnx, onnxruntime-android). minSdk 26,
target and compile SDK 36. Make sure every `.so` is **16 KB-page aligned**: Android 15+ devices may
use 16 KB pages, and Android 16 shows a compatibility dialog for 4 KB-aligned apps [verified:
https://developer.android.com/about/versions/16/behavior-changes-all]. Check this for each native
engine.

### 7.2 Capture service state machine (in `CaptureService`, FGS `microphone|location`)

```
             start shift (visible UI / notif / widget)
 [Off] ───────────────────────────────────────────────▶ [IdleListening]
   ▲   stop shift / end of shift time                     │  wake word / button
   └──────────────────────────────────────────────────────┤
                                                          ▼
 [Paused] ◀── call active / mic silenced ──  [Recording] ──(end phrase+VAD | silence | max | Stop)──▶ [Finalizing]
   │ (auto-resume when unsilenced)                ▲ cancel phrase → discard                    │ write FLAC, manifest,
   └──────────────────────────────▶ IdleListening │                                            │ optional draft STT
                                                                                               ▼
                                   [Queued] ──(WorkManager upload, retry w/ backoff)──▶ [Uploaded/Transcribing]
                                                                                               │ transcript returned (FCM or poll)
                                                                                               ▼
                                   [AwaitingReview] ──(confirm by voice/tap, edits)──▶ [Submitted] ──▶ [Processed]
                                          └──(reject / re-record)──▶ [Discarded]
```

- The service owns only **IdleListening, Recording, Finalizing and Paused**. Everything after
  **Queued** is a Room row driven by WorkManager and the UI, so a process death never loses a
  report.
- Each transition is logged as an event and persisted, which makes the state machine testable as a
  pure Kotlin reducer (`(State, Event) -> (State, Effects)`) in the JVM-only core module.
- Return to IdleListening as soon as Finalizing ends. The user can file the next report before the
  previous one is reviewed.

### 7.3 Local queue and upload

- Room tables: `session(id, state, created_mono, created_utc, report_type, mic_route, file_path,
  bytes, sha256, server_id, transcript, review_state, error, attempts)` and `trail_point(...)`.
- Upload: a `CoroutineWorker`, **expedited** (`setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)`),
  `NetworkType.CONNECTED`, exponential backoff, and a **unique work** name per session. Use a
  resumable or chunked upload (tus or S3 multipart) keyed by the session UUID, and make the server
  endpoint idempotent on that UUID.
- Transcript return: FCM data message (high priority only for user-visible "transcript ready") with a
  polling fallback.
- Encrypt files at rest (Jetpack Security, or file-based encryption on a managed device) because the
  audio can contain sensitive operational data.

### 7.4 Gradle module layout (reusable SDK and reference app)

```
android/
  core-model/          (Kotlin JVM/KMP)  session + event schema, state machine reducer, report-type registry API
  core-audio/          (Android lib)     AudioRecord capture, ring buffer, routing (built-in/wired/BT), recording callback,
                                         FLAC/WAV writer, AudioTimestamp anchoring
  wakeword-api/        (Kotlin)          interface WakeWordEngine { start(frames: Flow<ShortArray>): Flow<Detection> }
  wakeword-porcupine/  (Android lib)     adapter (separate so the licensed dependency is optional)
  wakeword-sherpa/     (Android lib)     sherpa-onnx KWS + Silero VAD (+ optional enhancement / streaming ASR)
  wakeword-oww/        (Android lib)     openWakeWord ONNX adapter (custom models only)
  context-sensors/     (Android lib)     fused location trail, rotation-vector heading, activity, clock anchors
  storage/             (Android lib)     Room DB, session repository, file store, encryption
  sync/                (Android lib)     WorkManager workers, API client generated from OpenAPI, FCM handler
  capture-sdk/         (Android lib, published AAR)  facade: CaptureSdk.configure(tool = ToolConfig(...))
                                         + CaptureService + notification + earcons
  ui-components/       (Compose lib)     review screen, map preview, onboarding/OEM checklist
  app-fieldcrew/       (application)     reference app ("utilities field crew"); other tools = new thin apps
schemas/               JSON Schema (events, manifest) + OpenAPI (server)  ← shared with server
server-sdk/            Python package wrapping vrec endpoints + pydantic models generated from schemas/
```

Each custom tool (construction daily log, inspection) is a thin `app-*` module that supplies a
`ToolConfig`: wake and end phrases, report types, extra sensors, review-screen fields, and the server
"conditionals" pipeline id. The SDK modules stay unchanged.

---

## 8. Open questions and next experiments

1. Porcupine: confirm on picovoice.ai/pricing whether the Free plan allows commercial use, get a
   Foundation quote, and check AccessKey offline behaviour. **[unverified]**
2. Bench test: Porcupine vs sherpa-onnx KWS vs custom openWakeWord on field noise with Indian-English
   speakers (false accepts per hour and false-reject rate). Extend `testset/`.
3. Measure the battery cost per §6 on Pixel, Samsung and Xiaomi; measure SCO bring-up latency and
   earbud drain.
4. A/B the phone mic in a chest pocket against the earbud HFP mic (mSBC and CVSD) for Whisper word
   error rate, raw vs DeepFilterNet.
5. Spike: our app as default digital assistant on an MDM device. Does the earbud long-press reach
   our `VoiceInteractionService`?
6. Check whether a Quick Settings `TileService` click counts as an allowed while-in-use FGS start.
   **[unverified]**
7. Check the licence of the openWakeWord embedding backbone before shipping custom oWW models.
   **[unverified]**

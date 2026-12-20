# 42: iOS app

Research date: 2026-12-14. Scope: feature-list idea 42. Can the Android design (visible "Start shift", always-on on-device keyword spotting, RAM-only pre-roll, earbud mic, TTS read-back, voice confirm, 1 Hz location trail while recording) be built on iOS 26 and 27? What could a v1 honestly promise?

Tags used below:
- **[V]**: confirmed in the primary source linked next to the claim (Apple docs, App Review Guidelines, WWDC transcript, or an Apple engineer's forum answer).
- **[U]**: not confirmed from a primary source. It comes from a developer report, a vendor page, or our own reasoning. Test it before relying on it.

---

## Verdict

1. **The core design is possible on iOS.** An app with the `audio` background mode that activates its audio session **in the foreground** may keep recording in the background "indefinitely (as long as its session is active)". That is an Apple DTS engineer's answer, from May 2026 on iOS 26.5. [V] https://developer.apple.com/forums/thread/826462 . Apple's `record` category docs say the same thing: add `audio` to `UIBackgroundModes` "to continue recording audio when your app transitions to the background (for example, when the screen locks)". [V] https://developer.apple.com/documentation/avfaudio/avaudiosession/category-swift.struct/record
2. **iOS enforces our safety rule for us.** A third-party app cannot start a recording from the background. In Apple DTS's words: "There's a privacy block in place that prevents recording sessions from activating in the background." Only CallKit, LiveCommunicationKit and PushToTalk get around it, and only for communication apps. [V] https://developer.apple.com/forums/thread/816408 . So the visible "Start shift" is not just our rule. It is the only way in.
3. **The weak point is recovery, not staying alive.** Once the session dies, the app cannot reopen the mic until the worker brings it to the foreground. The session can die from a phone call, Siri, another app's audio, a crash or a memory kill. Developers report that reactivating after a call fails while the app is in the background [U] https://developer.apple.com/forums/thread/813278 (no Apple reply). Android's foreground service can restart its own `AudioRecord`, but iOS cannot. **Plan for "listening stopped, tap to resume" as a normal event, several times a shift.**
4. **Hands-free start from a locked phone is not available.** Siri, the Action button, a Live Activity button and a Bluetooth button cannot open the mic from the background. Apple DTS says `AudioRecordingIntent` does not change this [V] https://developer.apple.com/forums/thread/816408 . Those triggers can only open the app or act on a session that is already running.
5. **What a v1 iOS app can honestly promise:** "After you tap Start shift, say the wake phrase any time, with the phone locked. If a call, Siri or another app takes the mic, the app tells you and you tap once to resume." It should not promise listening through every interruption, an Apple Watch or CarPlay mode, or earbud-mic-all-shift (see the table). Battery cost has no Apple figure. It must be measured. [U]

### iOS vs Android at a glance

| Capability | Android (built) | iOS v1 | Source |
|---|---|---|---|
| Listening starts only after a visible Start | Foreground service started from the UI | Audio session activated in the foreground. Starting from the background is blocked by the OS | [V] thread 816408 |
| Listening survives the screen locking | Yes (`microphone` FGS) | Yes, with `UIBackgroundModes` `audio` and a session that stays active | [V] `record` docs, thread 826462 |
| Persistent "you are being listened to" sign | Ongoing notification | Orange mic dot (system), plus our Live Activity | [V] https://support.apple.com/108331 , ActivityKit docs |
| Resume after a phone call while backgrounded | App restarts `AudioRecord` itself | Reported to fail until the app is opened [U]. Design for a tap to resume | thread 813278 (no Apple reply) |
| Restart after the app is killed | Recovery in T2.9; the worker still has to restart the shift | Same: needs the worker to open the app | [V] thread 816408 |
| On-device keyword spotting (sherpa-onnx) | Yes | Library supports iOS arm64 and Swift [V]. Background CPU limits are unpublished [U] | sherpa-onnx README; EXC_RESOURCE docs |
| DSP / low-power hotword hardware | Not available to apps | Not available to apps (no public API found) [U] | — |
| Earbud mic all shift | Possible (SCO), not advised | Possible (HFP), not advised. iOS 26 adds a high-quality AirPods mode | [V] WWDC25 251 |
| Earbud button starts a Report | Planned (T5.12) | Not for our use. AirPods capture events go only to camera apps in the foreground | [V] AVCaptureEventInteraction docs |
| 1 Hz location while recording | `location` FGS type | `location` background mode with `allowsBackgroundLocationUpdates`, started in the foreground. Blue indicator | [V] CoreLocation docs |
| Fleet distribution | Play Console / managed Play | Custom app via Apple Business and MDM. App Review still applies | [V] https://developer.apple.com/custom-apps/ |

---

## 1. Keeping the mic open for a whole shift

### 1.1 What the platform allows [V]

- **Background mode.** `UIBackgroundModes` has an `audio` value. There is no separate recording mode. [V] https://developer.apple.com/documentation/bundleresources/information-property-list/uibackgroundmodes . Apple's capability page describes `audio` only as "The app plays audible content in the background". It does not mention recording. [V] https://developer.apple.com/documentation/xcode/configuring-background-execution-modes . The recording permission comes from the `record` category docs quoted in the Verdict. [V]
- **The recipe from Apple DTS** (Kevin Elliott, May 2026, iOS 26.5): "1. Have the 'audio' background category. 2. ONLY activate your audio session in the foreground." He recommends `playAndRecord` if the app also plays audio, otherwise `record`. He warns that higher-level APIs often activate or deactivate the session themselves, so avoid them. [V] https://developer.apple.com/forums/thread/826462
- **How long.** In the same thread, DTS says `backgroundTimeRemaining` is infinite "because your app has the 'audio' background category and an active audio session, which means it's allowed to stay active indefinitely (as long as its session is active)." Also: "Unless your audio session deactivated, the system wouldn't have ended your process assertion." iOS 26 does not treat recording without playback differently ("No."). [V] same thread
- **Not every case works.** The developer in that thread was still killed at about 50 s of background. DTS did not find the cause, said "50s isn't a standard system time", and pointed at the `runningboardd` termination reason in the system log. [V] same thread. We need our own device test (Open questions).

**Category choice for us:** `playAndRecord`, because the same session must play earcons and TTS read-back. The `record` category silences "virtually all output on the system". [V] `record` docs. Never deactivate the session between Sessions or around TTS. A deactivation in the background cannot be undone (1.3).

### 1.2 The orange indicator [V]

From iOS 14, an orange dot (an orange square with Differentiate Without Colour) means "the microphone is being used by an app on your iPhone." [V] https://support.apple.com/108331 . It stays on for the whole shift. That suits our trust rules, but workers need to hear about it at onboarding. Control Center shows which app is using the mic. [U] (community answers only. Apple's page does not say)

### 1.3 Interruptions

- **What interrupts.** The `record` category "doesn't prevent phone calls, alarms, or other nonmixable audio sessions from interrupting the audio session." [V] `record` docs. Siri also interrupts recording. Developers report that on iOS 27, audio recorded before a Siri interruption is lost from an `AVAudioRecorder` file [U] https://developer.apple.com/forums/thread/852971 (no Apple reply). We write our own chunks from a buffer tap, so this particular bug should not reach us. [U]
- **Incoming calls.** `setPrefersNoInterruptionsFromSystemAlerts(true)` (iOS 14.5+) keeps the session running while a call rings as a banner. "The system only interrupts the audio session if the user accepts the call." It has no effect if the worker uses the full-screen call style. [V] https://developer.apple.com/documentation/avfaudio/avaudiosession/setprefersnointerruptionsfromsystemalerts(_:)
- **New in iOS 27.** `AVAudioSession` posts life-cycle notifications (`didBecomeInactiveNotification`, `resumptionRecommendationNotification`). They replace the begin/end interruption pair, which is deprecated after iOS 26. Apple says the new ones "don't get out of sync when the system can't deliver an end event." [V] https://developer.apple.com/documentation/avfaudio/handling-audio-interruptions . Support both, since the pilot will have iOS 26 and 27 phones.
- **Resuming in the background.** One developer reports that after a call, `setActive(true)` fails with `560557684` ("!int") until the app comes to the foreground. Delays and retries do not help. [U] https://developer.apple.com/forums/thread/813278 (no Apple reply). This is consistent with DTS's "only activate in the foreground" rule, but nobody at Apple has confirmed it for the resume case. [U]
- **Our handling (design).** On deactivation, mark the audio epoch as ended. Update the Live Activity to "Listening paused". Post a local notification: "Listening stopped. Tap to resume." Try one reactivation when `shouldResume` arrives. If that fails, wait for the tap. This is the same state machine as Android's `Paused` state, but iOS enters it more often.

### 1.4 Suspended or killed

- An app with an active `audio` session is not suspended (1.1). [V]
- If the process dies (crash, memory pressure, `runningboardd`), nothing can reopen the mic until the worker opens the app. That follows from the background privacy block. [V] thread 816408. Chunk recovery (T1.4, T2.9) still applies on next launch.
- **CPU limits.** iOS kills processes that use "too much CPU over a short period of time" (`EXC_RESOURCE` `CPU_FATAL`). [V] https://developer.apple.com/documentation/xcode/exc_resource . Apple does not publish the background threshold. Figures like "80 % over 60 s" come from third parties. [U] A small streaming KWS model should sit far below that, but measure it.

---

## 2. Continuous on-device keyword spotting

- **Technically possible.** sherpa-onnx lists iOS (arm64) as a platform, Swift as a language, and keyword spotting as a function. [V] https://github.com/k2-fsa/sherpa-onnx (README). Its KWS docs page only mentions a command-line tool and an Android app, so there is no iOS KWS demo to copy. [V] https://k2-fsa.github.io/sherpa/onnx/kws/index.html . The engine is C++ behind a C API, so our `wakeword-api` interface can be ported. Same models and same fixtures. [U]
- **Picovoice Porcupine** ships an iOS `BackgroundService` demo that "runs microphone recording in the background and detects the wake word while the application is not in focus". [V, vendor] https://github.com/Picovoice/porcupine/tree/master/demo/ios . This is evidence that the approach works in shipping code. It is not proof that App Review accepts it. [U]
- **Apple's own speech stack** (`SpeechAnalyzer`, iOS 26) transcribes on device, but it has no keyword-spotting module. [V] https://developer.apple.com/documentation/speech/speechanalyzer . It could replace sherpa-onnx for the draft transcript after a Session (T5.16) but not for the wake word. [U]
- **No access to the "Hey Siri" hardware.** The always-on processor runs Siri's detector [V] https://machinelearning.apple.com/research/hey-siri . We found no public API for third-party use, so our spotter runs on the main CPU, as on Android. [U]
- **Pre-roll** works the same way: a RAM ring buffer fed from an `AVAudioEngine` input tap. Nothing iOS-specific blocks it. [U, design]

### App Review

- No guideline forbids background listening. The relevant rules are:
  - **2.5.4:** "Multitasking apps may only use background services for their intended purposes: VoIP, audio playback, location, task completion, local notifications, etc." [V] https://developer.apple.com/app-store/review/guidelines/
  - **2.5.14:** "Apps must request explicit user consent and provide a clear visual and/or audible indication when recording, logging, or otherwise making a record of user activity. This includes any use of the device camera, microphone…" [V] same page
  - **5.1.1(ii):** consent, and "an easily accessible and understandable way to withdraw consent". Purpose strings must "clearly and completely describe your use of the data." [V] same page
- **Risk.** "Audio playback" is the named purpose in 2.5.4, and a reviewer could read always-on listening as misuse. [U] Our answers: the shift is user-started and visible (Live Activity plus orange dot), Stop is one tap away, audio is kept only around a trigger, and the review notes explain the field-worker use case. Custom apps go through App Review too (section 6), so a private release does not avoid this. [V]
- **Do not use the communication APIs to get around it.** PushToTalk and CallKit can start audio in the background, but DTS says they "can't be used for any other purpose" [V] thread 816408, and "you're not a VoIP app, so you can't use CallKit" [V] thread 826462.

---

## 3. Triggers and the shift indicator

| Option | What it can do for us | Limit | Source |
|---|---|---|---|
| **App Shortcut / Siri** ("Hey Siri, start shift in Field Voice") | Run an App Intent with `supportedModes` set to foreground (iOS 26+), which opens the app. The app then activates the session, so this counts as a visible start | Must open the app. A background intent cannot open the mic. The default `authenticationPolicy` is `.alwaysAllowed` (runs while locked), but whether opening the app needs Face ID is untested [U] | [V] https://developer.apple.com/documentation/appintents/intentmodes.md , https://developer.apple.com/documentation/appintents/appintent/authenticationpolicy.md , DTS on `openAppWhenRun` → `supportedModes`: https://developer.apple.com/forums/thread/804015 |
| **Action button** | Can run a Shortcut or a Control, so it can run the same "Start shift" intent | Only on models with the button. Behaviour when locked is not documented | [V] https://support.apple.com/guide/iphone/use-and-customize-the-action-button-iphe89d61d66/ios |
| **`AudioRecordingIntent`** (iOS 18+) | Tells the system the app records, and shows a recording indicator | You "must start a Live Activity … If you don't start a Live Activity, the audio recording stops." It does not lift the background block. A developer on iOS 26 reports that `setActive` fails on the Lock Screen | [V] https://developer.apple.com/documentation/appintents/audiorecordingintent.md ; [V] thread 816408 ; [U] https://developer.apple.com/forums/thread/836958 |
| **Live Activity / Dynamic Island** | The shift indicator, with Pause, Stop and "Report now" buttons. Those buttons only change state in a session that is already running, so they need no new mic activation | Active for at most **8 hours**, then removed from the Dynamic Island. It stays on the Lock Screen for at most 4 more hours (12 h total). Starting one normally needs the foreground, but a `LiveActivityIntent` can start one from the background (for example a "Continue shift" button) | [V] https://developer.apple.com/documentation/activitykit/displaying-live-data-with-live-activities.md |
| **AirPods stem press** | Starting and stopping a recording by pressing the stem exists only for capture apps. "The system sends capture events only to apps that actively use the camera. Backgrounded capture apps … don't receive events." | Not usable for us. Separately, iOS "handles muting logic internally" for the AirPods mute gesture, so a stem press might mute our input mid-shift [U] | [V] https://developer.apple.com/videos/play/wwdc2025/251/ , https://developer.apple.com/documentation/avkit/avcaptureeventinteraction.md , https://developer.apple.com/documentation/avfaudio/avaudioapplication/setinputmutestatechangehandler(_:).md |
| **Headset media buttons** (`MPRemoteCommandCenter`) | Play/pause events from accessories | Apple's page does not say which app receives them. In practice it is the "Now Playing" app, and that is probably not us [U] | [V] https://developer.apple.com/documentation/mediaplayer/mpremotecommandcenter.md |
| **CarPlay** | Third-party categories include "voice-based conversational apps" and "driving task apps". Both need an entitlement | Whether a field-report app qualifies is unknown [U]. The CarPlay Developer Guide (PDF) was too large to fetch, so recording rules there are unchecked [U]. Live Activity buttons "don't perform actions in CarPlay" | [V] https://developer.apple.com/carplay/ ; ActivityKit docs |
| **Apple Watch** | A watch app could show the shift and a Report button | Forum reports say recording on watchOS must also start in the foreground [U] https://developer.apple.com/forums/thread/750432 . Out of scope for v1 | — |

**Takeaway.** Siri and the Action button can make "Start shift" faster, but every path still ends in the app on screen. The useful lock-screen controls act on a running shift through Live Activity buttons. None of them can start the mic.

---

## 4. Bluetooth headset mic (HFP)

- `allowBluetoothHFP` makes HFP devices available for input, with `record` and `playAndRecord` only. [V] https://developer.apple.com/documentation/avfaudio/avaudiosession/categoryoptions-swift.struct/allowbluetoothhfp.md
- iOS 26 adds `bluetoothHighQualityRecording`. With it, supported AirPods use a "high quality, high sample rate" link, and HFP is the fallback. [V] https://developer.apple.com/videos/play/wwdc2025/251/ . Which AirPods models support it is not in the transcript. [U]
- iOS 26 also adds `AVInputPickerInteraction`, an in-app input picker with level meters. It would be useful for an "Earbud mic" setting. [V] same session
- **Background behaviour.** Nothing in Apple's docs says HFP input behaves differently in the background once the session is active. [U] The Android trade-offs (narrowband HFP, music drops to call quality, earbud battery) apply on iOS too. Default to the **phone mic for the wake word**, as on Android. Opening HFP mid-shift is a route change on an active session, not a new activation, so it should be allowed in the background. Test it. [U]

---

## 5. Location while recording

- Add `location` to `UIBackgroundModes` and set `allowsBackgroundLocationUpdates = true`. If updates start while the app is in the foreground, "Core Location configures the system to keep the app running to receive continuous background location updates, and arranges to show the background location indicator (blue bar or pill)". This extends When-In-Use authorization into the background. [V] https://developer.apple.com/documentation/corelocation/cllocationmanager/allowsbackgroundlocationupdates.md
- So, as on Android, **no "Always" location permission is needed**. Start updates at Start shift, at idle accuracy (30 to 60 s). Raise accuracy to 1 Hz during a Session. [U, design] Changing accuracy while in the background should be allowed because updates are already running. [U]
- Omitting the `location` background mode while setting the flag "is a fatal error that terminates the app." [V] same page

---

## 6. Distribution to enterprise fleets

- **Custom apps (the usual route).** "You can specify one or more organizations that can see and download the app on Apple Business or Apple School Manager. They can then distribute it through Mobile Device Management or redemption codes." Custom apps go through App Review. [V] https://developer.apple.com/custom-apps/ . The current page says "Apple Business", where older material says "Apple Business Manager". [V]
- **Apple Developer Enterprise Program.** It is "only for the internal use and distribution of proprietary apps in specific use cases that are not adequately addressed with public apps on the App Store, custom apps through Apple Business…". It requires 100 or more employees, a D-U-N-S number and a verification interview. It is for the customer's own apps, not for a vendor like us. [V] https://developer.apple.com/programs/enterprise/
- **Plan.** One App Store Connect app distributed as a custom app to each customer's Apple Business account, installed by their MDM. Our server-side enrolment (T2.5) stays the same. Purpose strings and review notes must explain always-on listening (section 2). [U, design]

---

## 7. Battery

- **No primary source gives a figure** for continuous background mic capture plus KWS on iPhone. [U]
- Our Android estimate (8 to 15 % of a 5000 mAh battery over 9 h) is itself unverified. It cannot be carried over, because iPhone batteries are smaller and the audio stack is different. [U]
- **Measure it.** MetricKit's `MXAppRunTimeMetric` reports `cumulativeBackgroundAudioTime` and `cumulativeBackgroundLocationTime`. [V] https://developer.apple.com/documentation/metrickit/mxappruntimemetric.md (its documented availability ends at iOS 27.3, so check for a replacement). Pair it with battery level at Start and Stop, which mirrors T5.18.

---

## 8. The cheapest design that keeps the safety rules

1. **Start shift in the app.** It can also be reached through a Siri App Shortcut or the Action button that opens the app. Then, in the foreground: activate one `playAndRecord` session (phone mic, `setPrefersNoInterruptionsFromSystemAlerts`), start location updates, and start a Live Activity. That is the only place the mic is ever activated. [V] the background block makes it the only possible place anyway.
2. **Keep that one session active for the whole shift.** The KWS, pre-roll, Session capture, earcons, TTS read-back and the voice confirm dialog all run inside it. They are state changes, not session changes. Never deactivate between Sessions. [V] DTS recipe; [U] that TTS through `AVSpeechSynthesizer` does not touch the session (use our own playback path if it does).
3. **Live Activity as the indicator and remote.** Show Listening, Recording or Paused, with Pause, Stop and "Report now" buttons that act on the running shift. Near hour 8, update it with a "Continue shift" button that starts a fresh Live Activity through a `LiveActivityIntent`. [V] limits and API; [U] the UX.
4. **Interruption = Paused.** On deactivation, end the audio epoch, set the Live Activity to Paused, and post a "Tap to resume" notification. Try one reactivation on `shouldResume`. Otherwise wait for the worker to open the app. Never resume from a server message or a timer. Remote start stays impossible by design, and by the OS.
5. **Stop shift** deactivates the session, stops location updates and ends the Live Activity at once.
6. **Out of v1:** earbud-mic wake word, earbud buttons, CarPlay, Apple Watch, `AudioRecordingIntent`.

This keeps both product rules: listening only after a visible start, and never a remote start. It reuses the server, schemas, keyword models and fixtures unchanged. The new work is a native iOS shell around a ported engine. [U, estimate]

---

## Open questions (device tests only)

1. On iOS 26.x and 27.x, does a foreground-started `playAndRecord` session with an `AVAudioEngine` tap and sherpa-onnx KWS survive a locked 9-hour shift on a current iPhone? If it dies, what `runningboardd` reason does the log give?
2. After a phone call (banner style and full-screen style), Siri, an alarm, a navigation prompt and a music app starting, which ones end with `shouldResume`? Does reactivation succeed while the app is in the background?
3. Battery drain over 9 h: phone mic and KWS only; plus the 1 Hz location trail during Sessions; plus HFP open. Measure on at least two iPhone models.
4. Does the KWS ever trigger `EXC_RESOURCE` (CPU or WAKEUPS) in the background? At what model size?
5. Does "Hey Siri" still work while our session holds the mic? Does invoking Siri always interrupt us?
6. Does a stem press on AirPods (mute gesture) mute our input during a shift? Does the app get `inputMuteStateChangeNotification`?
7. Can a mid-shift switch to the HFP or high-quality AirPods route happen in the background without a reactivation error? How long until audio flows (pre-roll clipping)?
8. From a locked phone, does a Siri or Action-button "Start shift" intent in foreground mode ask for Face ID before opening the app?
9. Do Live Activity buttons (Pause, Stop, Report now) reach the app process quickly enough while it runs a background audio session? Does the `LiveActivityIntent` "Continue shift" restart work at hour 8?
10. Does the background location indicator plus the orange dot read clearly to workers? Does the Live Activity stay visible on iPhones without a Dynamic Island?
11. Does an App Review submission (custom app) with always-on listening during a shift pass, and with what review notes?

# 08 — Android app model (implementation-ready design)

Status: design spec, 2026-12-10. Inputs: [07-architecture.md](07-architecture.md) (the chosen design), [03-android-and-wake-word.md](03-android-and-wake-word.md), [04-ux-ui.md](04-ux-ui.md). There is no app code yet. `apps/android/` will be built from this document. Scope: the phone only. Server endpoints appear only as the phone expects to call them; the OpenAPI file in `/schemas` stays the source of truth.

Tags:
- **[V]** = checked today against the linked primary source (developer.android.com, Google/Firebase docs, or the upstream repo).
- **[K]** = known platform behaviour, not re-checked today. Confirm it before relying on it.
- **[M]** = a number to measure in Phase 0.
- **[D]** = a design decision made in this document.

Package root: `fieldvoice` (07 §2). Kotlin 2.x, coroutines and Flow, Compose Material 3, Hilt, Room, WorkManager, kotlinx.serialization. minSdk 26, targetSdk/compileSdk 36.

---

## 0. What this adds to 07, and what verification changed

Checking the docs for this spec turned up the following platform facts. Each one changes or sharpens a decision in 03 or 07.

| # | Fact | Source | Design consequence |
|---|---|---|---|
| F1 | `AudioRecord.getTimestamp()`: "Calling `startRecording()` following a `stop()` will reset the frame count to 0." Timebase is `TIMEBASE_BOOTTIME` or `TIMEBASE_MONOTONIC`. | [V] https://developer.android.com/reference/android/media/AudioRecord#getTimestamp(android.media.AudioTimestamp,%20int) | [D] **One `AudioRecord` stays open for the whole listening period.** It is never stopped and restarted between Idle and Recording. Any restart (route change, error, user pause) starts a new **audio epoch** with its own anchors (§4.6). |
| F2 | The privacy-sensitive flag is set on `AudioRecord.Builder.setPrivacySensitive()`, so it applies when the recorder is built. | [K] API 30 | [D] We **do not** rebuild the recorder on wake to make it privacy-sensitive, as 03 §1.3 suggested. A rebuild resets the frame counter (F1) and leaves an audio gap at the most important moment. Instead we detect silencing (F3) and log gaps. Phase 0 can A/B a "rebuild on wake" variant. |
| F3 | `SensorPrivacyManager` exposes only `supportsSensorToggle()`. No public method reads whether the mic toggle is currently on. `AudioRecordingConfiguration.isClientSilenced()` reports silencing "due to concurrent capture policy". | [V] https://developer.android.com/reference/android/hardware/SensorPrivacyManager , https://developer.android.com/reference/android/media/AudioRecordingConfiguration#isClientSilenced() | [D] The mic toggle is detected heuristically with a **zero-run detector**: ≥ 3 s of exact digital zeros while no call is active (§2.5). |
| F4 | Android 16: "jobs that are executing concurrently with a foreground service will adhere to the job runtime quota." The WorkManager long-running guide says that when quota runs out, "you can try launching the foreground service directly instead of using WorkManager". | [V] https://developer.android.com/about/versions/16/behavior-changes-all , https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/long-running | [D] **During a shift, uploads run inside `CaptureService`**, which is already a foreground service, so job quota doesn't apply. WorkManager is the durable fallback after the shift or after process death. Both paths share one idempotent `SessionUploader` with a Room lease (§3.5). |
| F5 | Apps targeting 15+ "must be the top app or running a foreground service" to request audio focus. | [V] https://developer.android.com/about/versions/15/behavior-changes-15 | Earcons, TTS and voice review are available only while `CaptureService` runs. Off shift, review is screen-only. |
| F6 | Android 14+: users can dismiss `setOngoing(true)` FGS notifications, except when the phone is locked or on "Clear all". | [V] https://developer.android.com/about/versions/14/behavior-changes-all | A `deleteIntent` re-posts a compact notification, and the home screen shows a banner (§2.5 E13). |
| F7 | If `POST_NOTIFICATIONS` is denied, FGS notices appear only in the Task Manager, not the drawer. An FGS doesn't need the permission to start. | [V] https://developer.android.com/develop/ui/views/notifications/notification-permission | [D] The notification is the main control surface (04 §2.2) and the only allowed restart path after a kill. So **onboarding requires notification permission before Start shift is enabled.** An admin override is allowed for MDM fleets. |
| F8 | Task Manager "Stop" removes the whole app from memory and sends no callback. On the next start, check `ApplicationExitInfo.REASON_USER_REQUESTED`. | [V] https://developer.android.com/develop/background-work/services/fgs/handle-user-stopping | Treat this as the user stopping the shift. Don't post a "tap to resume" alert (§2.6). |
| F9 | FCM can lower high-priority messages to normal if they don't produce user-visible notifications. For high-priority messages that need a fetch, "start an expedited WorkManager job". | [V] https://firebase.google.com/docs/cloud-messaging/android/message-priority | Only "needs your review" and "hazard acknowledged" are sent high priority (§6.6). |
| F10 | A Live Update needs `POST_PROMOTED_NOTIFICATIONS`, must be ongoing with a title, no `RemoteViews`, not colorized, and not on an `IMPORTANCE_MIN` channel. It must represent an activity "actively in progress, with a distinct start and end". | [V] https://developer.android.com/develop/ui/views/notifications/live-update | Promote **only while Recording** ("REC 0:23" through `setShortCriticalText`). Shift-long listening stays an ordinary ongoing notification. |
| F11 | The microphone, location and camera FGS types can't be *created* from the background, even under the general exemptions. The listed exceptions include starts from a notification or widget interaction. | [V] https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start | Notification and widget taps may call `startForegroundService` directly. A Quick Settings tile is not on the list, so the tile goes through a visible trampoline activity (§8.3). |
| F12 | Android 15+: `BOOT_COMPLETED` can't launch a `microphone` FGS (true since 14 for microphone). | [V] https://developer.android.com/about/versions/15/behavior-changes-15 | The boot receiver only runs recovery and posts a "Start shift" notification. |
| F13 | `dataSync` FGS has a 6 h per 24 h limit on 15+. | [V] same page | Never use `dataSync`. Remove `FOREGROUND_SERVICE_DATA_SYNC` from the merged manifest (§8). |
| F14 | FLAC *encoding* is available from Android 4.1, but the platform muxer has no FLAC container. | [V] https://developer.android.com/media/platform/supported-formats | `FlacEncoder` writes the native FLAC stream (`fLaC` + STREAMINFO + frames) itself, using MediaCodec `audio/flac` or bundled libFLAC (§4.5). |
| F15 | Android 16 local network protection: opt-in now and to be enforced in a later release. Traffic to RFC1918/LAN addresses will need a permission. | [V] https://developer.android.com/about/versions/16/behavior-changes-16 | The pilot "Mac Studio on site" server (07 §6.4) must be reached through a public TLS hostname, not a LAN IP. |
| F16 | Target 36: edge-to-edge can't be opted out of. Predictive back is on by default, and `onBackPressed` is no longer called. `elegantTextHeight` is ignored, and Kannada is named as affected. Orientation locks are ignored at sw ≥ 600dp. | [V] https://developer.android.com/about/versions/16/behavior-changes-16 | UI rules in §1.10. Add a Kannada text-clipping screenshot test (§9). |
| F17 | Google Play: new apps and updates must target API 36 by 31 Aug 2026. | [V] https://support.google.com/googleplay/android-developer/answer/11926878 | targetSdk 36 is mandatory, not a choice. |

---

## 1. Components

### 1.1 Module graph

```
 ┌──────────────── app-fieldcrew ────────────────┐   ┌──── app-sitelog (example, §7.3) ────┐
 │ Application, ToolConfig, theme, strings, icons│   │ ToolConfig + SiteGeofenceSource      │
 └──────────────┬───────────────────┬────────────┘   └──────────────┬──────────────────────┘
                │                   │                               │
                ▼                   ▼                               ▼
        ┌─────────────┐     ┌───────────────┐          (same two dependencies)
        │ capture-sdk │◄────│ ui-components │
        │ facade, FGS,│     │ Compose UI    │
        │ effects,    │     └───────┬───────┘
        │ triggers,   │             │ (reads ports from core-model only)
        │ feedback,   │             │
        │ review dlg  │             │
        └──┬──┬──┬──┬─┘             │
   ┌───────┘  │  │  └─────────┐     │
   ▼          ▼  ▼            ▼     │
core-audio  context-  storage ◄── sync
   │        sensors     │         │
   │          │         │         │       wakeword-sherpa ─┐   wakeword-porcupine ─┐
   │          │         │         │               │        │            │          │
   ▼          ▼         ▼         ▼               ▼        │            ▼          │
 ┌──────────────────── core-model (pure Kotlin/JVM) ───────┴──── wakeword-api ◄────┘
 │ ids, clocks, reducer, review dialog, ToolConfig,  ◄────────── (pure Kotlin/JVM)
 │ session package schema classes, ports, security-hook interfaces
 └──────────────────────────────────────────────────────────────────────────────────
```

Dependency rules [D]:

1. `core-model` and `wakeword-api` are **pure JVM** (Kotlin, kotlinx.serialization, kotlinx.coroutines-core only). This is what allows the reducer and fixture-replay tests to run without a device (§9).
2. Engine modules depend only on `wakeword-api`. An app chooses engines at build time by depending on the artifact, and at runtime through `ToolConfig.engines` and a Hilt `@IntoMap` multibinding keyed by engine id.
3. `ui-components` never imports `storage` or `sync`. It reads the **ports** declared in `core-model` (`SessionQueue`, `ReviewRepository`, `PlaybackController`) through the `CaptureSdk` facade.
4. Security hooks are interfaces in `fieldvoice.core.security` inside `core-model`. Implementations come from the security design (a separate document, in progress) as a `security-impl` module. See §10.
5. All native libraries (sherpa-onnx, onnxruntime, Porcupine, libFLAC if used) must be 16 KB-page aligned. CI checks each `.so` with `zipalign -c -P 16` and `llvm-objdump -p` LOAD alignment [K]. Android 16 shows a compatibility dialog for 4 KB-aligned apps [V https://developer.android.com/about/versions/16/behavior-changes-all].

### 1.2 `core-model`: identifiers, time, ports

```kotlin
package fieldvoice.core.model

@JvmInline value class SessionId(val value: String)          // ULID, generated on phone, 26 chars
@JvmInline value class ShiftId(val value: String)            // ULID
@JvmInline value class ReportId(val value: String)           // server-assigned
@JvmInline value class RevisionId(val value: String)         // ULID, doubles as Idempotency-Key

/** SystemClock.elapsedRealtimeNanos(): monotonic, counts through deep sleep, resets on reboot. */
@JvmInline value class MonoNanos(val value: Long) : Comparable<MonoNanos> {
    operator fun minus(o: MonoNanos): Long = value - o.value        // nanoseconds
    operator fun plus(ns: Long) = MonoNanos(value + ns)
    override fun compareTo(other: MonoNanos) = value.compareTo(other.value)
}
/** Frames read from the AudioRecord within one epoch (16 kHz mono => 1 frame = 62.5 µs). */
@JvmInline value class FramePos(val value: Long)

data class AudioEpoch(val index: Int, val startedAt: MonoNanos, val bootCount: Int)

interface MonoClock {
    fun mono(): MonoNanos                 // elapsedRealtimeNanos
    fun wallMillis(): Long                // System.currentTimeMillis (may jump)
    fun bootCount(): Int                  // Settings.Global.BOOT_COUNT [K]
}
interface IdGenerator { fun session(): SessionId; fun shift(): ShiftId; fun revision(): RevisionId }

enum class TriggerSource { APP_BUTTON, NOTIFICATION, WIDGET, TILE, MEDIA_BUTTON, WAKE_WORD, VOICE_COMMAND, SYSTEM }

/** Read-side ports implemented by storage/sync, consumed by ui-components and capture-sdk. */
interface SessionQueue {
    fun observe(): kotlinx.coroutines.flow.Flow<List<SessionSummary>>
    suspend fun get(id: SessionId): SessionSummary?
}
interface ReviewRepository {
    fun observeNeedingReview(): kotlinx.coroutines.flow.Flow<List<ReportDraft>>
    fun observe(reportId: ReportId): kotlinx.coroutines.flow.Flow<ReportDraft?>
    suspend fun submit(revision: Revision): SubmitResult          // writes to outbox; never blocks on network
}
interface PlaybackController {                                     // review-screen audio
    suspend fun load(session: SessionId)
    fun playFrom(offsetMs: Long); fun pause(); fun seekBy(deltaMs: Long); fun setSpeed(x: Float)
    val positionMs: kotlinx.coroutines.flow.StateFlow<Long>
}

data class SessionSummary(
    val id: SessionId, val createdUtcMs: Long, val durationMs: Long, val status: SessionStatus,
    val urgent: Boolean, val reportId: ReportId?, val reportStatus: ReportStatus?,
    val pipelineDots: Int /*0..4*/, val lastError: String?,
)
```

Server report model as the phone sees it. These classes are generated from `/schemas/field-report.schema.json`; the hand-written shape below is for reference.

```kotlin
@Serializable data class ReportDraft(
    val reportId: ReportId, val sessionId: SessionId, val version: Int,
    val reportType: String,                    // "hazard@3"
    val status: ReportStatus,
    val severity: Severity, val urgent: Boolean,
    val fields: kotlinx.serialization.json.JsonObject,   // validated server-side by report-type schema
    val slots: List<SlotView>,                 // ordered slots for read-back and screen chips
    val geometry: GeometryView?,
    val transcript: TranscriptView?,
    val confidence: Confidence,
    val reviewPolicy: ReviewPolicy,
    val spokenSummary: Map<String, String>,    // locale -> plain text (no SSML)
)
@Serializable data class SlotView(val key: String, val label: Map<String,String>, val display: String,
                                  val confidence: Float, val evidence: EvidenceSpan?, val editable: Boolean)
@Serializable data class EvidenceSpan(val text: String, val startMs: Long, val endMs: Long)
@Serializable data class GeometryView(val verdict: GeoVerdict, val point: LatLon?, val radius68M: Double?,
                                      val region68: GeoJsonPolygon?, val region95: GeoJsonPolygon?,
                                      val candidates: List<LatLon> = emptyList(), val explanation: String?)
enum class GeoVerdict { PIN, CLOUD, CANDIDATES, CORRIDOR, UNRESOLVED }
@Serializable data class Confidence(val asrMean: Float, val lowConfWordShare: Float, val geo: Float, val overall: Float)
@Serializable sealed interface ReviewPolicy {
    @Serializable @SerialName("implicit") data class Implicit(val undoSeconds: Int = 5) : ReviewPolicy
    @Serializable @SerialName("explicit") data class Explicit(val offerEscalation: Boolean) : ReviewPolicy
    @Serializable @SerialName("slot")     data class AskSlot(val slot: String, val heard: String) : ReviewPolicy
    @Serializable @SerialName("screen")   data object ScreenOnly : ReviewPolicy      // unreadable / low ASR
    @Serializable @SerialName("answer")   data class Answer(val citation: String) : ReviewPolicy  // Q&A, never "confirm"
}
enum class Severity { LOW, MEDIUM, HIGH, CRITICAL }
enum class ReportStatus { DRAFT, NEEDS_REVIEW, AUTO_PENDING, CONFIRMED, DISCARDED, ACKNOWLEDGED, DISPATCHED, RESOLVED }
```

### 1.3 `core-audio`

Responsibilities: own the single `AudioRecord`; the capture thread; the SPSC ring buffer; mic routing; silencing and zero-run detection; audio anchors; PCM chunk parts; FLAC encoding.

```kotlin
package fieldvoice.audio

enum class AudioSourceKind { VOICE_RECOGNITION, UNPROCESSED, MIC }

sealed interface MicRoute {
    data object BuiltIn : MicRoute
    data class Wired(val name: String) : MicRoute
    data class Usb(val name: String) : MicRoute
    data class BluetoothSco(val address: String?, val name: String) : MicRoute
    data class BleHeadset(val address: String?, val name: String) : MicRoute
}

data class CaptureConfig(
    val sampleRate: Int = 16_000,
    val source: AudioSourceKind = AudioSourceKind.VOICE_RECOGNITION,
    val preferred: MicRoute = MicRoute.BuiltIn,
    val readFrames: Int = 640,              // 40 ms per blocking read [D], [M] 20 vs 40 vs 100 ms
    val ringFramesPow2: Int = 1 shl 17,     // 131072 frames = 8.19 s = 256 KiB
    val recorderBufferMs: Int = 500,        // AudioRecord internal buffer >= max(4*minBuf, 500 ms)
    val zeroRunMs: Int = 3_000,
)

interface AudioCapture {
    val epoch: kotlinx.coroutines.flow.StateFlow<AudioEpoch?>
    val signals: kotlinx.coroutines.flow.SharedFlow<AudioSignal>
    val ring: PcmRing
    /** Opens AudioRecord + capture thread. Returns the new epoch. Throws AudioStartException. */
    fun start(cfg: CaptureConfig): AudioEpoch
    fun stop()
    fun currentRoute(): MicRoute
}

sealed interface AudioSignal {
    val at: fieldvoice.core.model.MonoNanos
    data class Anchor(override val at: MonoNanos, val epoch: Int, val framePos: Long, val readFrames: Long) : AudioSignal
    data class ClientSilenced(override val at: MonoNanos, val silenced: Boolean) : AudioSignal
    data class ZeroRun(override val at: MonoNanos, val ms: Long, val ended: Boolean) : AudioSignal
    data class RouteChanged(override val at: MonoNanos, val from: MicRoute, val to: MicRoute) : AudioSignal
    data class ReadError(override val at: MonoNanos, val code: Int) : AudioSignal
    data class Overrun(override val at: MonoNanos, val consumer: String, val lostFrames: Long) : AudioSignal
}

/** Single-producer (capture thread), multi-consumer ring. Frame positions are absolute within an epoch. */
interface PcmRing {
    val capacityFrames: Int
    fun writePos(): FramePos                       // next frame to be written
    fun oldest(): FramePos                         // writePos - capacity (clamped at 0)
    /** Copies [from, from+len) into dst. Returns frames copied, or -1 if `from` was overwritten. */
    fun read(from: FramePos, dst: ShortArray, dstOff: Int, len: Int): Int
    fun awaitPast(pos: FramePos, timeoutMs: Long): Boolean     // consumer parking
}

interface RouteController {
    val available: kotlinx.coroutines.flow.StateFlow<List<MicRoute>>
    /** setCommunicationDevice on 31+, startBluetoothSco on 26-30. Suspends until routed or timeout. */
    suspend fun routeTo(route: MicRoute, timeoutMs: Long = 2_500): RouteResult
    fun clear()                                    // clearCommunicationDevice; restores mode
}
sealed interface RouteResult { data class Ready(val route: MicRoute, val latencyMs: Long) : RouteResult
                               data class Failed(val reason: String) : RouteResult }

/** Writes one session's PCM, from startFrame, into 30 s .pcm.part files (encrypted via FileCipher hook). */
interface ChunkWriter {
    fun open(session: SessionId, dir: java.io.File, startFrame: FramePos, epoch: Int, chunkFrames: Int = 480_000)
    fun pumpUntil(pos: FramePos): List<ClosedPart>  // called by writer thread; closes parts at boundaries
    fun closeAt(endFrame: FramePos): ClosedPart?    // final partial part
    fun reopen(atFrame: FramePos, epoch: Int)       // "continue" or new epoch mid-session (writes gap marker)
    fun syncDurable()                               // fsync; called every ~2 s and on state change
}
data class ClosedPart(val seq: Int, val epoch: Int, val startFrame: FramePos, val frames: Long, val path: java.io.File)

interface FlacEncoder {
    /** PCM part -> native FLAC file. Idempotent: if `out` exists and verifies, returns it. */
    fun encode(part: ClosedPart, out: java.io.File, compressionLevel: Int = 5): EncodedChunk
}
data class EncodedChunk(val seq: Int, val epoch: Int, val startFrame: Long, val frames: Long,
                        val path: java.io.File, val bytes: Long, val sha256Hex: String)
```

### 1.4 `wakeword-api` (pure JVM)

07 sketches `detections(frames): Flow<Detection>`. [D] The core contract is **synchronous** (`accept(...)` returns detections), because that makes replay deterministic and allows ring backfill. A Flow adapter wraps it for consumers that want one.

```kotlin
package fieldvoice.wakeword

enum class KeywordRole { START, END, CANCEL, CONTINUE, URGENT_HINT, PAUSE,
                         CONFIRM, CHANGE, REPEAT, LATER, DETAILS }

data class Keyword(
    val id: String,                 // "start.hey_fieldnote"
    val role: KeywordRole,
    val phrase: String,             // display/plain text, e.g. "hey field note"
    val tokens: String? = null,     // engine-specific (sherpa: BPE/phone tokens); generated at build time
    val locale: String = "en-IN",
    val threshold: Float = 0.25f,   // sherpa default keywordsThreshold is 0.25 [V Kotlin API]
    val boost: Float = 1.5f,        // sherpa default keywordsScore is 1.5 [V]
    val slot: String? = null,       // for CHANGE: "location", "severity", ...
)
data class KeywordSet(val name: String, val keywords: List<Keyword>)

data class Detection(
    val keyword: Keyword, val score: Float?, val engineId: String,
    val epoch: Int, val startFrame: FramePos, val endFrame: FramePos,
)

interface WakeWordEngine : AutoCloseable {
    val id: String                  // "sherpa-kws", "porcupine"
    val modelId: String             // e.g. "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01"
    val preferredChunkFrames: Int   // sherpa: any; porcupine: 512 [K]
    fun prepare(sets: List<KeywordSet>)                  // build streams/handles once
    fun activate(setName: String, at: FramePos, epoch: Int)   // swap set; resets stream position
    /** Feed contiguous PCM starting at firstFrame. Must be called from one thread. */
    fun accept(pcm: ShortArray, off: Int, frames: Int, firstFrame: FramePos): List<Detection>
    fun reset(at: FramePos)
    /** Score threshold offset applied while TTS plays (barge-in). */
    fun setThresholdBoost(delta: Float)
}

sealed interface VadTransition { val frame: FramePos
    data class SpeechStart(override val frame: FramePos) : VadTransition
    data class SpeechEnd(override val frame: FramePos) : VadTransition }

interface VoiceActivityDetector : AutoCloseable {
    val windowFrames: Int           // Silero: 512 @ 16 kHz [V sherpa Vad.kt default windowSize]
    fun accept(pcm: ShortArray, off: Int, frames: Int, firstFrame: FramePos): List<VadTransition>
    fun isSpeech(): Boolean
    fun reset()
}

interface DraftAsr : AutoCloseable {           // optional on-device draft (07 §2)
    val id: String; val modelId: String
    suspend fun transcribe(chunks: List<java.io.File>, localeHint: String): DraftTranscript
}
data class DraftTranscript(val text: String, val words: List<DraftWord>, val engine: String, val modelId: String)
data class DraftWord(val w: String, val startMs: Long, val endMs: Long, val conf: Float?)

interface EngineRegistry {
    fun wake(id: String): WakeWordEngine
    fun vad(id: String): VoiceActivityDetector
    fun draftAsr(id: String): DraftAsr?
}
```

`wakeword-sherpa` implements these on top of `com.k2fsa.sherpa.onnx.KeywordSpotter` (`createStream(keywords)`, `isReady`, `decode`, `getResult`, `reset`) and `Vad` (`acceptWaveform`, `isSpeechDetected`, `front/pop`) [V https://github.com/k2-fsa/sherpa-onnx/blob/master/sherpa-onnx/kotlin-api/KeywordSpotter.kt , .../Vad.kt]. Each `KeywordSet` gets its own stream through `createStream(keywordsString)`, so switching sets never reloads the model. `wakeword-porcupine` buffers to Porcupine's fixed 512-sample frame [K] and keeps the AccessKey in the `SecretStore` hook (§10).

### 1.5 `context-sensors`

```kotlin
package fieldvoice.context

enum class SensingMode { OFF, IDLE, RECORDING, PAUSED }

/** Thread-safe sink. The service routes events to the shift log and, when recording, the session log. */
fun interface EventSink { fun emit(event: fieldvoice.core.model.events.SessionEvent) }

interface ContextSource {
    val id: String                                   // "location", "heading", "ext.sitelog.site_presence"
    val requiredPermissions: Set<String>
    val optional: Boolean                            // missing permission => source disabled, not fatal
    fun start(mode: SensingMode, sink: EventSink)
    fun setMode(mode: SensingMode)
    fun stop()
}
fun interface ContextSourceFactory { fun create(ctx: android.content.Context, cfg: fieldvoice.core.model.ToolConfig): ContextSource }

data class TrailPoint(
    val tMonoNs: Long, val bootCount: Int, val utcMs: Long,
    val lat: Double, val lon: Double, val accM: Float?,
    val altM: Double?, val speedMps: Float?, val bearingDeg: Float?, val bearingAccDeg: Float?,
    val provider: String, val approximate: Boolean,
    val cumDistM: Double,                            // odometer from shift start, computed on RAW points
    val tier: Tier,
) { enum class Tier { RAW, THINNED } }

interface TrailStore {
    suspend fun append(p: TrailPoint)
    suspend fun slice(fromMono: Long, toMono: Long, bootCount: Int): List<TrailPoint>
    suspend fun compact(nowMono: Long)               // §5.2 thinning + retention
    suspend fun purgeShift(shift: fieldvoice.core.model.ShiftId)
}

// Built-in sources (all ContextSource):
class LocationTrailSource /* FusedLocationProviderClient + TrailStore */
class HeadingSource       /* TYPE_ROTATION_VECTOR + GeomagneticField declination; RECORDING only */
class ActivitySource      /* Activity Recognition Transition API */
class ClockAnchorSource   /* every 60 s + on demand */
class BatterySource; class NetworkSource; class ThermalSource; class LocationProviderSource
```

### 1.6 `storage`

Room database (`FieldVoiceDb`, §3), the session file layout, and the event log writer.

```kotlin
package fieldvoice.storage

interface SessionFileStore {
    fun dir(id: SessionId): SessionDir            // files/sessions/<ulid>/  (noBackupFilesDir)
    fun openEventLog(id: SessionId): EventLogWriter
    fun openShiftLog(id: ShiftId): EventLogWriter // shift-level events (heartbeat, state, network) for diagnostics
    suspend fun moveToTrash(id: SessionId)        // 24 h undo (04 §1.6)
    suspend fun purge(id: SessionId)              // deletes audio; keeps row with status PURGED
    fun allocatableBytes(): Long                  // StorageManager.getAllocatableBytes [K]
}
data class SessionDir(val root: java.io.File) {
    val audio get() = java.io.File(root, "audio")          // 0001.flac ... + NNNN.pcm.part while open
    val events get() = java.io.File(root, "events.jsonl")
    val trail get() = java.io.File(root, "trail.jsonl")
    val manifest get() = java.io.File(root, "manifest.json")
    val draft get() = java.io.File(root, "draft.json")
}
interface EventLogWriter : AutoCloseable {
    fun append(e: SessionEvent)                   // assigns seq, serialises one JSON line
    fun flush(durable: Boolean)                   // durable=true => fsync; called on every state event
}

class SessionRepository(/* db, files, clock, ids */) {
    suspend fun createRecording(shift: ShiftId, trigger: TriggerSource, start: FramePos, epoch: Int,
                                urgentHint: Boolean): SessionId
    /** Compare-and-set status transition. Returns false if the row wasn't in one of `from`. */
    suspend fun transition(id: SessionId, from: Set<SessionStatus>, to: SessionStatus,
                           patch: SessionPatch = SessionPatch()): Boolean
    suspend fun recordChunk(c: EncodedChunk)
    suspend fun seal(id: SessionId, manifest: SessionManifest)   // idempotent, §2.6
    fun observeQueue(): kotlinx.coroutines.flow.Flow<List<SessionSummary>>
}
```

### 1.7 `sync`

```kotlin
package fieldvoice.sync

sealed interface ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T>
    data class Retryable(val cause: String, val retryAfterMs: Long?) : ApiResult<Nothing>   // IO, 5xx, 429
    data class Conflict(val body: String) : ApiResult<Nothing>                               // 409
    data object AuthRequired : ApiResult<Nothing>                                            // 401 after refresh
    data class Permanent(val code: Int, val body: String) : ApiResult<Nothing>               // other 4xx
}

/** Generated from /schemas/openapi.yaml; hand-written shape shows what the phone needs. */
interface FieldVoiceApi {
    suspend fun createSession(req: CreateSessionReq): ApiResult<SessionAck>          // POST /v1/sessions (idempotent on id)
    suspend fun putChunk(id: SessionId, c: EncodedChunk, body: ChunkBody): ApiResult<ChunkAck>  // PUT /v1/sessions/{id}/chunks/{seq}
    suspend fun putFile(id: SessionId, name: String, body: FileBody): ApiResult<FileAck>         // PUT /v1/sessions/{id}/files/{name}
    suspend fun commit(id: SessionId, req: CommitReq): ApiResult<CommitAck>          // POST /v1/sessions/{id}/commit
    suspend fun getResult(id: SessionId, sinceVersion: Int?): ApiResult<ResultEnvelope>   // GET /v1/sessions/{id}/result
    suspend fun postRevision(report: ReportId, rev: RevisionReq): ApiResult<RevisionAck> // POST /v1/reports/{id}/revisions
    suspend fun registerPushToken(req: PushTokenReq): ApiResult<Unit>                 // PUT /v1/devices/{id}/push-token
}

class SessionUploader(/* api, repo, files, cipher */) {
    /** Upload everything pending for this session, in order. Safe to call from service or worker. */
    suspend fun syncOnce(id: SessionId, owner: LeaseOwner): SyncOutcome
}
enum class LeaseOwner { SERVICE, WORKER }
sealed interface SyncOutcome { data object Done : SyncOutcome; data object MoreLater : SyncOutcome
    data class Retry(val afterMs: Long?) : SyncOutcome; data class Failed(val reason: String) : SyncOutcome
    data object Leased : SyncOutcome }

interface UploadScheduler {
    fun onChunkEncoded(id: SessionId, urgent: Boolean)
    fun onSealed(id: SessionId, urgent: Boolean)
    fun onConnectivity(online: Boolean)
    fun onShiftEnded()                    // hands everything pending to WorkManager
}
class InServiceUploader : UploadScheduler      // coroutine in CaptureService scope (F4)
class WorkUploadScheduler : UploadScheduler    // WorkManager graph, §3.5

class FieldVoiceMessagingService : com.google.firebase.messaging.FirebaseMessagingService()  // §6.6
```

### 1.8 `capture-sdk` (public facade)

```kotlin
package fieldvoice.capture

object CaptureSdk {
    fun configure(app: android.app.Application, tool: ToolConfig, engines: EngineRegistry, hooks: SecurityHooks)
    val shift: kotlinx.coroutines.flow.StateFlow<ShiftUiState>       // derived from CaptureModel
    val queue: SessionQueue
    val review: ReviewRepository
    fun preflight(ctx: android.content.Context): Preflight           // permissions, notif, storage, models, OEM
    /** Must be called from a visible Activity (F11). Starts CaptureService as FGS microphone|location. */
    fun startShift(from: android.app.Activity): StartResult
    fun stopShift(source: TriggerSource)
    fun recordNow(source: TriggerSource)
    fun stopRecording(source: TriggerSource)
    fun discardRecording(source: TriggerSource)
    fun pause(spec: PauseSpec); fun resume(source: TriggerSource)
    fun markUrgent()                                                  // hazard button during/after recording
}

data class Preflight(val missing: List<Requirement>, val warnings: List<Requirement>) { val canStart get() = missing.isEmpty() }
sealed interface Requirement { data class Permission(val name: String) : Requirement
    data object NotificationsEnabled : Requirement; data object LocationServicesOn : Requirement
    data class StorageBelow(val freeBytes: Long) : Requirement; data class ModelMissing(val id: String) : Requirement
    data object BatteryOptimized : Requirement; data class OemStep(val id: String) : Requirement
    data object PromotedNotificationsOff : Requirement }
sealed interface StartResult { data object Started : StartResult; data class Blocked(val p: Preflight) : StartResult
    data class Failed(val error: Throwable) : StartResult }
data class PauseSpec(val until: PauseUntil) 
sealed interface PauseUntil { data class Duration(val ms: Long) : PauseUntil; data object Manual : PauseUntil
    data class LeaveGeofence(val radiusM: Float) : PauseUntil }

// Internals (internal visibility, listed for the implementer):
//  CaptureService      : LifecycleService, FGS microphone|location, hosts everything below
//  CaptureController   : single-threaded actor: Channel<CaptureEvent> -> reducer -> EffectRunner
//  EffectRunner        : executes Effect (§2.3) against AudioCapture, ChunkWriter, sensors, repo, feedback
//  NotificationController, FeedbackPlayer (SoundPool earcons + TTS + haptics), ReviewCoordinator (§6)
//  MediaButtonTrigger  : platform MediaSession, best effort (03 §3.6)
//  ShiftTileService, StartShiftTrampolineActivity, ShiftWidgetReceiver (Glance), NotificationActionReceiver
//  SystemEventsReceiver: BOOT_COMPLETED, MY_PACKAGE_REPLACED, TIME_SET, TIMEZONE_CHANGED
//  StartupRecovery     : App.onCreate -> §2.6
```

### 1.9 `ui-components`

```kotlin
package fieldvoice.ui

@Composable fun ShiftHome(state: ShiftUiState, queue: List<SessionSummary>,
    onStartShift: () -> Unit, onStopShift: () -> Unit, onRecordNow: () -> Unit,
    onPause: (PauseSpec) -> Unit, onOpenQueue: () -> Unit, gloveMode: Boolean)

@Composable fun ReviewScreen(draft: ReportDraft, playback: PlaybackController,
    track: List<TrailPoint>, inVehicle: Boolean, gloveMode: Boolean,
    onRevision: (Revision) -> Unit, onClose: () -> Unit)

@Composable fun QueueScreen(items: List<SessionSummary>, lastSyncUtcMs: Long?, network: NetworkState,
    onOpen: (SessionId) -> Unit, onSendOnMobileData: () -> Unit)

@Composable fun MapPreview(geometry: GeometryView?, track: List<TrailPoint>, onAdjust: () -> Unit)
@Composable fun PinAdjustMap(geometry: GeometryView, onMove: (LatLon) -> Unit, onRadius: (Double) -> Unit)
@Composable fun OnboardingFlow(steps: List<OnboardingStep>, oem: OemProfile, onDone: () -> Unit)
@Composable fun BlockedBanner(reason: PauseReason, onFix: () -> Unit)

data class ShiftUiState(val phase: UiPhase, val recordingElapsedMs: Long?, val pauseReason: PauseReason?,
                        val resumeAtUtcMs: Long?, val queued: Int, val needsReview: Int, val micRoute: String)
enum class UiPhase { OFF, STARTING, LISTENING, RECORDING, SAVING, PAUSED, BLOCKED, STOPPING }
```

### 1.10 UI platform rules for target 36 [V F16]

- Edge-to-edge always: every screen uses `Scaffold` + `WindowInsets.safeDrawing`. No `windowOptOutEdgeToEdgeEnforcement`.
- Back: use `BackHandler`/`PredictiveBackHandler` only. `android:enableOnBackInvokedCallback="true"`.
- No orientation lock. Layouts adapt from compact to expanded window sizes, because the sw600dp opt-out goes away at API 37.
- Kannada: no fixed text heights. Run screenshot tests at 200 % font scale ([V] Android 14 non-linear scaling, https://developer.android.com/about/versions/14/behavior-changes-all).
- Touch targets: 72 dp primary and 56 dp secondary (04 §2.1).

### 1.11 `app-fieldcrew`

`FieldCrewApp : Application` calls `CaptureSdk.configure(this, fieldCrewConfig, engines, hooks)` (§7.2). It also provides the theme, strings (en, kn), earcon raw resources, the launcher icon with a monochrome layer (Android 16 QPR2 auto-themes icons [V behavior-changes-all]), and `MainActivity`, which hosts `ShiftHome`, `QueueScreen` and `ReviewScreen` in a Compose NavHost.

---

## 2. Capture state machine (exact spec)

### 2.1 Model

The reducer is a pure function in `core-model`:

```
reduce(CaptureModel, CaptureEvent) -> Transition(CaptureModel, List<Effect>)
```

It has no clocks, timers or I/O. Time arrives only as `event.at`, and a 250 ms `Tick` drives every timeout. That makes every timeout a guard on `Tick`, so tests can replay a whole shift on the JVM in milliseconds.

`CaptureModel = state + env + cfg`. `env` holds the latest environment facts, updated by environment events in **any** state. Guards read it.

```kotlin
package fieldvoice.core.model.capture

data class CaptureModel(
    val state: CaptureState,
    val env: Env = Env(),
    val shift: ShiftCtx? = null,
)

data class ShiftCtx(val id: ShiftId, val startedAt: MonoNanos, val epoch: Int, val voiceReviewAllowed: Boolean)

data class Env(
    val inCall: Boolean = false,              // AudioManager mode IN_CALL / IN_COMMUNICATION / CALL_SCREENING (not caused by us)
    val clientSilenced: Boolean = false,      // AudioRecordingConfiguration.isClientSilenced
    val silencedSince: MonoNanos? = null,
    val zeroRunMs: Long = 0,                  // current run of exact-zero PCM
    val speaking: Boolean = false,            // VAD state
    val lastSpeechEndAt: MonoNanos? = null,
    val batteryPct: Int = 100, val charging: Boolean = false, val powerSave: Boolean = false,
    val freeBytes: Long = Long.MAX_VALUE,
    val thermal: Thermal = Thermal.NONE,
    val online: Boolean = true, val airplane: Boolean = false,
    val micGranted: Boolean = true, val locationGranted: Boolean = true,
    val route: String = "builtin",
    val ttsBusy: Boolean = false,
    val audioErrors: Int = 0,
)
enum class Thermal { NONE, LIGHT, MODERATE, SEVERE, CRITICAL, EMERGENCY, SHUTDOWN }

sealed interface CaptureState {
    data object Off : CaptureState
    data class Starting(val source: TriggerSource, val since: MonoNanos) : CaptureState
    data class Idle(val since: MonoNanos, val refractoryUntil: MonoNanos? = null) : CaptureState
    data class Recording(
        val session: SessionId,
        val trigger: TriggerSource,
        val startFrame: FramePos,
        val startedAt: MonoNanos,
        val lastSpeechAt: MonoNanos,          // starts = startedAt (grace before first speech)
        val phase: RecPhase = RecPhase.Active,
        val capWarned: Boolean = false,
        val urgentHint: Boolean = false,
        val maxDurationMs: Long,
        val routing: Routing = Routing.None,
    ) : CaptureState
    data class Closing(                       // "continue" window after end phrase / silence stop
        val rec: Recording, val reason: EndReason, val endFrame: FramePos, val continueUntil: MonoNanos,
    ) : CaptureState
    data class Finalizing(val session: SessionId, val reason: EndReason, val refractoryUntil: MonoNanos,
                          val done: Boolean = false, val ok: Boolean = true) : CaptureState
    data class Paused(val reason: PauseReason, val since: MonoNanos, val resumeAt: MonoNanos?,
                      val autoResume: Boolean) : CaptureState
    data class Stopping(val reason: StopReason, val pendingSeals: Set<SessionId>) : CaptureState
}

sealed interface RecPhase {
    data object Active : RecPhase
    data class SilenceWarned(val at: MonoNanos) : RecPhase
    data class EndCandidate(val detectedAt: MonoNanos, val phraseStart: FramePos, val phraseEnd: FramePos,
                            val keywordId: String) : RecPhase
}
sealed interface Routing { data object None : Routing; data class Pending(val since: MonoNanos) : Routing
                           data class Ready(val route: String) : Routing; data object Failed : Routing }

enum class EndReason { END_PHRASE, SILENCE_TIMEOUT, MAX_DURATION, BUTTON, CANCELLED, PHONE_CALL, MIC_LOST,
                       STORAGE, BATTERY, THERMAL, PAUSE, SHIFT_STOP, PROCESS_DEATH }
enum class StopReason { USER, SHIFT_HOURS, PERMISSION_LOST, FATAL }
sealed interface PauseReason {
    data class User(val until: PauseUntil) : PauseReason
    data object PhoneCall : PauseReason
    data object MicInUseByOtherApp : PauseReason        // isClientSilenced, not a call
    data object MicBlocked : PauseReason                // zero-run heuristic => likely system toggle
    data class PermissionMissing(val perm: String) : PauseReason
    data object LowBattery : PauseReason
    data object StorageFull : PauseReason
    data object Thermal : PauseReason
    data class AudioFault(val code: Int) : PauseReason
}
```

Events:

```kotlin
sealed interface CaptureEvent {
    val at: MonoNanos
    // user / triggers
    data class StartShift(override val at: MonoNanos, val source: TriggerSource, val fromVisibleUi: Boolean) : CaptureEvent
    data class StopShift(override val at: MonoNanos, val source: TriggerSource) : CaptureEvent
    data class RecordNow(override val at: MonoNanos, val source: TriggerSource, val writePos: FramePos) : CaptureEvent
    data class StopRecording(override val at: MonoNanos, val source: TriggerSource, val writePos: FramePos) : CaptureEvent
    data class Discard(override val at: MonoNanos, val source: TriggerSource) : CaptureEvent
    data class Pause(override val at: MonoNanos, val spec: PauseSpec) : CaptureEvent
    data class Resume(override val at: MonoNanos, val source: TriggerSource) : CaptureEvent
    data class MarkUrgent(override val at: MonoNanos) : CaptureEvent
    // service / audio lifecycle
    data class ServiceStarted(override val at: MonoNanos, val types: Int) : CaptureEvent
    data class ServiceStartFailed(override val at: MonoNanos, val error: String) : CaptureEvent
    data class AudioStarted(override val at: MonoNanos, val epoch: Int) : CaptureEvent
    data class AudioFailed(override val at: MonoNanos, val code: Int) : CaptureEvent
    data class AudioReadError(override val at: MonoNanos, val code: Int) : CaptureEvent
    // speech
    data class KeywordDetected(override val at: MonoNanos, val det: Detection, val writePos: FramePos) : CaptureEvent
    data class VadSpeechStart(override val at: MonoNanos, val frame: FramePos) : CaptureEvent
    data class VadSpeechEnd(override val at: MonoNanos, val frame: FramePos) : CaptureEvent
    data class Tick(override val at: MonoNanos, val writePos: FramePos) : CaptureEvent
    // routing / mic health
    data class RouteChanged(override val at: MonoNanos, val from: String, val to: String) : CaptureEvent
    data class RouteReady(override val at: MonoNanos, val route: String) : CaptureEvent
    data class RouteFailed(override val at: MonoNanos, val reason: String) : CaptureEvent
    data class ClientSilenced(override val at: MonoNanos, val silenced: Boolean) : CaptureEvent
    data class ZeroRun(override val at: MonoNanos, val ms: Long, val ended: Boolean) : CaptureEvent
    data class CallState(override val at: MonoNanos, val inCall: Boolean) : CaptureEvent
    // persistence
    data class FinalizeDone(override val at: MonoNanos, val session: SessionId, val ok: Boolean, val error: String?) : CaptureEvent
    // environment
    data class Storage(override val at: MonoNanos, val freeBytes: Long) : CaptureEvent
    data class Battery(override val at: MonoNanos, val pct: Int, val charging: Boolean, val powerSave: Boolean) : CaptureEvent
    data class ThermalChanged(override val at: MonoNanos, val status: Thermal) : CaptureEvent
    data class ClockChanged(override val at: MonoNanos, val kind: ClockChangeKind) : CaptureEvent
    data class Connectivity(override val at: MonoNanos, val online: Boolean, val airplane: Boolean) : CaptureEvent
    data class PermissionChanged(override val at: MonoNanos, val perm: String, val granted: Boolean) : CaptureEvent
    data class ShiftHoursEnded(override val at: MonoNanos) : CaptureEvent
    data class NotificationDismissed(override val at: MonoNanos) : CaptureEvent
    data class TtsState(override val at: MonoNanos, val busy: Boolean) : CaptureEvent
}
enum class ClockChangeKind { TIME_SET, TIMEZONE }
```

Effects. The `EffectRunner` executes them in list order; each is idempotent.

```kotlin
sealed interface Effect {
    data class StartForeground(val mic: Boolean, val location: Boolean) : Effect
    data object StopForeground : Effect
    data class StartAudio(val newEpochReason: String) : Effect          // opens AudioRecord => AudioStarted
    data object StopAudio : Effect
    data class KeywordSet(val name: String) : Effect                    // "idle" | "recording" | "closing" | "none"
    data class Sensing(val mode: SensingMode) : Effect
    data class OpenSession(val id: SessionId, val trigger: TriggerSource, val startFrame: FramePos,
                           val urgentHint: Boolean) : Effect            // Room RECORDING + dir + writer start
    data class CloseSession(val id: SessionId, val endFrame: FramePos, val reason: EndReason) : Effect // Room CLOSING
    data class ReopenSession(val id: SessionId, val atFrame: FramePos) : Effect   // "continue"
    data class Seal(val id: SessionId, val reason: EndReason) : Effect  // async => FinalizeDone
    data class Trash(val id: SessionId) : Effect                        // 24 h undo
    data class Log(val event: SessionEventDraft) : Effect               // shift log (+ session log if open)
    data object ForceClockAnchor : Effect
    data class Earcon(val kind: EarconKind) : Effect
    data class Speak(val key: String, val args: Map<String, String> = emptyMap(), val verboseOnly: Boolean = false) : Effect
    data class Haptic(val pattern: HapticPattern) : Effect
    data class Notify(val model: NotificationModel) : Effect            // ongoing FGS notification
    data class Alert(val kind: AlertKind) : Effect                      // separate high-importance notification
    data class RouteMic(val toEarbud: Boolean) : Effect                 // => RouteReady / RouteFailed
    data object ClearRoute : Effect
    data class WakeLock(val hold: Boolean, val timeoutMs: Long = 0) : Effect
    data class KickUpload(val id: SessionId?, val urgent: Boolean) : Effect
    data class PersistSnapshot(val model: CaptureModel) : Effect        // DataStore, for recovery (§2.6)
    data object StopSelf : Effect
}
enum class EarconKind { ARMED, WAKE, KNOCK, CAP_WARN, STOP, SAVED, QUEUED_OFFLINE, ERROR, PAUSED, RESUMED,
                        DISCARDED, QUESTION, CONFIRMED, ACK, OFF }
enum class AlertKind { TAP_TO_RESUME, MIC_BLOCKED, MIC_IN_USE, PERMISSION_LOST, STORAGE_FULL, LOW_BATTERY,
                       START_FAILED, SAVE_FAILED, RECORDING_INTERRUPTED }
```

### 2.2 Configuration constants (defaults; overridable per tool and per report type)

| Name | Default | Source |
|---|---|---|
| `preRollWakeMs` | 250 ms before the wake phrase **start** | [D]. The wake phrase stays in the audio and is trimmed on the server using the `wake` event. |
| `preRollButtonMs` | 1 000 ms before the press | [D] Catches speech that starts while the user is pressing. |
| `endConfirmSilenceMs` | 700 ms | 03 §2.3, 07 §4 |
| `silenceWarnMs` | 8 000 ms of no speech | 04 §1.5 |
| `silenceStopAfterWarnMs` | 20 000 ms | 04 §1.5 |
| `maxDurationMs` | 300 000 ms (daily log: 900 000) | 04 §1.5 |
| `capWarnBeforeMs` | 30 000 ms | 04 §1.5 |
| `continueWindowMs` | 3 000 ms after the stop earcon | 04 §1.5.7 |
| `wakeRefractoryMs` | 1 500 ms after the stop earcon | [D] So the earcon or echo can't re-trigger. |
| `micLostGraceMs` | 5 000 ms of silencing while recording | [D] |
| `zeroRunBlockedMs` | 3 000 ms | [D] [M] |
| `minFreeToStartBytes` / `minFreeToRecordBytes` / `criticalFreeBytes` | 200 MB / 100 MB / 30 MB | [D] One minute of FLAC is about 1 MB, so these leave wide margins. |
| `lowBatteryPausePct` / `criticalBatteryPct` | 10 % (no pause while charging) / 3 % | [D] Per-org setting "never pause on low battery". |
| `tickMs` | 250 ms | [D] |

### 2.3 Reducer sketch

```kotlin
class CaptureReducer(private val cfg: CaptureParams, private val ids: IdGenerator) {

    fun reduce(m: CaptureModel, e: CaptureEvent): Transition {
        val env = m.env.apply(e)                                   // environment facts first, any state
        val mm = m.copy(env = env)
        // Global rules (any state)
        when (e) {
            is CaptureEvent.ClockChanged -> return mm.stay(Effect.Log(clockChange(e)), Effect.ForceClockAnchor)
            is CaptureEvent.Connectivity -> return mm.stay(Effect.Log(network(e)),
                                                *(if (e.online) arrayOf(Effect.KickUpload(null, false)) else emptyArray()))
            is CaptureEvent.NotificationDismissed -> return mm.stay(Effect.Notify(compactNotification(mm)))
            is CaptureEvent.StopShift -> return stopShift(mm, StopReason.USER, e.at)
            is CaptureEvent.FinalizeDone -> if (mm.state !is CaptureState.Finalizing && mm.state !is CaptureState.Stopping)
                return mm.stay(*finalizeFeedback(e, deferEarcon = mm.state is CaptureState.Recording))
            else -> Unit
        }
        return when (val s = mm.state) {
            CaptureState.Off            -> off(mm, e)
            is CaptureState.Starting    -> starting(mm, s, e)
            is CaptureState.Idle        -> idle(mm, s, e)
            is CaptureState.Recording   -> recording(mm, s, e)
            is CaptureState.Closing     -> closing(mm, s, e)
            is CaptureState.Finalizing  -> finalizing(mm, s, e)
            is CaptureState.Paused      -> paused(mm, s, e)
            is CaptureState.Stopping    -> stopping(mm, s, e)
        }.withSnapshotIfStateClassChanged(m)
    }

    private fun idle(m: CaptureModel, s: CaptureState.Idle, e: CaptureEvent): Transition = when {
        e is CaptureEvent.KeywordDetected && e.det.keyword.role == KeywordRole.START ->
            if (s.refractoryUntil != null && e.at < s.refractoryUntil) m.stay(Effect.Log(ignoredWake(e, "refractory")))
            else blockReason(m.env)?.let { pauseFor(m, it, e.at) }
                ?: startRecording(m, TriggerSource.WAKE_WORD, FramePos(e.det.startFrame.value - cfg.preRollWakeFrames), e.at, e.det)
        e is CaptureEvent.RecordNow ->
            blockReason(m.env)?.let { pauseFor(m, it, e.at) }
                ?: startRecording(m, e.source, FramePos(e.writePos.value - cfg.preRollButtonFrames), e.at, null)
        e is CaptureEvent.CallState && e.inCall -> pauseFor(m, PauseReason.PhoneCall, e.at)
        e is CaptureEvent.ClientSilenced && e.silenced && !m.env.inCall -> pauseFor(m, PauseReason.MicInUseByOtherApp, e.at)
        e is CaptureEvent.ZeroRun && !e.ended && e.ms >= cfg.zeroRunBlockedMs && !m.env.inCall && !m.env.clientSilenced ->
            pauseFor(m, PauseReason.MicBlocked, e.at)
        e is CaptureEvent.Pause -> userPause(m, e)
        e is CaptureEvent.Storage && e.freeBytes < cfg.minFreeToRecordBytes -> pauseFor(m, PauseReason.StorageFull, e.at)
        e is CaptureEvent.Battery && e.pct <= cfg.lowBatteryPausePct && !e.charging && cfg.pauseOnLowBattery ->
            pauseFor(m, PauseReason.LowBattery, e.at)
        e is CaptureEvent.ThermalChanged && e.status >= Thermal.CRITICAL -> pauseFor(m, PauseReason.Thermal, e.at)
        e is CaptureEvent.AudioReadError -> if (m.env.audioErrors < 3) m.stay(Effect.StopAudio, Effect.StartAudio("read_error"))
                                            else pauseFor(m, PauseReason.AudioFault(e.code), e.at)
        e is CaptureEvent.ShiftHoursEnded -> stopShift(m, StopReason.SHIFT_HOURS, e.at)
        else -> m.stay()
    }

    private fun startRecording(m: CaptureModel, trigger: TriggerSource, start: FramePos, at: MonoNanos,
                               det: Detection?): Transition {
        val id = ids.session()
        val rec = CaptureState.Recording(id, trigger, start, at, lastSpeechAt = at,
            maxDurationMs = cfg.maxDurationMs, routing = if (cfg.recordViaEarbud) Routing.Pending(at) else Routing.None)
        return Transition(m.copy(state = rec), listOfNotNull(
            Effect.WakeLock(true, cfg.maxDurationMs + 60_000),
            Effect.OpenSession(id, trigger, start, urgentHint = false),
            det?.let { Effect.Log(wakeEvent(it)) },
            Effect.KeywordSet("recording"),
            Effect.Sensing(SensingMode.RECORDING),
            if (cfg.recordViaEarbud) Effect.RouteMic(true) else Effect.Earcon(EarconKind.WAKE),  // earcon after RouteReady otherwise
            Effect.Haptic(HapticPattern.ONE_FIRM),
            Effect.Notify(NotificationModel.recording(at, promoted = true)),
        ))
    }

    private fun recording(m: CaptureModel, s: CaptureState.Recording, e: CaptureEvent): Transition = when (e) {
        is CaptureEvent.Tick -> recordingTick(m, s, e)
        is CaptureEvent.VadSpeechStart -> m.with(s.copy(lastSpeechAt = e.at,
            phase = if (s.phase is RecPhase.EndCandidate || s.phase is RecPhase.SilenceWarned) RecPhase.Active else s.phase),
            *if (s.phase is RecPhase.EndCandidate) arrayOf(Effect.Log(endRejected(s.phase))) else emptyArray())
        is CaptureEvent.VadSpeechEnd -> m.with(s.copy(lastSpeechAt = e.at))
        is CaptureEvent.KeywordDetected -> when (e.det.keyword.role) {
            KeywordRole.END -> m.with(s.copy(phase = RecPhase.EndCandidate(e.at, e.det.startFrame, e.det.endFrame, e.det.keyword.id)),
                                      Effect.Log(endCandidate(e.det)))
            KeywordRole.CANCEL -> cancel(m, s, e.at)
            KeywordRole.URGENT_HINT -> m.with(s.copy(urgentHint = true), Effect.Log(urgentHint(e.det)))
            else -> m.stay()
        }
        is CaptureEvent.StopRecording -> finalize(m, s, EndReason.BUTTON, e.writePos, e.at)
        is CaptureEvent.Discard -> cancel(m, s, e.at)
        is CaptureEvent.MarkUrgent -> m.with(s.copy(urgentHint = true), Effect.Log(urgentButton(e)))
        is CaptureEvent.RouteReady -> m.with(s.copy(routing = Routing.Ready(e.route)), Effect.Earcon(EarconKind.WAKE), Effect.Log(route(e)))
        is CaptureEvent.RouteFailed -> m.with(s.copy(routing = Routing.Failed), Effect.Earcon(EarconKind.WAKE),
                                              Effect.Speak("route_failed_phone_mic", verboseOnly = true), Effect.Log(route(e)))
        is CaptureEvent.CallState -> if (e.inCall) finalizeThenPause(m, s, EndReason.PHONE_CALL, PauseReason.PhoneCall, e.at) else m.stay()
        is CaptureEvent.ClientSilenced -> m.stay(Effect.Log(if (e.silenced) gapStart("silenced") else gapEnd("silenced")))
        is CaptureEvent.ZeroRun -> m.stay(Effect.Log(if (e.ended) gapEnd("zero") else gapStart("zero")))
        is CaptureEvent.Pause -> finalizeThenPause(m, s, EndReason.PAUSE, PauseReason.User(e.spec.until), e.at)
        is CaptureEvent.Storage -> if (e.freeBytes < cfg.criticalFreeBytes)
                finalizeThenPause(m, s, EndReason.STORAGE, PauseReason.StorageFull, e.at) else m.stay()
        is CaptureEvent.Battery -> if (e.pct <= cfg.criticalBatteryPct && !e.charging)
                finalizeThenPause(m, s, EndReason.BATTERY, PauseReason.LowBattery, e.at) else m.stay()
        is CaptureEvent.ThermalChanged -> if (e.status >= Thermal.EMERGENCY)
                finalizeThenPause(m, s, EndReason.THERMAL, PauseReason.Thermal, e.at) else m.stay(Effect.Log(thermal(e)))
        is CaptureEvent.AudioReadError -> m.stay(Effect.Log(gapStart("read_error")), Effect.StopAudio, Effect.StartAudio("read_error"))
        is CaptureEvent.ShiftHoursEnded -> m.stay()                 // never cut a report; checked again in Idle
        else -> m.stay()
    }

    private fun recordingTick(m: CaptureModel, s: CaptureState.Recording, e: CaptureEvent.Tick): Transition {
        val now = e.at
        val durMs = (now - s.startedAt) / 1_000_000
        if (durMs >= s.maxDurationMs) return finalize(m, s, EndReason.MAX_DURATION, e.writePos, now)
        m.env.silencedSince?.let { if ((now - it) / 1_000_000 >= cfg.micLostGraceMs)
            return finalizeThenPause(m, s, EndReason.MIC_LOST, PauseReason.MicInUseByOtherApp, now) }
        if (m.env.zeroRunMs >= cfg.micLostGraceMs && !m.env.inCall)
            return finalizeThenPause(m, s, EndReason.MIC_LOST, PauseReason.MicBlocked, now)
        val quietMs = if (m.env.speaking) 0 else (now - s.lastSpeechAt) / 1_000_000
        when (val p = s.phase) {
            is RecPhase.EndCandidate ->
                if (!m.env.speaking && (now - p.detectedAt) / 1_000_000 >= cfg.endConfirmSilenceMs)
                    return close(m, s, EndReason.END_PHRASE, e.writePos, now, p)
            is RecPhase.SilenceWarned ->
                if (quietMs > 0 && (now - p.at) / 1_000_000 >= cfg.silenceStopAfterWarnMs)
                    return close(m, s, EndReason.SILENCE_TIMEOUT, e.writePos, now, null)
            RecPhase.Active ->
                if (quietMs >= cfg.silenceWarnMs)
                    return m.with(s.copy(phase = RecPhase.SilenceWarned(now)), Effect.Earcon(EarconKind.KNOCK),
                                  Effect.Haptic(HapticPattern.TWO), Effect.Speak("still_recording", verboseOnly = true))
        }
        if (!s.capWarned && durMs >= s.maxDurationMs - cfg.capWarnBeforeMs)
            return m.with(s.copy(capWarned = true), Effect.Earcon(EarconKind.CAP_WARN))
        return m.stay(Effect.Notify(NotificationModel.recording(s.startedAt, promoted = true)))   // throttled by runner to 1 Hz
    }

    /** End phrase or silence: enter the "continue" window. Audio keeps flowing into the session until sealed. */
    private fun close(m: CaptureModel, s: CaptureState.Recording, r: EndReason, endPos: FramePos, now: MonoNanos,
                      p: RecPhase.EndCandidate?) = Transition(
        m.copy(state = CaptureState.Closing(s, r, endPos, now + cfg.continueWindowMs * 1_000_000)),
        listOfNotNull(
            Effect.Log(endEvent(r, endPos, p)),
            Effect.CloseSession(s.session, endPos, r),
            Effect.KeywordSet("closing"),                         // CONTINUE + START
            Effect.Earcon(EarconKind.STOP), Effect.Haptic(HapticPattern.TWO_SHORT),
            if (r == EndReason.SILENCE_TIMEOUT) Effect.Speak("stopped_after_pause") else null,
        ))

    private fun closing(m: CaptureModel, s: CaptureState.Closing, e: CaptureEvent): Transition = when {
        e is CaptureEvent.KeywordDetected && e.det.keyword.role == KeywordRole.CONTINUE && e.at <= s.continueUntil ->
            Transition(m.copy(state = s.rec.copy(phase = RecPhase.Active, lastSpeechAt = e.at)), listOf(
                Effect.ReopenSession(s.rec.session, e.writePos), Effect.Log(continueEvent(s, e)),
                Effect.KeywordSet("recording"), Effect.Earcon(EarconKind.WAKE)))
        e is CaptureEvent.Tick && e.at > s.continueUntil -> seal(m, s.rec.session, s.reason, e.at)
        e is CaptureEvent.RecordNow || (e is CaptureEvent.KeywordDetected && e.det.keyword.role == KeywordRole.START) ->
            seal(m, s.rec.session, s.reason, e.at).then { mm -> idle(mm, CaptureState.Idle(e.at), e) }  // seal old, open new
        e is CaptureEvent.Discard || (e is CaptureEvent.KeywordDetected && e.det.keyword.role == KeywordRole.CANCEL) ->
            cancel(m, s.rec, e.at)
        e is CaptureEvent.CallState && e.inCall -> seal(m, s.rec.session, s.reason, e.at)
            .then { mm -> pauseFor(mm, PauseReason.PhoneCall, e.at) }
        else -> m.stay()
    }

    private fun seal(m: CaptureModel, id: SessionId, r: EndReason, at: MonoNanos) = Transition(
        m.copy(state = CaptureState.Finalizing(id, r, refractoryUntil = at + cfg.wakeRefractoryMs * 1_000_000)),
        listOf(Effect.Seal(id, r), Effect.KeywordSet("idle"), Effect.Sensing(SensingMode.IDLE), Effect.WakeLock(true, 30_000)))

    private fun finalize(m: CaptureModel, s: CaptureState.Recording, r: EndReason, endPos: FramePos, at: MonoNanos) =
        Transition(m, listOf(Effect.Log(endEvent(r, endPos, null)), Effect.CloseSession(s.session, endPos, r),
                             Effect.Earcon(EarconKind.STOP))).then { mm -> seal(mm, s.session, r, at) }

    private fun finalizing(m: CaptureModel, s: CaptureState.Finalizing, e: CaptureEvent): Transition = when {
        e is CaptureEvent.FinalizeDone && e.session == s.session ->
            Transition(m.copy(state = CaptureState.Idle(e.at, s.refractoryUntil)), listOf(
                Effect.WakeLock(false),
                Effect.Earcon(if (!e.ok) EarconKind.ERROR else if (m.env.online) EarconKind.SAVED else EarconKind.QUEUED_OFFLINE),
                if (!e.ok) Effect.Speak("save_failed", mapOf("reason" to (e.error ?: ""))) else Effect.Speak("saved", verboseOnly = true),
                Effect.Notify(NotificationModel.listening()),
                Effect.KickUpload(s.session, urgent = false)))
        e is CaptureEvent.RecordNow -> idle(m.copy(state = CaptureState.Idle(e.at)), CaptureState.Idle(e.at), e)  // button never blocked
        e is CaptureEvent.KeywordDetected && e.det.keyword.role == KeywordRole.START && e.at >= s.refractoryUntil ->
            idle(m.copy(state = CaptureState.Idle(e.at)), CaptureState.Idle(e.at), e)
        else -> idle(m, CaptureState.Idle(e.at, s.refractoryUntil), e).keepStateIfIdle(s)   // pause/call rules still apply
    }
    // off(), starting(), paused(), stopping(), cancel(), userPause(), pauseFor(), finalizeThenPause(), stopShift()
    // follow the transition table (§2.4) literally; each table row is one `when` branch and one unit test.
}

data class Transition(val model: CaptureModel, val effects: List<Effect>) {
    fun then(next: (CaptureModel) -> Transition): Transition = next(model).let { Transition(it.model, effects + it.effects) }
}
```

`blockReason(env)` returns the first of: `!micGranted` → `PermissionMissing`; `inCall` → `PhoneCall`; `freeBytes < minFreeToRecordBytes` → `StorageFull`; `batteryPct <= critical && !charging` → `LowBattery`; `thermal >= CRITICAL` → `Thermal`; otherwise null. A blocked wake plays `ERROR` and speaks the reason instead of starting silently.

### 2.4 Transition table

Notation: `→X` is the target state. "Seal" means CloseSession (if still open), then Seal, then `Finalizing`. Rows are checked in order and the first matching guard wins. Every row is one JVM test case (§9.1).

| # | From | Event | Guard | To | Effects |
|---|---|---|---|---|---|
| 1 | Off | StartShift | `fromVisibleUi` or source ∈ {NOTIFICATION, WIDGET} (F11) ∧ micGranted ∧ free ≥ minFreeToStart | →Starting | StartForeground(mic=true, location=locationGranted), Notify(starting), PersistSnapshot |
| 2 | Off | StartShift | guard fails | Off | Alert(START_FAILED) with the preflight list. UI shows `Preflight.missing`. |
| 3 | Starting | ServiceStarted | – | Starting | StartAudio("shift_start"), Sensing(IDLE), Log(shift_start) |
| 4 | Starting | AudioStarted | – | →Idle | KeywordSet(idle), Earcon(ARMED), Speak("listening_on", verbose), Notify(listening), ForceClockAnchor |
| 5 | Starting | ServiceStartFailed / AudioFailed | – | →Off | Alert(START_FAILED), StopForeground, StopSelf |
| 6 | Starting | Tick | `now − since > 5 s` | →Off | as row 5 (watchdog) |
| 7 | Idle | KeywordDetected(START) | within refractory | Idle | Log(wake_ignored) |
| 8 | Idle | KeywordDetected(START) | blockReason ≠ null | →Paused(reason) | Earcon(ERROR), Speak(reason) |
| 9 | Idle | KeywordDetected(START) | – | →Recording | WakeLock(on), OpenSession(start = det.start − 250 ms), Log(wake), KeywordSet(recording), Sensing(RECORDING), Earcon(WAKE) (or RouteMic if earbud mode), Haptic, Notify(recording, promoted) |
| 10 | Idle | RecordNow | blockReason = null | →Recording | as row 9, start = writePos − 1 000 ms, Log(button) |
| 11 | Idle | CallState(inCall) | – | →Paused(PhoneCall, autoResume) | KeywordSet(none), Notify(paused_call). No earcon during a call. |
| 12 | Idle | ClientSilenced(true) | ¬inCall | →Paused(MicInUseByOtherApp, autoResume) | Earcon(PAUSED), Speak("mic_in_use"), Notify |
| 13 | Idle | ZeroRun(≥ 3 s) | ¬inCall ∧ ¬clientSilenced | →Paused(MicBlocked, autoResume) | Earcon(ERROR), Speak("mic_blocked"), Alert(MIC_BLOCKED) |
| 14 | Idle | Pause(spec) | – | →Paused(User, resumeAt) | KeywordSet(none), **StopAudio** (privacy indicator goes off), Sensing(PAUSED), Earcon(PAUSED), Notify(paused_until) |
| 15 | Idle | Storage(< 100 MB) | – | →Paused(StorageFull, autoResume) | Speak("storage_full"), Alert(STORAGE_FULL) |
| 16 | Idle | Battery(≤ 10 %, ¬charging) | `pauseOnLowBattery` | →Paused(LowBattery, autoResume) | StopAudio, Speak("battery_low_paused"), Alert(LOW_BATTERY) |
| 17 | Idle | ThermalChanged(≥ CRITICAL) | – | →Paused(Thermal, autoResume) | StopAudio, Notify |
| 18 | Idle | AudioReadError | audioErrors < 3 | Idle | StopAudio, StartAudio("read_error") (new epoch) |
| 19 | Idle | AudioReadError | audioErrors ≥ 3 | →Paused(AudioFault) | Alert(TAP_TO_RESUME) |
| 20 | Idle | ShiftHoursEnded | – | →Stopping(SHIFT_HOURS) | as row 50 |
| 21 | Recording | VadSpeechStart | phase = EndCandidate | Recording(Active) | Log(end_rejected) |
| 22 | Recording | VadSpeechStart / VadSpeechEnd | – | Recording(lastSpeechAt = at) | Log(vad) |
| 23 | Recording | KeywordDetected(END) | – | Recording(EndCandidate) | Log(end_candidate) |
| 24 | Recording | Tick | EndCandidate ∧ ¬speaking ∧ ≥ 700 ms since detection | →Closing(END_PHRASE, continueUntil = now + 3 s) | Log(end), CloseSession, KeywordSet(closing), Earcon(STOP), Haptic |
| 25 | Recording | Tick | Active ∧ quiet ≥ 8 s | Recording(SilenceWarned) | Earcon(KNOCK), Haptic(2), Speak("still_recording", verbose) |
| 26 | Recording | Tick | SilenceWarned ∧ quiet ∧ ≥ 20 s since warning | →Closing(SILENCE_TIMEOUT) | as row 24 + Speak("stopped_after_pause") |
| 27 | Recording | Tick | duration ≥ max − 30 s ∧ ¬capWarned | Recording(capWarned) | Earcon(CAP_WARN) |
| 28 | Recording | Tick | duration ≥ max | Seal → Finalizing(MAX_DURATION) | Log(end), CloseSession, Earcon(STOP), Seal |
| 29 | Recording | Tick | silencedSince ≥ 5 s, or zeroRun ≥ 5 s ∧ ¬inCall | Seal(MIC_LOST) then →Paused(MicInUse / MicBlocked) | Earcon(ERROR), Speak("mic_lost_saved", {dur}) |
| 30 | Recording | StopRecording | – | Seal → Finalizing(BUTTON) | Log(button, end), CloseSession, Earcon(STOP) |
| 31 | Recording | KeywordDetected(CANCEL) or Discard | – | →Idle | CloseSession(CANCELLED), Trash, KeywordSet(idle), Sensing(IDLE), Earcon(DISCARDED), Speak("discarded_undo"), Notify(with Undo action, 24 h) |
| 32 | Recording | KeywordDetected(URGENT_HINT) / MarkUrgent | – | Recording(urgentHint) | Log(urgent_hint), KickUpload(session, urgent) for chunks already closed |
| 33 | Recording | RouteReady | earbud mode | Recording(routing Ready) | Earcon(WAKE) after 300 ms (04 §1.2), Log(route_change) |
| 34 | Recording | RouteFailed | earbud mode | Recording(routing Failed) | Earcon(WAKE), Speak("route_failed_phone_mic", verbose), Log |
| 35 | Recording | RouteChanged | – | Recording | Log(route_change). If the new device is BT but earbud mode is off: re-pin the preferred device to built-in (§2.5 E3). |
| 36 | Recording | ClientSilenced / ZeroRun | – | Recording | Log(gap start/end). Row 29 handles a long gap. |
| 37 | Recording | CallState(inCall) | – | Seal(PHONE_CALL) then →Paused(PhoneCall) | Log(end) |
| 38 | Recording | Pause | – | Seal(PAUSE) then →Paused(User) | as row 14 |
| 39 | Recording | Storage(< 30 MB) | – | Seal(STORAGE) then →Paused(StorageFull) | Alert(STORAGE_FULL) |
| 40 | Recording | Battery(≤ 3 %, ¬charging) | – | Seal(BATTERY) then →Paused(LowBattery) | Alert(LOW_BATTERY) |
| 41 | Recording | AudioReadError | – | Recording | Log(gap), StopAudio, StartAudio (new epoch; writer `reopen` in new epoch) |
| 42 | Recording | ShiftHoursEnded | – | Recording | none; checked again on return to Idle (never cut a report) |
| 43 | Closing | KeywordDetected(CONTINUE) | at ≤ continueUntil | →Recording(same session, Active) | ReopenSession, Log(continue), KeywordSet(recording), Earcon(WAKE) |
| 44 | Closing | Tick | at > continueUntil | Seal → Finalizing(reason) | Seal |
| 45 | Closing | RecordNow / KeywordDetected(START) | – | Seal(old) then →Recording(new) | Seal(old) + row 9/10 effects |
| 46 | Closing | Discard / CANCEL | – | →Idle | Trash, Earcon(DISCARDED) |
| 47 | Finalizing | FinalizeDone(ok) | – | →Idle(refractoryUntil) | WakeLock(off), Earcon(SAVED or QUEUED_OFFLINE), Notify(listening, queued + 1), KickUpload |
| 48 | Finalizing | FinalizeDone(error) | – | →Idle | Earcon(ERROR), Speak("save_failed"), Alert(SAVE_FAILED). The row stays CLOSING and the sweeper retries the seal (§2.6). |
| 49 | Finalizing | RecordNow; START after refractory | – | →Recording(new) | row 9/10. The pending seal continues; its FinalizeDone later applies the global rule (feedback deferred while recording). |
| 50 | Any active | StopShift / ShiftHoursEnded (from Idle) | – | →Stopping | if a session is open: Log(end SHIFT_STOP), CloseSession, Seal. Then StopAudio, Sensing(OFF), ClearRoute, Earcon(OFF), Speak("listening_off") |
| 51 | Stopping | FinalizeDone | pendingSeals empty after removal | →Off | KickUpload(all), StopForeground, StopSelf, Log(shift_end) |
| 52 | Stopping | Tick | > 10 s | →Off | as row 51. Unfinished seals are finished by recovery (§2.6). |
| 53 | Paused(PhoneCall) | CallState(¬inCall) | – | →Idle | after 1 s: KeywordSet(idle), Earcon(RESUMED), Speak("listening_resumed", verbose) |
| 54 | Paused(MicInUse) | ClientSilenced(false) | – | →Idle | Earcon(RESUMED) |
| 55 | Paused(MicBlocked) | ZeroRun(ended) | – | →Idle | Earcon(RESUMED), cancel Alert |
| 56 | Paused(User) | Resume, or Tick ≥ resumeAt | micGranted | →Idle (via StartAudio → AudioStarted) | StartAudio("resume"), Sensing(IDLE), Earcon(RESUMED) |
| 57 | Paused(StorageFull / LowBattery / Thermal) | Storage ≥ 200 MB / Battery ≥ 15 % or charging / Thermal ≤ MODERATE | – | →Idle | StartAudio if it was stopped, Earcon(RESUMED) |
| 58 | Paused(*) | RecordNow | blockReason = null | →Recording | row 10. A user press overrides a pause (not a call or blocked mic). |
| 59 | Paused(AudioFault) | Resume | – | →Starting-like restart | StartAudio("manual") |
| 60 | Any | NotificationDismissed | – | same | Notify(compact). Android 14+ lets users swipe it away (F6). |
| 61 | Any | ClockChanged | – | same | Log(clock_change), ForceClockAnchor |
| 62 | Any | Connectivity | – | same | Log(network); online → KickUpload(null) |
| 63 | Any active | PermissionChanged(RECORD_AUDIO, false) | – | Seal if recording, then →Stopping(PERMISSION_LOST) | Alert(PERMISSION_LOST). In practice the OS kills the process first [K]; see §2.6. |
| 64 | Any active | PermissionChanged(location, false) | – | same | Sensing(OFF) for location only, Log(error "location_revoked"), Alert. Recording continues without a trail. |

### 2.5 Edge cases

| # | Case | Detection | Handling |
|---|---|---|---|
| E1 | **Phone or VoIP call** | `AudioManager.addOnModeChangedListener` (API 31) [K]; on API 26–30, poll `getMode()` every Tick. Modes IN_CALL, IN_COMMUNICATION, CALL_SCREENING. **Ignore mode changes we caused** with `setCommunicationDevice` in earbud mode (flag `selfModeOwner`). Backed by `isClientSilenced` [V]. No `READ_PHONE_STATE`. | During a call the call owns the mic (03 §1.3), so our audio is silence. A recording is sealed with `PHONE_CALL`: we don't hold a session open through a call of unknown length. AudioRecord stays open, keyword spotting is off, and the location trail continues. On resume, wait 1 s before re-arming (rows 11, 37, 53). |
| E2 | **System mic toggle off** | No public API (F3). The zero-run detector on the capture thread counts consecutive exact-zero samples. A real mic on `VOICE_RECOGNITION` practically never produces 3 s of exact 0 [K][M]. `SensorPrivacyManager.supportsSensorToggle(MICROPHONE)` [V] decides whether to mention the toggle in the message. | Rows 13, 29, 55. The spoken message: "Microphone is blocked in system settings." The notification action opens the app with instructions; there is no intent to flip the toggle. |
| E3 | **BT route change mid-recording** | `AudioRecord.addOnRoutingChangedListener` [V], `AudioManager.registerAudioDeviceCallback` (API 23) [K], `addOnCommunicationDeviceChangedListener` (31) [K]; `ACTION_AUDIO_BECOMING_NOISY` for the output side. | (a) **Earbud mode, earbud disconnects:** capture falls back to the built-in mic on the same AudioRecord [K][M]. Log `route_change`; speak "Earbud lost, recording on phone" through the phone only if the output route is still private (wired/BT); otherwise haptic only. (b) **Phone-mic mode, a BT headset connects:** the input must not move to SCO. Keep `setPreferredDevice(builtin)` [V] and re-assert it on each routing callback. (c) If the AudioRecord errors after a route change: restart it (new epoch, `gap` event). The session continues across epochs; the server aligns each epoch with its own anchors. (d) **Earcon output** after A2DP is lost: if the output would fall back to the loudspeaker, earcons are muted and haptics are used, unless "speaker cues" is on. |
| E4 | **Process death** | §2.6 | §2.6 |
| E5 | **Low storage** | `StorageManager.getAllocatableBytes(uuid)` [K], polled every 60 s when idle and every 10 s when recording, plus after each chunk. | Before pausing: purge (1) trash older than 24 h and (2) audio of sessions the server has acknowledged and that are past local retention (default 7 days). Then rows 15, 39, 57. Preflight blocks Start shift below 200 MB. |
| E6 | **Low battery** | `ACTION_BATTERY_CHANGED` sticky intent and `PowerManager.ACTION_POWER_SAVE_MODE_CHANGED` [K]. | Rows 16, 40, 57. Battery saver: log it, keep listening, and widen the idle location interval ×2. Location may be throttled by the OS in saver mode [K]; the trail notes `power_save=true`. |
| E7 | **OEM battery killer** | No callback. Signals: a heartbeat gap (the service writes `shift.last_heartbeat_*` every 60 s); `ApplicationExitInfo` (API 30) on the next start; `SweepWorker` sees the shift ACTIVE but the service not running. | §2.6. Post Alert(TAP_TO_RESUME). A notification tap is an allowed while-in-use FGS start [V F11]. Onboarding OEM checklist (03 §4.3). |
| E8 | **User stops the app from Task Manager** | `REASON_USER_REQUESTED` [V F8] | Treat as Stop shift: seal any open session, mark the shift ENDED, **no** resume nag. |
| E9 | **Clock change** | `ACTION_TIME_CHANGED` / `ACTION_TIMEZONE_CHANGED`, manifest-registrable (both are listed FGS-start exemptions, so they're delivered to stopped apps [V F11]). | All timing uses `elapsedRealtimeNanos`, so nothing in capture moves. Emit `clock_change` plus an immediate `clock_anchor`; the server's mono→UTC fit handles the step. The manifest records the IANA tz at start; a tz change mid-session is only an event. **Reboot** resets the monotonic clock, so `boot_count` is in every anchor and trail point, and a session can't span a reboot. |
| E10 | **Airplane mode / no network** | `ConnectivityManager.registerDefaultNetworkCallback` [K]. | Capture is unaffected. GNSS usually still works in airplane mode [K]. Uploads wait. The finalize earcon is `QUEUED_OFFLINE`. The optional on-device draft is shown "pending location". On reconnect: KickUpload and a fetch sweep for sessions waiting on results (FCM may have been missed). |
| E11 | **Permission revoked mid-shift** | Revoking a runtime permission kills the process [K]; `ApplicationExitInfo.REASON_PERMISSION_CHANGE` (API 30) [K] on the next start. Precise→approximate downgrade: the location source sees `ACCESS_FINE_LOCATION` denied but coarse granted. | Recovery seals any open session (§2.6). Alert(PERMISSION_LOST): "Microphone permission was removed. Open the app to restore." Coarse only: keep the trail with `approximate=true`, warn "relative locations will be rough", and send `approximate` in the manifest so the geo engine widens its uncertainty. Also request exemption from auto-revoke of unused permissions in onboarding [K]. |
| E12 | **Notifications revoked** | `NotificationManager.areNotificationsEnabled()` [V] checked at each Starting and on app resume. | The FGS keeps running (F7), but restart alerts are invisible, so show an in-app blocking banner and speak "Notifications are off, I can't warn you if listening stops." |
| E13 | **Notification swiped away** (Android 14+) | `deleteIntent` → NotificationDismissed | Row 60. Re-post a compact notification once. If it's dismissed again, don't re-post; show the home banner. |
| E14 | **Location services switched off** | `LocationManager.PROVIDERS_CHANGED_ACTION` [K] | Log `error{code:"location_off"}`, speak once "Location is off, reports will have no position", keep capturing. |
| E15 | **Reboot or app update mid-shift** | `BOOT_COMPLETED`, `MY_PACKAGE_REPLACED` | A microphone FGS can't be started from these (F12). Run recovery and post "Shift interrupted by restart — tap to start listening". |
| E16 | **Another app takes the mic** (camera, Assistant) | `isClientSilenced` [V] | Rows 12, 29, 54. The Assistant can listen alongside us when we're not privacy-sensitive (03 §1.3), which is acceptable. |
| E17 | **Thermal throttling** | `PowerManager.addThermalStatusListener` (API 29) [K] | Disable draft STT at SEVERE. Pause at CRITICAL (Idle only). Seal only at EMERGENCY. |
| E18 | **Wake word inside the report** ("…the hey fieldnote device…") | START isn't in the recording keyword set | No action. The end phrase is the risk case, handled by the VAD silence confirmation and the continue window (rows 21, 43). |

### 2.6 Process death and recovery, per state

What's durable: the `CaptureModel` snapshot (DataStore, written by `PersistSnapshot` on every change of state class); Room rows; `events.jsonl` (fsync on every state-class event and at least every 2 s); PCM parts written through the streaming cipher in 64 KiB segments (about 2.05 s of audio), fsync every 2 s.

`StartupRecovery` runs on every cold start (`Application.onCreate`, off the main thread), on `BOOT_COMPLETED`/`MY_PACKAGE_REPLACED`, and in `SweepWorker`:

1. Read `ApplicationExitInfo` (API 30+) for the last exit: `USER_REQUESTED` → "user stop"; `PERMISSION_CHANGE`; `LOW_MEMORY`/`SIGNALED`/`OTHER` → "killed"; `CRASH`/`ANR` → "crashed" [K reason constants].
2. For each `session` row with status in {RECORDING, CLOSING}: run `Sealer.recover(id)`:
   - Truncate the open `.pcm.part` to the last authenticated cipher segment. The streaming AEAD can't verify a torn last segment, so up to ~2 s can be lost [D]. Encode it as the last chunk.
   - Append the `end` event with `reason=process_death` (or the stored `closing_reason` if the row was CLOSING) and `end_frame` = last durable frame. Its `t_mono_ns` is derived from the last audio anchor.
   - Write the trail slice and manifest. Mark the row SEALED and enqueue upload.
3. For each SEALED row without upload work: enqueue (§3.5).
4. Mark the snapshot's shift INTERRUPTED (or ENDED if "user stop"). If the snapshot state wasn't Off and the exit wasn't "user stop", post Alert(TAP_TO_RESUME) or Alert(RECORDING_INTERRUPTED) ("Recording interrupted — saved 0:42 of audio").
5. Reset the snapshot to Off. **Never auto-restart listening.** A background restart would throw `SecurityException` on 14+ (F11). `onStartCommand` returns `START_STICKY` only so a system restart runs steps 1–5 quickly, then calls `stopSelf()` without `startForeground` [D][M].

| State at death | Lost | On next start |
|---|---|---|
| Off | nothing | nothing |
| Starting | nothing | shift → INTERRUPTED; Alert(TAP_TO_RESUME) |
| Idle | nothing (idle audio is never stored); ≤ 1 trail fix | Alert(TAP_TO_RESUME) unless user stop |
| Recording | ≤ ~2 s audio, ≤ 2 s of non-state events | seal with `PROCESS_DEATH`, upload, Alert(RECORDING_INTERRUPTED) |
| Closing | nothing (the end is known) | seal with the stored reason |
| Finalizing | nothing; `Sealer.seal` is idempotent (each step checks its output) | re-run the seal |
| Paused | nothing | Alert(TAP_TO_RESUME) for a user pause with auto-resume; nothing for a manual pause |
| Stopping | nothing | finish pending seals; shift → ENDED |

`Sealer.seal(id)` steps, each skipped if its output already exists and verifies:
(a) encode every `ClosedPart` without a FLAC file → (b) write `events.jsonl` final flush → (c) write `trail.jsonl` = `TrailStore.slice(t_start − 90 min, t_end)` → (d) optional draft STT (only if `ToolConfig.draftAsr` and not thermal-limited; can finish after SEALED) → (e) write `manifest.json` with chunk hashes → (f) Room `CLOSING→SEALED` → (g) `UploadScheduler.onSealed`.

---

## 3. Session and report lifecycle: Room and WorkManager

### 3.1 Lifecycle

```
           (capture-sdk)                         (sync)                       (server → FCM/poll)
RECORDING ─► CLOSING ─► SEALED ─► UPLOADING ─► UPLOADED ─────────────► RESULT_READY ─► REVIEWING ─► DONE ─► PURGED
    │           │                      │ (chunks stream while RECORDING)        │            │
    └─► TRASHED (cancel/discard; purge after 24 h; restorable) ◄──────────────────┘ discard     └─► (report row
                       FAILED (permanent API error, needs support) ◄── any sync step              continues its own
                                                                                                  status: ACK, DISPATCHED…)
```

- The `session` row tracks **the phone's capture and transport** state.
- The `report` row tracks **the server's interpretation** and its review status. One session has at most one report, but a Q&A answer is a report with `ReviewPolicy.Answer`.
- `DONE` means the server acknowledged the review decision (confirm/discard) or auto-confirm. `PURGED` means local audio was deleted under retention; the row stays as a tombstone for 30 days.
- Every status change goes through `SessionRepository.transition(id, from, to)`, a compare-and-set:
  `UPDATE session SET status=:to, status_changed_utc_ms=:now, … WHERE id=:id AND status IN (:from)`.
  It returns whether a row changed. Illegal transitions are bugs, logged as errors and never forced.

### 3.2 Entities

All tables are in one SQLCipher-encrypted Room database (`fieldvoice.db`). The key comes from the `DatabaseKeyProvider` hook (§10). Times: `*_utc_ms` is wall clock for display and sorting; `*_mono_ns` + `boot_count` are for alignment.

```kotlin
@Entity(tableName = "shift")
data class ShiftEntity(
    @PrimaryKey val id: String,                       // ULID
    val toolId: String, val userId: String, val deviceId: String,
    val startedUtcMs: Long, val startedMonoNs: Long, val bootCount: Int, val tz: String,
    val status: ShiftStatus,                          // ACTIVE, ENDED, INTERRUPTED
    val endedUtcMs: Long?, val endReason: String?,
    val lastHeartbeatUtcMs: Long, val lastHeartbeatMonoNs: Long,
)

@Entity(tableName = "session",
    indices = [Index("status"), Index("shiftId"), Index(value = ["urgentHint", "createdUtcMs"])],
    foreignKeys = [ForeignKey(entity = ShiftEntity::class, parentColumns = ["id"], childColumns = ["shiftId"])])
data class SessionEntity(
    @PrimaryKey val id: String,                       // ULID == server session id
    val shiftId: String, val toolId: String, val purpose: String,  // "report" | "slot_answer"
    val parentReportId: String?, val slot: String?,   // for slot answers (§6.2)
    val trigger: TriggerSource,
    val status: SessionStatus,
    val statusChangedUtcMs: Long,
    val createdUtcMs: Long, val createdMonoNs: Long, val bootCount: Int,
    val epochStart: Int, val startFrame: Long, val endFrame: Long?, val durationMs: Long?,
    val endReason: EndReason?, val closingReason: EndReason?,
    val urgentHint: Boolean, val urgentServer: Boolean,
    val micRoute: String, val sampleRate: Int, val codec: String,          // "flac"
    val dirPath: String, val bytesTotal: Long, val chunkCount: Int,
    val manifestSha256: String?,
    val serverAcked: Boolean,                         // POST /sessions accepted
    val committedUtcMs: Long?,
    val reportId: String?,
    val attempts: Int, val lastError: String?, val nextAttemptUtcMs: Long?,
    val leaseOwner: String?, val leaseUntilUtcMs: Long?,                  // F4 dual uploader
    val trashedUtcMs: Long?, val purgeAfterUtcMs: Long?,
)
enum class SessionStatus { RECORDING, CLOSING, SEALED, UPLOADING, UPLOADED, RESULT_READY, REVIEWING, DONE,
                           TRASHED, FAILED, PURGED }

@Entity(tableName = "audio_chunk", primaryKeys = ["sessionId", "seq"],
    foreignKeys = [ForeignKey(entity = SessionEntity::class, parentColumns = ["id"], childColumns = ["sessionId"],
                              onDelete = ForeignKey.CASCADE)])
data class AudioChunkEntity(
    val sessionId: String, val seq: Int, val epoch: Int,
    val startFrame: Long, val frames: Long,
    val status: ChunkStatus,                          // WRITING, PART_CLOSED, ENCODED, UPLOADED
    val partPath: String?, val flacPath: String?, val bytes: Long?, val sha256: String?,
    val uploadedUtcMs: Long?, val attempts: Int,
)

@Entity(tableName = "session_file", primaryKeys = ["sessionId", "name"])
data class SessionFileEntity(
    val sessionId: String, val name: String,          // manifest.json | events.jsonl | trail.jsonl | draft.json
    val sha256: String, val bytes: Long, val status: FileStatus, val uploadedUtcMs: Long?,
)

@Entity(tableName = "trail_point", indices = [Index(value = ["bootCount", "tMonoNs"]), Index("shiftId")])
data class TrailPointEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0,
    val shiftId: String, val tMonoNs: Long, val bootCount: Int, val utcMs: Long,
    val lat: Double, val lon: Double, val accM: Float?, val altM: Double?, val vAccM: Float?,
    val speedMps: Float?, val bearingDeg: Float?, val bearingAccDeg: Float?,
    val provider: String, val approximate: Boolean, val mock: Boolean,
    val cumDistM: Double, val tier: Int,              // 0 RAW, 1 THINNED
)

@Entity(tableName = "report", indices = [Index(value = ["sessionId"], unique = true), Index("reviewState")])
data class ReportEntity(
    @PrimaryKey val reportId: String, val sessionId: String,
    val version: Int, val reportType: String, val status: ReportStatus,
    val severity: Severity, val urgent: Boolean,
    val reviewPolicy: String,                         // serialized ReviewPolicy
    val payloadJson: String,                          // full ReportDraft JSON (DB is encrypted)
    val fetchedUtcMs: Long,
    val reviewState: ReviewState,                     // NONE, QUEUED_VOICE, ANNOUNCED, ASKED, DEFERRED, DONE
    val reviewAttempts: Int, val reviewDeadlineUtcMs: Long?,
)

@Entity(tableName = "revision_outbox", indices = [Index(value = ["reportId", "createdUtcMs"])])
data class RevisionOutboxEntity(
    @PrimaryKey val id: String,                       // RevisionId (ULID) == Idempotency-Key
    val reportId: String, val baseVersion: Int,
    val kind: String,                                 // confirm | discard | field | pin | words | slot_audio | escalate
    val payloadJson: String,
    val createdUtcMs: Long, val status: OutboxStatus, // PENDING, SENDING, ACKED, CONFLICT, FAILED
    val attempts: Int, val lastError: String?, val resultVersion: Int?,
)

@Entity(tableName = "draft_transcript")
data class DraftTranscriptEntity(@PrimaryKey val sessionId: String, val engine: String, val modelId: String,
                                 val text: String, val wordsJson: String, val createdUtcMs: Long)

@Entity(tableName = "push_token")
data class PushTokenEntity(@PrimaryKey val id: Int = 1, val token: String, val registeredUtcMs: Long?, val serverAck: Boolean)
```

### 3.3 DAOs

```kotlin
@Dao interface SessionDao {
    @Insert suspend fun insert(s: SessionEntity)
    @Query("UPDATE session SET status=:to, statusChangedUtcMs=:now WHERE id=:id AND status IN (:from)")
    suspend fun cas(id: String, from: List<SessionStatus>, to: SessionStatus, now: Long): Int
    @Query("SELECT * FROM session WHERE id=:id") suspend fun get(id: String): SessionEntity?
    @Query("SELECT * FROM session WHERE status IN ('RECORDING','CLOSING')") suspend fun openSessions(): List<SessionEntity>
    @Query("""SELECT * FROM session WHERE status IN ('SEALED','UPLOADING','RECORDING')
              AND (leaseUntilUtcMs IS NULL OR leaseUntilUtcMs < :now)
              ORDER BY urgentHint DESC, createdUtcMs ASC""")
    suspend fun uploadable(now: Long): List<SessionEntity>
    @Query("""UPDATE session SET leaseOwner=:owner, leaseUntilUtcMs=:until
              WHERE id=:id AND (leaseUntilUtcMs IS NULL OR leaseUntilUtcMs < :now OR leaseOwner=:owner)""")
    suspend fun acquireLease(id: String, owner: String, now: Long, until: Long): Int
    @Query("UPDATE session SET leaseOwner=NULL, leaseUntilUtcMs=NULL WHERE id=:id AND leaseOwner=:owner")
    suspend fun releaseLease(id: String, owner: String)
    @Query("SELECT * FROM session WHERE status='UPLOADED' AND reportId IS NULL") suspend fun awaitingResult(): List<SessionEntity>
    @Query("SELECT * FROM session WHERE status NOT IN ('PURGED') ORDER BY createdUtcMs DESC")
    fun observeQueue(): Flow<List<SessionEntity>>
    @Query("SELECT * FROM session WHERE purgeAfterUtcMs IS NOT NULL AND purgeAfterUtcMs < :now") suspend fun purgeDue(now: Long): List<SessionEntity>
}
@Dao interface ChunkDao {
    @Upsert suspend fun upsert(c: AudioChunkEntity)
    @Query("SELECT * FROM audio_chunk WHERE sessionId=:id ORDER BY seq") suspend fun all(id: String): List<AudioChunkEntity>
    @Query("SELECT * FROM audio_chunk WHERE sessionId=:id AND status='ENCODED' ORDER BY seq") suspend fun pendingUpload(id: String): List<AudioChunkEntity>
    @Query("SELECT * FROM audio_chunk WHERE status='PART_CLOSED'") suspend fun unencoded(): List<AudioChunkEntity>
    @Query("UPDATE audio_chunk SET status='UPLOADED', uploadedUtcMs=:now WHERE sessionId=:id AND seq=:seq") suspend fun markUploaded(id: String, seq: Int, now: Long)
}
@Dao interface TrailDao {
    @Insert suspend fun insert(p: TrailPointEntity)
    @Query("SELECT * FROM trail_point WHERE bootCount=:boot AND tMonoNs BETWEEN :from AND :to ORDER BY tMonoNs")
    suspend fun slice(boot: Int, from: Long, to: Long): List<TrailPointEntity>
    @Query("SELECT * FROM trail_point WHERE tier=0 AND bootCount=:boot AND tMonoNs < :before ORDER BY tMonoNs")
    suspend fun rawBefore(boot: Int, before: Long): List<TrailPointEntity>
    @Query("DELETE FROM trail_point WHERE rowId IN (:ids)") suspend fun delete(ids: List<Long>)
    @Query("UPDATE trail_point SET tier=1 WHERE rowId IN (:ids)") suspend fun markThinned(ids: List<Long>)
    @Query("DELETE FROM trail_point WHERE utcMs < :cutoff") suspend fun deleteOlderThan(cutoff: Long)
}
@Dao interface ReportDao {
    @Upsert suspend fun upsert(r: ReportEntity)            // only if version >= stored (checked in repo, in a transaction)
    @Query("SELECT * FROM report WHERE reviewState IN ('NONE','QUEUED_VOICE','DEFERRED') AND status='NEEDS_REVIEW'")
    fun observeNeedingReview(): Flow<List<ReportEntity>>
    @Query("SELECT * FROM report WHERE reportId=:id") fun observe(id: String): Flow<ReportEntity?>
    @Query("UPDATE report SET reviewState=:st, reviewAttempts=reviewAttempts+1 WHERE reportId=:id") suspend fun setReview(id: String, st: ReviewState)
}
@Dao interface RevisionDao {
    @Insert suspend fun enqueue(r: RevisionOutboxEntity)
    @Query("SELECT * FROM revision_outbox WHERE status IN ('PENDING','SENDING') ORDER BY createdUtcMs") suspend fun pending(): List<RevisionOutboxEntity>
    @Query("UPDATE revision_outbox SET status=:st, attempts=attempts+1, lastError=:err, resultVersion=:v WHERE id=:id")
    suspend fun update(id: String, st: OutboxStatus, err: String?, v: Int?)
}
@Dao interface ShiftDao {
    @Upsert suspend fun upsert(s: ShiftEntity)
    @Query("UPDATE shift SET lastHeartbeatUtcMs=:utc, lastHeartbeatMonoNs=:mono WHERE id=:id") suspend fun heartbeat(id: String, utc: Long, mono: Long)
    @Query("SELECT * FROM shift WHERE status='ACTIVE'") suspend fun active(): List<ShiftEntity>
}
```

### 3.4 Migrations strategy [D]

- `exportSchema = true`. Schema JSON goes in `storage/schemas/`, committed and reviewed in PRs.
- Additive changes use `@AutoMigration(from = n, to = n+1)`. Renames and deletes use `AutoMigrationSpec` (`@RenameColumn`, `@DeleteColumn`) or a hand-written `Migration`.
- **Never** `fallbackToDestructiveMigration()` in release builds. The queue holds unsent field reports. Debug builds may use it.
- `MigrationTestHelper` instrumented tests run every path **from version 1 to latest**, with seeded rows in every `SessionStatus`. They also check that the CAS rules still hold.
- The DB version is independent of the session-package `schema_version` (§5.6). The package is what the server reads. The DB is only a local index.
- **The disk is the source of truth for audio.** `IndexRebuilder.scan()` can rebuild `session` and `audio_chunk` rows from `sessions/*/manifest.json` and part files if the DB is lost or corrupt. Whether that works when the DB key is gone depends on the key design (§10).

### 3.5 WorkManager graph

Upload path depends on whether the shift is running (F4):

```
 chunk encoded / session sealed / connectivity up / FCM / sweep
            │
            ▼
   UploadScheduler.kick(id, urgent)
            │
   ┌────────┴──────────────────────────────┐
   │ CaptureService running?                │
   ├── yes: InServiceUploader (FGS, no job  │   both call SessionUploader.syncOnce(id, owner)
   │        quota; one coroutine; urgent    │   which takes the Room lease first
   │        first)                          │
   └── no : WorkManager ────────────────────┘
            │
            ▼
 ┌──────────────────────────── unique "sync-<sid>" (APPEND_OR_REPLACE) ───────────────────────────┐
 │ SessionSyncWorker: createSession → PUT chunks (seq order) → PUT events/trail/manifest/draft → commit │
 │   ⟶ Result.success when committed (status UPLOADED), or when still RECORDING with nothing pending   │
 └──────────────────────────────────────────────┬─────────────────────────────────────────────────┘
                                                │ on commit success: enqueue with initialDelay = server poll_after_s
                                                ▼
 ┌──────────── unique "fetch-<sid>" (REPLACE) ───────────┐       FCM data "result_ready" ─► same unique work,
 │ FetchResultWorker: GET /result → Room report row       │       expedited, REPLACE (newer trigger wins)
 │   ⟶ ReviewCoordinator observes report rows (§6)        │
 └──────────────────────────┬────────────────────────────┘
                            ▼
 ┌──────────── unique "revisions" (APPEND_OR_REPLACE) ───┐
 │ RevisionOutboxWorker: POST revisions in created order  │ ◄── ReviewRepository.submit() / voice dialog
 └────────────────────────────────────────────────────────┘
 Periodic: "sweep" 15 min (KEEP) · "retention" 24 h (KEEP, BatteryNotLow) · "push-token" one-time on onNewToken (REPLACE)
```

| Work | Unique name / policy | Constraints | Expedited | Backoff | Input `Data` |
|---|---|---|---|---|---|
| `SessionSyncWorker` (normal) | `sync-<sid>` / `APPEND_OR_REPLACE` | `NetworkType.CONNECTED`; `UNMETERED` if the user chose Wi-Fi-only and the session is not urgent | no | EXPONENTIAL, 30 s | `sid` |
| `SessionSyncWorker` (urgent hint or server-urgent) | same name, REPLACE with expedited | `CONNECTED` (ignores Wi-Fi-only) | `setExpedited(RUN_AS_NON_EXPEDITED_WORK_REQUEST)` | EXPONENTIAL, 10 s (`MIN_BACKOFF_MILLIS`) | `sid`, `urgent=true` |
| `FetchResultWorker` | `fetch-<sid>` / `REPLACE` | `CONNECTED` | yes when triggered by a high-priority FCM (F9); otherwise no | EXPONENTIAL, 20 s; give up after 8 attempts (sweep and FCM restart it) | `sid` |
| `RevisionOutboxWorker` | `revisions` / `APPEND_OR_REPLACE` | `CONNECTED` | yes for `confirm`/`escalate` on urgent reports | EXPONENTIAL, 10 s | none (reads outbox) |
| `PushTokenWorker` | `push-token` / `REPLACE` | `CONNECTED` | no | EXPONENTIAL, 60 s | none |
| `SweepWorker` | periodic 15 min / `KEEP` | none | – | – | none |
| `RetentionWorker` | periodic 24 h / `KEEP` | `BatteryNotLow`, `StorageNotLow`=false (it frees storage) | – | – | none |

Notes:
- WorkManager facts [V https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started/define-work]: the default backoff is EXPONENTIAL with 30 s; the minimum is 10 s; `OutOfQuotaPolicy` is `RUN_AS_NON_EXPEDITED_WORK_REQUEST` or `DROP_WORK_REQUEST`; the minimum periodic interval is 15 min. Expedited workers must implement `getForegroundInfo()` because WorkManager may run them as an FGS before Android 12. [D] Our workers return a `ForegroundInfo` with **no** service type and never call `setForeground()`. On 31+ expedited work runs as an expedited job, not an FGS. Verify on an API 30 device that the pre-12 fallback runs without a declared type [M].
- `Data` carries only ids. Payloads live in Room/files, because `Data` has a small size limit (10 KB) [K].
- **Android 16 quota** [V F4]: jobs that run while our FGS runs count against quota. That's why the in-service uploader exists. Test both paths with `adb shell am compat enable OVERRIDE_QUOTA_ENFORCEMENT_TO_FGS_JOBS <pkg>` and `am set-standby-bucket <pkg> rare` [V].
- Ordering inside `syncOnce`: (1) take the lease (2 min, renewed per chunk) → (2) `POST /v1/sessions` if not `serverAcked` → (3) `PUT` each ENCODED chunk in seq order → (4) if SEALED: `PUT` `events.jsonl`, `trail.jsonl`, `draft.json` (optional), then `manifest.json` last → (5) `POST commit` with `{chunks:[{seq,sha256}], manifest_sha256}` → (6) `UPLOADED`, `committedUtcMs`, enqueue `fetch-<sid>` with `initialDelay = poll_after_s` (default 20 s) → release the lease.
- Request headers: `Idempotency-Key: <sid>:<seq>` (chunks) or `<sid>:<name>`; `Content-Type: audio/flac`; `X-Content-SHA256`; `X-Chunk-Epoch`, `X-Chunk-Start-Frame`, `X-Chunk-Frames`. The body is plaintext FLAC streamed from the decrypting `FileCipher` (§10); TLS protects it in transit.
- Retry classification:

| Response | Action |
|---|---|
| IOException, timeout, 5xx, 429 | `Result.retry()`; honour `Retry-After` by enqueueing with `initialDelay` instead |
| 401 | `TokenRefresher` hook (§10) once, then `AuthRequired` → notification "Sign in again"; work stays queued |
| 409 on chunk (same seq, different hash) | **Bug alarm.** Mark the session FAILED, upload a diagnostic, show "Contact support". Never overwrite server bytes. |
| 409 on revision (stale `base_version`) | Outbox CONFLICT → fetch the latest report → auto-rebase if the touched fields weren't changed by the server, else show the conflict UI (§6.5) |
| 410 / 403 (session deleted, org revoked) | FAILED, user notice |
| 413 | Bug (chunks are ≤ 1 MB). FAILED. |

- **Hazard fast path:** while recording, any closed chunk of an `urgentHint` session uploads immediately, so the server can show an UNCONFIRMED hazard (07 principle 6) as soon as the first 30 s chunk plus `events.jsonl` so far (sent as `PUT files/events.partial.jsonl`) arrive. The urgent hint comes from the `URGENT_HINT` keywords (§7), the Hazard button, or a report type preset.
- `SweepWorker`, every 15 min: (a) sessions SEALED/UPLOADING with an expired lease and no enqueued work → re-kick; (b) UPLOADED with no report after 10 min → enqueue fetch; (c) shift ACTIVE, service not running, heartbeat older than 3 min → Alert(TAP_TO_RESUME) (E7); (d) chunks PART_CLOSED with no FLAC → encode; (e) outbox PENDING → kick.
- `RetentionWorker`: purge trash older than 24 h; purge audio of DONE sessions older than `privacy.localAudioRetentionDays` (default 7); delete trail points older than the shift end + `privacy.localTrailRetentionHours` (default 12 h, so "location while on shift only" holds on the device too).

---

## 4. Audio pipeline and threading

### 4.1 Threads

```
                         ┌───────────────────────────── PcmRing (SPSC, 131072 frames = 8.19 s, 256 KiB) ───┐
 AudioRecord ──read()──► │ T1 capture  (THREAD_PRIORITY_URGENT_AUDIO)                                         │
 16 kHz mono s16         │   read 640 frames (40 ms) blocking → ring.write → zero-run + RMS meter            │
 VOICE_RECOGNITION       │   every 5 s: getTimestamp(BOOTTIME) → Anchor signal                               │
                         └──────────────┬──────────────────────────────┬──────────────────────────────────────┘
                                        │ cursor k                     │ cursor w (only while a session is open)
                                        ▼                              ▼
                  T2 kws  (THREAD_PRIORITY_AUDIO)            T3 writer (THREAD_PRIORITY_DEFAULT)
                  s16→f32; Silero VAD (512-frame windows)   copies [startFrame, …) into NNNN.pcm.part
                  KWS stream (active keyword set)           via FileCipher stream; fsync ~2 s;
                  ─► CaptureEvent (KeywordDetected,         closes a part every 480 000 frames (30 s)
                     VadSpeechStart/End)                    ─► ClosedPart ─► T4
                                        │                              │
                                        ▼                              ▼
   T5 "capture-state" (single-thread dispatcher)          T4 encoder (single thread, THREAD_PRIORITY_BACKGROUND)
   Channel<CaptureEvent> → reducer → EffectRunner          part → FLAC → sha256 → Room → UploadScheduler
   Ticker 250 ms; effects dispatched to owners             delete part after FLAC fsync
                                        │
   T6 sensors HandlerThread: fused location callbacks, rotation vector, battery/net/thermal → EventSink
   T7 event-log writer (single thread): JSON lines → events.jsonl (session) + shift log; batched, fsync on state events
   T8 feedback: SoundPool/AudioTrack earcons, TextToSpeech callbacks, Vibrator
   IO dispatcher: uploads (InServiceUploader), Room
```

Rules [D]:
- T1 does no allocation, no logging and no locking in steady state. Its only cross-thread operations are the ring's atomic write index and a lock-free signal queue.
- Consumers (T2, T3) each own a cursor. If `writePos − cursor > capacity`, frames were overwritten. The consumer emits `Overrun(lostFrames)`, jumps to `oldest()`, and the writer logs a `gap` event. With an 8.19 s ring, T3 can stall for about 6 s after the 2 s pre-roll before it loses audio.
- T5 is the only thread that mutates `CaptureModel`. Effects that block (seal, encode, I/O) run elsewhere and report back as events.
- **Wake lock** [D][M]: in Idle we hold **no** app wake lock. An active capture stream keeps the audio path awake [K], and Phase 0 must confirm reads keep flowing with the screen off on all three test phones (`batterystats` and a missing-anchor check). During Recording and Finalizing we hold a `PARTIAL_WAKE_LOCK` with a timeout of `maxDuration + 60 s`, so encoding and fsync aren't suspended.

### 4.2 AudioRecord configuration

```kotlin
val minBuf = AudioRecord.getMinBufferSize(16_000, CHANNEL_IN_MONO, ENCODING_PCM_16BIT)
val bufBytes = maxOf(minBuf * 4, 16_000 * 2 / 2)                       // >= 500 ms
val rec = AudioRecord.Builder()
    .setAudioSource(if (cfg.source == UNPROCESSED && unprocessedSupported) MediaRecorder.AudioSource.UNPROCESSED
                    else MediaRecorder.AudioSource.VOICE_RECOGNITION)
    .setAudioFormat(AudioFormat.Builder().setSampleRate(16_000).setChannelMask(CHANNEL_IN_MONO)
                    .setEncoding(ENCODING_PCM_16BIT).build())
    .setBufferSizeInBytes(bufBytes)
    .build()
rec.setPreferredDevice(builtInMicOrWired())                             // [V] AudioRecord.setPreferredDevice
rec.addOnRoutingChangedListener(routingListener, handler)              // [V]
if (SDK_INT >= 29) rec.registerAudioRecordingCallback(executor, recCallback)   // isClientSilenced [V], API level [K]
else audioManager.registerAudioRecordingCallback(cb, handler)          // match by session id
rec.startRecording()                                                   // ONE start per epoch (F1)
```

- `unprocessedSupported` = `AudioManager.getProperty(PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"` (03 §5.1). It's off by default; a ToolConfig flag turns it on after the Phase 0 A/B.
- We never call `setPrivacySensitive(true)` (F2).
- On API ≥ 28, `setPreferredMicrophoneDirection(MIC_DIRECTION_TOWARDS_USER)` is a best-effort hint [K].

### 4.3 Frame sizes per consumer

| Consumer | Unit it needs | How it's fed |
|---|---|---|
| Capture read | 640 frames (40 ms) [D] | Blocking `read(short[], 0, 640)`. Phase 0 compares 20/40/100 ms for battery vs latency [M]. |
| Silero VAD (sherpa-onnx) | 512 frames (32 ms) at 16 kHz [V `windowSize = 512`] | T2 accumulates into a 512-frame window; `acceptWaveform(float[])`. Defaults `threshold=0.5`, `minSilenceDuration=0.25 s`, `minSpeechDuration=0.25 s` [V]. We use `minSilenceDuration=0.3 s` for VadSpeechEnd and our own 700 ms rule for end confirmation. |
| sherpa-onnx KWS | Any length; the model decodes in internal chunks once `isReady()` [V API] | Feed each 640-frame block as float: `stream.acceptWaveform(samples, 16000)` [K signature], then `while (kws.isReady(stream)) kws.decode(stream)`. A non-empty `getResult(stream).keyword` is a detection; then `kws.reset(stream)` [K required after a hit]. Token `timestamps` (seconds from stream start) map to frames: `streamStartFrame + t*16000`. `numTrailingBlanks` defaults to 2 [V]; it trades latency against false triggers [M]. |
| Porcupine | 512 frames fixed [K] | Adapter re-blocks. |
| Chunk writer | 480 000 frames (30 s) per part | T3 copies in 16 384-frame blocks (~1 s) → about 1 write per second |
| Draft ASR (optional) | Whole chunks after seal | Off the capture path entirely. |

**VAD-gated KWS in Idle** [D][M]: when VAD has reported no speech for ≥ 1 s, T2 stops calling `acceptWaveform` on the KWS stream; only VAD runs, at < 1 ms per 30 ms chunk per 03 §2.3. On `SpeechStart`, T2 **backfills** the KWS stream from `speechStartFrame − 300 ms` out of the ring and resets the stream origin. The ring makes this free. Phase 0 checks that gating doesn't raise the miss rate.

### 4.4 Keyword sets

| Set | Active in | Roles | Threshold notes |
|---|---|---|---|
| `idle` | Idle, Finalizing (after refractory), Paused(User) is **off** | START | strictest; tuned for false accepts/h |
| `recording` | Recording | END, CANCEL, URGENT_HINT | END needs VAD confirmation; CANCEL needs a high threshold, because it discards (with 24 h trash) |
| `closing` | Closing (3 s) | CONTINUE, START, CANCEL | |
| `review` | Voice review dialog (§6) | CONFIRM, CHANGE(slot), CANCEL, REPEAT, LATER, DETAILS | +0.10 threshold boost while TTS plays (barge-in) |
| `none` | Paused(call/blocked), Stopping | – | |

Each set is a separate sherpa stream built once at shift start (`createStream(keywords)` [V]). `activate()` swaps the pointer and resets the origin frame.

### 4.5 Writing: PCM parts → FLAC chunks

- **While recording**, audio goes to `audio/NNNN.pcm.part` (raw s16le) through `FileCipher.openAppend()` (streaming AEAD, 64 KiB segments ≈ 2.05 s; key from the security design). Raw PCM is used while recording because a torn file is trivial to recover (§2.6), while a half-written FLAC with an unfinished STREAMINFO is fragile.
- **On part close**, T4 encodes the part to `audio/NNNN.flac`:
  - Preferred: MediaCodec `audio/flac` encoder (Android 4.1+ [V F14]), `KEY_FLAC_COMPRESSION_LEVEL` = 5 [K]. MediaCodec emits codec-specific data (the `fLaC` marker + STREAMINFO) and raw frames, and we write the FLAC stream ourselves, because MediaMuxer has no FLAC container [V F14].
  - Fallback: bundled libFLAC (BSD-3) through JNI, 16 KB aligned. It's used if a device's encoder fails self-test at onboarding (encode 1 s of a fixture, decode it, compare samples bit-exactly).
  - Expected size about 50–60 % of PCM [K]: 30 s = 960 KB PCM → about 0.5 MB FLAC.
  - The FLAC file is written through `FileCipher` too. `sha256` is computed over the **plaintext** FLAC bytes, because that's what the server receives and verifies.
  - The part is deleted only after the FLAC is fsynced, its hash recorded in Room, and a decode check of the first and last frame passes.
- Chunk numbering: `seq` starts at 1 and is contiguous within the session even across epochs and "continue". Each chunk row carries `epoch` and `startFrame`.

### 4.6 Time anchors

- **Audio anchors**: every 5 s, and at each epoch start and session open/close, T1 calls `getTimestamp(ts, AudioTimestamp.TIMEBASE_BOOTTIME)` [V] and emits `audio_anchor {epoch, frame_pos: ts.framePosition, mono_ns: ts.nanoTime, read_frames}`. `TIMEBASE_BOOTTIME` is the same clock as `elapsedRealtimeNanos` and `Location.getElapsedRealtimeNanos()` (03 §5.5). The server fits `mono_ns = a + b·frame` per epoch, which absorbs sample-rate drift. `read_frames` (our counter) is logged too, so the fit can detect frames dropped inside the HAL [M].
- **Clock anchors**: every 60 s, plus on Starting, session open/close and clock change: `{utc_ms, gnss_utc_ms?, boot_count, tz}`. `gnss_utc_ms` = `Location.getTime()` of the latest GPS-provider fix, if one is under 10 s old.
- **Sensor timestamps**: `SensorEvent.timestamp` is assumed to be on the elapsed-realtime base. On the first event of each shift, check it against `elapsedRealtimeNanos()`; if they differ by > 1 s, apply an offset and log `error{code:"sensor_clock_offset"}` [K OEM variance].

### 4.7 Latency budget: end of wake phrase → wake earcon

| Stage | p50 target | p95 target | Note |
|---|---|---|---|
| Acoustic → samples in app (HAL buffering + 40 ms read) | 60 ms | 120 ms | [M] varies by device |
| VAD gate (if closed) | 0 | 0 | The gate opens at speech *start*, before the phrase ends; backfill is instant |
| KWS feature + decode after phrase end (model chunking + 2 trailing blanks) | 250 ms | 400 ms | [M] the largest term; tune `numTrailingBlanks` |
| Event to T5 + reducer + effect dispatch | 2 ms | 10 ms | |
| Earcon start: SoundPool preloaded, wired/speaker output | 40 ms | 100 ms | [M] |
| A2DP output (BT earbuds) | +120 ms | +250 ms | [K][M] codec buffering |
| **Total, wired/speaker** | **≈ 350 ms** | **≈ 650 ms** | budget: p50 ≤ 450 ms, p95 ≤ 750 ms |
| **Total, BT earbuds** | ≈ 470 ms | ≈ 900 ms | budget: p95 ≤ 1 000 ms |

Latency never causes lost speech: the session starts from the ring at `wakeStart − 250 ms`, not from the earcon. A user who starts talking before the earcon is still captured. Earbud recording mode adds SCO bring-up (0.3–2 s, 03 §3.1). Its earcon waits for `RouteReady` + 300 ms, and the phone mic records in the meantime.

Memory budget: ring 256 KiB; sherpa KWS model (~3.3 M params) and Silero (~2 MB) [V 03 §2]; native total < 60 MB [M]. CPU: one little core at low frequency for VAD+KWS [M].

---

## 5. Context sensors

### 5.1 Location requests

All requests use `FusedLocationProviderClient.requestLocationUpdates(LocationRequest, executor, callback)` on the sensors thread. `LocationRequest.Builder(priority, intervalMillis)` with `setMinUpdateIntervalMillis`, `setMinUpdateDistanceMeters`, `setMaxUpdateDelayMillis`, `setWaitForAccurateLocation`, `setGranularity`, `setMaxUpdateAgeMillis` [V https://developers.google.com/android/reference/com/google/android/gms/location/LocationRequest.Builder].

| Mode | Priority | interval | minUpdateInterval | minDistance | maxUpdateDelay (batching) | Granularity | Why |
|---|---|---|---|---|---|---|---|
| IDLE, slow (walking/still) | `PRIORITY_BALANCED_POWER_ACCURACY` | 30 s | 10 s | 0 m | 120 s | `GRANULARITY_FINE` if fine granted [K] | 07 §5.4: trail every 30–60 s. Batching lets the GNSS/AP sleep; the trail is retrospective, so a 2 min delivery delay is harmless. |
| IDLE, moving fast (activity IN_VEHICLE, or last speed > 8 m/s) | `PRIORITY_BALANCED_POWER_ACCURACY` | 10 s | 5 s | 0 m | 60 s | fine | At 60 km/h, 10 s ≈ 170 m between fixes, enough for "5 miles back along the road" [M against the geo golden set] |
| IDLE + battery saver | balanced | 60 s | 30 s | 0 | 180 s | fine | E6 |
| RECORDING | `PRIORITY_HIGH_ACCURACY` | 1 s | 1 s | 0 m | **0** (no batching) | fine | 07 §5.4. `setWaitForAccurateLocation(false)`; first fix ASAP. |
| PAUSED (user pause) | none (remove updates) | – | – | – | – | – | Privacy: a user pause also pauses the trail |
| PAUSED (call/mic/battery) | as IDLE | | | | | | The trail must continue through calls |

On **wake**, before switching to RECORDING, call `flushLocations()` [K] so batched idle fixes up to now are delivered and the trail has no 2-minute hole right before the report. Then call `getCurrentLocation(PRIORITY_HIGH_ACCURACY, cancellationToken)` [K] in parallel with the 1 Hz request, so the first fix arrives sooner.

Every fix becomes (a) a `TrailPoint` in Room and (b) while a session is open, a `location` event in its `events.jsonl`. The fix time is `Location.getElapsedRealtimeNanos()` [V 03 §5.5], not the callback time. Mock locations (`Location.isMock()`, API 31 [K]) are kept but flagged `mock=true`.

### 5.2 Trail storage and thinning

Requirement (07 §2, §5.4): "distance back along the trail" for at least 60–90 min or 50 km.

- **Odometer first.** `cumDistM` is computed when each **raw** fix is inserted: `cumDistM = prev.cumDistM + haversine(prev, p)`, but only when `p.accM ≤ max(25 m, 2·prev.accM)` and the implied speed is ≤ 70 m/s. Otherwise the fix is stored but adds no distance (`jump` flag). Thinning later removes points but **never recomputes `cumDistM`**, so distance-along-trail stays exact even after compression [D].
- **Tiers.** Fixes from the last 10 min stay RAW. Every 5 min, `TrailStore.compact()` runs Douglas–Peucker on RAW points older than 10 min, with epsilon = `max(8 m, median accuracy / 2)`, always keeping: the first and last point; any point next to a time gap > 90 s; and the closest point to every session start and end. Kept points become THINNED; the others are deleted.
- **Retention on the device**: keep points from `max(now − 90 min, point where cumDistM ≥ odometer − 50 km)`, whichever is **older**. Cap at 4 h and never before the shift start. After the shift ends, delete after `privacy.localTrailRetentionHours`.
- **Size:** about 120 raw points per hour idle and 3 600/h recording; after thinning, < 1 000 points per shift. Each row is ~100 bytes.
- **Per-session slice**: at seal, `trail.jsonl` = `slice(t_start − 90 min, t_end)` (07 §5.3). It includes THINNED and RAW points, each with `cum_dist_m` and `tier`.

### 5.3 Heading

- `Sensor.TYPE_ROTATION_VECTOR` at `SENSOR_DELAY_UI`, registered **only in RECORDING** (and for 10 s before close, to cover the end phrase). `getRotationMatrixFromVector` → `getOrientation` → magnetic azimuth; add `GeomagneticField(lat, lon, alt, utc).declination` for true north (03 §5.4).
- Emitted at 1 Hz as `heading` events with `source="rotation_vector"`, `accuracy` (SensorManager status 0–3), pitch and roll. Pitch and roll show "phone flat in a holster" versus upright, which helps the server decide whether the azimuth means anything.
- Two derived candidates are **not** computed on the phone (the server derives them from the trail): course over ground (`bearing_deg` on fixes where speed > 1 m/s) and the trail vector. 03 §5.4 names all three. The phone only records raw inputs.
- `TYPE_ROTATION_VECTOR` missing → fall back to `TYPE_GEOMAGNETIC_ROTATION_VECTOR`; if that's also missing, emit nothing.

### 5.4 Activity and other context

- **Activity:** Activity Recognition Transition API for IN_VEHICLE, ON_BICYCLE, RUNNING, STILL and WALKING, ENTER/EXIT [V https://developer.android.com/develop/sensors-and-location/location/transitions]. Delivered by `PendingIntent` to a non-exported receiver → `activity` event + an `inVehicle` flag in the review coordinator (no visual prompts while driving, 04 §2.6). It needs `ACTIVITY_RECOGNITION` (runtime on 29+ [K]; the page shows the `com.google.android.gms.permission.ACTIVITY_RECOGNITION` manifest entry for older devices [V]). It's optional: if denied, fall back to speed > 4 m/s for 30 s as "vehicle".
- **Battery** (`ACTION_BATTERY_CHANGED` on change of ≥ 1 % or charging state), **network** (default-network callback), **thermal**, **audio route**, **location providers** — each a `ContextSource` that emits the events in §5.5.
- **Plugin sources** from `ToolConfig.contextSources` (§7) emit namespaced types `ext.<tool>.<name>`.

### 5.5 `events.jsonl` JSON Schema (draft 2020-12)

One JSON object per line, UTF-8, `\n`-terminated, append-only. `seq` is strictly increasing per file. Readers **must ignore unknown `type` values and unknown properties** (07 §5.3). The canonical file is `/schemas/session-event.schema.json`, and both Kotlin and pydantic classes are generated from it.

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "$id": "urn:fieldvoice:schema:session-event:1",
  "title": "SessionEvent",
  "description": "One line of events.jsonl. Envelope plus a type-specific body. Unknown types and properties are allowed and must be ignored by readers.",
  "type": "object",
  "required": ["v", "seq", "t_mono_ns", "boot", "type"],
  "properties": {
    "v": { "const": 1, "description": "Event schema major version" },
    "seq": { "type": "integer", "minimum": 0 },
    "t_mono_ns": { "type": "integer", "minimum": 0, "description": "SystemClock.elapsedRealtimeNanos at the moment the event describes (fix time for locations)" },
    "boot": { "type": "integer", "minimum": 0, "description": "Settings.Global.BOOT_COUNT; t_mono_ns is only comparable within one boot" },
    "t_utc_ms": { "type": "integer", "description": "Optional wall-clock hint. Never used for alignment." },
    "type": { "type": "string", "pattern": "^([a-z][a-z0-9_]*|ext\\.[a-z0-9_]+\\.[a-z0-9_]+)$" }
  },
  "allOf": [
    { "if": { "properties": { "type": { "const": "session_start" } } }, "then": { "$ref": "#/$defs/session_start" } },
    { "if": { "properties": { "type": { "const": "clock_anchor" } } }, "then": { "$ref": "#/$defs/clock_anchor" } },
    { "if": { "properties": { "type": { "const": "audio_epoch" } } }, "then": { "$ref": "#/$defs/audio_epoch" } },
    { "if": { "properties": { "type": { "const": "audio_anchor" } } }, "then": { "$ref": "#/$defs/audio_anchor" } },
    { "if": { "properties": { "type": { "const": "wake" } } }, "then": { "$ref": "#/$defs/wake" } },
    { "if": { "properties": { "type": { "const": "button" } } }, "then": { "$ref": "#/$defs/button" } },
    { "if": { "properties": { "type": { "const": "end_candidate" } } }, "then": { "$ref": "#/$defs/phrase_span" } },
    { "if": { "properties": { "type": { "const": "end_rejected" } } }, "then": { "$ref": "#/$defs/phrase_span" } },
    { "if": { "properties": { "type": { "const": "end" } } }, "then": { "$ref": "#/$defs/end" } },
    { "if": { "properties": { "type": { "const": "continue" } } }, "then": { "$ref": "#/$defs/continue" } },
    { "if": { "properties": { "type": { "const": "cancel" } } }, "then": { "$ref": "#/$defs/cancel" } },
    { "if": { "properties": { "type": { "const": "vad" } } }, "then": { "$ref": "#/$defs/vad" } },
    { "if": { "properties": { "type": { "const": "command" } } }, "then": { "$ref": "#/$defs/command" } },
    { "if": { "properties": { "type": { "const": "urgent_hint" } } }, "then": { "$ref": "#/$defs/urgent_hint" } },
    { "if": { "properties": { "type": { "const": "location" } } }, "then": { "$ref": "#/$defs/location" } },
    { "if": { "properties": { "type": { "const": "heading" } } }, "then": { "$ref": "#/$defs/heading" } },
    { "if": { "properties": { "type": { "const": "activity" } } }, "then": { "$ref": "#/$defs/activity" } },
    { "if": { "properties": { "type": { "const": "route_change" } } }, "then": { "$ref": "#/$defs/route_change" } },
    { "if": { "properties": { "type": { "const": "gap" } } }, "then": { "$ref": "#/$defs/gap" } },
    { "if": { "properties": { "type": { "const": "mic_state" } } }, "then": { "$ref": "#/$defs/mic_state" } },
    { "if": { "properties": { "type": { "const": "state" } } }, "then": { "$ref": "#/$defs/state" } },
    { "if": { "properties": { "type": { "const": "chunk" } } }, "then": { "$ref": "#/$defs/chunk" } },
    { "if": { "properties": { "type": { "const": "battery" } } }, "then": { "$ref": "#/$defs/battery" } },
    { "if": { "properties": { "type": { "const": "network" } } }, "then": { "$ref": "#/$defs/network" } },
    { "if": { "properties": { "type": { "const": "thermal" } } }, "then": { "$ref": "#/$defs/thermal" } },
    { "if": { "properties": { "type": { "const": "clock_change" } } }, "then": { "$ref": "#/$defs/clock_change" } },
    { "if": { "properties": { "type": { "const": "error" } } }, "then": { "$ref": "#/$defs/error" } }
  ],
  "$defs": {
    "frame": { "type": "integer", "minimum": 0, "description": "Audio frame index within an epoch (16 kHz)" },
    "epoch": { "type": "integer", "minimum": 0 },
    "deg360": { "type": "number", "minimum": 0, "exclusiveMaximum": 360 },

    "session_start": {
      "type": "object",
      "required": ["session_id", "shift_id", "trigger", "epoch", "start_frame", "pre_roll_ms"],
      "properties": {
        "session_id": { "type": "string", "pattern": "^[0-9A-HJKMNP-TV-Z]{26}$" },
        "shift_id": { "type": "string", "pattern": "^[0-9A-HJKMNP-TV-Z]{26}$" },
        "trigger": { "enum": ["app_button", "notification", "widget", "tile", "media_button", "wake_word", "voice_command", "system"] },
        "epoch": { "$ref": "#/$defs/epoch" },
        "start_frame": { "$ref": "#/$defs/frame" },
        "pre_roll_ms": { "type": "integer", "minimum": 0, "maximum": 2000 },
        "purpose": { "enum": ["report", "slot_answer"], "default": "report" }
      }
    },
    "clock_anchor": {
      "type": "object",
      "required": ["utc_ms", "tz", "reason"],
      "properties": {
        "utc_ms": { "type": "integer", "description": "System.currentTimeMillis at t_mono_ns" },
        "gnss_utc_ms": { "type": "integer", "description": "Location.getTime of a GPS fix < 10 s old" },
        "gnss_fix_mono_ns": { "type": "integer" },
        "tz": { "type": "string", "description": "IANA zone id" },
        "reason": { "enum": ["periodic", "state", "clock_change", "session_open", "session_close"] }
      }
    },
    "audio_epoch": {
      "type": "object",
      "required": ["epoch", "sample_rate", "source", "device_type", "reason"],
      "properties": {
        "epoch": { "$ref": "#/$defs/epoch" },
        "sample_rate": { "const": 16000 },
        "source": { "enum": ["voice_recognition", "unprocessed", "mic"] },
        "device_type": { "enum": ["builtin", "wired", "usb", "bt_sco", "ble_headset", "unknown"] },
        "device_name": { "type": "string" },
        "reason": { "enum": ["shift_start", "resume", "route", "read_error", "manual"] }
      }
    },
    "audio_anchor": {
      "type": "object",
      "required": ["epoch", "frame_pos", "read_frames", "timebase"],
      "properties": {
        "epoch": { "$ref": "#/$defs/epoch" },
        "frame_pos": { "$ref": "#/$defs/frame", "description": "AudioTimestamp.framePosition; t_mono_ns = AudioTimestamp.nanoTime" },
        "read_frames": { "$ref": "#/$defs/frame", "description": "frames read by the app so far in this epoch" },
        "timebase": { "const": "boottime" }
      }
    },
    "wake": {
      "type": "object",
      "required": ["engine", "model_id", "keyword_id", "epoch", "start_frame", "end_frame"],
      "properties": {
        "engine": { "type": "string" }, "model_id": { "type": "string" },
        "keyword_id": { "type": "string" }, "phrase": { "type": "string" },
        "score": { "type": "number" },
        "epoch": { "$ref": "#/$defs/epoch" },
        "start_frame": { "$ref": "#/$defs/frame" }, "end_frame": { "$ref": "#/$defs/frame" },
        "ignored": { "enum": ["refractory", "blocked"], "description": "present if the wake did not start a session" }
      }
    },
    "button": {
      "type": "object",
      "required": ["source", "action"],
      "properties": {
        "source": { "enum": ["app", "notification", "widget", "tile", "media_button", "headset_hook"] },
        "action": { "enum": ["record", "stop", "discard", "pause", "resume", "urgent", "undo_discard"] },
        "keycode": { "type": "integer" }
      }
    },
    "phrase_span": {
      "type": "object",
      "required": ["keyword_id", "epoch", "start_frame", "end_frame"],
      "properties": {
        "keyword_id": { "type": "string" }, "score": { "type": "number" },
        "epoch": { "$ref": "#/$defs/epoch" },
        "start_frame": { "$ref": "#/$defs/frame" }, "end_frame": { "$ref": "#/$defs/frame" }
      }
    },
    "end": {
      "type": "object",
      "required": ["reason", "epoch", "end_frame"],
      "properties": {
        "reason": { "enum": ["end_phrase", "silence_timeout", "max_duration", "button", "cancelled", "phone_call", "mic_lost", "storage", "battery", "thermal", "pause", "shift_stop", "process_death"] },
        "epoch": { "$ref": "#/$defs/epoch" },
        "end_frame": { "$ref": "#/$defs/frame" },
        "phrase": { "$ref": "#/$defs/phrase_span", "description": "for end_phrase: the span to trim on the server" },
        "trailing_silence_ms": { "type": "integer", "minimum": 0 }
      }
    },
    "continue": {
      "type": "object", "required": ["epoch", "resume_frame", "gap_ms"],
      "properties": { "epoch": { "$ref": "#/$defs/epoch" }, "resume_frame": { "$ref": "#/$defs/frame" },
                      "gap_ms": { "type": "integer", "minimum": 0 }, "keyword_id": { "type": "string" } }
    },
    "cancel": {
      "type": "object", "required": ["via"],
      "properties": { "via": { "enum": ["phrase", "button", "notification"] }, "keyword_id": { "type": "string" } }
    },
    "vad": {
      "type": "object", "required": ["speech", "epoch", "frame"],
      "properties": { "speech": { "type": "boolean" }, "epoch": { "$ref": "#/$defs/epoch" },
                      "frame": { "$ref": "#/$defs/frame" }, "prev_dur_ms": { "type": "integer", "minimum": 0 } }
    },
    "command": {
      "type": "object", "required": ["role", "keyword_id", "context"],
      "properties": {
        "role": { "enum": ["confirm", "change", "cancel", "repeat", "later", "details", "continue", "pause"] },
        "keyword_id": { "type": "string" }, "score": { "type": "number" },
        "slot": { "type": "string" },
        "context": { "enum": ["review", "recording", "closing", "idle"] },
        "report_id": { "type": "string" }
      }
    },
    "urgent_hint": {
      "type": "object", "required": ["via"],
      "properties": { "via": { "enum": ["keyword", "button", "report_type"] }, "keyword_id": { "type": "string" } }
    },
    "location": {
      "type": "object",
      "required": ["lat", "lon", "provider"],
      "properties": {
        "lat": { "type": "number", "minimum": -90, "maximum": 90 },
        "lon": { "type": "number", "minimum": -180, "maximum": 180 },
        "acc_m": { "type": "number", "minimum": 0 },
        "alt_m": { "type": "number" }, "v_acc_m": { "type": "number", "minimum": 0 },
        "speed_mps": { "type": "number", "minimum": 0 }, "speed_acc_mps": { "type": "number", "minimum": 0 },
        "bearing_deg": { "$ref": "#/$defs/deg360" }, "bearing_acc_deg": { "type": "number", "minimum": 0 },
        "provider": { "enum": ["fused", "gps", "network", "unknown"] },
        "fix_utc_ms": { "type": "integer", "description": "Location.getTime (not monotonic)" },
        "cum_dist_m": { "type": "number", "minimum": 0 },
        "approximate": { "type": "boolean", "default": false },
        "mock": { "type": "boolean", "default": false },
        "mode": { "enum": ["idle", "recording"] }
      }
    },
    "heading": {
      "type": "object",
      "required": ["azimuth_mag_deg", "source", "accuracy"],
      "properties": {
        "azimuth_mag_deg": { "$ref": "#/$defs/deg360" },
        "declination_deg": { "type": "number", "minimum": -180, "maximum": 180 },
        "azimuth_true_deg": { "$ref": "#/$defs/deg360" },
        "pitch_deg": { "type": "number", "minimum": -180, "maximum": 180 },
        "roll_deg": { "type": "number", "minimum": -180, "maximum": 180 },
        "accuracy": { "type": "integer", "minimum": 0, "maximum": 3 },
        "source": { "enum": ["rotation_vector", "geomagnetic_rotation_vector"] }
      }
    },
    "activity": {
      "type": "object", "required": ["activity", "transition"],
      "properties": { "activity": { "enum": ["in_vehicle", "on_bicycle", "running", "still", "walking"] },
                      "transition": { "enum": ["enter", "exit"] },
                      "source": { "enum": ["transition_api", "speed_fallback"] } }
    },
    "route_change": {
      "type": "object", "required": ["from", "to", "reason"],
      "properties": {
        "from": { "type": "string" }, "to": { "type": "string" },
        "reason": { "enum": ["device_added", "device_removed", "routing_callback", "requested", "route_failed", "repinned_builtin"] },
        "latency_ms": { "type": "integer", "minimum": 0 }
      }
    },
    "gap": {
      "type": "object", "required": ["epoch", "start_frame", "cause"],
      "properties": { "epoch": { "$ref": "#/$defs/epoch" }, "start_frame": { "$ref": "#/$defs/frame" },
                      "end_frame": { "$ref": "#/$defs/frame" },
                      "cause": { "enum": ["overrun", "silenced", "zero", "read_error", "route", "process_death"] } }
    },
    "mic_state": {
      "type": "object", "required": ["silenced", "cause"],
      "properties": { "silenced": { "type": "boolean" },
                      "cause": { "enum": ["client_silenced", "zero_run", "call", "permission"] } }
    },
    "state": {
      "type": "object", "required": ["from", "to"],
      "properties": { "from": { "type": "string" }, "to": { "type": "string" }, "event": { "type": "string" },
                      "reason": { "type": "string" } }
    },
    "chunk": {
      "type": "object", "required": ["seq", "epoch", "start_frame", "frames"],
      "properties": { "seq": { "type": "integer", "minimum": 1 }, "epoch": { "$ref": "#/$defs/epoch" },
                      "start_frame": { "$ref": "#/$defs/frame" }, "frames": { "type": "integer", "minimum": 0 },
                      "sha256": { "type": "string", "pattern": "^[0-9a-f]{64}$" } }
    },
    "battery": {
      "type": "object", "required": ["pct", "charging"],
      "properties": { "pct": { "type": "integer", "minimum": 0, "maximum": 100 }, "charging": { "type": "boolean" },
                      "power_save": { "type": "boolean" }, "temp_c": { "type": "number" } }
    },
    "network": {
      "type": "object", "required": ["online"],
      "properties": { "online": { "type": "boolean" }, "transport": { "enum": ["wifi", "cellular", "ethernet", "vpn", "none"] },
                      "metered": { "type": "boolean" }, "airplane": { "type": "boolean" } }
    },
    "thermal": {
      "type": "object", "required": ["status"],
      "properties": { "status": { "enum": ["none", "light", "moderate", "severe", "critical", "emergency", "shutdown"] } }
    },
    "clock_change": {
      "type": "object", "required": ["kind"],
      "properties": { "kind": { "enum": ["time_set", "timezone"] }, "old_tz": { "type": "string" }, "new_tz": { "type": "string" } }
    },
    "error": {
      "type": "object", "required": ["code"],
      "properties": { "code": { "type": "string" }, "detail": { "type": "string", "maxLength": 500 } }
    }
  }
}
```

Example lines:

```json
{"v":1,"seq":0,"t_mono_ns":81234567890123,"boot":412,"type":"session_start","session_id":"01JF3Z8Q4K7M2N5P8R1S3T6V9W","shift_id":"01JF3Y0A1B2C3D4E5F6G7H8J9K","trigger":"wake_word","epoch":0,"start_frame":1203200,"pre_roll_ms":250}
{"v":1,"seq":1,"t_mono_ns":81234567890123,"boot":412,"type":"wake","engine":"sherpa-kws","model_id":"kws-zipformer-gigaspeech-3.3M","keyword_id":"start.hey_fieldnote","score":0.71,"epoch":0,"start_frame":1207200,"end_frame":1221600}
{"v":1,"seq":2,"t_mono_ns":81234570000000,"boot":412,"type":"audio_anchor","epoch":0,"frame_pos":1222400,"read_frames":1222400,"timebase":"boottime"}
{"v":1,"seq":3,"t_mono_ns":81234569000000,"boot":412,"type":"location","lat":12.9716,"lon":77.5946,"acc_m":4.1,"speed_mps":13.2,"bearing_deg":182.0,"provider":"fused","cum_dist_m":48210.5,"mode":"recording"}
{"v":1,"seq":9,"t_mono_ns":81234612000000,"boot":412,"type":"end","reason":"end_phrase","epoch":0,"end_frame":1940800,"phrase":{"keyword_id":"end.end_report","epoch":0,"start_frame":1915200,"end_frame":1929600},"trailing_silence_ms":700}
```

Plugin event types (`ext.<tool>.<name>`) ship their own schema in `/schemas/ext/<tool>/<name>.schema.json`. The `add-context-source` skill (07 §6.1) scaffolds it.

`trail.jsonl` lines use the `location` body plus `{"t_mono_ns","boot","tier":"raw|thinned"}` (schema `urn:fieldvoice:schema:trail-point:1`, same field definitions).

### 5.6 `manifest.json` JSON Schema (draft 2020-12)

Written last at seal. It's the index the server validates the upload against.

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "$id": "urn:fieldvoice:schema:session-manifest:1",
  "title": "SessionManifest",
  "type": "object",
  "required": ["schema_version", "session_id", "shift_id", "purpose", "tool", "app", "device", "user_id",
               "tz", "boot", "created_utc_ms", "start", "end", "audio", "engines", "files", "privacy"],
  "properties": {
    "schema_version": { "const": "1.0" },
    "session_id": { "type": "string", "pattern": "^[0-9A-HJKMNP-TV-Z]{26}$" },
    "shift_id": { "type": "string", "pattern": "^[0-9A-HJKMNP-TV-Z]{26}$" },
    "purpose": { "enum": ["report", "slot_answer"] },
    "parent_report_id": { "type": "string", "description": "required when purpose = slot_answer" },
    "slot": { "type": "string" },
    "tool": {
      "type": "object", "required": ["id", "version", "pipeline_id"],
      "properties": { "id": { "type": "string" }, "version": { "type": "string" }, "pipeline_id": { "type": "string" },
                      "report_type_hint": { "type": "string" } }
    },
    "app": {
      "type": "object", "required": ["package", "version_name", "version_code", "sdk_version"],
      "properties": { "package": { "type": "string" }, "version_name": { "type": "string" },
                      "version_code": { "type": "integer" }, "sdk_version": { "type": "string" } }
    },
    "device": {
      "type": "object", "required": ["device_id", "manufacturer", "model", "android_sdk"],
      "properties": { "device_id": { "type": "string", "description": "server-issued device registration id, not a hardware id" },
                      "manufacturer": { "type": "string" }, "model": { "type": "string" },
                      "android_sdk": { "type": "integer" }, "page_size": { "type": "integer" } }
    },
    "user_id": { "type": "string" },
    "org_id": { "type": "string" },
    "locale": { "type": "string", "description": "BCP-47 UI locale, e.g. kn-IN" },
    "tz": { "type": "string", "description": "IANA zone at session start" },
    "boot": { "type": "integer", "minimum": 0 },
    "created_utc_ms": { "type": "integer" },
    "start": {
      "type": "object", "required": ["trigger", "mono_ns", "epoch", "frame", "pre_roll_ms"],
      "properties": {
        "trigger": { "enum": ["app_button", "notification", "widget", "tile", "media_button", "wake_word", "voice_command", "system"] },
        "mono_ns": { "type": "integer" }, "epoch": { "type": "integer" }, "frame": { "type": "integer" },
        "pre_roll_ms": { "type": "integer" }, "speech_start_frame": { "type": "integer", "description": "wake end frame; server trims before this" }
      }
    },
    "end": {
      "type": "object", "required": ["reason", "mono_ns", "epoch", "frame"],
      "properties": {
        "reason": { "enum": ["end_phrase", "silence_timeout", "max_duration", "button", "phone_call", "mic_lost", "storage", "battery", "thermal", "pause", "shift_stop", "process_death"] },
        "mono_ns": { "type": "integer" }, "epoch": { "type": "integer" }, "frame": { "type": "integer" },
        "speech_end_frame": { "type": "integer", "description": "end-phrase start frame; server trims after this" }
      }
    },
    "duration_ms": { "type": "integer", "minimum": 0 },
    "urgent_hint": { "type": "boolean", "default": false },
    "audio": {
      "type": "object",
      "required": ["codec", "sample_rate", "channels", "bits", "source", "chunk_ms", "chunks"],
      "properties": {
        "codec": { "const": "flac" }, "sample_rate": { "const": 16000 }, "channels": { "const": 1 }, "bits": { "const": 16 },
        "source": { "enum": ["voice_recognition", "unprocessed", "mic"] },
        "routes": { "type": "array", "items": { "type": "object", "required": ["epoch", "device_type"],
                    "properties": { "epoch": { "type": "integer" }, "device_type": { "type": "string" }, "device_name": { "type": "string" } } } },
        "chunk_ms": { "const": 30000 },
        "chunks": {
          "type": "array", "minItems": 1,
          "items": {
            "type": "object", "required": ["seq", "file", "epoch", "start_frame", "frames", "bytes", "sha256"],
            "properties": { "seq": { "type": "integer", "minimum": 1 }, "file": { "type": "string", "pattern": "^audio/[0-9]{4}\\.flac$" },
                            "epoch": { "type": "integer" }, "start_frame": { "type": "integer" }, "frames": { "type": "integer" },
                            "bytes": { "type": "integer" }, "sha256": { "type": "string", "pattern": "^[0-9a-f]{64}$" } }
          }
        },
        "gaps_ms_total": { "type": "integer", "minimum": 0 }
      }
    },
    "engines": {
      "type": "object", "required": ["wake", "vad"],
      "properties": {
        "wake": { "type": "object", "required": ["id", "model_id"], "properties": { "id": { "type": "string" }, "model_id": { "type": "string" } } },
        "vad": { "type": "object", "required": ["id", "model_id"], "properties": { "id": { "type": "string" }, "model_id": { "type": "string" } } },
        "draft_asr": { "type": "object", "properties": { "id": { "type": "string" }, "model_id": { "type": "string" } } }
      }
    },
    "location": {
      "type": "object",
      "properties": { "permission": { "enum": ["fine", "coarse", "none"] }, "services_on": { "type": "boolean" },
                      "trail_from_mono_ns": { "type": "integer" }, "trail_points": { "type": "integer" } }
    },
    "files": {
      "type": "object", "required": ["events"],
      "properties": {
        "events": { "$ref": "#/$defs/file" }, "trail": { "$ref": "#/$defs/file" }, "draft": { "$ref": "#/$defs/file" }
      }
    },
    "privacy": {
      "type": "object", "required": ["consent_notice_version", "retention_class"],
      "properties": { "consent_notice_version": { "type": "string" }, "retention_class": { "type": "string" },
                      "legal_hold": { "type": "boolean", "default": false } }
    },
    "integrity": { "type": "object", "description": "Reserved for the security design (attestation token, signature). See section 10." }
  },
  "$defs": {
    "file": { "type": "object", "required": ["name", "bytes", "sha256"],
              "properties": { "name": { "type": "string" }, "bytes": { "type": "integer" },
                              "sha256": { "type": "string", "pattern": "^[0-9a-f]{64}$" }, "lines": { "type": "integer" } } }
  },
  "if": { "properties": { "purpose": { "const": "slot_answer" } } },
  "then": { "required": ["parent_report_id", "slot"] }
}
```

---

## 6. Review flow

### 6.1 Overview

```
FCM "result_ready" ─► FetchResultWorker ─► report row (Room) ─► ReviewCoordinator (in CaptureService)
                                                                    │ decides channel
        ┌───────────────────────────────────────────────────────────┼──────────────────────────────┐
        ▼                                                           ▼                              ▼
 Voice now (service running, Idle, not TTS-blocked,     Deferred voice (Recording/Closing    Screen only (off shift,
 not in a call, audio focus granted)                    or in a call → queue; announce        ReviewPolicy.ScreenOnly,
                                                        when Idle; never interrupt a report)  driving + needs screen)
        │                                                           │                              │
        └────────────► ReviewDialog (pure reducer, §6.2) ◄──────────┘                              ▼
                              │ Effects: Speak, Earcon, KeywordSet("review"), RecordSlotAnswer, Submit(Revision)
                              ▼
                        RevisionOutbox ─► RevisionOutboxWorker ─► POST /v1/reports/{id}/revisions
```

Channel rules [D] (04 §1.3–§1.7):
- **Never** interrupt Recording or Closing, and never speak during a call.
- Wait for Idle plus 2 s of no VAD speech (don't talk over the worker).
- In vehicle mode: voice only, short prompts, and nothing that needs the screen. A "change location" that needs a map becomes `DEFERRED` with "Review when parked".
- Audio focus: `AudioFocusRequest(AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)`, with `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` for TTS and `USAGE_ASSISTANCE_SONIFICATION` for earcons. Allowed only while our FGS runs (F5). If focus is denied, fall back to notification and screen.
- Several pending reports: announce one at a time, newest urgent first. After 3 pending, say "You have 3 reports to review on your phone" and stop voicing until the queue shrinks.

### 6.2 Voice dialog state machine (pure, in `core-model`)

```kotlin
sealed interface DialogState {
    data object Idle : DialogState
    data class Announcing(val report: ReportId, val attempt: Int) : DialogState        // earcon QUESTION + TTS summary
    data class AwaitingCommand(val report: ReportId, val attempt: Int, val deadline: MonoNanos) : DialogState
    data class SlotQuestion(val report: ReportId, val slot: String, val deadline: MonoNanos) : DialogState
    data class CapturingSlotAnswer(val report: ReportId, val slot: String, val session: SessionId) : DialogState
    data class UndoWindow(val report: ReportId, val until: MonoNanos) : DialogState     // implicit confirm
    data class Escalation(val report: ReportId, val deadline: MonoNanos) : DialogState  // "confirm and alert dispatch?"
    data class Answering(val report: ReportId) : DialogState                           // Q&A read-out
}
sealed interface DialogEvent { /* Present(report), TtsDone, Command(role, slot?), Tick, Interrupted(reason),
                                  SlotAnswerSealed(session), Cancelled */ }
sealed interface DialogEffect { /* Speak(text, locale), Earcon, KeywordSet("review"|"idle"),
                                   StartSlotCapture(report, slot), Submit(RevisionDraft), MarkDeferred(report),
                                   Notify(reviewNeeded) */ }
```

| From | Event | Guard | To | Effects |
|---|---|---|---|---|
| Idle | Present(r) | policy = Implicit | Announcing → UndoWindow(now + undo s) | Earcon(CONFIRMED-soft); Speak("Logged: {summary}. Say cancel to undo.") |
| Idle | Present(r) | policy = Explicit / AskSlot | Announcing | Earcon(QUESTION); KeywordSet(review); Speak(summary + "Say confirm, change, or cancel.") |
| Idle | Present(r) | policy = Explicit ∧ offerEscalation (hazard) | Announcing → Escalation | Speak("{summary}. Confirm and alert dispatch?") |
| Idle | Present(r) | policy = ScreenOnly | Idle | Speak("I didn't catch that clearly. Saved for review on your phone."), MarkDeferred, Notify |
| Idle | Present(r) | policy = Answer | Answering | Speak("Per {citation}: {answer}"). Then "Say details to save this." |
| Announcing | Command(any) | barge-in | (handle as AwaitingCommand) | stop TTS |
| Announcing | TtsDone | – | AwaitingCommand(deadline = now + 6 s) | – |
| AwaitingCommand / Escalation | Command(CONFIRM) | – | Idle | Submit(confirm{escalate = state is Escalation}), Earcon(CONFIRMED), Speak("Sent to {channel}.") |
| AwaitingCommand | Command(CHANGE, slot) | slot known, or only one editable slot | SlotQuestion(slot) | Speak("What's the {slot}?" or "Where was that? I heard '{heard}'.") |
| AwaitingCommand | Command(CHANGE) | no slot ∧ several editable | AwaitingCommand | Speak("Change location, severity, or type?") (one re-prompt) |
| AwaitingCommand | Command(CANCEL) | – | Idle | Submit(discard), Earcon(DISCARDED), Speak("Deleted. You can restore it on your phone for 24 hours.") |
| AwaitingCommand | Command(REPEAT) | attempt < 3 | Announcing(attempt + 1) | Speak(summary) |
| AwaitingCommand | Command(LATER) | – | Idle | MarkDeferred, Earcon, Notify |
| AwaitingCommand | Tick ≥ deadline | attempt = 1 | AwaitingCommand(attempt 2, +6 s) | Speak("Confirm or change?") (04 §1.3) |
| AwaitingCommand | Tick ≥ deadline | attempt = 2 | Idle | MarkDeferred, Earcon("saved for review"), Notify. **Never auto-confirm silence; never discard on silence.** |
| SlotQuestion | VadSpeechStart | – | CapturingSlotAnswer | StartSlotCapture → a mini-session `purpose=slot_answer` using the same recorder (max 10 s, end by 700 ms silence) |
| CapturingSlotAnswer | SlotAnswerSealed | – | Idle | Submit(slot_audio{session}), Speak("Got it, updating."). The server re-runs extraction for that slot and pushes a new version, which re-enters Present. |
| SlotQuestion | Tick ≥ deadline | – | Idle | MarkDeferred |
| UndoWindow | Command(CANCEL) | before `until` | Idle | Submit(discard), Earcon(DISCARDED) |
| UndoWindow | Tick ≥ until | – | Idle | Submit(confirm{implicit = true}) |
| Any | Interrupted(wake / record / call) | – | Idle | stop TTS; MarkDeferred; the report re-presents later (attempt + 1, max 3) |

The **grammar** for the `review` keyword set is closed, with no free text (04 §1.3):

```ebnf
command   = confirm | change | cancel | repeat | later | details ;
confirm   = "confirm" | "yes" | "send it" | "haudu" | "sari" | "kalisu" ;
change    = ( "change" | "no" | "beda" | "badalisu" ) , [ slot ] ;
slot      = "location" | "place" | "severity" | "type" | "asset" | tool_slot ;   (* tool_slot from ToolConfig *)
cancel    = "cancel" | "delete" | "rad maadu" | "beda bidu" ;
repeat    = "repeat" | "again" | "innondsala" ;
later     = "later" | "skip" | "aamele" ;
details   = "details" ;
```

"no" maps to CHANGE, not CANCEL, so a reflexive "no" can't delete a report. The Kannada entries are proposals to validate with crews (04 §1.3). Each phrase is a `Keyword` with role and slot; `change location` is compiled as one keyword (`role=CHANGE, slot="location"`) as well as bare `change`.

### 6.3 Text-to-speech

- `android.speech.tts.TextToSpeech`, created once per shift. Locale order comes from `ToolConfig.locales` (e.g. `kn-IN`, then `en-IN`). Use the first with `isLanguageAvailable() >= LANG_AVAILABLE` [K]. The voice may be network-only; prefer voices where `isNetworkConnectionRequired == false` [K].
- **The server writes the sentence.** `spokenSummary[locale]` is plain text with technical nouns in English (04 §1.3). The phone only fills templates for its own prompts (`strings.xml`). If the server summary is missing for the chosen locale: fall back to a slot template, "{type}. {location}. {severity}."
- Earbud quirk: prepend 300 ms of silence when SCO opened in the last 2 s (04 §1.2).
- **Barge-in:** keyword spotting keeps running on the mic during TTS with `setThresholdBoost(+0.10)`. If `AcousticEchoCanceler.isAvailable()`, attach it to the capture session for the duration of TTS [K][M]. The `TtsState(busy)` event is logged so false accepts during TTS can be measured.

### 6.4 Screen review

`ReviewScreen` (04 §2.3) produces `Revision` values. It never calls the network.

```kotlin
sealed interface Revision {
    val id: RevisionId; val reportId: ReportId; val baseVersion: Int
    data class Confirm(override val id: RevisionId, override val reportId: ReportId, override val baseVersion: Int,
                       val implicit: Boolean, val escalate: Boolean, val via: Via) : Revision
    data class Discard(override val id: RevisionId, override val reportId: ReportId, override val baseVersion: Int, val via: Via) : Revision
    data class FieldEdit(override val id: RevisionId, override val reportId: ReportId, override val baseVersion: Int,
                         val key: String, val value: kotlinx.serialization.json.JsonElement) : Revision
    data class PinMove(override val id: RevisionId, override val reportId: ReportId, override val baseVersion: Int,
                       val point: LatLon, val radiusM: Double?) : Revision
    data class WordFix(override val id: RevisionId, override val reportId: ReportId, override val baseVersion: Int,
                       val segment: Int, val wordIndex: Int, val from: String, val to: String) : Revision
    data class SlotAudio(override val id: RevisionId, override val reportId: ReportId, override val baseVersion: Int,
                         val slot: String, val session: SessionId) : Revision
    enum class Via { VOICE, SCREEN, NOTIFICATION }
}
```

- Press-and-hold to confirm when severity ≥ HIGH (04 §2.3). In vehicle mode with speed > 5 km/h, actions are disabled and the screen shows "Parked? Tap to review" (04 §2.6).
- Tapping a word plays from 1 s before its `t_ms` using `PlaybackController`, which decrypts the chunks into a temporary in-memory or cache stream (§10).
- Multiple edits are batched into one POST when the user taps Confirm (a `Confirm` plus prior edits share a `batch_id`). Edits made without confirming are still sent, so the server can update the dashboard.

### 6.5 Sending revisions

```
POST /v1/reports/{report_id}/revisions
Idempotency-Key: <revision ULID>
{
  "revision_id": "01JF41…",
  "base_version": 3,
  "batch_id": "01JF41…",
  "kind": "pin",                     // confirm | discard | field | pin | words | slot_audio | escalate
  "via": "screen",
  "payload": { "point": {"lat": 12.97, "lon": 77.59}, "radius_m": 25 },
  "client_mono_ns": 81234999000000, "client_utc_ms": 1765330000000
}
→ 200 { "report_id": "...", "version": 4, "status": "needs_review" | "confirmed" | … }
→ 409 { "current_version": 5, "changed_fields": ["severity"] }
```

- The outbox is FIFO per report. The worker sends the oldest PENDING first and stops that report's queue on CONFLICT.
- **Conflict:** fetch the latest version. If the conflicting server change touches none of the keys in the pending revision, rebase (`base_version = current`) and resend. Otherwise mark CONFLICT and show "Your manager or the system updated this report"; the user sees both values and picks one.
- `discard` is soft on the server and locally restorable for 24 h.
- `confirm` on a server-urgent report uses expedited work (§3.5).

### 6.6 FCM handling

`FieldVoiceMessagingService.onMessageReceived` receives **data-only** messages and does no network I/O inline. FCM gives a handler only "several seconds" [V F9]. The payload carries ids, never report content or PII (§10).

| `type` | Priority | Payload | Handling |
|---|---|---|---|
| `result_ready` | **high** if `review_needed=true` (a notification will follow), else normal | `session_id, report_id, version, review_needed, urgent` | Enqueue `fetch-<sid>` (REPLACE; expedited if `RemoteMessage.priority == PRIORITY_HIGH` [V]). Post a "Report ready" notification at once if the service isn't running, which keeps the high priority legitimate (F9). |
| `report_status` | normal | `report_id, version, status` (acknowledged / dispatched / resolved) | Enqueue fetch; when it lands: Earcon(ACK) if Idle and in shift (closing the loop, 04 §2.4) |
| `revision_applied` | normal | `report_id, version` | fetch |
| `hazard_ack` | **high** | `report_id, by_role` | Notification "Dispatch acknowledged your hazard report", plus Earcon if in shift |
| `config_changed` | normal | `tool_config_version` | enqueue a config refresh (phrases, report types) |
| `wipe` | high | `reason` | handled by the security hook `RemoteWipe` (§10) |

`onNewToken(token)` → `push_token` row → `PushTokenWorker`. If FCM is unavailable (no Play services, blocked network), the poll schedule in `FetchResultWorker` plus `SweepWorker` covers results, only more slowly. Notifications: channel `review` (IMPORTANCE_HIGH) and channel `status` (IMPORTANCE_DEFAULT). Lock-screen visibility is `VISIBILITY_PRIVATE`, with a public version "Report needs review" (04 §2.2).

---

## 7. ToolConfig: configuring the SDK for a vertical

### 7.1 API

```kotlin
package fieldvoice.core.model

data class ToolConfig(
    val toolId: String,                                   // "fieldcrew" — also the server tool id
    val toolVersion: String,
    val displayName: Map<String, String>,                 // locale -> name
    val serverPipelineId: String,                         // selects server pack/pipeline
    val locales: List<String>,                            // UI/TTS preference order
    val phrases: PhraseConfig,
    val reportTypes: List<ReportTypeConfig>,
    val capture: CaptureParams = CaptureParams(),
    val review: ReviewParams = ReviewParams(),
    val sensing: SensingParams = SensingParams(),
    val contextSources: List<ContextSourceFactory> = emptyList(),
    val triggers: TriggerConfig = TriggerConfig(),
    val engines: EngineSelection = EngineSelection(),
    val shift: ShiftPolicy = ShiftPolicy(),
    val privacy: PrivacyConfig,
    val branding: Branding,
    val serverConfigOverrides: Boolean = true,            // phrases/report types may be refreshed from server (§6.6)
)

data class PhraseConfig(
    val start: List<Keyword>, val end: List<Keyword>, val cancel: List<Keyword>, val cont: List<Keyword>,
    val urgentHints: List<Keyword> = emptyList(),
    val review: List<Keyword>,                            // confirm/change(+slot)/cancel/repeat/later/details
)
data class ReportTypeConfig(
    val id: String,                                       // "hazard@3" — must exist in the server pack
    val label: Map<String, String>,
    val maxDurationMs: Long = 300_000,
    val urgentByDefault: Boolean = false,                 // upload expedited regardless of hint
    val reviewFloor: ReviewFloor = ReviewFloor.SERVER_DECIDES,   // EXPLICIT_ALWAYS for life-safety
    val editableSlots: List<String>,
    val pinTargetRadiusM: Double? = null,
)
enum class ReviewFloor { SERVER_DECIDES, EXPLICIT_ALWAYS, SCREEN_ONLY }

data class CaptureParams(
    val preRollWakeMs: Int = 250, val preRollButtonMs: Int = 1000,
    val endConfirmSilenceMs: Int = 700, val silenceWarnMs: Int = 8000, val silenceStopAfterWarnMs: Int = 20000,
    val maxDurationMs: Long = 300_000, val capWarnBeforeMs: Long = 30_000, val continueWindowMs: Int = 3000,
    val wakeRefractoryMs: Int = 1500, val micLostGraceMs: Int = 5000, val zeroRunBlockedMs: Int = 3000,
    val recordViaEarbud: Boolean = false, val unprocessedSource: Boolean = false,
    val pauseOnLowBattery: Boolean = true, val lowBatteryPausePct: Int = 10, val criticalBatteryPct: Int = 3,
    val minFreeToStartBytes: Long = 200L shl 20, val minFreeToRecordBytes: Long = 100L shl 20, val criticalFreeBytes: Long = 30L shl 20,
)
data class ReviewParams(val voiceReview: Boolean = true, val verboseDays: Int = 14, val implicitUndoSeconds: Int = 5,
                        val promptTimeoutMs: Int = 6000, val maxVoiceQueue: Int = 3)
data class SensingParams(val trailMinutes: Int = 90, val trailMinKm: Int = 50, val trailMaxHours: Int = 4,
                         val idleIntervalMs: Long = 30_000, val idleVehicleIntervalMs: Long = 10_000,
                         val recordingIntervalMs: Long = 1_000, val heading: Boolean = true, val activity: Boolean = true)
data class TriggerConfig(val wakeWord: Boolean = true, val mediaButton: Boolean = true, val tile: Boolean = true,
                         val widget: Boolean = true, val hazardButton: Boolean = true)
data class EngineSelection(val wake: String = "sherpa-kws", val vad: String = "silero", val draftAsr: String? = null)
data class ShiftPolicy(val schedule: List<ShiftWindow> = emptyList(), val autoStopAtEnd: Boolean = true,
                       val maxShiftHours: Int = 12, val requireNotifications: Boolean = true)
data class PrivacyConfig(val consentNoticeVersion: String, val retentionClass: String,
                         val localAudioRetentionDays: Int = 7, val localTrailRetentionHours: Int = 12,
                         val pauseTrailOnUserPause: Boolean = true)
```

A small DSL (`toolConfig("fieldcrew") { … }`) builds this. `ToolConfigValidator` runs at `configure()` and in a unit test per app. It fails fast on: duplicate keyword ids; START phrases shorter than 3 syllables or found in a common-words list; END phrases that are a prefix of START; a report type missing from the server pack manifest bundled at build time; a CHANGE slot not present in any report type.

### 7.2 Example: utilities field crew (`app-fieldcrew`)

```kotlin
val fieldCrewConfig = toolConfig("fieldcrew") {
    version = "1.0.0"
    pipeline = "utilities/v1"
    locales("kn-IN", "en-IN")
    phrases {
        start("hey field note", locale = "en-IN", threshold = 0.30f)
        end("end report", "over and out")
        end("mugithu", locale = "kn-IN")
        cancel("cancel report", threshold = 0.40f)
        cont("continue")
        urgent("live wire", "wire down", "fire", "gas leak", "injury", "pole on road")
        review(standardReviewGrammar(slots = listOf("location", "severity", "type", "asset")))
    }
    reportType("hazard@3", maxDurationMs = 120_000, urgentByDefault = true,
               reviewFloor = EXPLICIT_ALWAYS, slots = listOf("type", "location", "severity"), pinRadiusM = 50.0)
    reportType("vegetation_contact@1", slots = listOf("location", "asset", "severity"), pinRadiusM = 30.0)
    reportType("pole_damage@2", slots = listOf("asset", "location", "severity"), pinRadiusM = 15.0)
    reportType("transformer_fault@1", slots = listOf("asset", "location", "severity"), pinRadiusM = 30.0)
    sensing { trailMinutes = 90; trailMinKm = 50; heading = true; activity = true }   // "5 miles behind me" in trucks
    capture { recordViaEarbud = false }                     // Phase 0 decides
    shift { schedule = listOf(ShiftWindow("06:00", "18:00")); autoStopAtEnd = true }
    privacy { consentNotice = "util-2026-11"; retentionClass = "ops-90d" }
    engines { wake = "sherpa-kws"; vad = "silero"; draftAsr = null }
}
```

### 7.3 Example: construction daily log (`app-sitelog`)

This shows the plugin points: a custom `ContextSource`, a long-dictation report type and different review defaults. No SDK module changes.

```kotlin
val siteLogConfig = toolConfig("sitelog") {
    version = "0.3.0"
    pipeline = "construction/v1"
    locales("en-IN", "hi-IN")
    phrases {
        start("hey site log")
        end("end log", "that's all")
        cancel("scrap that")
        cont("continue")
        urgent("injury", "collapse", "fire")
        review(standardReviewGrammar(slots = listOf("location", "trade", "quantity")))
    }
    reportType("daily_log@1", maxDurationMs = 900_000, reviewFloor = SCREEN_ONLY,       // end-of-day screen review
               slots = listOf("trade", "quantity", "location"))
    reportType("safety_observation@1", urgentByDefault = true, reviewFloor = EXPLICIT_ALWAYS,
               slots = listOf("type", "location", "severity"), pinRadiusM = 20.0)
    reportType("delivery@1", slots = listOf("material", "quantity"))
    sensing { trailMinutes = 30; trailMinKm = 5; heading = false; activity = false }    // on foot, inside a site
    capture { maxDurationMs = 900_000; silenceWarnMs = 15_000 }                         // dictation pauses are longer
    review { voiceReview = false }                                                       // noisy sites: screen review
    contextSource { ctx, cfg -> SiteGeofenceSource(ctx, sites = SiteRegistry.fromServer(ctx)) }
    shift { schedule = listOf(ShiftWindow("07:00", "17:00")) }
    privacy { consentNotice = "site-2026-12"; retentionClass = "construction-1y" }
}

/** Emits ext.sitelog.site_presence {site_id, inside}. Computes inside/outside from the fused fixes the trail
 *  already receives (hysteresis 20 m), not from the Geofencing API, which needs ACCESS_BACKGROUND_LOCATION [K]. */
class SiteGeofenceSource(private val ctx: Context, private val sites: SiteRegistry) : ContextSource {
    override val id = "ext.sitelog.site_presence"
    override val requiredPermissions = setOf(Manifest.permission.ACCESS_FINE_LOCATION)
    override val optional = true
    override fun start(mode: SensingMode, sink: EventSink) { /* subscribe to LocationTrailSource fixes; on enter/exit: sink.emit(ExtEvent(id, json)) */ }
    override fun setMode(mode: SensingMode) {}
    override fun stop() { /* unsubscribe */ }
}
```

The same fix-based approach implements `PauseUntil.LeaveGeofence` (04 §2.5, "until I leave this place").

---

## 8. Permissions and manifest

### 8.1 Merged manifest (capture-sdk + sync + app-fieldcrew)

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <uses-feature android:name="android.hardware.microphone" android:required="true" />
    <uses-feature android:name="android.hardware.location.gps" android:required="false" />
    <uses-feature android:name="android.hardware.sensor.compass" android:required="false" />
    <uses-feature android:name="android.hardware.bluetooth" android:required="false" />

    <!-- Network -->
    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />

    <!-- Capture (runtime: RECORD_AUDIO, location) -->
    <uses-permission android:name="android.permission.RECORD_AUDIO" />
    <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
    <uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />

    <!-- Foreground service: base + one permission per declared type (Android 14+) [V service-types] -->
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_LOCATION" />

    <!-- Notifications (runtime on 33+) and Live Updates (36, install-time) [V] -->
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
    <uses-permission android:name="android.permission.POST_PROMOTED_NOTIFICATIONS" />

    <!-- Recovery after reboot/update (cannot start the mic FGS from here) [V F12] -->
    <uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />

    <!-- Partial wake lock during Recording/Finalizing (WorkManager also merges this) -->
    <uses-permission android:name="android.permission.WAKE_LOCK" />
    <uses-permission android:name="android.permission.VIBRATE" />

    <!-- setCommunicationDevice / mode for "record via earbud" [K] -->
    <uses-permission android:name="android.permission.MODIFY_AUDIO_SETTINGS" />
    <!-- Only needed to show BT device names / observe headset profile; request only if earbud mode is on -->
    <uses-permission android:name="android.permission.BLUETOOTH_CONNECT" />

    <!-- Activity Recognition: runtime on 29+ [K]; legacy GMS permission for 26-28 [V transitions page] -->
    <uses-permission android:name="android.permission.ACTIVITY_RECOGNITION" />
    <uses-permission android:name="com.google.android.gms.permission.ACTIVITY_RECOGNITION"
        android:maxSdkVersion="28" />

    <!-- Explicitly NOT used; strip if any library merges them -->
    <uses-permission android:name="android.permission.ACCESS_BACKGROUND_LOCATION" tools:node="remove" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" tools:node="remove" />
    <uses-permission android:name="android.permission.READ_PHONE_STATE" tools:node="remove" />
    <uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW" tools:node="remove" />

    <application
        android:name=".FieldCrewApp"
        android:allowBackup="false"
        android:fullBackupContent="false"
        android:dataExtractionRules="@xml/data_extraction_rules"
        android:enableOnBackInvokedCallback="true"
        android:intentMatchingFlags="enforceIntentFilter"
        android:localeConfig="@xml/locales_config"
        android:networkSecurityConfig="@xml/network_security_config"
        android:supportsRtl="true"
        android:theme="@style/Theme.FieldCrew">

        <activity
            android:name=".MainActivity"
            android:exported="true"
            android:launchMode="singleTask"
            android:windowSoftInputMode="adjustResize">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>

        <!-- Visible, translucent trampoline used by the QS tile and the "Start shift" notification to satisfy F11 -->
        <activity
            android:name="fieldvoice.capture.StartShiftTrampolineActivity"
            android:exported="false"
            android:excludeFromRecents="true"
            android:noHistory="true"
            android:theme="@style/Theme.FieldVoice.Translucent" />

        <!-- THE capture service: one service, two FGS types [V service-types; 03 §4.1] -->
        <service
            android:name="fieldvoice.capture.CaptureService"
            android:exported="false"
            android:foregroundServiceType="microphone|location" />

        <!-- Quick Settings tile -->
        <service
            android:name="fieldvoice.capture.ShiftTileService"
            android:exported="true"
            android:icon="@drawable/ic_tile_listen"
            android:label="@string/tile_label"
            android:permission="android.permission.BIND_QUICK_SETTINGS_TILE">
            <intent-filter>
                <action android:name="android.service.quicksettings.action.QS_TILE" />
            </intent-filter>
            <meta-data android:name="android.service.quicksettings.TOGGLEABLE_TILE" android:value="true" />
        </service>

        <!-- FCM -->
        <service
            android:name="fieldvoice.sync.FieldVoiceMessagingService"
            android:exported="false">
            <intent-filter>
                <action android:name="com.google.firebase.MESSAGING_EVENT" />
            </intent-filter>
        </service>

        <!-- Notification actions (Stop & save, Discard, Pause, Resume, Record now, Undo) -->
        <receiver android:name="fieldvoice.capture.NotificationActionReceiver" android:exported="false" />

        <!-- System broadcasts: recovery + clock changes (protected broadcasts) -->
        <receiver android:name="fieldvoice.capture.SystemEventsReceiver" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.BOOT_COMPLETED" />
                <action android:name="android.intent.action.MY_PACKAGE_REPLACED" />
                <action android:name="android.intent.action.TIME_SET" />
                <action android:name="android.intent.action.TIMEZONE_CHANGED" />
            </intent-filter>
        </receiver>

        <!-- Activity transitions (PendingIntent target, mutable as required by GMS) -->
        <receiver android:name="fieldvoice.context.ActivityTransitionReceiver" android:exported="false" />

        <!-- Home-screen widget (Glance) -->
        <receiver android:name="fieldvoice.capture.ShiftWidgetReceiver" android:exported="false">
            <intent-filter>
                <action android:name="android.appwidget.action.APPWIDGET_UPDATE" />
            </intent-filter>
            <meta-data android:name="android.appwidget.provider" android:resource="@xml/shift_widget_info" />
        </receiver>

        <!-- WorkManager: no FGS type declared; workers never call setForeground (§3.5) -->
    </application>
</manifest>
```

Notes:
- `startForeground` in `CaptureService.onStartCommand` uses `ServiceCompat.startForeground(this, NOTIF_ID, notification, FOREGROUND_SERVICE_TYPE_MICROPHONE or (if location granted) FOREGROUND_SERVICE_TYPE_LOCATION)`. Passing `location` without a location permission throws on 14+ [V restrictions-bg-start]. So without location the service runs as `microphone` only and the trail is off (Requirement warning, not a blocker).
- The notification is required for the FGS (F7). The channel `capture` uses IMPORTANCE_LOW (no sound; earcons do the audio). Live Update promotion needs a channel that isn't `IMPORTANCE_MIN` [V F10], so LOW is fine. A separate channel `alerts` (IMPORTANCE_HIGH) carries "tap to resume".
- Every `PendingIntent` is `FLAG_IMMUTABLE`, except the one GMS fills for Activity Recognition, which must be `FLAG_MUTABLE` [K]. Notification and widget actions target `NotificationActionReceiver`, and Record/Resume call `startForegroundService` there. That's allowed because the start comes from a notification or widget interaction [V F11].
- The `SystemEventsReceiver` must be exported to receive these system broadcasts. Under `intentMatchingFlags="enforceIntentFilter"` [V F16] it still only matches its declared actions.
- Media button: a platform `MediaSession` held by `CaptureService` while in shift. It's best effort, because Android routes buttons to the most recently active playback session (03 §3.6) [K]. No `MediaSessionService`, and no fake "playing" state.

### 8.2 Runtime permission order (onboarding)

1. `POST_NOTIFICATIONS` (33+). Required unless the MDM override is set (F7). Rationale: "Shows listening status and lets you stop or resume from the lock screen."
2. `RECORD_AUDIO`. Required. The prominent in-app disclosure covers the wake word, the "nothing stored until the wake word" rule and the green mic dot (03 §4.4).
3. `ACCESS_FINE_LOCATION` (the user may choose approximate). Strongly recommended; coarse only → warning (E11).
4. `ACTIVITY_RECOGNITION` (29+). Optional.
5. `BLUETOOTH_CONNECT` (31+). Only if the user enables "record via earbud".
6. Battery: send the user to `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` (03 §4.3), then the per-OEM checklist with deep links and a self-test that kills and expects a resume alert. `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` is declared only in an `enterprise` flavor, after the Play policy review.
7. Live Updates: if `NotificationManager.canPostPromotedNotifications()` is false, offer `Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS` [V F10]. Optional.
8. Microphone/QS: `TileService.requestAddTileService` (33+) [K] offers the tile.

### 8.3 Trigger entry points and their FGS legality

| Entry | Shift off → start shift | Shift on → record / stop |
|---|---|---|
| App button | `startForegroundService` from a visible Activity ✓ [V] | direct call into the service ✓ |
| Notification action | ✓ (notification interaction exemption) [V] | ✓ |
| Widget | ✓ (widget interaction exemption) [V] | ✓ |
| Quick Settings tile | **Not on the while-in-use exemption list** [V F11]. Use `startActivityAndCollapse(PendingIntent)` (the PendingIntent form is required on 34+ [K]) to `StartShiftTrampolineActivity`, which is visible, then start the service | the service is already running, so the tile calls it directly ✓ |
| Wake word | n/a (needs a running shift) | ✓ |
| Media button | ✗ (don't start shifts from it) | ✓ best effort |
| BOOT_COMPLETED / FCM / alarm | ✗ for mic (F11, F12). Post a "Start shift" notification instead | n/a |

### 8.4 minSdk 26 fallbacks

| Capability | API | Fallback below |
|---|---|---|
| `AudioRecord.registerAudioRecordingCallback`, `isClientSilenced` | 29 [K] | `AudioManager.registerAudioRecordingCallback` (24) matched by session id; zero-run only |
| `addOnModeChangedListener` | 31 [K] | poll `getMode()` on Tick |
| `setCommunicationDevice` / `clearCommunicationDevice` | 31 [K] | deprecated `startBluetoothSco()` (deprecated in 34 [K]) |
| `ApplicationExitInfo` | 30 [K] | heartbeat gaps only |
| `POST_NOTIFICATIONS` | 33 | not needed |
| `PowerManager` thermal listener | 29 [K] | none |
| Live Updates | 36 [V] | plain ongoing notification |
| Expedited work | 31 | WorkManager runs it as an FGS via `getForegroundInfo` [V] |
| `Location.isMock` | 31 [K] | `isFromMockProvider` |

### 8.5 Play Console declarations

- **FGS types** (target 14+ requires a declaration under App content [V https://developer.android.com/develop/background-work/services/fgs/service-types]):
  - `microphone`: "User-started shift; on-device wake word detection; records field reports between wake and end phrase". Include a video showing Start shift, the notification, and the Stop control (03 §4.4).
  - `location`: "Breadcrumb trail while a user-started shift is active, used to locate spoken relative references".
- **No** background-location declaration (§8.1 strips it).
- Data safety: audio, precise location and device ids are collected, encrypted in transit and at rest, and deletion requests are supported. Exact answers come from the security/legal review.
- Target API 36 [V F17]. 16 KB alignment [V].

---

## 9. Testing strategy

### 9.1 JVM: reducers and schema (no device, every PR)

- **Table-driven reducer tests.** §2.4 and §6.2 are kept as data (`transitions.csv`: from, event, guard-fixture, expected state, expected effects). One parameterised test per row asserts the exact `Transition`. A row added to the table without a test fails CI (a row-count check).
- **Property tests** (kotest-property or jqwik): random sequences of 10³–10⁵ events with a virtual clock. Invariants:
  1. At most one session is open (RECORDING/CLOSING), ever.
  2. Every `OpenSession` is followed by exactly one of `Seal` or `Trash` for the same id.
  3. No `StartAudio` while `micGranted=false` or in `Paused(User)`.
  4. No `Earcon`/`Speak` while `inCall` or while Recording, except the WAKE/KNOCK/CAP_WARN/STOP set.
  5. No `Submit(confirm)` from the dialog without a CONFIRM command or an expired UndoWindow (**never confirm silence**).
  6. Time never goes backwards in emitted events. `seq` is strictly increasing.
  7. `Recording.duration ≤ maxDuration + tick`.
- **Fixture-time tests** for timers: the 8 s warn, 20 s stop, 700 ms end confirm, 3 s continue window, 6 s re-prompt — exact to one tick.
- **Schema tests**: every event emitted by a reducer run is serialised and validated against `session-event.schema.json` with a 2020-12 validator (networknt json-schema-validator [K]). Golden `manifest.json` examples are validated. A **cross-language round trip** in CI: Kotlin writes → pydantic (`fieldvoice-core`) reads → re-serialises → Kotlin reads, all equal.
- **ToolConfigValidator** test per app module.
- **Trail math**: Douglas–Peucker keeps `cumDistM` exact; slicing honours boot boundaries; retention keeps max(90 min, 50 km).

### 9.2 JVM with real engines: audio fixture replay

- `FixtureAudioCapture : AudioCapture` plays WAV fixtures (16 kHz mono) into a real `PcmRing` at N× real time, driven by a virtual `MonoClock`. It also synthesises anchors, `ClientSilenced`, `ZeroRun` and `RouteChanged` from a script.
- sherpa-onnx also ships JVM bindings and host native libraries [K]. `wakeword-sherpa` has a `jvmTest` source set that loads the **same model files** as the APK. That makes the full T1→T2→T5 pipeline (minus Android I/O) testable on a laptop and in CI.
- Fixture format (`evals/android-replay/<case>/`):
  ```
  audio.wav            # field recording or composed (wake + report + end phrase over noise)
  script.yaml          # timed injections: call_start at 12.0 s, route_change at 20 s, zero_run 30–34 s, …
  context.jsonl        # optional location/heading events to inject
  expect.yaml          # sessions: [{start_s: 3.2±0.15, end_reason: end_phrase, chunks: 2}], wakes_ignored: 0
  ```
- Cases: clean wake + report; wake in truck-cab noise; end phrase mid-sentence ("…end report from yesterday…") must **not** stop; missed end word → knock at 8 s → stop at 28 s; "continue" within 3 s; cancel; call interruption; mic blocked; BT drop mid-report; Kannada end word; TTS barge-in (TTS audio mixed into the mic track).
- **Engine metrics** (also feed 07's `evals/` wake-word target): run 2 h+ of field noise for false accepts per hour per keyword, and the 200-utterance, 10-speaker set (03 §2.2) for miss rate. Output `evals/wakeword/report.json`, with the CI gate set at Phase 0 values.

### 9.3 Instrumented (device/emulator, nightly + pre-release)

- **Room**: `MigrationTestHelper` from v1 to latest with seeded rows (§3.4). DAO CAS tests under concurrent coroutines (service uploader and worker racing for the lease).
- **WorkManager**: `work-testing` (`WorkManagerTestInitHelper`, `TestDriver.setAllConstraintsMet`, `setInitialDelayMet`) with MockWebServer. Covers: chunk ordering; idempotent retry after a mid-chunk disconnect; 409 hash mismatch → FAILED; 401 → refresh; `Retry-After`; expedited fallback when out of quota; APPEND_OR_REPLACE when chunks arrive while the worker runs.
- **Service**: `ServiceTestRule` + UiAutomator: Start shift from the activity → notification present → `Record now` action → Stop → session SEALED and uploaded to MockWebServer. Assert the FGS types with `dumpsys activity services`.
- **On-device fixture replay**: the same `FixtureAudioCapture`, injected by Hilt test modules into the real `CaptureService`. This checks threading, fsync, encryption hooks and FLAC on real ABIs (arm64, x86_64 emulator) and on a **16 KB-page emulator image** [V Android 15 16 KB guidance].
- **FLAC**: the encoder self-test (§4.5) on each device in the lab. Decode with libFLAC on the host and compare samples bit-exactly.
- **Fault matrix** (scripted with adb; one run per state from §2.6):

| Fault | Command / method |
|---|---|
| OEM-style kill | `adb shell am kill <pkg>` (only when cached) or `adb shell kill -9 <pid>` with a debuggable build via `run-as` [K] |
| Task Manager stop | `adb shell cmd activity stop-app <pkg>` [V handle-user-stopping] |
| Permission revoke | `adb shell pm revoke <pkg> android.permission.RECORD_AUDIO` [K] |
| Notification permission | `adb shell pm revoke <pkg> android.permission.POST_NOTIFICATIONS` [V notification-permission page] |
| Airplane mode | `adb shell cmd connectivity airplane-mode enable` [K] |
| Job quota with FGS (Android 16) | `adb shell am compat enable OVERRIDE_QUOTA_ENFORCEMENT_TO_FGS_JOBS <pkg>` and disable; `am set-standby-bucket <pkg> rare` [V] |
| Force a job | `adb shell cmd jobscheduler run -f <pkg> <jobId>` [V uidt page] |
| Low storage | fill app-external storage with a test helper until `getAllocatableBytes` < threshold |
| Clock change | Settings automation (UiAutomator) toggling automatic time and setting time ±1 h; tz change |
| Mic toggle | Quick Settings toggle via UiAutomator (no adb command assumed) |
| BT drop | real earbuds in the lab, scripted power-off (relay), or `adb shell cmd bluetooth_manager disable` [K] |
| Reboot | `adb reboot`, then check the "Shift interrupted" notification and the sealed session |

Each run asserts: no lost sealed audio; ≤ 2 s lost for the open session; the correct alert; no auto-restart of the mic; uploads complete after recovery.

### 9.4 Battery harness (Phase 0 exit criterion: ≤ 15 % per 9 h shift, 07 §8)

- **Devices**: Pixel (ODPM power rails), Samsung mid-range, Xiaomi/Redmi budget (03 §6).
- **Setup**: release build with a `bench` flag (extra logging off, a scripted shift schedule). Wireless adb, or a USB hub with switchable VBUS, because `adb shell dumpsys battery unplug` only fakes the state and the cable still charges [K]. Screen off. Earbuds connected over A2DP. Music on a loop for 50 % of the run.
- **Script** (`tools/battery/run.sh`): `dumpsys batterystats --reset` → start the shift through an intent to the trampoline → a speaker next to the phone plays a 9 h schedule: 20 wake + report utterances (about 1 min each), 2 false-wake-prone talk segments, plus truck/wind noise beds → stop → `dumpsys batterystats > bs.txt` and `adb bugreport` for Battery Historian. On Pixel, a Perfetto trace with `android.power` rails.
- **In-app sampler** (bench builds): every 5 min, log `BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER` and `CURRENT_AVERAGE` [K], CPU time per thread (T1/T2), KWS decode count, and whether reads continued with the screen off (anchor cadence).
- **A/B matrix**: read size 20/40/100 ms × VAD gate on/off × idle location 30/60 s × batching on/off × phone mic vs "record via earbud". Report % per 9 h and false accepts per hour side by side.
- **Gate**: the median of 3 runs per device must be ≤ 15 %. If it fails, apply 07 §5.5's mitigations in order.

### 9.5 UI

- Compose screenshot tests (Paparazzi or Roborazzi [K]) for all `UiPhase` states, at 1× and 2× font scale, in en and kn, light, dark and high-contrast. This catches Kannada clipping (F16).
- Accessibility: TalkBack labels on all controls; 72 dp primary targets (lint rule); colour never the only cue (04 §2.1).

---

## 10. Security hooks (interfaces only; the design is in the separate security document)

The security design is being written in parallel. This section lists **where** it plugs in, so the modules above compile against stable interfaces now. All interfaces live in `fieldvoice.core.security` (`core-model`). Implementations come from a `security-impl` module chosen in `CaptureSdk.configure(..., hooks)`. 07 §2 fixes Tink StreamingAead + Android Keystore and SQLCipher; key hierarchy, rotation, attestation choice and threat model belong to the security document.

| Hook | Interface (sketch) | Called from | Notes / requirements on the implementation |
|---|---|---|---|
| Key storage | `interface KeyProvider { fun fileKeyset(): KeysetHandle; fun dbPassphrase(): ByteArray; fun wipe() }` | storage, core-audio writer | Keystore-backed. Behaviour on biometric/lockscreen changes, key invalidation, and multi-user/work profile is defined there. |
| File encryption | `interface FileCipher { fun openAppend(f: File, aad: ByteArray): AppendSink; fun openRead(f: File, aad: ByteArray): InputStream; fun recoverTruncated(f: File, aad: ByteArray): Long }` | `ChunkWriter`, `FlacEncoder`, `EventLogWriter`, `PlaybackController`, `SessionUploader` | Must support **append with periodic durable segments** and **recovery of a torn last segment** (§2.6, §4.5). AAD = session id + file name. |
| Database | `interface DatabaseKeyProvider { fun supportFactory(): SupportSQLiteOpenHelper.Factory }` | storage (`Room.databaseBuilder(...).openHelperFactory(...)`) | SQLCipher (07 §2). Rekey and lost-key behaviour decide whether `IndexRebuilder` (§3.4) can work. |
| Secrets | `interface SecretStore { fun get(name: String): String?; fun put(name: String, value: String) }` | wakeword-porcupine (AccessKey), sync (refresh token) | |
| Network client | `interface HttpClientFactory { fun create(): okhttp3.OkHttpClient }` with `TokenProvider` and `TokenRefresher` | sync (`FieldVoiceApi`), MapLibre tile client | TLS pinning policy, `network_security_config.xml` (cleartext disabled), mTLS if chosen, OIDC (AppAuth + Keycloak, 07 §2), 401 handling (§3.5). |
| Auth session | `interface AuthSession { val state: StateFlow<AuthState>; suspend fun signIn(activity: Activity); suspend fun signOut(purge: Boolean) }` | ui-components onboarding, sync | Shift start requires a signed-in session, or an offline grace period set by policy. |
| Attestation | `interface AttestationProvider { suspend fun token(nonce: ByteArray): AttestationToken? }` | `createSession`, `registerPushToken`, device registration | Play Integrity and/or key attestation. The result goes in a request header and optionally `manifest.integrity` (§5.6). |
| Payload integrity | `interface ManifestSigner { fun sign(manifestBytes: ByteArray): SignatureBlock? }` | `Sealer` (§2.6 step e) | Optional, for chain of custody of audio evidence (07 principle 6). |
| Logging / telemetry | `interface Telemetry { fun event(name: String, attrs: Map<String, Any>); fun error(t: Throwable, attrs: Map<String, Any>) }` + `interface Redactor { fun scrub(s: String): String }` | everywhere instead of `Log.*` | **No transcripts, coordinates, phrases heard, user names or tokens** in logcat, crash reports or OpenTelemetry attributes. Release builds strip `Log.v/d` (R8 rules). |
| Remote wipe / sign-out | `interface RemoteWipe { suspend fun execute(reason: String) }` | FCM `wipe` (§6.6), sign-out | Order: stop shift → cancel work → delete files → drop DB → wipe keys. |
| UI exposure | `interface ScreenPolicy { fun secureWindow(): Boolean }` | `ReviewScreen`, `QueueScreen` | `FLAG_SECURE` on transcript and audio screens if the policy says so; notification `VISIBILITY_PRIVATE` with a public version (§6.6); widget shows no content. |
| Backup / transfer | manifest `allowBackup=false`, `dataExtractionRules` excluding everything (§8.1) | app manifest | Final rules set by the security document. |
| Component exposure | – | manifest | Only `MainActivity`, the tile and the system receiver are exported. `intentMatchingFlags="enforceIntentFilter"`. Android 16 Intent-redirection hardening stays on (never call `removeLaunchSecurityProtection`) [V behavior-changes-all]. Immutable PendingIntents. |
| Local network | – | sync | F15. The security document decides if LAN endpoints are ever allowed. |
| Consent | `interface ConsentRecorder { fun current(): ConsentRecord?; suspend fun record(version: String) }` | onboarding, `Sealer` (writes `privacy.consent_notice_version`) | Legal review (07 §7) sets the content. |

---

## 11. Open items for Phase 0 (measure before freezing)

1. Screen-off read continuity without an app wake lock, on all three phones (§4.1) [M].
2. KWS latency and `numTrailingBlanks` against false accepts (§4.7) [M]; VAD gating's effect on miss rate (§4.3) [M].
3. Read size 20/40/100 ms vs battery (§9.4) [M].
4. Zero-run detector: false positives in very quiet rooms with `VOICE_RECOGNITION` on each device; confirm mic-toggle behaviour (zeros vs `isClientSilenced`) (E2) [M].
5. Route behaviour when a BT headset connects or drops with `setPreferredDevice(builtin)`: same AudioRecord or a forced error (E3) [M].
6. Rebuild-on-wake with `setPrivacySensitive(true)` vs the current design: measure the gap length (F2) [M].
7. MediaCodec FLAC encoder availability and bit-exactness per device, vs bundled libFLAC (§4.5) [M].
8. `START_STICKY` restart behaviour on Samsung/Xiaomi after an OEM kill (§2.6) [M].
9. WorkManager pre-12 expedited fallback without a declared FGS type on API 30 (§3.5) [M].
10. Doze: network availability to the in-service uploader during long idle screen-off periods with the FGS running [K][M].

---

## Sources checked for this document (2026-12-10)

- FGS types and permissions: https://developer.android.com/develop/background-work/services/fgs/service-types
- Background start and while-in-use restrictions: https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start
- Task Manager stop: https://developer.android.com/develop/background-work/services/fgs/handle-user-stopping
- Android 16 changes (all apps): https://developer.android.com/about/versions/16/behavior-changes-all
- Android 16 changes (target 36): https://developer.android.com/about/versions/16/behavior-changes-16
- Android 15 changes (target 35; audio focus, dataSync, BOOT_COMPLETED): https://developer.android.com/about/versions/15/behavior-changes-15
- Android 15 changes (all apps): https://developer.android.com/about/versions/15/behavior-changes-all
- Android 14 changes (dismissible FGS notifications): https://developer.android.com/about/versions/14/behavior-changes-all
- WorkManager define work, expedited, backoff: https://developer.android.com/develop/background-work/background-tasks/persistent/getting-started/define-work
- WorkManager long-running workers: https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/long-running
- User-initiated data transfer jobs: https://developer.android.com/develop/background-work/background-tasks/uidt
- AudioRecord: https://developer.android.com/reference/android/media/AudioRecord
- AudioRecordingConfiguration: https://developer.android.com/reference/android/media/AudioRecordingConfiguration
- SensorPrivacyManager: https://developer.android.com/reference/android/hardware/SensorPrivacyManager
- Notification permission: https://developer.android.com/develop/ui/views/notifications/notification-permission
- Live Updates: https://developer.android.com/develop/ui/views/notifications/live-update
- Supported media formats (FLAC/Opus encoders, muxers): https://developer.android.com/media/platform/supported-formats
- Activity Recognition Transition API: https://developer.android.com/develop/sensors-and-location/location/transitions
- LocationRequest.Builder: https://developers.google.com/android/reference/com/google/android/gms/location/LocationRequest.Builder
- FCM message priority: https://firebase.google.com/docs/cloud-messaging/android/message-priority
- Play target API requirement: https://support.google.com/googleplay/android-developer/answer/11926878
- sherpa-onnx Kotlin API: https://github.com/k2-fsa/sherpa-onnx/blob/master/sherpa-onnx/kotlin-api/KeywordSpotter.kt , https://github.com/k2-fsa/sherpa-onnx/blob/master/sherpa-onnx/kotlin-api/Vad.kt

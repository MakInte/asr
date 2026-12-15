package fieldvoice.core.audio

import fieldvoice.core.model.AudioEpoch
import fieldvoice.core.model.session.AudioSource
import fieldvoice.core.model.session.DeviceType
import fieldvoice.core.model.session.EpochReason
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/** Which `MediaRecorder.AudioSource` to capture from (08 §4.2). */
enum class AudioSourceKind(val wire: AudioSource) {
    VOICE_RECOGNITION(AudioSource.VOICE_RECOGNITION),
    UNPROCESSED(AudioSource.UNPROCESSED),
    MIC(AudioSource.MIC),
}

/**
 * An input route. [address] and [name] are for routing only: events carry [wire] (the device type)
 * and, for wired/USB devices, the product name, never a Bluetooth address or user-assigned BT name.
 */
sealed interface MicRoute {
    val deviceType: DeviceType

    /** Value used in `route_change.from/to`. */
    val wire: String get() = deviceType.name.lowercase()

    /** Value for `audio_epoch.device_name`, or null if it could identify a person. */
    val eventName: String? get() = null

    /** A mic other than the phone's own: it can go away mid-Session. */
    val isExternal: Boolean get() = this is Wired || this is Usb || this is BluetoothSco || this is BleHeadset

    data object BuiltIn : MicRoute { override val deviceType get() = DeviceType.BUILTIN }
    data class Wired(val name: String) : MicRoute {
        override val deviceType get() = DeviceType.WIRED
        override val eventName get() = name
    }
    data class Usb(val name: String) : MicRoute {
        override val deviceType get() = DeviceType.USB
        override val eventName get() = name
    }
    data class BluetoothSco(val address: String?, val name: String) : MicRoute {
        override val deviceType get() = DeviceType.BT_SCO
        override fun toString() = "BluetoothSco"
    }
    data class BleHeadset(val address: String?, val name: String) : MicRoute {
        override val deviceType get() = DeviceType.BLE_HEADSET
        override fun toString() = "BleHeadset"
    }
    /** Not routed yet, or an input type we don't model. */
    data class Unknown(val type: Int) : MicRoute { override val deviceType get() = DeviceType.UNKNOWN }
}

data class CaptureConfig(
    val sampleRate: Int = PcmRing.SAMPLE_RATE,
    val source: AudioSourceKind = AudioSourceKind.VOICE_RECOGNITION,
    /** `setPreferredDevice` target; re-asserted on every routing callback (08 §2.5 E3b). */
    val preferred: MicRoute = MicRoute.BuiltIn,
    /** Frames per blocking read: 640 = 40 ms (08 §4.3). */
    val readFrames: Int = 640,
    /** AudioRecord internal buffer: at least max(4 × minBuf, this). */
    val recorderBufferMs: Int = 500,
    /** Exact-zero run that counts as a blocked mic (F3, 08 §2.5 E2). */
    val zeroRunMs: Int = ZeroRunDetector.DEFAULT_THRESHOLD_MS,
    /** `audio_anchor` cadence (08 §4.6). */
    val anchorPeriodMs: Int = 5_000,
    /**
     * On a read error, restart the recorder (new epoch, reason `read_error`) by itself, up to
     * [maxConsecutiveRestarts] times without a healthy second of audio in between. Set false once the
     * reducer (T2.1) drives restarts.
     */
    val restartOnReadError: Boolean = true,
    val maxConsecutiveRestarts: Int = 3,
) {
    init {
        require(sampleRate == PcmRing.SAMPLE_RATE) { "only 16 kHz is supported (schema audio_epoch.sample_rate)" }
        require(readFrames in 1..PcmRing.SAMPLE_RATE) { "readFrames out of range" }
        require(zeroRunMs > 0 && anchorPeriodMs > 0 && recorderBufferMs > 0)
    }
}

class AudioStartException(message: String, val code: Int = 0, cause: Throwable? = null) : Exception(message, cause)

/**
 * The microphone, as the rest of the app sees it (08 §1.3). One recorder per [AudioEpoch]; it runs
 * for the whole listening period and is never stopped between Idle and Recording (F1). Audio goes
 * into [ring]; everything else that happens (epochs, anchors, silencing, routing, errors) comes out
 * of [signals], which [AudioEvents] turns into `events.jsonl` bodies.
 *
 * Implementations: `AndroidAudioCapture` (device) and `FixtureAudioCapture` (JVM test fixtures).
 */
interface AudioCapture {
    val ring: PcmRing

    /** The current epoch, or null while stopped. */
    val epoch: StateFlow<AudioEpoch?>

    /** Never suspends the capture thread: overflow drops the oldest signal. */
    val signals: SharedFlow<AudioSignal>

    val isRunning: Boolean

    /** Opens the recorder and starts epoch N+1. Throws [AudioStartException]. */
    fun start(cfg: CaptureConfig = CaptureConfig(), reason: EpochReason = EpochReason.SHIFT_START): AudioEpoch

    /** Closes the recorder and opens a new one: always a new epoch (F1). */
    fun restart(reason: EpochReason)

    /** Asks for an `audio_anchor` at the next read (session open/close, 08 §4.6). */
    fun requestAnchor()

    /** Closes the recorder and wipes the ring. */
    fun stop()

    fun currentRoute(): MicRoute
}

package fieldvoice.wakeword.api

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A per-keyword override of the compiled [Keyword] tuning. Null fields keep the compiled value. */
@Serializable
data class KeywordTuning(val threshold: Float? = null, val boost: Float? = null) {
    init {
        require(threshold == null || threshold in 0f..1f) { "threshold $threshold not in 0..1" }
        require(boost == null || boost >= 0f) { "boost $boost < 0" }
    }
}

/**
 * Listening thresholds as config (T3.1): per-keyword threshold/boost overrides by keyword id, the
 * VAD rule and the gate. Defaults are the compiled pilot values (research defaults plus the T3.1
 * host replay on synthetic speech); M1's field data review hasn't happened, so a tool config or a
 * debug override can replace any of them without a build.
 *
 * JSON shape (every field optional):
 * ```
 * {"keywords": {"urgent.urgent_report": {"threshold": 0.4}},
 *  "vad": {"threshold": 0.5, "min_silence_ms": 300}, "gate": {"hangover_ms": 1000}}
 * ```
 */
@Serializable
data class ListenTuning(
    val keywords: Map<String, KeywordTuning> = emptyMap(),
    val vad: VadConfig = VadConfig(),
    val gate: GateConfig = GateConfig(),
    /**
     * Extra threshold while the app's own read-back plays (08 §4.4 review set: +0.10 for barge-in).
     * Built into the `review_tts` set ([PilotKeywordSets.reviewPlayback]) rather than through
     * [WakeWordEngine.setThresholdBoost], which rebuilds every stream.
     */
    val playbackThresholdBoost: Float = 0.10f,
) {
    init { require(playbackThresholdBoost in 0f..1f) { "playbackThresholdBoost $playbackThresholdBoost not in 0..1" } }

    /** [sets] with this tuning's overrides applied. Unknown keyword ids are rejected (a typo would silently do nothing). */
    fun apply(sets: List<KeywordSet>): List<KeywordSet> {
        val known = sets.flatMap { s -> s.keywords.map { it.id } }.toSet()
        val unknown = keywords.keys - known
        require(unknown.isEmpty()) { "tuning names unknown keyword ids $unknown" }
        return sets.map { set ->
            set.copy(keywords = set.keywords.map { k ->
                val t = keywords[k.id] ?: return@map k
                k.copy(threshold = t.threshold ?: k.threshold, boost = t.boost ?: k.boost)
            })
        }
    }

    fun toJson(): String = JSON.encodeToString(serializer(), this)

    companion object {
        @OptIn(ExperimentalSerializationApi::class)
        private val JSON = Json {
            ignoreUnknownKeys = false
            explicitNulls = false
            encodeDefaults = false
            namingStrategy = kotlinx.serialization.json.JsonNamingStrategy.SnakeCase
        }

        fun fromJson(text: String): ListenTuning = JSON.decodeFromString(serializer(), text)
    }
}

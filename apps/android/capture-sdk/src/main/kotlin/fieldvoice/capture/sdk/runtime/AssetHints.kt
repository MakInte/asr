package fieldvoice.capture.sdk.runtime

import fieldvoice.core.faults.FaultGeo
import fieldvoice.wakeword.api.Keyword
import fieldvoice.wakeword.api.VoiceCommandKeywords

/**
 * Rscribe T8.5: keeps the spotter listening for the register assets near the scouter, so "pole 4417" is heard
 * in a report. On a trail fix, at most every [MOVE_M] of travel or [EVERY_MS], it looks up the assets within
 * [RADIUS_M] ([near]; the offline map's register) and hands their keywords to [listen]; the listener takes
 * them at the next report. Ids that can't be said aloud are left out. Runs on the watchers' thread.
 */
class AssetHints(
    private val near: (lat: Double, lon: Double, radiusM: Double, limit: Int) -> List<Pair<String, String>>,
    private val listen: (List<Keyword>) -> Unit,
    private val nowMs: () -> Long,
) {
    private var last: Triple<Double, Double, Long>? = null
    private var heard: List<String>? = null

    fun onPoint(lat: Double, lon: Double) {
        val now = nowMs()
        last?.let { (la, lo, at) -> if (now - at < EVERY_MS && FaultGeo.distanceM(la, lo, lat, lon) < MOVE_M) return }
        last = Triple(lat, lon, now)
        val keywords = near(lat, lon, RADIUS_M, LOOKUP).mapNotNull { (id, type) -> VoiceCommandKeywords.asset(id, type) }
            .distinctBy { it.id }.take(MAX)
        val ids = keywords.map { it.id }
        if (ids == heard) return
        heard = ids
        listen(keywords)
    }

    companion object {
        const val RADIUS_M = 300.0
        const val MOVE_M = 100.0
        const val EVERY_MS = 60_000L
        /** What the spotter takes (RingListener.MAX_ASSETS); more are looked up since some can't be said. */
        const val MAX = 25
        private const val LOOKUP = 50
    }
}

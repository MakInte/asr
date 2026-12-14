package fieldvoice.ui.review

import fieldvoice.capture.sdk.review.QueueItem
import fieldvoice.capture.sdk.review.QueueReport
import fieldvoice.capture.sdk.review.QueueSnapshot
import fieldvoice.capture.sdk.review.QueueStage
import fieldvoice.capture.sdk.review.ReportPhase
import fieldvoice.capture.sdk.review.ReviewView
import fieldvoice.core.model.RevisionId
import fieldvoice.core.model.review.PlaybackState
import fieldvoice.core.model.review.ReviewBundle
import fieldvoice.core.model.review.ReviewItem
import fieldvoice.core.model.review.Severity
import fieldvoice.core.model.session.FieldVoiceJson
import fieldvoice.core.model.session.LocationProvider
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.model.session.TrailTier
import java.io.File

/** Review screens built from /schemas/fixtures/review-bundle, as the phone stores them. */
object ReviewFixtures {
    /** Every fixture with a location geometry (04 §3.2's rows): the screenshot cases. */
    val GEOMETRY = listOf("hazard-pin", "cloud", "corridor", "candidates", "unresolved")

    const val RECORDED_UTC_MS = 1_765_380_000_000L

    fun view(name: String, phase: ReportPhase = ReportPhase.NEEDS_REVIEW): ReviewView {
        val b = FieldVoiceJson.decodeFromString(
            ReviewBundle.serializer(),
            File(System.getProperty("fieldvoice.schemasDir"), "fixtures/review-bundle/$name.json").readText(),
        )
        val r = b.reports.single()
        return ReviewView(r.id, b.session.id, r.version, phase, ReviewItem(r, b.transcript), emptySet(), 0, false, RECORDED_UTC_MS)
    }

    /**
     * The worker's track: for the corridor the drive east along US-30 past the stretch, for the others a
     * short walk ending where they spoke (unresolved: where the cloud goes).
     */
    fun track(name: String): List<TrailPoint> {
        val pts: List<Pair<Double, Double>> = when (name) {
            "corridor" -> (0..12).map { i -> 41.4706 + i * 0.00001 to -87.4100 + i * 0.0085 }
            "cloud" -> listOf(39.9605 to -82.9995, 39.9609 to -82.9991, 39.9612 to -82.9987)
            "unresolved" -> listOf(39.9700 to -83.0100, 39.9712 to -83.0080, 39.9725 to -83.0050)
            "candidates" -> listOf(40.1050 to -83.0500, 40.1080 to -83.0450)
            else -> listOf(41.8778 to -87.6305, 41.8780 to -87.6300)
        }
        return pts.mapIndexed { i, (lat, lon) ->
            TrailPoint(i * 30_000_000_000L, 1, TrailTier.RAW, lat, lon, LocationProvider.FUSED, accM = 5.0)
        }
    }

    val PLAYBACK = PlaybackState(loaded = true, playing = false, positionMs = 1500, durationMs = 6400, speed = 1f)

    private var n = 0
    fun newId() = RevisionId("01JF3Z8Q4K7M2N5P8R1S3T%04d".format(++n))

    fun queue(): QueueSnapshot {
        fun item(
            sid: String, stage: QueueStage, title: String?, sev: Severity, urgent: Boolean = false, conflict: Boolean = false, minutesAgo: Int,
            draft: String? = null,
        ) = QueueItem(
            sid, RECORDED_UTC_MS - minutesAgo * 60_000L, 20_000, urgent, stage,
            title?.let { QueueReport("rpt_$sid", 1, it, "utility.hazard@1.0.0", sev, if (stage == QueueStage.NEEDS_REVIEW) ReportPhase.NEEDS_REVIEW else ReportPhase.CONFIRMED, conflict) },
            null, draft,
        )
        return QueueSnapshot(
            listOf(
                // T5.17: the on-device draft until the server's result is on the phone.
                item("s1", QueueStage.UPLOADING, null, Severity.LOW, minutesAgo = 1, draft = "transformer humming loud on pole forty two by the school"),
                item("s2", QueueStage.NEEDS_REVIEW, "Tree on lines", Severity.HIGH, urgent = true, minutesAgo = 6),
                item("s3", QueueStage.NEEDS_REVIEW, "Streetlight out", Severity.LOW, minutesAgo = 12),
                item("s4", QueueStage.NEEDS_REVIEW, "Bird nest on crossarm", Severity.LOW, minutesAgo = 20),
                item("s5", QueueStage.SENDING, "Meter seal broken", Severity.LOW, conflict = true, minutesAgo = 31),
                item("s6", QueueStage.ACKNOWLEDGED, "Leaning pole", Severity.MEDIUM, minutesAgo = 55),
                item("s7", QueueStage.NO_REPORT, null, Severity.LOW, minutesAgo = 70),
            ),
            lastSyncedUtcMs = RECORDED_UTC_MS - 14 * 60_000L,
        )
    }
}

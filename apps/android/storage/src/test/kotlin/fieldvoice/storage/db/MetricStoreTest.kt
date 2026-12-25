package fieldvoice.storage.db

import androidx.test.ext.junit.runners.AndroidJUnit4
import fieldvoice.core.model.session.SessionStatus
import fieldvoice.core.telemetry.MetricPoint
import fieldvoice.core.telemetry.PhoneMetric
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** T5.18: measurements wait in Room until exported; the Session row keeps the metrics' starting points. */
@RunWith(AndroidJUnit4::class)
class MetricStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var db: FieldVoiceDatabase

    @Before fun setUp() { db = DbTestSupport.open(tmp.newFile("fv.db").also { it.delete() }) }
    @After fun tearDown() = db.close()

    private fun point(v: Double, at: Long = 1_800_000_000_000) =
        MetricPoint.of(PhoneMetric.UPLOAD_QUEUE_LAG, v, mapOf("urgent" to true), at)!!

    @Test fun `points round-trip in order and are removed by id`() = runBlocking {
        val store = MetricStore(db.metrics())
        store.add(point(1.0)); store.add(point(2.0)); store.add(MetricPoint.of(PhoneMetric.SHIFT_DURATION, 60.0, emptyMap(), 5)!!)
        val got = store.oldest(10)
        assertEquals(listOf(1.0, 2.0, 60.0), got.map { it.second.value })
        assertEquals(mapOf("urgent" to true), got[0].second.attrs)
        assertEquals(PhoneMetric.SHIFT_DURATION, got[2].second.metric)
        store.remove(got.take(2).map { it.first })
        assertEquals(listOf(60.0), store.oldest(10).map { it.second.value })
    }

    @Test fun `past the cap the oldest go first`() = runBlocking {
        val store = MetricStore(db.metrics(), maxRows = 3)
        (1..5).forEach { store.add(point(it.toDouble())) }
        assertEquals(listOf(3.0, 4.0, 5.0), store.oldest(10).map { it.second.value })
    }

    @Test fun `a row this build doesn't know is dropped, never sent`() = runBlocking {
        db.metrics().insert(MetricPointEntity(metric = "WHERE_I_WAS", value = 1.0, attrsJson = "{}", utcMs = 1))
        db.metrics().insert(MetricPointEntity(metric = "UPLOAD_QUEUE_LAG", value = 1.0, attrsJson = "{\"note\":\"pole down\"}", utcMs = 1))
        val store = MetricStore(db.metrics())
        store.add(point(7.0))
        assertEquals(listOf(7.0), store.oldest(10).map { it.second.value })
        assertEquals(1, store.count())
    }

    @Test fun `the first seal's time and end of speech stick`() = runBlocking {
        val shift = DbTestSupport.shift().also { db.shifts().upsert(it) }
        val repo = SessionRepository(db, TestWallClock())
        val s = DbTestSupport.session(shift.id, status = SessionStatus.RECORDING).also { repo.createRecording(it) }
        assertNull(repo.get(s.id)!!.sealedUtcMs)
        repo.setTiming(s.id, sealedUtcMs = 100, speechEndUtcMs = 50)
        repo.setTiming(s.id, sealedUtcMs = 900, speechEndUtcMs = 800)
        assertEquals(100L, repo.get(s.id)!!.sealedUtcMs)
        assertEquals(50L, repo.get(s.id)!!.speechEndUtcMs)
    }
}

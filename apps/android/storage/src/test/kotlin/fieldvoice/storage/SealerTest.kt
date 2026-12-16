package fieldvoice.storage

import fieldvoice.core.model.MonoNanos
import fieldvoice.core.model.SessionId
import fieldvoice.core.model.session.AnchorReason
import fieldvoice.core.model.session.AudioSource
import fieldvoice.core.model.session.DeviceType
import fieldvoice.core.model.session.EndReason
import fieldvoice.core.model.session.EpochReason
import fieldvoice.core.model.session.EventBody
import fieldvoice.core.model.session.GapCause
import fieldvoice.core.model.session.LocationProvider
import fieldvoice.core.model.session.SessionManifest
import fieldvoice.core.model.session.TrailPoint
import fieldvoice.core.model.session.TrailSliceSource
import fieldvoice.core.model.session.TrailTier
import fieldvoice.core.model.session.Trigger
import fieldvoice.core.security.FileCipher
import fieldvoice.core.security.KeyLockedException
import fieldvoice.core.security.PlaintextFileCipher
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val S = 10_000_000_000_000L // session start mono
private const val SEC = MonoNanos.PER_SECOND
private const val MIN = 60 * SEC
private const val BOOT = 7

class SealerTest {
    @get:Rule val tmp = TemporaryFolder()

    private val id = SessionId(SID)
    private val cipher = LockingCipher()
    private var enc: SessionManifest.Enc? = null
    private val store by lazy { SessionFileStore(tmp.root, cipher, encFor = { enc }) }
    private val audio = FakeAudio(listOf(Triple(0, 160_000L, 480_000L), Triple(0, 640_000L, 100_000L)))
    private val sliceCalls = mutableListOf<Triple<Int, Long, Long>>()

    /** Returns every point regardless of the window or boot, so the sealer's own filtering is tested. */
    private fun trailOf(vararg points: TrailPoint) = TrailSliceSource { b, f, t -> sliceCalls += Triple(b, f, t); points.toList() }

    private fun pt(t: Long, boot: Int = BOOT, cum: Double = 0.0) =
        TrailPoint(t, boot, TrailTier.RAW, 41.0 + t / 1e15, -87.0, LocationProvider.FUSED, accM = 5.0, cumDistM = cum, fixUtcMs = 1_765_000_000_000L)

    private val defaultTrail = trailOf(
        pt(S - 91 * MIN), // before the window
        pt(S - 89 * MIN, cum = 10.0),
        pt(S + 10 * SEC, cum = 20.0),
        pt(S + 10 * SEC, boot = BOOT + 1), // other boot, same mono: never mixed in
        pt(S + 3 * MIN), // after the end
    )

    private fun sealer(trail: TrailSliceSource = defaultTrail) = Sealer(store, audio, trail)

    /** A recording as the capture service would log it; [end] null = died before the end. */
    private fun record(end: EventBody.End? = EventBody.End(EndReason.BUTTON, 0, 740_000), urgent: Boolean = false): JsonlEventLog {
        store.create(sampleOpen(boot = BOOT, startMonoNs = S, startFrame = 160_000))
        val log = store.openEventLog(id)
        log.append(S - SEC, BOOT, EventBody.ClockAnchor(1_765_390_000_000L, "America/Chicago", AnchorReason.SESSION_OPEN))
        log.append(S, BOOT, EventBody.SessionStart(SID, SHIFT, Trigger.APP_BUTTON, 0, 160_000, 500))
        log.append(S, BOOT, EventBody.AudioEpochStart(0, 16_000, AudioSource.VOICE_RECOGNITION, DeviceType.BUILTIN, EpochReason.SHIFT_START))
        // frame 200 000 was sampled at S + 2.5 s (frame 160 000 = S)
        log.append(S + 2_500_000_000L, BOOT, EventBody.AudioAnchor(0, 200_000, 200_000, "boottime"))
        log.append(S + SEC, BOOT, EventBody.Location(41.0, -87.0, LocationProvider.FUSED, accM = 4.0))
        log.append(S + 5 * SEC, BOOT, EventBody.Gap(0, 240_000, GapCause.ZERO))
        log.append(S + 9 * SEC, BOOT, EventBody.Gap(0, 240_000, GapCause.ZERO, endFrame = 288_000)) // 3 s
        if (urgent) log.append(S + 6 * SEC, BOOT, EventBody.UrgentHint(fieldvoice.core.model.session.UrgentVia.BUTTON))
        if (end != null) log.append(S + 37 * SEC, BOOT, end)
        return log
    }

    private fun dir() = store.dir(id)

    @Test fun `a sealed package validates and its manifest matches the files`() {
        val r = sealer().seal(id, record(urgent = true))
        assertIs<SealResult.Sealed>(r)
        assertFalse(r.alreadySealed)
        val m = Schemas.assertValidPackage(dir().root)
        assertEquals(r.manifest, m)

        assertEquals(SessionManifest.End(EndReason.BUTTON, S + 37 * SEC, 0, 740_000), m.end)
        assertEquals(37_000L, m.durationMs)
        assertEquals(listOf(1, 2), m.audio.chunks.map { it.seq })
        assertEquals(listOf(SessionManifest.Route(0, "builtin")), m.audio.routes)
        assertEquals(3_000L, m.audio.gapsMsTotal)
        assertEquals(true, m.urgentHint)
        assertEquals(PrivacyDefaults.CONSENT_NOTICE_UNRECORDED, m.privacy.consentNoticeVersion)
        assertEquals(setOf("events", "trail"), setOfNotNull(m.files.events.let { "events" }, m.files.trail?.let { "trail" }))

        // chunk events for chunks the log didn't mention, after the end it already had
        val events = store.readEvents(id)
        val chunkEvents = events.mapNotNull { it.body as? EventBody.Chunk }
        assertEquals(listOf(1, 2), chunkEvents.map { it.chunkSeq })
        assertEquals(m.audio.chunks.map { it.sha256 }, chunkEvents.map { it.sha256 })
        assertEquals(1, events.count { it.body is EventBody.End })
        assertEquals(m.files.events.lines, events.size)
    }

    @Test fun `each seal takes the registration's next seq, chained to the previous manifest, and is signed`() {
        val signed = mutableListOf<SessionManifest>()
        var now = 1_765_843_200_000L
        val s = SessionFileStore(tmp.root, cipher, signManifest = { signed += it; "jws-${it.sessionId}" }, nowUtcMs = { now })
        val first = Sealer(s, audio, defaultTrail).seal(id, record()) as SealResult.Sealed
        assertEquals(SessionManifest.Seal(1, null, now), first.manifest.seal)
        assertEquals(listOf(first.manifest), signed, "signed at the seal, exactly what was written")
        assertEquals("jws-$SID", s.signature(id, first.manifest))
        Schemas.assertValidPackage(dir().root)

        now += 60_000
        val other = SessionId("01JF3Z8Q4K7M2N5P8R1S3T6V9X")
        s.create(sampleOpen(sid = other.value))
        val second = Sealer(s, audio, trailOf()).seal(other) as SealResult.Sealed
        assertEquals(SessionManifest.Seal(2, manifestJcsSha256(first.manifest), now), second.manifest.seal)
        assertEquals(2L, s.sealChain.lastSeq("dev_7Q2"))

        // Already sealed: nothing new is handed out.
        assertEquals(second.manifest, (Sealer(s, audio, trailOf()).seal(other) as SealResult.Sealed).manifest)
        assertEquals(2L, s.sealChain.lastSeq("dev_7Q2"))
    }

    @Test fun `a new registration starts at 1, and an older one goes on with its own count`() {
        val base = (sealer().seal(id, record()) as SealResult.Sealed).manifest.copy(seal = null)
        val chain = SealChain(File(tmp.root, "chain.json"))
        val a1 = chain.assign(base, 1)
        val a2 = chain.assign(base.copy(sessionId = "01JF3Z8Q4K7M2N5P8R1S3T6V9X"), 2)
        val b1 = chain.assign(base.copy(device = base.device.copy(deviceId = "dev_new")), 3)
        val a3 = chain.assign(base.copy(sessionId = "01JF3Z8Q4K7M2N5P8R1S3T6V9Y"), 4)
        assertEquals(listOf(1L, 2L, 1L, 3L), listOf(a1, a2, b1, a3).map { it.seal!!.seq })
        assertEquals(null, b1.seal!!.prevSha256)
        assertEquals(manifestJcsSha256(a2), a3.seal!!.prevSha256)
        // Durable: a new instance (process) reads the same heads.
        assertEquals(3L, SealChain(File(tmp.root, "chain.json")).lastSeq(base.device.deviceId))
        assertEquals(1L, SealChain(File(tmp.root, "chain.json")).lastSeq("dev_new"))
        assertFalse(File(tmp.root, "chain.json.tmp").exists())
        assertFailsWith<IllegalArgumentException> { chain.assign(base.copy(device = base.device.copy(deviceId = SessionFileStore.UNENROLLED)), 5) }
    }

    @Test fun `an unreadable counter seals without a seal block rather than reuse a seq`() {
        File(tmp.root, "seal_chain.json").writeText("not json")
        val r = sealer().seal(id, record()) as SealResult.Sealed
        assertEquals(null, r.manifest.seal)
        assertEquals("not json", File(tmp.root, "seal_chain.json").readText())
    }

    @Test fun `a Session sealed before enrolment gets its seq and signature when it is adopted`() {
        var now = 1_765_843_200_000L
        val s = SessionFileStore(tmp.root, cipher, signManifest = { "jws-${it.device.deviceId}" }, nowUtcMs = { now })
        s.create(sampleOpen().copy(device = sampleOpen().device.copy(deviceId = SessionFileStore.UNENROLLED), userId = SessionFileStore.UNENROLLED))
        s.openEventLog(id).use { it.append(S, BOOT, EventBody.SessionStart(SID, SHIFT, Trigger.APP_BUTTON, 0, 160_000, 500)) }
        val sealed = (Sealer(s, audio, defaultTrail).seal(id) as SealResult.Sealed).manifest
        assertEquals(null, sealed.seal)
        assertEquals(null, s.signature(id, sealed), "nothing to sign for: the device id isn't known")

        now += 5_000
        assertTrue(s.adopt(id, "usr_41", "dev_7Q2"))
        val adopted = s.readManifest(id)!!
        assertEquals(SessionManifest.Seal(1, null, now), adopted.seal)
        assertEquals("jws-dev_7Q2", s.signature(id, adopted))
        assertEquals("dev_7Q2", s.readOpen(id)!!.device.deviceId)
        assertTrue(Sealer(s, audio, defaultTrail).verify(id))
        assertFalse(s.adopt(id, "usr_41", "dev_7Q2"), "idempotent: no second seq")
        assertEquals(1L, s.sealChain.lastSeq("dev_7Q2"))
    }

    @Test fun `a draft attached before the upload is signed again, and the chain head follows it`() {
        val s = SessionFileStore(tmp.root, cipher, signManifest = { "jws-" + manifestJcsSha256(it).take(8) })
        val m = (Sealer(s, audio, defaultTrail).seal(id, record()) as SealResult.Sealed).manifest
        val draft = fieldvoice.core.model.session.SessionDraft(
            sessionId = SID, engine = SessionManifest.EngineId("sherpa", "m"), createdUtcMs = 1, audioMs = 1_000, text = "", words = emptyList(),
        )
        val amended = s.attachDraft(id, draft)!!
        assertEquals(null, s.signature(id, m), "the old signature no longer names the manifest")
        assertEquals("jws-" + manifestJcsSha256(amended).take(8), s.signature(id, amended))
        val other = SessionId("01JF3Z8Q4K7M2N5P8R1S3T6V9X")
        s.create(sampleOpen(sid = other.value))
        val next = (Sealer(s, audio, trailOf()).seal(other) as SealResult.Sealed).manifest
        assertEquals(manifestJcsSha256(amended), next.seal!!.prevSha256)
    }

    @Test fun `a signer that fails leaves the seal intact and unsigned`() {
        val s = SessionFileStore(tmp.root, cipher, signManifest = { error("keystore gone") })
        val r = Sealer(s, audio, defaultTrail).seal(id, record()) as SealResult.Sealed
        assertEquals(1L, r.manifest.seal!!.seq)
        assertEquals(null, s.signature(id, r.manifest))
    }

    @Test fun `trail slice covers start minus 90 min to end, one boot only`() {
        val r = sealer().seal(id, record()) as SealResult.Sealed
        assertEquals(listOf(Triple(BOOT, S - 90 * MIN, S + 37 * SEC)), sliceCalls)
        val lines = dir().trail.readLines()
        assertEquals(2, lines.size)
        val pts = lines.map { fieldvoice.core.model.session.FieldVoiceJson.decodeFromString(TrailPoint.serializer(), it) }
        assertEquals(listOf(S - 89 * MIN, S + 10 * SEC), pts.map { it.tMonoNs })
        assertTrue(pts.all { it.boot == BOOT })
        assertEquals(SessionManifest.LocationInfo("fine", true, S - 90 * MIN, 2), r.manifest.location)
    }

    @Test fun `a session near boot clamps the window at mono 0 and an empty trail is still a valid file`() {
        store.create(sampleOpen(boot = BOOT, startMonoNs = 30 * SEC, startFrame = 0))
        store.openEventLog(id).use { it.append(30 * SEC, BOOT, EventBody.SessionStart(SID, SHIFT, Trigger.APP_BUTTON, 0, 0, 500)) }
        val r = Sealer(store, audio, trailOf()).seal(id) as SealResult.Sealed
        assertEquals(0L, sliceCalls.single().second)
        assertEquals(0, r.manifest.location?.trailPoints)
        assertEquals(0L, dir().trail.length())
        Schemas.assertValidPackage(dir().root)
    }

    @Test fun `seal is idempotent and a re-run after a crash before the manifest gives the same bytes but the next seq`() {
        val first = sealer().seal(id, record()) as SealResult.Sealed
        val snapshot = dir().root.walk().filter { it.isFile }.associate { it.relativeTo(dir().root).path to it.readBytes() }

        val again = sealer().seal(id)
        assertIs<SealResult.Sealed>(again)
        assertTrue(again.alreadySealed)
        assertEquals(first.manifest, again.manifest)
        assertEquals(1, audio.calls, "nothing redone")

        // process death after step c, before the manifest
        dir().manifest.delete()
        val rerun = sealer().recover(id) as SealResult.Sealed
        assertFalse(rerun.alreadySealed)
        val after = dir().root.walk().filter { it.isFile }.associate { it.relativeTo(dir().root).path to it.readBytes() }
        assertEquals(snapshot.keys, after.keys)
        snapshot.filterKeys { it != "manifest.json" }.forEach { (k, v) -> assertContentEquals(v, after[k], k) }
        // The counter was durable before the first manifest: the re-run skips a number, never repeats one.
        assertEquals(first.manifest.copy(seal = null), rerun.manifest.copy(seal = null))
        assertEquals(2L, rerun.manifest.seal!!.seq)
        assertEquals(manifestJcsSha256(first.manifest), rerun.manifest.seal!!.prevSha256)
    }

    @Test fun `process death - torn last line recovered, end appended from the last chunk and audio anchor`() {
        val log = record(end = null)
        log.append(S + 20 * SEC, BOOT, EventBody.Location(41.0, -87.0, LocationProvider.FUSED))
        log.close()
        dir().events.appendBytes("""{"v":1,"seq":9,"t_mono_ns":1000""".toByteArray())

        val r = sealer().recover(id)
        assertIs<SealResult.Sealed>(r)
        val m = Schemas.assertValidPackage(dir().root)
        // mono(740 000) = S + 2.5 s + 540 000 frames × 62.5 µs
        assertEquals(SessionManifest.End(EndReason.PROCESS_DEATH, S + 2_500_000_000L + 33_750_000_000L, 0, 740_000), m.end)
        val end = store.readEvents(id).last()
        assertEquals(EventBody.End(EndReason.PROCESS_DEATH, 0, 740_000), end.body)
        assertEquals(m.end.monoNs, end.tMonoNs)
        assertEquals(store.readEvents(id).map { it.seq }, (0L until m.files.events.lines!!).toList())
    }

    @Test fun `a session that died while closing keeps its stored reason`() {
        record(end = null).close()
        val r = sealer().recover(id, closingReason = EndReason.SHIFT_STOP) as SealResult.Sealed
        assertEquals(EndReason.SHIFT_STOP, r.manifest.end.reason)
    }

    @Test fun `a continue reopens the Session - the end after it is the manifest's`() {
        val log = record(end = EventBody.End(EndReason.END_PHRASE, 0, 500_000))
        log.append(S + 24 * SEC, BOOT, EventBody.Continue(0, 500_000, gapMs = 1_200, keywordId = "cmd.continue"))
        log.append(S + 37 * SEC, BOOT, EventBody.End(EndReason.SILENCE_TIMEOUT, 0, 740_000))
        val r = sealer().seal(id, log) as SealResult.Sealed
        assertEquals(SessionManifest.End(EndReason.SILENCE_TIMEOUT, S + 37 * SEC, 0, 740_000), r.manifest.end)
        Schemas.assertValidPackage(dir().root)
    }

    @Test fun `a death after a continue gets a process-death end, not the end before the continue`() {
        val log = record(end = EventBody.End(EndReason.END_PHRASE, 0, 500_000))
        log.append(S + 24 * SEC, BOOT, EventBody.Continue(0, 500_000, gapMs = 1_200, keywordId = "cmd.continue"))
        log.close()
        val r = sealer().recover(id) as SealResult.Sealed
        assertEquals(EndReason.PROCESS_DEATH, r.manifest.end.reason)
        assertEquals(740_000, r.manifest.end.frame)
    }

    @Test fun `cancelled, empty and unopened sessions are not sealed`() {
        assertIs<SealResult.Unrecoverable>(sealer().seal(id))
        assertEquals(SealResult.Cancelled, sealer().seal(id, record(end = EventBody.End(EndReason.CANCELLED, 0, 300_000))))
        assertFalse(dir().manifest.exists())
        assertEquals(0, audio.calls)

        val other = SessionId("01JF3Z8Q4K7M2N5P8R1S3T6V9X")
        store.create(sampleOpen(sid = other.value))
        assertEquals(SealResult.NoAudio, Sealer(store, FakeAudio(emptyList()), trailOf()).seal(other))
        assertFalse(store.dir(other).manifest.exists())
    }

    @Test fun `verify fails when a chunk no longer matches, and a re-seal rebuilds the manifest`() {
        sealer().seal(id, record())
        assertTrue(sealer().verify(id))
        File(dir().audio, "0002.flac").appendText("x")
        assertFalse(sealer().verify(id))
        val r = sealer().seal(id) as SealResult.Sealed
        assertFalse(r.alreadySealed)
        assertNotNull(r.manifest)
        Schemas.assertValidPackage(dir().root)
    }

    @Test fun `files go through the cipher with their package AAD`() {
        val cipher = CountingCipher()
        val s = SessionFileStore(tmp.root, cipher)
        s.create(sampleOpen(boot = BOOT, startMonoNs = S))
        s.openEventLog(id).use { it.append(S, BOOT, EventBody.SessionStart(SID, SHIFT, Trigger.APP_BUTTON, 0, 160_000, 500)) }
        Sealer(s, audio, defaultTrail).seal(id)
        for (n in listOf("open.json", "events.jsonl", "trail.jsonl", "manifest.json")) assertEquals("fv1|$SID|$n", cipher.aads[n], n)
    }

    @Test fun `a hardened Session's manifest carries its enc block (T5_7)`() {
        enc = SessionManifest.Enc.of(kid = "k".repeat(43), wrappedDek = "BAbc")
        val r = sealer().seal(id, record()) as SealResult.Sealed
        assertEquals(enc, r.manifest.enc)
        assertEquals(enc, Schemas.assertValidPackage(dir().root).enc)
        assertTrue(sealer().verify(id))
    }

    @Test fun `a locked key stops the seal and changes nothing until an unlock (T5_7)`() {
        record().close()
        val before = dir().root.walkTopDown().filter { it.isFile }.associate { it.path to it.readBytes().toList() }
        cipher.locked = true
        assertFailsWith<KeyLockedException> { sealer().recover(id) }
        assertEquals(before, dir().root.walkTopDown().filter { it.isFile }.associate { it.path to it.readBytes().toList() })

        cipher.locked = false
        assertIs<SealResult.Sealed>(sealer().recover(id))
        cipher.locked = true
        // Sealed but unreadable now: not "no manifest", not "doesn't verify" (either would re-seal or fail it).
        assertFailsWith<KeyLockedException> { store.readManifest(id) }
        assertFailsWith<KeyLockedException> { sealer().verify(id) }
        assertFailsWith<KeyLockedException> { store.isSealed(id) }
    }
}

/** [PlaintextFileCipher] whose reads fail like a hardened key while the device is locked. */
private class LockingCipher : FileCipher by PlaintextFileCipher {
    var locked = false

    override fun openRead(f: File, aad: ByteArray): InputStream {
        if (locked) throw KeyLockedException("locked")
        return PlaintextFileCipher.openRead(f, aad)
    }

    override fun recoverTruncated(f: File, aad: ByteArray): Long {
        if (locked) throw KeyLockedException("locked")
        return PlaintextFileCipher.recoverTruncated(f, aad)
    }
}

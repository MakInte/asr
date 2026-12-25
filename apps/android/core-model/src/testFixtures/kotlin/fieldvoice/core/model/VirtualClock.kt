package fieldvoice.core.model

/**
 * A [MonoClock] that only moves when told to. [advance] moves mono and wall together, like real
 * time passing; [setWall]/[jumpWall] change only the wall clock, like the user or NITZ setting
 * the time; [reboot] resets mono and bumps the boot count.
 *
 * Use from other modules' tests with `testImplementation(testFixtures(project(":core-model")))`.
 */
class VirtualClock(
    monoNs: Long = 1_000 * MonoNanos.PER_SECOND,
    wallMs: Long = 1_765_000_000_000L,
    boot: Int = 1,
) : MonoClock {
    private var monoNs = monoNs
    private var wallMs = wallMs
    private var wallRemainderNs = 0L
    private var boot = boot

    @Synchronized override fun mono() = MonoNanos(monoNs)
    @Synchronized override fun wallMillis() = wallMs
    @Synchronized override fun bootCount() = boot

    @Synchronized fun advance(ns: Long) {
        require(ns >= 0) { "mono time cannot go back" }
        monoNs += ns
        val total = wallRemainderNs + ns
        wallMs += total / MonoNanos.PER_MS
        wallRemainderNs = total % MonoNanos.PER_MS
    }
    fun advanceMillis(ms: Long) = advance(ms * MonoNanos.PER_MS)
    fun advanceSeconds(s: Long) = advance(s * MonoNanos.PER_SECOND)

    @Synchronized fun setWall(ms: Long) { wallMs = ms }
    fun jumpWall(deltaMs: Long) = setWall(wallMillis() + deltaMs)

    @Synchronized fun reboot(monoAfterBootNs: Long = 5 * MonoNanos.PER_SECOND) {
        monoNs = monoAfterBootNs
        boot += 1
    }
}

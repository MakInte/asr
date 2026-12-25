package fieldvoice.core.model

import java.security.SecureRandom
import kotlin.random.Random
import kotlin.random.asKotlinRandom

/** ULID, generated on the phone (08 §1.2). */
@JvmInline value class SessionId(val value: String) {
    init { require(Ulid.isValid(value)) { "SessionId must be a ULID: $value" } }
    override fun toString() = value
}

/** ULID, generated on the phone. */
@JvmInline value class ShiftId(val value: String) {
    init { require(Ulid.isValid(value)) { "ShiftId must be a ULID: $value" } }
    override fun toString() = value
}

/** Server-assigned; the phone never generates one, so its format is not checked here. */
@JvmInline value class ReportId(val value: String) {
    override fun toString() = value
}

/** ULID; doubles as the Idempotency-Key of the revision upload. */
@JvmInline value class RevisionId(val value: String) {
    init { require(Ulid.isValid(value)) { "RevisionId must be a ULID: $value" } }
    override fun toString() = value
}

interface IdGenerator {
    fun session(): SessionId
    fun shift(): ShiftId
    fun revision(): RevisionId
}

/** Crockford base32 ULIDs: 48-bit Unix ms time + 80-bit randomness, 26 chars. */
object Ulid {
    /** Same as the `ulid` pattern in /schemas. */
    val PATTERN = Regex("^[0-9A-HJKMNP-TV-Z]{26}$")
    internal const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    const val MAX_TIME_MS = (1L shl 48) - 1

    /** Also rejects values over the 128-bit range (first char > '7'). */
    fun isValid(s: String): Boolean = PATTERN.matches(s) && s[0] <= '7'

    /** The ms timestamp encoded in the first 10 chars. */
    fun timeMs(s: String): Long {
        require(isValid(s)) { "not a ULID: $s" }
        return s.substring(0, 10).fold(0L) { acc, c -> (acc shl 5) or ALPHABET.indexOf(c).toLong() }
    }

    internal fun encode(timeMs: Long, randHi: Int, randLo: Long): String {
        val out = CharArray(26)
        var t = timeMs
        for (i in 9 downTo 0) { out[i] = ALPHABET[(t and 31).toInt()]; t = t ushr 5 }
        // 80 random bits = randHi (16) | randLo (64), written as 16 chars from the low end.
        var lo = randLo
        var hi = randHi.toLong()
        for (i in 25 downTo 10) {
            out[i] = ALPHABET[(lo and 31).toInt()]
            lo = (lo ushr 5) or ((hi and 31) shl 59)
            hi = hi ushr 5
        }
        return String(out)
    }
}

/**
 * ULID [IdGenerator]. Monotonic: within the same millisecond (or if the wall clock steps back)
 * the previous randomness is incremented by one, so ids sort in creation order within a process.
 * If the 80 random bits would overflow, time is advanced by 1 ms rather than failing capture.
 *
 * @param wallMillis Unix ms; on the phone this is [MonoClock.wallMillis].
 */
class UlidGenerator(
    private val wallMillis: () -> Long,
    private val random: Random = SecureRandom().asKotlinRandom(),
) : IdGenerator {
    constructor(clock: MonoClock, random: Random = SecureRandom().asKotlinRandom()) : this(clock::wallMillis, random)

    private var lastMs = -1L
    private var hi = 0          // 16 bits
    private var lo = 0L         // 64 bits

    @Synchronized fun next(): String {
        val now = wallMillis().coerceIn(0, Ulid.MAX_TIME_MS)
        if (now > lastMs) {
            lastMs = now
            hi = random.nextInt(1 shl 16)
            lo = random.nextLong()
        } else {
            lo += 1
            if (lo == 0L) {
                hi += 1
                if (hi == 1 shl 16) {
                    lastMs += 1
                    hi = random.nextInt(1 shl 16)
                    lo = random.nextLong()
                }
            }
        }
        return Ulid.encode(lastMs, hi, lo)
    }

    override fun session() = SessionId(next())
    override fun shift() = ShiftId(next())
    override fun revision() = RevisionId(next())
}

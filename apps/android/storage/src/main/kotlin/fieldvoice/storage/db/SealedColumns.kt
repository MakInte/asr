package fieldvoice.storage.db

import fieldvoice.core.security.FieldCipher
import fieldvoice.core.security.SealedFieldException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.Base64

/**
 * The content columns as stored (red team, hardened mode): a sealed value is [PREFIX] + base64url of
 * [FieldCipher.seal]'s output, in the same TEXT column the plaintext used, so nothing else in the schema
 * changes. A value without the prefix is plaintext (baseline mode, or written before hardened mode was
 * on) and is returned as is. JSON never starts with a raw control character and the draft engine never
 * writes one, so the prefix can't be mistaken for content.
 *
 * Each value's AAD names its table, row and column ([aad]), so a sealed value copied to another row or
 * column doesn't open.
 */
internal class SealedColumns(private val cipher: FieldCipher) {
    fun sealing(): Boolean = cipher.sealing()

    /** [value] sealed; one already sealed is kept as it is. */
    fun seal(value: String, aad: String): String =
        if (isSealed(value)) value else sealBytes(value.toByteArray(Charsets.UTF_8), aad)

    fun sealBytes(value: ByteArray, aad: String): String = PREFIX + B64E.encodeToString(cipher.seal(value, aad.toByteArray(Charsets.UTF_8)))

    /** The plaintext of [stored]. Throws `KeyLockedException` or [SealedFieldException]. */
    fun open(stored: String, aad: String): String =
        if (isSealed(stored)) openBytes(stored, aad).toString(Charsets.UTF_8) else stored

    fun openBytes(stored: String, aad: String): ByteArray {
        val raw = try {
            B64D.decode(stored.substring(PREFIX.length))
        } catch (e: IllegalArgumentException) {
            throw SealedFieldException("sealed value isn't base64", e)
        }
        return cipher.open(raw, aad.toByteArray(Charsets.UTF_8))
    }

    companion object {
        const val PREFIX = "\u001Ffv1f:"
        private val B64E = Base64.getUrlEncoder().withoutPadding()
        private val B64D = Base64.getUrlDecoder()

        fun isSealed(stored: String?): Boolean = stored?.startsWith(PREFIX) == true

        fun aad(table: String, row: String, column: String) = "fv1|db|$table|$row|$column"

        fun reportAad(reportId: String) = aad("report", reportId, "payloadJson")

        fun revisionAad(id: String, column: String) = aad("revision_outbox", id, column)

        fun draftAad(sessionId: String, column: String) = aad("draft_transcript", sessionId, column)

        fun checkAad(sessionId: String, column: String) = aad("submission_outbox", sessionId, column)

        /** A fix has no row id before it is inserted: its shift, boot and monotonic time name it. */
        fun trailAad(p: TrailPointEntity) = aad("trail_point", "${p.shiftId}|${p.bootCount}|${p.tMonoNs}", "fix")
    }
}

/**
 * A trail fix's position fields, as sealed into `trail_point.sealed`. Version byte, then lat, lon,
 * cumulative distance, and the six nullable accuracy and motion fields (a presence byte each).
 */
internal object TrailFix {
    fun encode(p: TrailPointEntity): ByteArray = ByteArrayOutputStream().also { b ->
        DataOutputStream(b).run {
            writeByte(1)
            writeDouble(p.lat)
            writeDouble(p.lon)
            writeDouble(p.cumDistM)
            optF(p.accM); optD(p.altM); optF(p.vAccM); optF(p.speedMps); optF(p.bearingDeg); optF(p.bearingAccDeg)
        }
    }.toByteArray()

    /** [p] (its position fields blanked) with the fields of [bytes] back in place. */
    fun decode(p: TrailPointEntity, bytes: ByteArray): TrailPointEntity = try {
        DataInputStream(ByteArrayInputStream(bytes)).run {
            if (readByte().toInt() != 1) throw SealedFieldException("unknown trail fix version")
            p.copy(
                lat = readDouble(), lon = readDouble(), cumDistM = readDouble(),
                accM = optF(), altM = optD(), vAccM = optF(), speedMps = optF(), bearingDeg = optF(), bearingAccDeg = optF(),
                sealed = null,
            )
        }
    } catch (e: IOException) {
        if (e is SealedFieldException) throw e
        throw SealedFieldException("trail fix truncated", e)
    }

    /** What stays in the plain columns of a sealed fix: no position, no motion. */
    fun blanked(p: TrailPointEntity, sealed: String) = p.copy(
        lat = 0.0, lon = 0.0, cumDistM = 0.0, accM = null, altM = null, vAccM = null, speedMps = null,
        bearingDeg = null, bearingAccDeg = null, sealed = sealed,
    )

    private fun DataOutputStream.optF(v: Float?) {
        writeBoolean(v != null)
        if (v != null) writeFloat(v)
    }

    private fun DataOutputStream.optD(v: Double?) {
        writeBoolean(v != null)
        if (v != null) writeDouble(v)
    }

    private fun DataInputStream.optF(): Float? = if (readBoolean()) readFloat() else null

    private fun DataInputStream.optD(): Double? = if (readBoolean()) readDouble() else null
}

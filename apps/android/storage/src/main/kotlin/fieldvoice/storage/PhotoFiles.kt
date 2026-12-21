package fieldvoice.storage

import fieldvoice.core.security.FileCipher
import java.io.File
import java.io.IOException

/**
 * The queued photos' images on disk (plan 14 T6.10), one encrypted file each under [dir], kept out of
 * every backup like the Sessions (no_backup). Each is sealed with [cipher] under its own key scope
 * (AAD `fv1|photo|<id>|image`); [shred] deletes the file and the key, so nothing readable is left.
 * The plaintext never touches the disk: the camera hands over the JPEG in memory.
 */
class PhotoFiles(
    private val dir: File,
    private val cipher: FileCipher,
    private val deleteKey: (String) -> Unit,
) {
    fun write(id: String, image: ByteArray) {
        require(ID.matches(id)) { "not a photo id" }
        dir.mkdirs()
        val tmp = File(dir, "$id.tmp")
        cipher.openAppend(tmp, aad(id)).use { it.write(image); it.sync() }
        if (!tmp.renameTo(file(id))) throw IOException("could not store photo $id")
    }

    fun read(id: String): ByteArray = cipher.openRead(file(id), aad(id)).use { it.readBytes() }

    fun exists(id: String): Boolean = file(id).exists()

    /** Deletes the image and its key. Safe to repeat. */
    fun shred(id: String) {
        File(dir, "$id.tmp").delete()
        val f = file(id)
        if (f.exists() && !f.delete()) throw IOException("could not delete photo $id")
        deleteKey(id)
    }

    private fun file(id: String) = File(dir, "$id.fve")

    companion object {
        private val ID = Regex("[0-9A-HJKMNP-TV-Z]{26}")

        fun aad(id: String): ByteArray = "fv1|photo|$id|image".toByteArray(Charsets.UTF_8)
    }
}

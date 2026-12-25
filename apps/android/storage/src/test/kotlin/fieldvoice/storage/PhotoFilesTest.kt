package fieldvoice.storage

import fieldvoice.core.security.PlaintextFileCipher
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PhotoFilesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val id = "01JF3Z8Q4K7M2N5P8R1S3T6V9W"

    @Test fun `a photo is written, read back, and shredded with its key`() {
        val deleted = mutableListOf<String>()
        val files = PhotoFiles(tmp.root, PlaintextFileCipher) { deleted += it }
        val image = ByteArray(5000) { (it % 251).toByte() }
        files.write(id, image)
        assertTrue(files.exists(id))
        assertContentEquals(image, files.read(id))
        assertEquals(listOf("$id.fve"), tmp.root.list()!!.toList(), "no temp file left")
        files.shred(id)
        assertFalse(files.exists(id))
        assertEquals(listOf(id), deleted)
        files.shred(id) // again: nothing to do, no error
    }

    @Test fun `the AAD names the photo scope, and only photo ids are files`() {
        assertEquals("fv1|photo|$id|image", PhotoFiles.aad(id).decodeToString())
        assertFailsWith<IllegalArgumentException> { PhotoFiles(tmp.root, PlaintextFileCipher) {}.write("../x", ByteArray(1)) }
    }
}

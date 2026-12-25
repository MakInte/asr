package fieldvoice.storage.db

import androidx.test.ext.junit.runners.AndroidJUnit4
import fieldvoice.core.security.FieldCipher
import org.junit.runner.RunWith

/** Red team: every repository behaviour holds the same with the content columns sealed (hardened mode). */
@RunWith(AndroidJUnit4::class)
class HardenedSessionRepositoryTest : SessionRepositoryTest() {
    override fun fields(): FieldCipher = TestFieldKeys().cipher()
}

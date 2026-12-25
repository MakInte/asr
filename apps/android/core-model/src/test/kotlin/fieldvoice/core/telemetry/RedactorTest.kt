package fieldvoice.core.telemetry

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RedactorTest {
    private fun scrub(s: String) = DefaultRedactor.scrub(s)

    @Test
    fun `transcript text in quoted strings and JSON input echoes is removed`() {
        val msg = "Unexpected JSON token at offset 40: Expected end of the object. JSON input: {\"text\":\"transformer down on main street\"}"
        val out = scrub(msg)
        assertFalse("transformer" in out, out)
        assertTrue(out.endsWith("JSON input: <text>"), out)
        assertEquals("bad field \"<text>\" in partial", scrub("bad field \"pole leaning near the school\" in partial"))
        // A quoted single word (a key, an enum) is not prose.
        assertEquals("missing \"trigger\"", scrub("missing \"trigger\""))
    }

    @Test
    fun `audio paths with IDs become path placeholders`() {
        val p = "/data/user/0/fieldvoice.app.fieldcrew/no_backup/fieldvoice/sessions/01JF3Z8Q4W5X6Y7Z8A9BCDEFGH/audio/chunk-0003.flac"
        assertEquals("open failed: <path> (No such file or directory)", scrub("open failed: $p (No such file or directory)"))
        assertEquals("delete <path>", scrub("delete /storage/emulated/0/Download/x.wav"))
        // One segment is not a path we care about; ratios and versions stay.
        assertEquals("parts 3/4 in /tmp", scrub("parts 3/4 in /tmp"))
    }

    @Test
    fun `bare IDs are removed`() {
        assertEquals("seal <id> failed", scrub("seal 01JF3Z8Q4W5X6Y7Z8A9BCDEFGH failed"))
        assertEquals("user <id>", scrub("user 3f2b8c1e-9a4d-4e7b-8c2a-1d2e3f4a5b6c"))
        assertEquals("illegal session transition SEALED -> RECORDING for <id>", scrub("illegal session transition SEALED -> RECORDING for 01JF3Z8Q4W5X6Y7Z8A9BCDEFGH"))
    }

    @Test
    fun `tokens are removed`() {
        val jwt = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.c2lnbmF0dXJlLWJ5dGVz"
        assertEquals("got <token>", scrub("got $jwt"))
        assertEquals("Authorization: <token> <token>", scrub("Authorization: Bearer abc.def-ghi"))
        assertEquals("DPoP <token>", scrub("DPoP abcdef123"))
        assertEquals("refresh_token=<token>&grant_type=refresh_token", scrub("refresh_token=r3fr3sh&grant_type=refresh_token"))
        assertEquals("{\"access_token\":\"<token>\",\"expires_in\":300}", scrub("{\"access_token\":\"a1b2c3\",\"expires_in\":300}"))
        assertEquals("password: <token>", scrub("password: hunter2"))
        assertEquals("key <secret>", scrub("key AbCdEfGhIjKlMnOpQrStUvWxYz0123456789+/=="))
        // HTTP status codes stay readable.
        assertEquals("HTTP 409 code=409", scrub("HTTP 409 code=409"))
    }

    @Test
    fun `URLs keep only scheme and host`() {
        assertEquals(
            "POST https://api.example.com/<redacted> -> 500",
            scrub("POST https://api.example.com/v1/sessions/01JF3Z8Q4W5X6Y7Z8A9BCDEFGH/chunks/3?sig=x -> 500"),
        )
        assertEquals("content://fieldvoice.files/<redacted>", scrub("content://fieldvoice.files/sessions/a/b"))
    }

    @Test
    fun `coordinates are removed but ordinary numbers stay`() {
        assertEquals("fix lat=<coord> lon=<coord> acc=4.5", scrub("fix lat=37.774929 lon=-122.419416 acc=4.5"))
        assertEquals("geo:<coord>,<coord>", scrub("geo:37.7749,-122.4194"))
        assertEquals("retry in 30000 ms (0.7 s), version 1.2.3, 12.5%", scrub("retry in 30000 ms (0.7 s), version 1.2.3, 12.5%"))
    }

    @Test
    fun `emails are removed`() {
        assertEquals("signed in as <email>", scrub("signed in as jane.doe@utility.example"))
    }

    @Test
    fun `plain status text is unchanged`() {
        val s = "upload hand-off to WorkManager: 3 sessions (1 waiting for sign-in)"
        assertEquals(s, scrub(s))
    }
}

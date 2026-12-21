package fieldvoice.security

/**
 * What one data key covers. A Session's files share a key, so deleting that key shreds the whole
 * package (and nothing else); a shift log has its own key. The scope is read from the file's AAD,
 * which every writer already builds (storage `SessionDir.aad`, core-audio `ChunkFiles.aad`):
 *
 * - `fv1|<session ulid>|<path>`        → `session-<ulid>`
 * - `fv1|shift|<shift ulid>|<name>`    → `shift-<ulid>`
 * - `fv1|photo|<photo ulid>|<name>`    → `photo-<ulid>` (T6.10): one key per photo, deleted once the
 *   server has it, so the queued file is shredded with its key like a Session's
 *
 * Any other AAD is rejected, so a new file type has to pick its scope on purpose.
 */
@JvmInline
value class KeyScope private constructor(val name: String) {
    override fun toString() = name

    val isSession: Boolean get() = name.startsWith("session-")

    companion object {
        private const val PREFIX = "fv1|"
        private val NAME = Regex("[0-9A-Za-z_-]{1,64}")

        fun session(id: String) = KeyScope("session-${checkName(id)}")

        fun shift(id: String) = KeyScope("shift-${checkName(id)}")

        fun photo(id: String) = KeyScope("photo-${checkName(id)}")

        fun fromAad(aad: ByteArray): KeyScope {
            val s = aad.toString(Charsets.UTF_8)
            require(s.startsWith(PREFIX)) { "AAD must start with $PREFIX" }
            val parts = s.substring(PREFIX.length).split('|')
            require(parts.size >= 2 && parts.last().isNotEmpty()) { "AAD must be fv1|<scope>|<name>" }
            return if (parts[0] == "shift") {
                require(parts.size >= 3) { "shift AAD must be fv1|shift|<id>|<name>" }
                shift(parts[1])
            } else if (parts[0] == "photo") {
                require(parts.size >= 3) { "photo AAD must be fv1|photo|<id>|<name>" }
                photo(parts[1])
            } else {
                session(parts[0])
            }
        }

        /** Names end up in file names and Keystore aliases. */
        internal fun checkName(s: String): String {
            require(NAME.matches(s)) { "bad key scope name" }
            return s
        }
    }
}

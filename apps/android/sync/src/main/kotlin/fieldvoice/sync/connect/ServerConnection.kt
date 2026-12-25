package fieldvoice.sync.connect

import fieldvoice.sync.auth.AuthConfig
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Which Birdseye appliance this phone talks to. Each utility runs its own, on its own network, so the
 * address is chosen at setup (by the device manager's managed configuration, or typed on the phone), not
 * built into the app.
 *
 * [origin] is the appliance's one public origin: Keycloak at `<origin>/auth/realms/fieldvoice`, the API at
 * `<origin>/api/v1/` (deploy/caddy-routes.caddy). [anchorSha256] is set when the appliance's certificate
 * doesn't chain to a CA Android trusts (a utility's own CA): the SHA-256 of one certificate the server
 * presents, its CA's or its own, as `openssl x509 -fingerprint -sha256` prints it (64 hex digits here).
 */
data class ServerConnection(val origin: HttpUrl, val anchorSha256: String? = null) {
    init {
        require(origin.encodedPath == "/" && origin.query == null && origin.fragment == null) { "origin has a path: $origin" }
        require(anchorSha256 == null || FINGERPRINT.matches(anchorSha256)) { "anchor is not 64 lowercase hex digits" }
    }

    val authConfig: AuthConfig get() = AuthConfig.forOrigin(origin)

    /** `host` or `host:port`, for screens. */
    val displayName: String get() = if (origin.port == HttpUrl.defaultPort(origin.scheme)) origin.host else "${origin.host}:${origin.port}"

    companion object {
        private val FINGERPRINT = Regex("[0-9a-f]{64}")
        private val LOOPBACK = setOf("localhost", "127.0.0.1", "10.0.2.2")

        /**
         * Reads what a person or a managed configuration gave: `birdseye.utility.lan`, `https://host:8443`,
         * with or without a trailing slash. HTTPS only; plain HTTP only to loopback and the emulator's host
         * alias, and only when [allowLoopbackHttp] (debug builds, `adb reverse` to the dev stack).
         * [anchor] may use colons, spaces and either case.
         */
        fun parse(address: String, anchor: String? = null, allowLoopbackHttp: Boolean = false): ServerConnection {
            val text = address.trim()
            if (text.isEmpty()) throw InvalidServerAddress("Enter the server address.")
            val withScheme = if ("://" in text) text else "https://$text"
            val url = withScheme.toHttpUrlOrNull() ?: throw InvalidServerAddress("That is not a server address.")
            if (url.username.isNotEmpty() || url.password.isNotEmpty()) throw InvalidServerAddress("Leave out the user name and password.")
            if (url.encodedPath != "/" || url.query != null || url.fragment != null) {
                throw InvalidServerAddress("Enter only the server's name, without a path.")
            }
            if (!url.isHttps && !(allowLoopbackHttp && url.host in LOOPBACK)) throw InvalidServerAddress("The address must start with https://.")
            return ServerConnection(url, anchor?.let(::fingerprint))
        }

        /** 64 hex digits, lowercase, from any common spelling of a SHA-256 fingerprint. */
        fun fingerprint(text: String): String {
            // OpenSSL prints `sha256 Fingerprint=6E:2E:…`; keep what follows the `=`.
            val hex = text.substringAfterLast('=').filterNot { it == ':' || it.isWhitespace() }.lowercase()
            if (!FINGERPRINT.matches(hex)) throw InvalidServerAddress("The certificate code must be 64 characters, 0–9 and A–F.")
            return hex
        }

        /** [hex] in groups of four, eight to a line: what the phone shows a person to compare. */
        fun grouped(hex: String): String = hex.uppercase().chunked(4).chunked(8).joinToString("\n") { it.joinToString(" ") }
    }
}

/** A server address or certificate code that can't be used; [message] is for the person who typed it. */
class InvalidServerAddress(message: String) : IllegalArgumentException(message)

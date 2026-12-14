package fieldvoice.capture.sdk.e2e

import fieldvoice.sync.auth.AuthConfig
import fieldvoice.sync.auth.BrowserResult
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * The browser half of sign-in without a browser (T4.7's scripted run): the same authorization-code +
 * PKCE request `AppAuthBrowser` sends, then the dev realm's own login pages filled in over HTTP (it asks
 * for the username, then the password), until Keycloak redirects to `fieldvoice://oauth2redirect`. The
 * code goes to the real `SignInFlow`, so the token exchange, the slot checks and the device
 * registration are the app's. One cookie jar, so the second (silent, `prompt=none`) grant rides on the
 * session the first one left, as in the Custom Tab.
 *
 * Dev realm only: it scrapes Keycloak's login form, which a production IdP may not offer at all.
 */
internal class KeycloakLogin(private val config: AuthConfig, private val username: String, private val password: String) {
    private val jar = object : CookieJar {
        private val cookies = mutableListOf<Cookie>()
        @Synchronized override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            this.cookies.removeAll { c -> cookies.any { it.name == c.name && it.domain == c.domain && it.path == c.path } }
            this.cookies += cookies
        }
        // Keycloak marks its cookies Secure; browsers treat http://localhost as a secure context and send
        // them (the dev stack is reached as localhost through adb reverse), OkHttp doesn't.
        @Synchronized override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val asSecure = if (url.host == "localhost") url.newBuilder().scheme("https").build() else url
            return cookies.filter { it.matches(asSecure) }
        }
    }
    private val http = OkHttpClient.Builder().cookieJar(jar).followRedirects(false).build()
    private val rnd = SecureRandom()

    /** What the Custom Tab would hand back for a browser step with [scope] ([silent] = `prompt=none`). */
    fun authorize(scope: String, silent: Boolean): BrowserResult {
        val verifier = b64(ByteArray(32).also(rnd::nextBytes))
        val state = b64(ByteArray(12).also(rnd::nextBytes))
        val challenge = b64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        var url = config.endpoints.authorization.newBuilder()
            .addQueryParameter("client_id", config.clientId)
            .addQueryParameter("response_type", "code")
            .addQueryParameter("redirect_uri", config.redirectUri)
            .addQueryParameter("scope", scope)
            .addQueryParameter("state", state)
            .addQueryParameter("code_challenge", challenge)
            .addQueryParameter("code_challenge_method", "S256")
            .apply { if (silent) addQueryParameter("prompt", "none") }
            .build()
        var form: FormBody? = null
        repeat(MAX_STEPS) {
            val request = Request.Builder().url(url).apply { form?.let(::post) }.build()
            http.newCall(request).execute().use { r ->
                val location = r.header("Location")
                when {
                    r.isRedirect && location != null && location.startsWith(config.redirectUri) ->
                        return redirect(location, state, verifier)
                    r.isRedirect && location != null -> {
                        url = url.resolve(location) ?: error("bad redirect $location")
                        form = null
                    }
                    r.code == 200 -> {
                        val html = r.body.string()
                        val (action, fields) = loginForm(html) ?: error("no login form at $url (HTTP 200)")
                        url = url.resolve(action) ?: error("bad form action $action")
                        form = FormBody.Builder().apply {
                            fields.filterKeys { it != "username" && it != "password" }.forEach { (k, v) -> add(k, v) }
                            if ("username" in fields) add("username", username)
                            if ("password" in fields) add("password", password)
                        }.build()
                    }
                    else -> error("HTTP ${r.code} at $url")
                }
            }
        }
        error("no redirect to ${config.redirectUri} after $MAX_STEPS steps")
    }

    private fun redirect(location: String, state: String, verifier: String): BrowserResult {
        // fieldvoice://oauth2redirect/?state=…&code=…: read the query as if it were an http URL.
        val q = ("http://x/?" + location.substringAfter('?', "")).toHttpUrl()
        check(q.queryParameter("state") == state) { "state mismatch" }
        q.queryParameter("error")?.let { return BrowserResult.Error(it, q.queryParameter("error_description")) }
        val code = q.queryParameter("code") ?: return BrowserResult.Error("no_code")
        return BrowserResult.Code(code, verifier, config.redirectUri)
    }

    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    companion object {
        private const val MAX_STEPS = 8

        /** The page's first form: its action (HTML entities undone) and its inputs' names with their values. */
        fun loginForm(html: String): Pair<String, Map<String, String>>? {
            val form = Regex("""<form\b[^>]*\baction="([^"]*)"[^>]*>(.*?)</form>""", RegexOption.DOT_MATCHES_ALL).find(html) ?: return null
            val inputs = Regex("""<input\b[^>]*>""").findAll(form.groupValues[2]).mapNotNull { m ->
                val tag = m.value
                val name = Regex("""\bname="([^"]*)"""").find(tag)?.groupValues?.get(1) ?: return@mapNotNull null
                name to unescape(Regex("""\bvalue="([^"]*)"""").find(tag)?.groupValues?.get(1).orEmpty())
            }.toMap()
            return unescape(form.groupValues[1]) to inputs
        }

        private fun unescape(s: String) = s.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">")
    }
}

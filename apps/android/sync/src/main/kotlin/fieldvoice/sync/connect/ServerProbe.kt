package fieldvoice.sync.connect

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLException
import javax.net.ssl.X509TrustManager

sealed interface ProbeResult {
    /** A Birdseye appliance answered at this origin over a trusted connection. */
    data object Reachable : ProbeResult

    /**
     * TLS failed because nothing trusts the server's certificate and no pin was given. [sha256] is the
     * last certificate the server sent (its CA's, or its own when it sends one): what a person compares
     * with the setup sheet before the phone pins it.
     */
    data class UnknownCertificate(val sha256: String, val subject: String) : ProbeResult

    /** A pin was given and the server's chain doesn't reach it: another server, or the CA changed. */
    data class PinMismatch(val presentedSha256: String?) : ProbeResult

    /** Something answered, but not a Birdseye realm at the expected issuer. */
    data class NotAppliance(val detail: String) : ProbeResult

    data class Unreachable(val detail: String) : ProbeResult
}

/**
 * Checks a [ServerConnection] before the phone keeps it: fetches the realm's OpenID configuration (no
 * credential needed) and compares its `issuer`. Blocking; call off the main thread.
 */
class ServerProbe(private val base: OkHttpClient, private val platform: X509TrustManager = ServerTrust.platform()) {
    fun probe(connection: ServerConnection): ProbeResult {
        val recorder = RecordingTrustManager(ServerTrust.trustManager(connection.anchorSha256, platform))
        val client = ServerTrust.apply(base.newBuilder().followRedirects(false).followSslRedirects(false), recorder).build()
        val issuer = connection.authConfig.issuer
        val url = issuer.newBuilder().addPathSegments(".well-known/openid-configuration").build()
        return try {
            client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                if (r.code != 200) return ProbeResult.NotAppliance("HTTP ${r.code} from ${url.encodedPath}")
                val said = runCatching {
                    Json.parseToJsonElement(r.body.string()).jsonObject["issuer"]?.jsonPrimitive?.content
                }.getOrNull()
                if (said == issuer.toString()) ProbeResult.Reachable else ProbeResult.NotAppliance("issuer is $said, expected $issuer")
            }
        } catch (e: SSLException) {
            val top = recorder.chain?.lastOrNull()
            when {
                top == null -> ProbeResult.Unreachable(e.message ?: "TLS failed")
                connection.anchorSha256 != null -> ProbeResult.PinMismatch(ServerTrust.sha256(top))
                else -> ProbeResult.UnknownCertificate(ServerTrust.sha256(top), top.subjectX500Principal.name)
            }
        } catch (e: IOException) {
            ProbeResult.Unreachable(e.message ?: e.javaClass.simpleName)
        }
    }
}

/** Remembers the chain the server sent, so a refused one can be shown. */
private class RecordingTrustManager(private val inner: X509TrustManager) : X509TrustManager by inner {
    @Volatile var chain: Array<X509Certificate>? = null

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        this.chain = chain
        inner.checkServerTrusted(chain, authType)
    }
}

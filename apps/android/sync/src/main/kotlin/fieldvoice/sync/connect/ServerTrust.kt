package fieldvoice.sync.connect

import okhttp3.OkHttpClient
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertPathValidator
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * TLS trust for the appliance. A utility often signs its servers' certificates with its own CA, which
 * Android doesn't trust; device managers install such CAs as *user* CAs, which this app refuses on purpose
 * (network_security_config, SEC-21). So the phone trusts what Android trusts and, in addition, the one
 * certificate pinned in its [ServerConnection]: a chain is accepted when it reaches a certificate whose
 * SHA-256 is the pin and the certificates below it verify up to it (signatures, validity dates, CA flags;
 * no revocation, which would need the CA's servers). OkHttp still checks the host name.
 *
 * The pin replaces nothing: a publicly trusted certificate on the appliance works without one.
 */
object ServerTrust {
    fun platform(): X509TrustManager {
        val f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        f.init(null as KeyStore?)
        return f.trustManagers.filterIsInstance<X509TrustManager>().single()
    }

    fun trustManager(anchorSha256: String?, platform: X509TrustManager = platform()): X509TrustManager =
        if (anchorSha256 == null) platform else PinnedAnchorTrustManager(platform, anchorSha256)

    /** [builder] trusting the platform's CAs and [connection]'s pinned certificate. */
    fun apply(builder: OkHttpClient.Builder, connection: ServerConnection, platform: X509TrustManager = platform()): OkHttpClient.Builder {
        if (connection.anchorSha256 == null) return builder
        return apply(builder, trustManager(connection.anchorSha256, platform))
    }

    fun apply(builder: OkHttpClient.Builder, tm: X509TrustManager): OkHttpClient.Builder {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(tm), null)
        return builder.sslSocketFactory(ctx.socketFactory, tm)
    }

    fun sha256(cert: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }
}

class PinnedAnchorTrustManager(private val platform: X509TrustManager, private val pin: String) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val platformError = try {
            platform.checkServerTrusted(chain, authType)
            return
        } catch (e: CertificateException) {
            e
        }
        val at = chain.indexOfFirst { ServerTrust.sha256(it) == pin }
        if (at < 0) throw CertificateException("the server's certificate is not trusted and none it sent matches the pinned one", platformError)
        try {
            if (at == 0) {
                chain[0].checkValidity() // the pinned certificate is the server's own
                return
            }
            val path = CertificateFactory.getInstance("X.509").generateCertPath(chain.take(at))
            val params = PKIXParameters(setOf(TrustAnchor(chain[at], null))).apply { isRevocationEnabled = false }
            CertPathValidator.getInstance("PKIX").validate(path, params)
        } catch (e: GeneralSecurityException) {
            throw CertificateException("the chain doesn't verify up to the pinned certificate", e)
        }
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
        throw CertificateException("client certificates are not accepted")

    override fun getAcceptedIssuers(): Array<X509Certificate> = platform.acceptedIssuers
}

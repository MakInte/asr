package fieldvoice.sync.connect

import mockwebserver3.MockWebServer
import java.net.InetAddress
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** The synthetic certificates in src/test/resources/tls (README there). */
object TlsFixtures {
    private fun resource(name: String) = TlsFixtures::class.java.getResourceAsStream("/tls/$name") ?: error("no fixture $name")

    fun cert(name: String): X509Certificate =
        resource(name).use { CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate }

    val root get() = ServerTrust.sha256(cert("root.pem"))
    val leaf get() = ServerTrust.sha256(cert("leaf.pem"))
    val otherRoot get() = ServerTrust.sha256(cert("other-root.pem"))

    /** A started HTTPS server presenting `server.p12` (leaf + root) or `server-leaf-only.p12`. */
    fun httpsServer(p12: String = "server.p12"): MockWebServer {
        val ks = KeyStore.getInstance("PKCS12").apply { resource(p12).use { load(it, "test".toCharArray()) } }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, "test".toCharArray()) }
        val ctx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        return MockWebServer().apply {
            useHttps(ctx.socketFactory)
            start(InetAddress.getByName("127.0.0.1"), 0) // one address: a refused handshake isn't retried on ::1
        }
    }
}

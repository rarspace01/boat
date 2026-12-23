package boat.core

import boat.expectedErrors
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** [HttpHelper.getPageResponse], the failures of the page methods and the fallback for sites with a self-signed certificate. */
internal class HttpHelperResponseTest {

    private lateinit var server: HttpServer
    private val helper = HttpHelper().apply { allowPrivateAddresses = { true } }

    private fun url(path: String) = "http://127.0.0.1:${server.address.port}$path"

    private fun respond(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
        exchange.close()
    }

    @BeforeEach
    fun startServer() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            when (exchange.requestURI.path) {
                "/ok" -> respond(exchange, 200, "hello")
                "/limited" -> {
                    exchange.responseHeaders.add("Retry-After", " 42 ")
                    respond(exchange, 429, "slow down")
                }
                "/limited-at" -> {
                    exchange.responseHeaders.add("Retry-After", "Wed, 21 Oct 2026 07:28:00 GMT")
                    respond(exchange, 429, "slow down")
                }
                else -> respond(exchange, 404, "nothing here")
            }
        }
        server.start()
    }

    @AfterEach
    fun stopServer() {
        server.stop(0)
    }

    private fun closedPort(): Int = ServerSocket(0).use { it.localPort }

    @Test
    fun shouldTellTheStatusAndThePage() {
        val response = helper.getPageResponse(url("/ok"))

        assertThat(response.status).isEqualTo(200)
        assertThat(response.page).isEqualTo("hello")
        assertThat(response.retryAfterSeconds).isNull()
    }

    @Test
    fun shouldTellHowLongToWaitAfterARateLimit() {
        val response = helper.getPageResponse(url("/limited"))

        assertThat(response.status).isEqualTo(429)
        assertThat(response.page).isEmpty()
        assertThat(response.errorPage).isEqualTo("slow down")
        assertThat(response.retryAfterSeconds).isEqualTo(42)
        assertThat(helper.getPageResponse(url("/limited-at")).retryAfterSeconds).isNull()
    }

    @Test
    fun shouldTellNoStatusWithoutAnAnswer() {
        val errors = expectedErrors(HttpHelper::class.java) {
            val response = helper.getPageResponse("http://127.0.0.1:${closedPort()}/ok?apikey=secret123")
            assertThat(response.status).isZero()
            assertThat(response.page).isEmpty()
        }

        assertThat(errors).isNotEmpty()
        assertThat(errors.map { it.formattedMessage }).noneMatch { it.contains("secret123") }
    }

    @Test
    fun shouldRefuseLocalAddressesUnlessAllowed() {
        val strict = HttpHelper().apply { allowPrivateAddresses = { false } }

        val errors = expectedErrors(HttpHelper::class.java) {
            assertThat(strict.getPageResponse(url("/ok")).status).isZero()
            assertThat(strict.getPage(url("/ok"))).isEmpty()
        }

        assertThat(errors.map { it.formattedMessage }).allMatch { it.contains("not a public address") }
    }

    @Test
    fun shouldStopWhenInterrupted() {
        Thread.currentThread().interrupt()
        try {
            assertThat(helper.getPage(url("/ok"))).isEmpty()
            assertThat(Thread.currentThread().isInterrupted).isTrue
            assertThat(helper.getPageResponse(url("/ok")).status).isZero()
            assertThat(Thread.currentThread().isInterrupted).isTrue
            assertThrows(IOException::class.java) { helper.getBinary(url("/ok")) }
            assertThat(Thread.currentThread().isInterrupted).isTrue
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun shouldFallBackToUnverifiedTlsForASiteWithASelfSignedCertificate() {
        val https = startHttpsServer()
        try {
            val siteUrl = "https://127.0.0.1:${https.address.port}/ok"

            val errors = expectedErrors(HttpHelper::class.java) {
                assertThat(helper.getPage(siteUrl)).isEqualTo("secure hello")
            }

            assertThat(errors.map { it.formattedMessage }).anyMatch { it.startsWith("TLS verification failed for [127.0.0.1], retrying") }
        } finally {
            https.stop(0)
        }
    }

    @Test
    fun shouldNotFallBackToUnverifiedTlsForUrlsWithAnApiKey() {
        val https = startHttpsServer()
        try {
            val errors = expectedErrors(HttpHelper::class.java) {
                assertThat(helper.getPage("https://127.0.0.1:${https.address.port}/ok?api_key=secret123")).isEmpty()
            }

            assertThat(errors.map { it.formattedMessage }).anyMatch { it.startsWith("TLS verification failed for [127.0.0.1]:") }
        } finally {
            https.stop(0)
        }
    }

    @Test
    fun shouldGiveNothingIfTheUnverifiedRetryFailsToo() {
        val https = startHttpsServer { exchange -> exchange.close() }
        try {
            val errors = expectedErrors(HttpHelper::class.java) {
                assertThat(helper.getPage("https://127.0.0.1:${https.address.port}/broken")).isEmpty()
            }

            assertThat(errors).hasSizeGreaterThanOrEqualTo(2)
        } finally {
            https.stop(0)
        }
    }

    private fun startHttpsServer(handler: (HttpExchange) -> Unit = { respond(it, 200, "secure hello") }): HttpsServer {
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(selfSignedContext)
        server.createContext("/") { handler(it) }
        server.start()
        return server
    }

    companion object {
        private val keyDir: File = Files.createTempDirectory("boat-tls").toFile()
        private const val PASSWORD = "changeit"
        private lateinit var selfSignedContext: SSLContext

        /** A certificate for 127.0.0.1 nobody trusts, made with the keytool of the JDK which runs the tests. */
        @JvmStatic
        @BeforeAll
        fun createCertificate() {
            val keyStore = File(keyDir, "self-signed.p12")
            val keytool = File(System.getProperty("java.home"), "bin/keytool").path
            val process = ProcessBuilder(
                keytool, "-genkeypair", "-alias", "test", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                "-dname", "CN=127.0.0.1", "-ext", "SAN=ip:127.0.0.1", "-storetype", "PKCS12",
                "-keystore", keyStore.path, "-storepass", PASSWORD, "-keypass", PASSWORD,
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { "keytool failed: $output" }
            val store = KeyStore.getInstance("PKCS12").apply { keyStore.inputStream().use { load(it, PASSWORD.toCharArray()) } }
            val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                .apply { init(store, PASSWORD.toCharArray()) }.keyManagers
            selfSignedContext = SSLContext.getInstance("TLS").apply { init(keyManagers, null, null) }
        }

        @JvmStatic
        @AfterAll
        fun deleteCertificate() {
            keyDir.deleteRecursively()
        }
    }
}

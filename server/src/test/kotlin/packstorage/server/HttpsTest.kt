package packstorage.server

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.ssl.SslBundle
import org.springframework.boot.ssl.SslStoreBundle
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ApplicationContextException
import org.springframework.core.NestedExceptionUtils

class HttpsTest {
    @TempDir lateinit var directory: Path

    @Test fun `server refuses a non-loopback HTTP listener`() {
        val error = assertThrows(ApplicationContextException::class.java) {
            start("--server.address=0.0.0.0").close()
        }
        assertEquals(
            "Configure server.ssl to accept connections on a non-loopback address",
            NestedExceptionUtils.getMostSpecificCause(error).message,
        )
    }

    @Test fun `HTTPS accepts a bearer token over a verified connection`() {
        val keyStore = createTestKeyStore()
        val trusted = KeyStore.getInstance(keyStore.toFile(), STORE_PASSWORD.toCharArray())
        val ssl = SslBundle.of(SslStoreBundle.of(null, null, trusted)).createSslContext()
        start(
            "--server.address=127.0.0.1",
            "--server.ssl.key-store=${keyStore.toUri()}",
            "--server.ssl.key-store-password=$STORE_PASSWORD",
        ).use { context ->
            val port = context.webServer.port
            val uri = URI.create("https://127.0.0.1:$port/v1/blocks/0?key=tls")
            val request = HttpRequest.newBuilder(uri).header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofString("payload"))
            HttpClient.newBuilder().sslContext(ssl).build().use { client ->
                assertEquals(401, client.send(request.build(), BodyHandlers.discarding()).statusCode())
                request.header("Authorization", "Bearer test-token")
                assertEquals(201, client.send(request.build(), BodyHandlers.discarding()).statusCode())
            }
        }
    }

    private fun start(vararg options: String): ServletWebServerApplicationContext {
        val token = Files.writeString(directory.resolve("token"), "test-token\n")
        return SpringApplicationBuilder(Server::class.java).run(
            "--server.port=0", "--packstorage.directory=$directory", "--packstorage.auth.token-file=$token", *options,
        ) as ServletWebServerApplicationContext
    }

    private fun createTestKeyStore(): Path {
        val path = directory.resolve("test.p12")
        val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool")
        val process = ProcessBuilder(
            keytool.toString(), "-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1",
            "-storetype", "PKCS12", "-keystore", path.toString(), "-storepass", STORE_PASSWORD,
            "-dname", "CN=localhost", "-ext", "SAN=IP:127.0.0.1", "-validity", "1", "-noprompt",
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, process.waitFor(), output)
        return path
    }

    private companion object {
        const val STORE_PASSWORD = "test-keystore-password"
    }
}

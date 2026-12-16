package packstorage.server

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.AbstractConfigurableWebServerFactory
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ApplicationContextException
import org.springframework.core.NestedExceptionUtils
import packstorage.BlockStore
import packstorage.MissingBlock

class ServerTest {
    @TempDir lateinit var directory: Path

    @Test fun `configured retention expires blocks while the application runs`() {
        SpringApplicationBuilder(Server::class.java).run(
            "--spring.main.web-application-type=none",
            "--packstorage.directory=$directory",
            "--packstorage.retention.max-age=PT0.2S",
            "--packstorage.retention.interval=PT0.05S",
        ).use { context ->
            val store = context.getBean(BlockStore::class.java)
            store.append("ttl", 0, byteArrayOf(1))
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                try {
                    store.read("ttl", 0)
                } catch (_: MissingBlock) {
                    break
                }
                Thread.sleep(25)
            }
            assertThrows(MissingBlock::class.java) { store.read("ttl", 0) }
        }
    }

    @Test fun `standalone server authenticates block reads writes and deletions`() {
        val tokenFile = Files.writeString(directory.resolve("token"), "test-token\n")
        val arguments = arrayOf(
            "--server.port=0", "--packstorage.directory=$directory", "--packstorage.auth.token-file=$tokenFile",
        )
        SpringApplicationBuilder(Server::class.java).run(*arguments).use { context ->
            assertEquals(0, context.getBeansOfType(Retention::class.java).size)
            val factory = context.getBean(AbstractConfigurableWebServerFactory::class.java)
            assertTrue(factory.address.isLoopbackAddress)
            val port = (context as ServletWebServerApplicationContext).webServer.port
            Files.delete(tokenFile)
            HttpClient.newHttpClient().use { verifyBlockAccess(it, port) }
        }
    }

    @Test fun `HTTP server requires a readable file with a single token at startup`() {
        fun startupFailure(vararg options: String): Throwable {
            val failure = assertThrows(ApplicationContextException::class.java) {
                SpringApplicationBuilder(Server::class.java).run(
                    "--server.address=127.0.0.1", "--server.port=0", "--packstorage.directory=$directory", *options,
                ).close()
            }
            return NestedExceptionUtils.getMostSpecificCause(failure)
        }
        assertEquals("packstorage.auth.token-file must specify a file", startupFailure().message)
        val file = directory.resolve("token")
        val option = "--packstorage.auth.token-file=$file"
        assertInstanceOf(NoSuchFileException::class.java, startupFailure(option))
        for (invalid in listOf("", "   \n", "first\nsecond")) {
            Files.writeString(file, invalid)
            val failure = startupFailure(option)
            assertEquals("packstorage.auth.token-file must contain a single Bearer token", failure.message)
        }
    }

    private fun verifyBlockAccess(client: HttpClient, port: Int) {
        val blocks = "http://localhost:$port/v1/blocks"
        val block = URI.create("$blocks/0?key=a%2Fb")
        val wholeKey = URI.create("$blocks?key=a%2Fb&all=true")
        val bytes = byteArrayOf(-1, 0, 13)
        val upload = HttpRequest.newBuilder(block).header("Content-Type", "application/octet-stream")
            .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
        val read = HttpRequest.newBuilder(block).GET()
        val delete = HttpRequest.newBuilder(wholeKey).DELETE()
        fun send(request: HttpRequest.Builder) = client.send(request.build(), BodyHandlers.ofByteArray())

        for (request in listOf(upload, read, delete)) {
            for (header in listOf(null, "Bearer wrong-token")) {
                val attempt = request.copy()
                if (header != null) attempt.header("Authorization", header)
                val denied = send(attempt)
                assertEquals(401, denied.statusCode())
                assertEquals("Bearer", denied.headers().firstValue("WWW-Authenticate").orElseThrow())
            }
        }
        fun authenticated(request: HttpRequest.Builder) =
            send(request.copy().header("Authorization", "Bearer test-token"))
        assertEquals(201, authenticated(upload).statusCode())
        assertEquals(401, send(delete).statusCode())
        val response = authenticated(read)
        assertEquals(200, response.statusCode())
        assertArrayEquals(bytes, response.body())
        assertEquals(200, authenticated(delete).statusCode())
        assertEquals(404, authenticated(read).statusCode())
    }
}

package packstorage.server

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext
import packstorage.BlockStore
import packstorage.MissingBlock
import org.junit.jupiter.api.Assertions.assertThrows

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

    @Test fun `standalone server accepts and serves an opaque payload over HTTP`() {
        val arguments = arrayOf("--server.address=127.0.0.1", "--server.port=0", "--packstorage.directory=$directory")
        SpringApplicationBuilder(Server::class.java).run(*arguments).use { context ->
            assertEquals(0, context.getBeansOfType(Retention::class.java).size)
            val port = (context as ServletWebServerApplicationContext).webServer.port
            val uri = URI.create("http://127.0.0.1:$port/v1/blocks/0?key=a%2Fb")
            val bytes = byteArrayOf(-1, 0, 13)
            val upload = HttpRequest.newBuilder(uri).header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build()
            HttpClient.newHttpClient().use { client ->
                assertEquals(201, client.send(upload, BodyHandlers.discarding()).statusCode())
                val response = client.send(HttpRequest.newBuilder(uri).build(), BodyHandlers.ofByteArray())
                assertEquals(200, response.statusCode())
                assertArrayEquals(bytes, response.body())
            }
        }
    }
}

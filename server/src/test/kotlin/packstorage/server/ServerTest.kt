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

class ServerTest {
    @TempDir lateinit var directory: Path

    @Test fun `standalone server accepts and serves an opaque payload over HTTP`() {
        val arguments = arrayOf("--server.address=127.0.0.1", "--server.port=0", "--packstorage.directory=$directory")
        SpringApplicationBuilder(Server::class.java).run(*arguments).use { context ->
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

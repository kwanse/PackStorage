package packstorage.server

import java.nio.ByteBuffer
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset.UTC
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import packstorage.BlockStore

class BlocksTest {
    @TempDir lateinit var root: Path

    @Test fun `HTTP deletion requires a selector and supports block range time and whole key`() {
        val now = Instant.parse("2026-12-01T00:00:00Z")
        BlockStore(root, clock = Clock.fixed(now, UTC)).use { store ->
            val mvc = MockMvcBuilders.standaloneSetup(Blocks(store, 16)).build()
            for (i in 0L..4L) store.append("k", i, byteArrayOf(i.toByte()))
            store.append("other", 0, byteArrayOf())
            fun request(vararg params: Pair<String, String>) =
                mvc.perform(delete("/v1/blocks").param("key", "k").also { builder ->
                    params.forEach { (name, value) -> builder.param(name, value) }
                }).andReturn().response
            assertEquals(400, request().status)
            assertEquals(400, request("all" to "true", "first" to "0").status)
            repeat(2) {
                assertEquals(204, mvc.perform(delete("/v1/blocks/0").param("key", "k")).andReturn().response.status)
            }
            assertEquals("2", request("first" to "1", "count" to "2").contentAsString)
            assertEquals(400, request("before" to "invalid").status)
            assertEquals("0", request("before" to now.toString()).contentAsString)
            val timed = request("from" to now.toString(), "before" to now.plusMillis(1).toString())
            assertEquals("2", timed.contentAsString)
            store.append("k", 5, byteArrayOf(1))
            assertEquals("1", request("all" to "true").contentAsString)
            assertArrayEquals(byteArrayOf(), store.read("other", 0))
            assertEquals(404, mvc.perform(get("/v1/blocks/5").param("key", "k")).andReturn().response.status)
        }
    }

    @Test fun `binary HTTP predicts retries and returns original bytes and range boundaries`() {
        BlockStore(root).use { store ->
            val mvc = MockMvcBuilders.standaloneSetup(Blocks(store, 16)).build()
            val key = "opaque/임의의 키"
            fun putBlock(number: Int, bytes: ByteArray) = mvc.perform(
                put("/v1/blocks/$number").param("key", key).contentType("application/octet-stream").content(bytes)
            ).andReturn().response.status
            val original = byteArrayOf(-1, 3, 0)
            assertEquals(201, putBlock(0, original))
            assertEquals(204, putBlock(0, original))
            assertEquals(409, putBlock(0, byteArrayOf(4)))
            assertEquals(409, putBlock(2, original))
            assertEquals(413, putBlock(1, ByteArray(17)))
            assertEquals(201, putBlock(1, byteArrayOf()))
            assertEquals(201, putBlock(2, byteArrayOf(7)))
            val single = mvc.perform(get("/v1/blocks/0").param("key", key)).andReturn().response
            assertArrayEquals(original, single.contentAsByteArray)
            val range = mvc.perform(get("/v1/blocks").param("key", key)
                .param("first", "0").param("count", "3")).andReturn().response
            assertEquals(200, range.status)
            val expected = ByteBuffer.allocate(16).putInt(3).putInt(0).putInt(1).put(original).put(7)
            assertArrayEquals(expected.array(), range.contentAsByteArray)
            assertEquals(404, mvc.perform(get("/v1/blocks/3").param("key", key)).andReturn().response.status)
            assertEquals(400, mvc.perform(get("/v1/blocks/-1").param("key", key)).andReturn().response.status)
        }
    }
}

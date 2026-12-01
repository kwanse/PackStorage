package packstorage.server

import java.nio.ByteBuffer
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import packstorage.BlockStore

class BlocksTest {
    @TempDir lateinit var root: Path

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

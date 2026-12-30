package packstorage.server

import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import packstorage.BlockStore

class RingServerTest {
    @TempDir lateinit var directory: Path

    @Test fun `external YAML applies per key limits without changing the binary HTTP contract`() {
        val configuration = Files.writeString(directory.resolve("rings.yml"), """
            packstorage:
              ring:
                max-total-bytes: 9
                min-free-bytes: 0
                defaults:
                  capacity-bytes: 5
                  max-blocks: 2
                  reserve-percent: 20
                  preallocate: true
                  overflow: REJECT
                keys:
                  - name: "candles/BTCUSDT"
                  - name: "다른/키"
                    capacity-bytes: 4
                    max-blocks: 1
                    overflow: EVICT_OLDEST
                    preallocate: false
        """.trimIndent())
        SpringApplicationBuilder(Server::class.java).run(
            "--spring.main.web-application-type=none",
            "--spring.config.additional-location=${configuration.toUri()}",
            "--packstorage.directory=$directory",
        ).use { context ->
            val store = context.getBean(BlockStore::class.java)
            val mvc = MockMvcBuilders.standaloneSetup(context.getBean(Blocks::class.java)).build()
            val key = "candles/BTCUSDT"
            val other = "다른/키"
            fun upload(name: String, number: Int, value: String) = mvc.perform(
                put("/v1/blocks/$number").param("key", name).param("capacityBytes", "100000")
                    .contentType("application/octet-stream").content(value.toByteArray())
            ).andReturn().response.status

            assertEquals(403, upload("unlisted", 0, "a"))
            assertEquals(201, upload(key, 0, "abc"))
            assertEquals(204, upload(key, 0, "abc"))
            assertEquals(409, upload(key, 0, "z"))
            assertEquals(507, upload(key, 1, "xyz"))
            assertEquals(201, upload(key, 1, "de"))
            assertEquals(507, upload(key, 2, ""))
            assertEquals(204, mvc.perform(delete("/v1/blocks/0").param("key", key)).andReturn().response.status)
            assertEquals(201, upload(key, 2, "fgh"))
            val range = mvc.perform(get("/v1/blocks").param("key", key)
                .param("first", "1").param("count", "2")).andReturn().response
            assertEquals(200, range.status)
            val expected = ByteBuffer.allocate(13).putInt(2).putInt(3).put("defgh".toByteArray())
            assertArrayEquals(expected.array(), range.contentAsByteArray)
            assertEquals(507, upload(other, 0, "12345"))
            assertEquals(201, upload(other, 0, "1"))
            assertEquals(201, upload(other, 1, "2"))
            assertEquals(404, mvc.perform(get("/v1/blocks/0").param("key", other)).andReturn().response.status)
            assertArrayEquals("de".toByteArray(), store.read(key, 1))
        }
    }

    @Test fun `invalid registration and budgets fail before any allocation`() {
        val properties = RingProperties()
        val entry = RingProperties.Registration().apply { name = "same" }
        properties.keys = listOf(entry, entry)
        assertThrows(IllegalArgumentException::class.java) { properties.policy() }
        properties.keys = listOf(entry)
        properties.maxTotalBytes = 1000
        assertThrows(IllegalArgumentException::class.java) { properties.policy() }
        properties.maxTotalBytes = Long.MAX_VALUE
        properties.defaults.reservePercent = 100
        assertThrows(IllegalArgumentException::class.java) { properties.policy() }
    }
}

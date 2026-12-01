package packstorage

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset.UTC
import java.util.BitSet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class BlockDeletionTest {
    @TempDir lateinit var root: Path
    private val bytes = byteArrayOf(0, -1, 42)
    private val t0 = Instant.parse("2026-12-01T00:00:00Z")

    @Test fun `delete invalidates reads and retries preserve the published sequence`() {
        BlockStore(root).use { store ->
            assertEquals(0L, store.delete("unknown", 99))
            repeat(3) { store.append("a", it.toLong(), bytes) }
            store.append("b", 0, bytes)
            val old = store.readRange("a", 0, 2)
            assertEquals(1L, store.delete("a", 1))
            assertEquals(0L, store.delete("a", 1))
            val output = ByteArrayOutputStream()
            assertThrows(MissingBlock::class.java) { old.writeTo(output) { output.write(1) } }
            assertEquals(0, output.size())
            assertThrows(MissingBlock::class.java) { store.readRange("a", 1, 2) }
            assertThrows(BlockConflict::class.java) { store.append("a", 1, bytes) }
            assertArrayEquals(bytes, store.read("a", 2))
        }
        BlockStore(root).use { store ->
            assertThrows(MissingBlock::class.java) { store.read("a", 1) }
            assertEquals(2L, store.deleteAll("a"))
            assertArrayEquals(bytes, store.read("b", 0))
            assertTrue(store.append("a", 3, bytes))
            assertArrayEquals(bytes, store.read("a", 3))
        }
    }

    @Test fun `a sealed mapped segment is reclaimed and a crossing deletion keeps the tail addressable`() {
        BlockStore(root).use { it.append("k", 0, bytes) }
        val pack = file("0.pack")
        val index = ByteBuffer.allocate(BLOCKS_PER_SEGMENT * 16)
        repeat(BLOCKS_PER_SEGMENT) { index.putLong(bytes.size.toLong()).putLong(bytes.size.toLong().inv()) }
        Files.write(pack.resolveSibling("0.idx"), index.array())
        BlockStore(root, SealedReadMode.MMAP).use { store ->
            store.append("k", BLOCKS_PER_SEGMENT.toLong(), bytes)
            assertArrayEquals(bytes, store.read("k", 0))
            assertEquals(2L, store.delete("k", BLOCKS_PER_SEGMENT - 1L, 2))
            assertEquals(0L, Files.size(pack.resolveSibling("1.pack")))
            assertEquals(BLOCKS_PER_SEGMENT - 1L, store.deleteAll("k"))
            assertEquals(0L, Files.size(pack))
        }
        BlockStore(root).use { store ->
            assertThrows(MissingBlock::class.java) { store.read("k", 0) }
            assertThrows(MissingBlock::class.java) { store.read("k", BLOCKS_PER_SEGMENT.toLong()) }
            assertTrue(store.append("k", BLOCKS_PER_SEGMENT + 1L, bytes))
        }
    }

    @Test fun `stored time is immutable on retries and interval bounds are exact`() {
        at(t0).use { it.append("k", 0, bytes) }
        at(t0.plusSeconds(1)).use { it.append("k", 1, bytes) }
        at(t0.plusSeconds(2)).use { store ->
            store.append("k", 2, bytes)
            assertFalse(store.append("k", 0, bytes))
            assertEquals(1L, store.deleteByStoredTime("k", t0.plusSeconds(2), t0.plusSeconds(1)))
            assertArrayEquals(bytes, store.read("k", 0))
            assertArrayEquals(bytes, store.read("k", 2))
            assertThrows(MissingBlock::class.java) { store.read("k", 1) }
            assertEquals(1L, store.deleteByStoredTime("k", t0.plusMillis(1)))
            assertThrows(IllegalArgumentException::class.java) { store.deleteByStoredTime("k", t0, t0) }
        }
    }

    @Test fun `retention sweeps unopened keys and preserves legacy blocks of unknown age`() {
        at(t0).use { it.append("legacy", 0, bytes) }
        Files.delete(file("0.time"))
        at(t0).use { store ->
            store.append("legacy", 1, bytes)
            store.append("old", 0, bytes)
        }
        at(t0.plusSeconds(5)).use { it.append("cutoff", 0, bytes) }
        at(t0.plusSeconds(10)).use { store ->
            assertEquals(2L, store.expireOlderThan(Duration.ofSeconds(5)))
            assertEquals(0L, store.expireOlderThan(Duration.ofSeconds(5)))
            assertArrayEquals(bytes, store.read("legacy", 0))
            assertArrayEquals(bytes, store.read("cutoff", 0))
            assertThrows(MissingBlock::class.java) { store.read("old", 0) }
            assertThrows(IllegalArgumentException::class.java) { store.expireOlderThan(Duration.ZERO) }
        }
    }

    @Test fun `recovery completes each interrupted stage of segment reclamation`() {
        for (stage in 0..2) {
            val directory = root.resolve("stage-$stage")
            BlockStore(directory).use { store -> repeat(2) { store.append("k", it.toLong(), bytes) } }
            val pack = Files.walk(directory).use { paths ->
                paths.filter { it.fileName.toString() == "0.pack" }.findFirst().orElseThrow()
            }
            SegmentDeletion(BitSet().apply { set(0, 2) }, 2).save(pack.parent, 0)
            if (stage >= 1) {
                val emptyIndex = ByteBuffer.allocate(32)
                repeat(2) { emptyIndex.putLong(0).putLong(-1L) }
                Files.write(pack.resolveSibling("0.idx"), emptyIndex.array())
            }
            if (stage == 2) Files.write(pack, byteArrayOf())
            BlockStore(directory).use { store ->
                assertThrows(MissingBlock::class.java) { store.read("k", 0) }
                assertThrows(BlockConflict::class.java) { store.append("k", 1, bytes) }
                assertTrue(store.append("k", 2, bytes))
            }
            BlockStore(directory).use { assertArrayEquals(bytes, it.read("k", 2)) }
            assertEquals(bytes.size.toLong(), Files.size(pack))
        }
    }

    @Test fun `corrupt metadata fails closed`() {
        at(t0).use { store ->
            store.append("k", 0, bytes)
            store.append("k", 1, bytes)
            store.delete("k", 0)
            Files.write(file("0.time"), byteArrayOf(42))
            assertThrows(IOException::class.java) { store.deleteByStoredTime("k", t0.plusSeconds(1)) }
            assertArrayEquals(bytes, store.read("k", 1))
        }
        Files.write(file("0.del"), byteArrayOf(42))
        BlockStore(root).use { store ->
            assertThrows(IOException::class.java) { store.read("k", 0) }
        }
    }

    @Test fun `one damaged key does not prevent other keys from expiring`() {
        at(t0).use { store ->
            store.append("bad", 0, bytes)
            Files.write(file("0.time"), byteArrayOf(42))
            store.append("healthy", 0, bytes)
        }
        at(t0.plusSeconds(10)).use { store ->
            assertThrows(IOException::class.java) { store.expireOlderThan(Duration.ofSeconds(1)) }
            assertArrayEquals(bytes, store.read("bad", 0))
            assertThrows(MissingBlock::class.java) { store.read("healthy", 0) }
        }
    }

    @Test fun `deletion waits for a stream already sending bytes`() {
        BlockStore(root).use { store ->
            store.append("k", 0, bytes)
            val range = store.readRange("k", 0, 1)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            Executors.newFixedThreadPool(2).use { pool ->
                val reader = pool.submit<ByteArray> {
                    val out = ByteArrayOutputStream()
                    range.writeTo(out) {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                    out.toByteArray()
                }
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    val deletion = pool.submit<Long> { store.delete("k", 0) }
                    assertThrows(TimeoutException::class.java) { deletion.get(100, TimeUnit.MILLISECONDS) }
                    release.countDown()
                    assertArrayEquals(bytes, reader.get(5, TimeUnit.SECONDS))
                    assertEquals(1L, deletion.get(5, TimeUnit.SECONDS))
                } finally {
                    release.countDown()
                }
            }
        }
    }

    private fun file(name: String): Path = Files.walk(root).use { paths ->
        paths.filter { it.fileName.toString() == name }.findFirst().orElseThrow()
    }

    private fun at(instant: Instant) = BlockStore(root, clock = Clock.fixed(instant, UTC))
}

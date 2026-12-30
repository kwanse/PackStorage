package packstorage

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset.UTC
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class RingStoreTest {
    @TempDir lateinit var root: Path
    private val key = "opaque/키"
    private val settings = RingSettings(capacityBytes = 10, maxBlocks = 4, reservePercent = 0)
    private val policy = RingPolicy(mapOf(key to settings))
    private val directory get() = root.resolve("rings").resolve(keyDigest(key))
    private val first = byteArrayOf(1, 2, 3, 4, 5, 6)
    private val second = byteArrayOf(7, 8)

    @Test fun `one range crosses EOF inside a block and also crosses the index boundary`() {
        val expected = second + first + second
        BlockStore(root, policy).use {
            it.append(key, 0, first)
            it.append(key, 1, second)
            it.delete(key, 0)
            it.append(key, 2, first)
            it.append(key, 3, byteArrayOf())
            it.append(key, 4, second)
            assertArrayEquals(first, it.read(key, 2))
            assertArrayEquals(expected, stream(it.readRange(key, 1, 4)))
            assertThrows(RingFull::class.java) { it.append(key, 5, byteArrayOf()) }
            assertThrows(MissingBlock::class.java) { it.readRange(key, Long.MAX_VALUE, 1) }
            assertEquals(10L, Files.size(directory.resolve("ring.pack")))
        }
        BlockStore(root, policy).use {
            assertFalse(it.append(key, 2, first))
            assertThrows(BlockConflict::class.java) { it.append(key, 0, first) }
            assertThrows(BlockConflict::class.java) { it.append(key, 2, second) }
            assertThrows(BlockConflict::class.java) { it.append(key, 6, first) }
            val range = it.readRange(key, 1, 4)
            assertArrayEquals(intArrayOf(2, 6, 0, 2), range.lengths)
            assertArrayEquals(expected, stream(range))
            assertEquals(4L, it.deleteAll(key))
            assertTrue(it.append(key, 5, first))
        }
    }

    @Test fun `interior tombstones block reuse until the prefix is deleted`() {
        BlockStore(root, policy).use {
            it.append(key, 0, first)
            it.append(key, 1, second)
            it.append(key, 2, second)
            val range = it.readRange(key, 0, 3)
            assertEquals(1L, it.delete(key, 1))
            assertEquals(0L, it.delete(key, 1))
            assertThrows(MissingBlock::class.java) { it.read(key, 1) }
            assertThrows(RingFull::class.java) { it.append(key, 3, second) }
            assertArrayEquals(first, it.read(key, 0))
            assertEquals(1L, it.delete(key, 0, 2))
            it.append(key, 3, first)
            val output = ByteArrayOutputStream()
            assertThrows(MissingBlock::class.java) { range.writeTo(output) { output.write(42) } }
            assertEquals(0, output.size())
        }
    }

    @Test fun `opt in eviction advances only as far as necessary and oversize puts never evict`() {
        val ring = settings.copy(maxBlocks = 2, overflow = OverflowPolicy.EVICT_OLDEST)
        val automatic = RingPolicy(mapOf(key to ring))
        BlockStore(root, automatic).use {
            it.append(key, 0, first)
            it.append(key, 1, second)
            it.append(key, 2, first)
            assertThrows(MissingBlock::class.java) { it.read(key, 0) }
            assertArrayEquals(second, it.read(key, 1))
            it.append(key, 3, byteArrayOf())
            assertThrows(MissingBlock::class.java) { it.read(key, 1) }
            assertThrows(RingFull::class.java) { it.append(key, 4, ByteArray(11)) }
        }
        BlockStore(root, automatic).use {
            assertArrayEquals(first, it.read(key, 2))
            assertArrayEquals(byteArrayOf(), it.read(key, 3))
            assertFalse(it.append(key, 2, first))
        }
    }

    @Test fun `a failed snapshot after body wrap is retried without publishing partial data`() {
        BlockStore(root, policy).use {
            it.append(key, 0, first)
            it.append(key, 1, second)
            it.delete(key, 0)
            Files.createDirectory(directory.resolve(".ring.idx.new"))
            assertThrows(IOException::class.java) { it.append(key, 2, first) }
            assertThrows(IOException::class.java) { it.read(key, 2) }
        }
        Files.delete(directory.resolve(".ring.idx.new"))
        Files.write(directory.resolve(".ring.idx.new"), ByteArray(11))
        BlockStore(root, policy).use {
            assertThrows(MissingBlock::class.java) { it.read(key, 0) }
            assertThrows(MissingBlock::class.java) { it.read(key, 2) }
            assertArrayEquals(second, it.read(key, 1))
            assertTrue(it.append(key, 2, first))
            assertFalse(it.append(key, 2, first))
        }
    }

    @Test fun `retry reloads the committed snapshot in process after a transient write failure`() {
        BlockStore(root, policy).use { store ->
            store.append(key, 0, first)
            val obstacle = Files.createDirectory(directory.resolve(".ring.idx.new"))
            assertThrows(IOException::class.java) { store.append(key, 1, second) }
            Files.delete(obstacle)
            assertTrue(store.append(key, 1, second))
            assertFalse(store.append(key, 1, second))
            assertArrayEquals(first + second, stream(store.readRange(key, 0, 2)))
            Files.createDirectory(obstacle)
            assertThrows(IOException::class.java) { store.delete(key, 0) }
            Files.delete(obstacle)
            assertThrows(RingFull::class.java) { store.append(key, 2, first) }
            assertArrayEquals(first, store.read(key, 0))
            assertEquals(1L, store.delete(key, 0))
        }
    }

    @Test fun `policy enforces budget and registration before provisioning and keeps append logs independent`() {
        val keys = mapOf(key to settings, "other" to settings)
        assertThrows(IllegalArgumentException::class.java) { RingPolicy(keys, maxTotalBytes = 19) }
        BlockStore(root, RingPolicy(keys, minFreeBytes = Long.MAX_VALUE)).use {
            assertThrows(RingFull::class.java) { it.append(key, 0, first) }
        }
        BlockStore(root, RingPolicy(keys, UnlistedKeys.REJECT)).use {
            assertThrows(UnlistedKey::class.java) { it.append("unknown", 0, first) }
            assertThrows(BlockConflict::class.java) { it.append(key, 1, first) }
            assertThrows(RingFull::class.java) { it.append(key, 0, ByteArray(11)) }
            assertThrows(MissingBlock::class.java) { it.read(key, 0) }
            assertFalse(Files.exists(directory))
        }
        BlockStore(root, RingPolicy(keys)).use {
            it.append("append", 0, first)
            it.append(key, 0, first)
            assertThrows(RingFull::class.java) { it.append(key, 1, first) }
            it.append("other", 0, second)
            assertArrayEquals(first, it.read("append", 0))
            assertArrayEquals(second, it.read("other", 0))
        }
        assertThrows(IOException::class.java) { BlockStore(root) }
        val conflict = RingPolicy(keys + ("append" to settings))
        assertThrows(IOException::class.java) { BlockStore(root, conflict) }
        BlockStore(root, RingPolicy(keys)).use { assertArrayEquals(first, it.read(key, 0)) }
    }

    @Test fun `partial allocation is discarded and a truncated committed body is never recreated`() {
        val stage = Files.createDirectories(root.resolve("rings/.creating"))
        Files.write(stage.resolve("ring.pack"), byteArrayOf(42))
        BlockStore(root, policy).use {
            assertFalse(Files.exists(stage))
            it.append(key, 0, first)
        }
        FileChannel.open(directory.resolve("ring.pack"), WRITE).use { it.truncate(2) }
        assertThrows(IOException::class.java) { BlockStore(root, policy) }
        assertEquals(2L, Files.size(directory.resolve("ring.pack")))
    }

    @Test fun `retention uses original stored times even before first access after restart`() {
        val start = Instant.parse("2026-01-01T00:00:00Z")
        fun open(time: Instant) = BlockStore(root, SealedReadMode.POSITIONAL, Clock.fixed(time, UTC), policy)
        open(start).use { it.append(key, 0, first) }
        open(start.plusSeconds(1)).use {
            assertFalse(it.append(key, 0, first))
            it.append(key, 1, second)
        }
        open(start.plusSeconds(2)).use {
            assertEquals(1L, it.expireOlderThan(Duration.ofSeconds(1)))
            assertArrayEquals(second, it.read(key, 1))
            assertEquals(1L, it.deleteByStoredTime(key, start.plusSeconds(2), start.plusSeconds(1)))
        }
    }

    @Test fun `readers pin the entire range until the last byte is sent`() {
        BlockStore(root, policy).use { store ->
            store.append(key, 0, first)
            val range = store.readRange(key, 0, 1)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            Executors.newFixedThreadPool(2).use { pool ->
                val read = pool.submit<ByteArray> {
                    val out = ByteArrayOutputStream()
                    range.writeTo(out) {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                    out.toByteArray()
                }
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    val remove = pool.submit<Long> { store.delete(key, 0) }
                    assertThrows(TimeoutException::class.java) { remove.get(100, TimeUnit.MILLISECONDS) }
                    release.countDown()
                    assertArrayEquals(first, read.get(5, TimeUnit.SECONDS))
                    assertEquals(1L, remove.get(5, TimeUnit.SECONDS))
                } finally {
                    release.countDown()
                }
            }
        }
    }

    @Test fun `random variable blocks match a bounded queue over many wraps and reopens`() {
        val random = Random(42)
        val model = ArrayDeque<ByteArray>()
        val config = settings.copy(capacityBytes = 31, maxBlocks = 7, overflow = OverflowPolicy.EVICT_OLDEST)
        val automatic = RingPolicy(mapOf(key to config))
        var next = 0L
        repeat(8) {
            BlockStore(root, automatic).use { store ->
                repeat(12) {
                    val bytes = random.nextBytes(random.nextInt(14))
                    while (model.size == config.maxBlocks || model.sumOf { it.size } + bytes.size > 31) {
                        model.removeFirst()
                    }
                    model.addLast(bytes)
                    store.append(key, next++, bytes)
                    val firstNo = next - model.size
                    val range = store.readRange(key, firstNo, model.size)
                    assertArrayEquals(model.map { it.size }.toIntArray(), range.lengths)
                    assertArrayEquals(model.fold(byteArrayOf(), ByteArray::plus), stream(range))
                    if (firstNo > 0) assertThrows(MissingBlock::class.java) { store.read(key, firstNo - 1) }
                }
            }
        }
    }

    private fun stream(range: BlockRange): ByteArray =
        ByteArrayOutputStream().also { range.writeTo(it) }.toByteArray()
}

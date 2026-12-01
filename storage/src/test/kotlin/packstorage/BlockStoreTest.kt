package packstorage

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class BlockStoreTest {
    @TempDir lateinit var root: Path

    @Test fun `independent opaque keys preserve exact bytes and retries`() {
        val payload = byteArrayOf(0, -1, 6)
        BlockStore(root).use { store ->
            assertThrows(MissingBlock::class.java) { store.read("../가격?", 0) }
            assertThrows(BlockConflict::class.java) { store.append("../가격?", 1, payload) }
            assertTrue(store.append("../가격?", 0, payload))
            assertFalse(store.append("../가격?", 0, payload))
            assertThrows(BlockConflict::class.java) { store.append("../가격?", 0, byteArrayOf(1)) }
            store.append("other", 0, byteArrayOf())
            assertArrayEquals(payload, store.read("../가격?", 0))
            assertArrayEquals(byteArrayOf(), store.read("other", 0))
            assertThrows(MissingBlock::class.java) { store.readRange("other", 0, 2) }
            assertThrows(MissingBlock::class.java) { store.readRange("other", Long.MAX_VALUE, 1) }
        }
        BlockStore(root).use { assertArrayEquals(payload, it.read("../가격?", 0)) }
    }

    @Test fun `sequential range crosses segment boundaries and preserves empty blocks`() {
        BlockStore(root).use { store ->
            for (i in 0 until BLOCKS_PER_SEGMENT + 2) {
                val bytes = if (i == BLOCKS_PER_SEGMENT) byteArrayOf() else byteArrayOf(i.toByte())
                store.append("key", i.toLong(), bytes)
            }
            checkBoundary(store)
        }
        BlockStore(root).use { store ->
            checkBoundary(store)
            assertFalse(store.append("key", 0, byteArrayOf(0)))
        }
    }

    private fun checkBoundary(store: BlockStore) {
        val range = store.readRange("key", BLOCKS_PER_SEGMENT - 1L, 3)
        val output = ByteArrayOutputStream()
        range.writeTo(output)
        assertArrayEquals(intArrayOf(1, 0, 1), range.lengths)
        assertArrayEquals(byteArrayOf((BLOCKS_PER_SEGMENT - 1).toByte(), (BLOCKS_PER_SEGMENT + 1).toByte()),
            output.toByteArray())
    }

    @Test fun `process lock is exclusive and released on close`() {
        val store = BlockStore(root)
        store.use {
            assertThrows(OverlappingFileLockException::class.java) { BlockStore(root) }
            assertEquals(1, probeLock())
        }
        assertThrows(IllegalStateException::class.java) { store.read("key", 0) }
        assertEquals(0, probeLock())
        BlockStore(root).use {
            store.close()
            assertThrows(OverlappingFileLockException::class.java) { BlockStore(root) }
        }
    }

    private fun probeLock(): Int {
        val classpath = Path.of(FileLockProbe::class.java.protectionDomain.codeSource.location.toURI())
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        return ProcessBuilder(java.toString(), "-cp", classpath.toString(),
            FileLockProbe::class.java.name, root.resolve("store.lock").toString()).inheritIO().start().waitFor()
    }

    @Test fun `one of concurrent identical writes commits`() {
        BlockStore(root).use { store ->
            val bytes = ByteArray(64) { it.toByte() }
            Executors.newFixedThreadPool(8).use { pool ->
                val tasks = List(32) { Callable { store.append("shared", 0, bytes) } }
                assertEquals(1, pool.invokeAll(tasks).count { it.get() })
            }
            assertArrayEquals(bytes, store.read("shared", 0))
        }
    }

    @Test fun `uncommitted body and torn offset are removed and number is reused`() {
        for (torn in listOf(0, 5, 16)) {
            val path = root.resolve("case$torn")
            BlockStore(path).use { it.append("key", 0, byteArrayOf(1)) }
            val pack = find(path, "0.pack")
            val index = pack.resolveSibling("0.idx")
            Files.write(pack, byteArrayOf(99, 99), APPEND)
            Files.write(index, ByteArray(torn), APPEND)
            BlockStore(path).use {
                assertThrows(MissingBlock::class.java) { it.read("key", 1) }
                assertEquals(1L, Files.size(pack))
                assertEquals(16L, Files.size(index))
                it.append("key", 1, byteArrayOf(3))
            }
            assertArrayEquals(byteArrayOf(1, 3), Files.readAllBytes(pack))
        }
    }

    @Test fun `committed offset past end is reported without modifying the index`() {
        BlockStore(root).use { it.append("key", 0, byteArrayOf(1, 2)) }
        val pack = find(root, "0.pack")
        FileChannel.open(pack, WRITE).use { it.truncate(1) }
        BlockStore(root).use { store ->
            assertThrows(IOException::class.java) { store.read("key", 0) }
        }
        assertEquals(16L, Files.size(pack.resolveSibling("0.idx")))
    }

    @Test fun `64 bit offsets address a sparse file beyond 4 GiB`() {
        BlockStore(root).use { it.append("key", 0, byteArrayOf(1)) }
        val pack = find(root, "0.pack")
        val step = 1L shl 30
        FileChannel.open(pack, WRITE).use { it.write(ByteBuffer.wrap(byteArrayOf(42)), 4 * step) }
        val index = ByteBuffer.allocate(5 * 16)
        for (end in listOf(step, 2 * step, 3 * step, 4 * step, 4 * step + 1)) {
            index.putLong(end).putLong(end.inv())
        }
        Files.write(pack.resolveSibling("0.idx"), index.array())
        BlockStore(root).use { assertArrayEquals(byteArrayOf(42), it.read("key", 4)) }
    }

    @Test fun `sealed mapped index detects damaged interior entries on access`() {
        BlockStore(root).use { it.append("key", 0, byteArrayOf(1)) }
        val pack = find(root, "0.pack")
        val records = ByteBuffer.allocate(BLOCKS_PER_SEGMENT * 16)
        repeat(BLOCKS_PER_SEGMENT) { records.putLong(1).putLong(1L.inv()) }
        records.putLong(10 * 16 + 8, 123)
        Files.write(pack.resolveSibling("0.idx"), records.array())
        BlockStore(root).use {
            assertArrayEquals(byteArrayOf(1), it.read("key", 0))
            assertThrows(IOException::class.java) { it.readRange("key", 10, 1) }
        }
    }

    @Test fun `sealed payload read spans two mapped windows`() {
        BlockStore(root).use { it.append("key", 0, byteArrayOf(0)) }
        val pack = find(root, "0.pack")
        val start = (1L shl 30) - 2
        val bytes = byteArrayOf(11, 12, 13, 14, 15)
        FileChannel.open(pack, WRITE).use { it.writeFully(ByteBuffer.wrap(bytes), start) }
        val records = ByteBuffer.allocate(BLOCKS_PER_SEGMENT * 16)
        repeat(BLOCKS_PER_SEGMENT) { slot ->
            val end = if (slot == 0) start else start + bytes.size
            records.putLong(end).putLong(end.inv())
        }
        Files.write(pack.resolveSibling("0.idx"), records.array())
        BlockStore(root, SealedReadMode.MMAP).use {
            assertArrayEquals(bytes, it.read("key", 1))
            assertArrayEquals(byteArrayOf(), it.read("key", 2))
            it.append("key", BLOCKS_PER_SEGMENT.toLong(), bytes)
            assertArrayEquals(bytes, it.read("key", BLOCKS_PER_SEGMENT.toLong()))
        }
    }

    private fun find(directory: Path, file: String): Path =
        Files.walk(directory).use { paths -> paths.filter { it.fileName.toString() == file }.findFirst().orElseThrow() }
}

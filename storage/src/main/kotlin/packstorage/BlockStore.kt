package packstorage

import java.io.Closeable
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

class BlockConflict(expected: Long, next: Long) :
    IllegalStateException("Block $expected conflicts with this stream (next block $next)")

class MissingBlock(first: Long, count: Int = 1) :
    NoSuchElementException("No committed range starting at block $first with count $count")

/** A single process owns a directory. Each independent UTF-8 key has its own block sequence. */
class BlockStore(directory: Path, private val sealedReads: SealedReadMode = SealedReadMode.POSITIONAL) : Closeable {
    private val root = directory.toAbsolutePath().normalize()
    private val logs = ConcurrentHashMap<String, KeyLog>()
    private val lifecycle = ReentrantReadWriteLock()
    private val owner: FileChannel

    init {
        createDirectory(root)
        owner = FileChannel.open(root.resolve("store.lock"), CREATE, WRITE)
        try {
            check(owner.tryLock() != null) { "Store already open: $root" }
        } catch (failure: Exception) {
            owner.close()
            throw failure
        }
    }

    /** Returns true for a new append, false for a retry of an identical committed block. */
    fun append(key: String, expectedBlockNo: Long, bytes: ByteArray): Boolean = lifecycle.read {
        require(expectedBlockNo >= 0 && expectedBlockNo < Long.MAX_VALUE)
        val log = keyLog(key) { path ->
            if (expectedBlockNo != 0L) throw BlockConflict(expectedBlockNo, 0)
            createDirectory(path)
        }
        log.append(expectedBlockNo, bytes)
    }

    fun read(key: String, blockNo: Long): ByteArray = lifecycle.read {
        require(blockNo >= 0)
        keyLog(key) { throw MissingBlock(blockNo) }.read(blockNo)
    }

    fun readRange(key: String, first: Long, count: Int): BlockRange = lifecycle.read {
        require(first >= 0 && count > 0)
        keyLog(key) { throw MissingBlock(first, count) }.range(first, count)
    }

    private fun keyLog(key: String, onMissing: (Path) -> Unit): KeyLog {
        check(owner.isOpen) { "Store is closed" }
        require(key.isNotEmpty()) { "Key must be nonempty" }
        return logs.computeIfAbsent(key) {
            val bytes = key.encodeToByteArray(throwOnInvalidSequence = true)
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val path = root.resolve(HexFormat.of().formatHex(digest))
            if (!Files.isDirectory(path)) onMissing(path)
            KeyLog(path, sealedReads)
        }
    }

    override fun close() = lifecycle.write {
        logs.clear()
        owner.close()
    }
}

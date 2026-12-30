package packstorage

import java.io.Closeable
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

class BlockConflict(expected: Long, next: Long) :
    IllegalStateException("Block $expected conflicts with this stream (next block $next)")

class MissingBlock(first: Long, count: Int = 1) :
    NoSuchElementException("No committed range starting at block $first with count $count")

/** A single process owns a directory. Each independent UTF-8 key has its own block sequence. */
class BlockStore(
    directory: Path,
    private val sealedReads: SealedReadMode,
    private val clock: Clock,
    ringPolicy: RingPolicy,
) : Closeable {
    constructor(directory: Path, sealedReads: SealedReadMode, clock: Clock) :
        this(directory, sealedReads, clock, RingPolicy())

    constructor(directory: Path, ringPolicy: RingPolicy) :
        this(directory, SealedReadMode.POSITIONAL, Clock.systemUTC(), ringPolicy)

    constructor(directory: Path, sealedReads: SealedReadMode = SealedReadMode.POSITIONAL) :
        this(directory, sealedReads, Clock.systemUTC())

    constructor(directory: Path, clock: Clock) : this(directory, SealedReadMode.POSITIONAL, clock)

    private val root: Path
    private val logs = ConcurrentHashMap<String, KeyLog>()
    private val directories = ConcurrentHashMap<Path, KeyLog>()
    private val lifecycle = ReentrantReadWriteLock()
    private val owner: FileLock
    private val rings: RingStorage

    init {
        val requested = directory.toAbsolutePath().normalize()
        createDirectory(requested)
        root = requested.toRealPath()
        // Closing a second descriptor for this file can release the process's lock on POSIX systems.
        if (!ownedRoots.add(root)) throw OverlappingFileLockException()
        try {
            owner = acquireLock(root)
            try {
                rings = RingStorage(root, ringPolicy, clock)
            } catch (failure: Exception) {
                owner.channel().close()
                throw failure
            }
        } catch (failure: Exception) {
            ownedRoots.remove(root)
            throw failure
        }
    }

    /** Returns true for a new append, false for a retry of an identical committed block. */
    fun append(key: String, expectedBlockNo: Long, bytes: ByteArray): Boolean = lifecycle.read {
        require(expectedBlockNo >= 0 && expectedBlockNo < Long.MAX_VALUE)
        check(owner.isValid) { "Store is closed" }
        require(key.isNotEmpty()) { "Key must be nonempty" }
        val ring = rings.forAppend(key, expectedBlockNo, bytes.size)
        if (ring != null) return@read ring.append(expectedBlockNo, bytes)
        val log = keyLog(key) { path ->
            if (expectedBlockNo != 0L) throw BlockConflict(expectedBlockNo, 0)
            createDirectory(path)
            true
        } ?: error("Key creation failed")
        log.append(expectedBlockNo, bytes)
    }

    fun read(key: String, blockNo: Long): ByteArray = lifecycle.read {
        require(blockNo >= 0)
        keyLog(key)?.read(blockNo) ?: throw MissingBlock(blockNo)
    }

    fun readRange(key: String, first: Long, count: Int): BlockRange = lifecycle.read {
        require(first >= 0 && count > 0)
        val log = keyLog(key) ?: throw MissingBlock(first, count)
        log.range(first, count, ::whileOpen)
    }

    private fun whileOpen(action: () -> Unit) = lifecycle.read {
        check(owner.isValid) { "Store is closed" }
        action()
    }

    fun delete(key: String, first: Long, count: Int = 1): Long = lifecycle.read {
        require(first >= 0 && count > 0)
        keyLog(key)?.delete(first, count.toLong()) ?: 0L
    }

    fun deleteAll(key: String): Long = lifecycle.read {
        keyLog(key)?.delete(0, Long.MAX_VALUE) ?: 0L
    }

    fun deleteByStoredTime(key: String, before: Instant, fromInclusive: Instant? = null): Long = lifecycle.read {
        require(fromInclusive == null || fromInclusive < before)
        keyLog(key)?.deleteStoredBetween(fromInclusive, before) ?: 0L
    }

    /** Includes durable keys that haven't been opened by a request since restart. */
    fun expireOlderThan(age: Duration): Long = lifecycle.read {
        check(owner.isValid) { "Store is closed" }
        require(!age.isZero && !age.isNegative) { "Retention age must be positive" }
        val before = clock.instant().minus(age)
        var removed = 0L
        var failure: IOException? = null
        fun expire(open: () -> KeyLog) {
            try {
                removed += open().deleteStoredBetween(null, before)
            } catch (error: IOException) {
                val aggregate = failure ?: IOException("Retention sweep incomplete").also { failure = it }
                aggregate.addSuppressed(error)
            }
        }
        for (ring in rings.active) expire { ring }
        Files.newDirectoryStream(root).use { entries ->
            for (path in entries) {
                if (!KEY_DIRECTORY.matches(path.fileName.toString()) || !Files.isDirectory(path)) continue
                expire { openLog(path) }
            }
        }
        failure?.let { throw it }
        removed
    }

    private fun keyLog(key: String, onMissing: (Path) -> Boolean = { false }): KeyLog? {
        check(owner.isValid) { "Store is closed" }
        require(key.isNotEmpty()) { "Key must be nonempty" }
        rings.find(key)?.let { return it }
        logs[key]?.let { return it }
        val path = root.resolve(keyDigest(key))
        if (!Files.isDirectory(path) && !onMissing(path)) return null
        return openLog(path).also { logs[key] = it }
    }

    private fun openLog(path: Path) = directories.computeIfAbsent(path) { SegmentedLog(it, sealedReads, clock) }

    override fun close() = lifecycle.write {
        if (!owner.isValid) return@write
        rings.close()
        logs.clear()
        directories.clear()
        try {
            owner.channel().close()
        } finally {
            ownedRoots.remove(root)
        }
    }

    private companion object {
        val KEY_DIRECTORY = Regex("[0-9a-f]{64}")
        val ownedRoots = ConcurrentHashMap.newKeySet<Path>()

        fun acquireLock(root: Path): FileLock {
            val channel = FileChannel.open(root.resolve("store.lock"), CREATE, WRITE)
            try {
                return checkNotNull(channel.tryLock()) { "Store already open: $root" }
            } catch (failure: Exception) {
                channel.close()
                throw failure
            }
        }
    }
}

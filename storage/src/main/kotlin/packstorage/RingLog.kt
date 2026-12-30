package packstorage

import java.io.IOException
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.logging.Logger
import kotlin.concurrent.read
import kotlin.concurrent.write

internal class RingLog(
    directory: Path,
    private val settings: RingSettings,
    private val clock: Clock,
) : KeyLog {
    private val snapshot = directory.resolve("ring.idx")
    private var index = RingSnapshot.load(snapshot, settings)
    private val body = RingBody(directory.resolve("ring.pack"), settings.capacityBytes)
    private val access = ReentrantReadWriteLock()
    private var failed = false

    override fun append(expected: Long, bytes: ByteArray): Boolean = edit {
        if (expected != index.next) {
            if (index.contains(expected) && readBlock(expected).contentEquals(bytes)) return@edit false
            throw BlockConflict(expected, index.next)
        }
        ensureSpace(bytes.size)
        val used = index.usedBytes
        val stored = clock.millis()
        body.write(index.tail, bytes)
        index.append(bytes.size, stored)
        RingSnapshot.save(snapshot, index)
        if (used <= settings.warningThreshold && index.usedBytes > settings.warningThreshold) {
            logger.warning("Ring reserve in use at $snapshot: ${index.usedBytes} of ${settings.capacityBytes} bytes")
        }
        true
    }

    private fun ensureSpace(length: Int) {
        if (index.fits(length)) return
        if (length > settings.capacityBytes || settings.overflow == OverflowPolicy.REJECT) {
            throw RingFull("Insufficient ring slots or bytes")
        }
        // Only a durable eviction permits overwriting the corresponding bytes, even if the next write fails.
        index.evictUntilFits(length)
        RingSnapshot.save(snapshot, index)
    }

    override fun read(number: Long): ByteArray = access.read {
        checkHealthy()
        if (!index.contains(number)) throw MissingBlock(number)
        readBlock(number)
    }

    private fun readBlock(number: Long) = body.read(index.offset(number), index.encodedSize(number))

    override fun range(first: Long, count: Int, whileOpen: (() -> Unit) -> Unit): BlockRange = access.read {
        validate(first, count)
        val lengths = IntArray(count) { index.encodedSize(first + it) }
        val spans = body.spans(index.offset(first), lengths.sumOf { it.toLong() })
        BlockRange(lengths, spans) { stream ->
            whileOpen {
                access.read {
                    validate(first, count)
                    stream()
                }
            }
        }
    }

    private fun validate(first: Long, count: Int) {
        checkHealthy()
        if (first < index.first || count > index.next - first) throw MissingBlock(first, count)
        for (i in 0 until count) {
            if (!index.contains(first + i)) throw MissingBlock(first, count)
        }
    }

    override fun delete(first: Long, count: Long) = remove { index.delete(first, count) }

    override fun deleteStoredBetween(from: Instant?, before: Instant) =
        remove { index.deleteStoredBetween(from, before) }

    private inline fun remove(action: () -> Long) = edit {
        val removed = action()
        if (removed > 0) RingSnapshot.save(snapshot, index)
        removed
    }

    private inline fun <T> edit(action: () -> T): T {
        check(access.readHoldCount == 0) { "Cannot modify a ring from its own range stream" }
        return access.write {
            if (failed) recover()
            try {
                action()
            } catch (failure: IOException) {
                failed = true
                throw failure
            }
        }
    }

    private fun recover() {
        // The previous rename may have succeeded even if syncing its directory failed.
        syncDirectory(snapshot.parent)
        body.verifySize()
        index = RingSnapshot.load(snapshot, settings)
        failed = false
    }

    private fun checkHealthy() {
        if (failed) throw IOException("Retry the failed write or reopen the store to recover $snapshot")
    }

    private companion object {
        val logger: Logger = Logger.getLogger(RingLog::class.java.name)
    }
}

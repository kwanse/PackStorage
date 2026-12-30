package packstorage

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

internal class SegmentedLog(
    private val directory: Path,
    private val sealedReads: SealedReadMode,
    private val clock: Clock,
) : KeyLog {
    private val access = ReentrantReadWriteLock()
    private val deletions = HashMap<Long, SegmentDeletion>()
    private var deletionFailed = false
    private val segments = ConcurrentHashMap<Long, Segment>()

    @Volatile private var published = 0L
    private var writeFailed = false

    init {
        Files.newDirectoryStream(directory, "*.del").use { paths ->
            for (path in paths) {
                val number = path.fileName.toString().removeSuffix(".del").toLongOrNull()
                    ?: throw IOException("Invalid deletion file: $path")
                val state = SegmentDeletion.load(directory, number)
                deletions[number] = if (state.pending == 0) state else state.finishReset(directory, number)
            }
        }
        val numbers = Files.list(directory).use { paths ->
            paths.map { it.fileName.toString() }
                .filter { it.endsWith(".pack") || it.endsWith(".idx") }
                .map { it.substringBeforeLast('.').toLongOrNull() ?: throw IOException("Invalid segment name: $it") }
                .distinct().sorted().toList()
        }
        for ((index, number) in numbers.withIndex()) {
            if (number != index.toLong()) throw IOException("Missing segment before $number in $directory")
        }
        numbers.lastOrNull()?.let { number ->
            val tail = Segment.open(directory, number, true)
            segments[number] = tail
            published = number * BLOCKS_PER_SEGMENT + tail.size
        }
    }

    @Synchronized
    override fun append(expected: Long, bytes: ByteArray): Boolean = access.read {
        checkHealthy()
        check(!writeFailed) { "A write failed. Reopen the store to recover $directory" }
        if (expected < published && !isDeleted(expected) && read(expected).contentEquals(bytes)) return@read false
        if (expected != published) throw BlockConflict(expected, published)
        try {
            val number = expected / BLOCKS_PER_SEGMENT
            val segment = segments.computeIfAbsent(number) { Segment.open(directory, number, true) }
            segment.append(bytes, clock.millis())
            if (segment.size == BLOCKS_PER_SEGMENT) segments[number] = segment.seal()
            published = expected + 1
            true
        } catch (failure: IOException) {
            writeFailed = true
            throw failure
        }
    }

    override fun read(number: Long): ByteArray = access.read {
        checkHealthy()
        if (number >= published || isDeleted(number)) throw MissingBlock(number)
        segment(number).read(slot(number), sealedReads)
    }

    private fun isDeleted(number: Long) = deletions[number / BLOCKS_PER_SEGMENT]?.slots?.get(slot(number)) == true

    private fun checkHealthy() {
        if (deletionFailed) throw IOException("A deletion failed. Reopen the store to recover $directory")
    }

    override fun delete(first: Long, count: Long): Long =
        edit(first, count) { _, slots, from, until -> slots.set(from, until) }

    override fun deleteStoredBetween(from: Instant?, before: Instant): Long =
        edit(0, published) { number, slots, _, until ->
            StoredTimes.select(directory.resolve("$number.time"), until, { millis ->
                val stored = Instant.ofEpochMilli(millis)
                stored < before && (from == null || stored >= from)
            }, slots::set)
        }

    private fun edit(first: Long, count: Long, mark: (Long, BitSet, Int, Int) -> Unit): Long {
        check(access.readHoldCount == 0) { "Cannot delete from an active range stream of the same key" }
        val available = published
        if (first >= available) return 0
        val end = first + minOf(count, available - first)
        var next = first
        var removed = 0L
        while (next < end) {
            val number = next / BLOCKS_PER_SEGMENT
            val start = slot(next)
            val size = minOf((BLOCKS_PER_SEGMENT - start).toLong(), end - next).toInt()
            removed += access.write {
                checkHealthy()
                if (writeFailed) throw IOException("A write failed. Reopen the store to recover $directory")
                val previous = deletions[number]?.slots ?: BitSet()
                val updated = previous.clone() as BitSet
                mark(number, updated, start, start + size)
                val added = updated.cardinality() - previous.cardinality()
                if (added > 0) saveDeletion(number, updated)
                added
            }
            next += size
        }
        return removed
    }

    private fun saveDeletion(number: Long, slots: BitSet) {
        val issued = minOf(BLOCKS_PER_SEGMENT.toLong(), published - number * BLOCKS_PER_SEGMENT).toInt()
        val reset = if (slots.nextClearBit(0) == issued) issued else 0
        val state = SegmentDeletion(slots, reset)
        try {
            state.save(directory, number)
            if (reset > 0) segments.remove(number)
            deletions[number] = if (reset == 0) state else state.finishReset(directory, number)
        } catch (failure: IOException) {
            deletionFailed = true
            throw failure
        }
    }

    override fun range(first: Long, count: Int, whileOpen: (() -> Unit) -> Unit): BlockRange = access.read {
        validateRange(first, count)
        val lengths = IntArray(count)
        val spans = mutableListOf<FileSpan>()
        var taken = 0
        while (taken < count) {
            val number = first + taken
            val segment = segment(number)
            val start = slot(number)
            val blocks = minOf(count - taken, BLOCKS_PER_SEGMENT - start)
            for (i in 0 until blocks) {
                lengths[taken + i] = segment.length(start + i)
            }
            spans.add(FileSpan(segment.file, segment.offset(start), segment.offset(start + blocks)))
            taken += blocks
        }
        BlockRange(lengths, spans) { stream ->
            whileOpen {
                access.read {
                    validateRange(first, count)
                    stream()
                }
            }
        }
    }

    private fun validateRange(first: Long, count: Int) {
        checkHealthy()
        val available = published
        if (first >= available || count > available - first) throw MissingBlock(first, count)
        val last = first + (count - 1)
        for (number in first / BLOCKS_PER_SEGMENT..last / BLOCKS_PER_SEGMENT) {
            val slots = deletions[number]?.slots ?: continue
            val lo = if (number == first / BLOCKS_PER_SEGMENT) slot(first) else 0
            val hi = if (number == last / BLOCKS_PER_SEGMENT) slot(last) else BLOCKS_PER_SEGMENT - 1
            if (slots.nextSetBit(lo) in lo..hi) throw MissingBlock(first, count)
        }
    }

    private fun segment(number: Long): Segment =
        segments.computeIfAbsent(number / BLOCKS_PER_SEGMENT) { Segment.open(directory, it, false) }
    private fun slot(number: Long) = (number % BLOCKS_PER_SEGMENT).toInt()
}

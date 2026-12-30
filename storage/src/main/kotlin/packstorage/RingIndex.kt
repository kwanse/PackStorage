package packstorage

import java.time.Instant

/** Only [first, next) occupies slots. An interior deletion retains its length until it reaches the head. */
internal class RingIndex(
    val settings: RingSettings,
    firstNumber: Long = 0,
    startOffset: Long = 0,
) {
    private val offsets = LongArray(settings.maxBlocks)
    private val sizes = IntArray(settings.maxBlocks)
    private val timestamps = LongArray(settings.maxBlocks)

    var first = firstNumber
        private set
    var next = firstNumber
        private set
    var tail = startOffset
        private set
    var usedBytes = 0L
        private set

    val count: Int get() = (next - first).toInt()
    val head: Long get() = if (first == next) tail else offset(first)

    fun fits(length: Int): Boolean = count < settings.maxBlocks && length <= settings.capacityBytes - usedBytes

    fun contains(number: Long): Boolean = number >= first && number < next && encodedSize(number) >= 0

    fun offset(number: Long): Long = offsets[slot(number)]
    fun storedMillis(number: Long): Long = timestamps[slot(number)]
    fun encodedSize(number: Long): Int = sizes[slot(number)]

    fun append(encodedSize: Int, storedMillis: Long) {
        val length = lengthOf(encodedSize)
        check(fits(length) && next < Long.MAX_VALUE)
        val slot = slot(next)
        offsets[slot] = tail
        sizes[slot] = encodedSize
        timestamps[slot] = storedMillis
        val remaining = settings.capacityBytes - tail
        tail = if (length < remaining) tail + length else length - remaining
        usedBytes += length
        next++
    }

    fun delete(start: Long, amount: Long): Long {
        val end = start + minOf(amount, Long.MAX_VALUE - start)
        return deleteMatching(maxOf(first, start), minOf(next, end)) { true }
    }

    fun deleteStoredBetween(from: Instant?, before: Instant): Long = deleteMatching(first, next) {
        val stored = Instant.ofEpochMilli(storedMillis(it))
        stored < before && (from == null || stored >= from)
    }

    fun evictUntilFits(length: Int) {
        while (!fits(length)) {
            check(first < next)
            delete(first, 1)
        }
    }

    private inline fun deleteMatching(start: Long, end: Long, matches: (Long) -> Boolean): Long {
        var removed = 0L
        for (number in start until end) {
            if (contains(number) && matches(number)) {
                sizes[slot(number)] = encodedSize(number).inv()
                removed++
            }
        }
        while (first < next && encodedSize(first) < 0) {
            usedBytes -= lengthOf(encodedSize(first))
            first++
        }
        if (first == next) tail = 0
        return removed
    }

    private fun slot(number: Long) = (number % settings.maxBlocks).toInt()

    companion object {
        // Inversion preserves the distinction between an empty block and a deleted empty block.
        fun lengthOf(encodedSize: Int) = if (encodedSize < 0) encodedSize.inv() else encodedSize
    }
}

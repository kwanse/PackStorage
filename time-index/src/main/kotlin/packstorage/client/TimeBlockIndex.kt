package packstorage.client

import java.time.Instant
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** Metadata supplied by the producer, in whole UTC epoch seconds, for one committed block. */
data class BlockWindow(val blockNo: Long, val start: Long, val endExclusive: Long) {
    init {
        require(blockNo >= 0 && start < endExclusive)
    }
}

/** A caller-owned index for one key. Replay its durable block catalog in order to rebuild. */
class TimeBlockIndex(private val bucketSeconds: Long = 1_000) {
    private val windows = ArrayList<BlockWindow>()
    private val firstInBucket = HashMap<Long, Int>()
    private val lock = ReentrantReadWriteLock()

    init {
        require(bucketSeconds > 0)
    }

    fun record(window: BlockWindow): Unit = lock.write {
        val previous = windows.lastOrNull()
        if (previous == window) return@write
        require(previous == null || previous.blockNo < window.blockNo) { "Block numbers must increase" }
        require(previous == null || previous.endExclusive <= window.start) { "Overlapping or unordered coverage" }
        val first = bucket(window.start)
        val last = bucket(window.endExclusive - 1)
        // Long outages can span years. Index their edges and locate interior buckets by ordered start time.
        firstInBucket.putIfAbsent(first, windows.size)
        firstInBucket.putIfAbsent(last, windows.size)
        windows.add(window)
    }

    fun find(instant: Instant): Long? = lock.read {
        val second = instant.epochSecond
        val first = firstInBucket[bucket(second)]
        if (first == null) return@read findByStart(second)
        for (i in first until windows.size) {
            val window = windows[i]
            if (window.start > second) return@read null
            if (second < window.endExclusive) return@read window.blockNo
        }
        null
    }

    private fun findByStart(second: Long): Long? {
        val match = windows.binarySearchBy(second) { it.start }
        val index = if (match >= 0) match else -match - 2
        return windows.getOrNull(index)?.takeIf { second < it.endExclusive }?.blockNo
    }

    private fun bucket(second: Long) = Math.floorDiv(second, bucketSeconds)
}

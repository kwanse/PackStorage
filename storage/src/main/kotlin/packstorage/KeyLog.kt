package packstorage

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

internal class KeyLog(private val directory: Path, private val sealedReads: SealedReadMode) {
    private val segments = ConcurrentHashMap<Long, Segment>()

    @Volatile private var published = 0L
    private var writeFailed = false

    init {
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
    fun append(expected: Long, bytes: ByteArray): Boolean {
        check(!writeFailed) { "A write failed. Reopen the store to recover $directory" }
        if (expected < published && read(expected).contentEquals(bytes)) return false
        if (expected != published) throw BlockConflict(expected, published)
        try {
            val number = expected / BLOCKS_PER_SEGMENT
            val segment = segments.computeIfAbsent(number) { Segment.open(directory, number, true) }
            segment.append(bytes)
            if (segment.size == BLOCKS_PER_SEGMENT) segments[number] = segment.seal()
            published = expected + 1
            return true
        } catch (failure: IOException) {
            writeFailed = true
            throw failure
        }
    }

    fun read(number: Long): ByteArray {
        if (number >= published) throw MissingBlock(number)
        return segment(number).read(slot(number), sealedReads)
    }

    fun range(first: Long, count: Int): BlockRange {
        val available = published
        if (first >= available || count > available - first) throw MissingBlock(first, count)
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
        return BlockRange(lengths, spans)
    }

    private fun segment(number: Long): Segment =
        segments.computeIfAbsent(number / BLOCKS_PER_SEGMENT) { Segment.open(directory, it, false) }
    private fun slot(number: Long) = (number % BLOCKS_PER_SEGMENT).toInt()
}

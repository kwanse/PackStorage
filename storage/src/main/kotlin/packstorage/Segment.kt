package packstorage

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.LongBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*

internal const val BLOCKS_PER_SEGMENT = 1024
private const val RECORD_BYTES = 2 * Long.SIZE_BYTES

/** A record stores an end offset and its complement to detect an interrupted index append. */
internal class Segment private constructor(
    val file: Path,
    private val index: Path,
    private val ends: LongBuffer,
    var size: Int,
) {
    private val mappedBody by lazy { MappedBody(file) }
    private val times = file.resolveSibling(file.fileName.toString().removeSuffix(".pack") + ".time")

    fun offset(slot: Int): Long {
        if (slot == 0) return 0
        val record = (slot - 1) * 2
        val end = ends.get(record)
        if (end < 0 || ends.get(record + 1) != end.inv()) {
            throw IOException("Invalid offset at record ${slot - 1} in $index")
        }
        return end
    }

    fun length(slot: Int): Int {
        val length = offset(slot + 1) - offset(slot)
        if (length !in 0..Int.MAX_VALUE.toLong()) throw IOException("Invalid block size at $slot in $index")
        return length.toInt()
    }

    fun append(bytes: ByteArray, storedMillis: Long) {
        val start = offset(size)
        val end = Math.addExact(start, bytes.size.toLong())
        FileChannel.open(file, WRITE).use {
            it.writeFully(ByteBuffer.wrap(bytes), start)
            it.force(true)
        }
        StoredTimes.record(times, size, storedMillis)
        val record = ByteBuffer.allocate(RECORD_BYTES).putLong(end).putLong(end.inv()).flip()
        FileChannel.open(index, WRITE).use {
            it.writeFully(record, size.toLong() * RECORD_BYTES)
            it.force(true)
        }
        ends.put(size * 2, end).put(size * 2 + 1, end.inv())
        size++
    }

    fun read(slot: Int, mode: SealedReadMode): ByteArray {
        val start = offset(slot)
        val bytes = ByteArray(length(slot))
        if (mode == SealedReadMode.MMAP && ends.isReadOnly) {
            mappedBody.read(start, bytes)
        } else {
            FileChannel.open(file, READ).use { it.readFully(ByteBuffer.wrap(bytes), start) }
        }
        return bytes
    }

    companion object {
        fun open(directory: Path, number: Long, last: Boolean): Segment {
            val file = directory.resolve("$number.pack")
            val index = directory.resolve("$number.idx")
            ensurePair(file, index, last)
            val dataSize = Files.size(file)
            val indexSize = Files.size(index)
            if (indexSize > RECORD_BYTES.toLong() * BLOCKS_PER_SEGMENT) {
                throw IOException("Oversized index: $index")
            }
            if (indexSize == BLOCKS_PER_SEGMENT.toLong() * RECORD_BYTES) {
                val sealed = mapSealed(file, index)
                val end = try {
                    sealed.offset(BLOCKS_PER_SEGMENT)
                } catch (torn: IOException) {
                    if (!last) throw torn
                    null
                }
                if (end != null && end == dataSize) return sealed
            }
            val records = ByteBuffer.wrap(Files.readAllBytes(index))
            val ends = LongBuffer.allocate(BLOCKS_PER_SEGMENT * 2)
            var size = 0
            var previous = 0L
            while (records.remaining() >= RECORD_BYTES) {
                val end = records.long
                val complement = records.long
                if (complement != end.inv()) {
                    if (last && !records.hasRemaining()) break
                    throw IOException("Invalid index record $size in $index")
                }
                if (end < previous || end > dataSize || end - previous > Int.MAX_VALUE) {
                    throw IOException("Invalid block boundary at record $size in $index")
                }
                ends.put(size * 2, end).put(size * 2 + 1, complement)
                size++
                previous = end
            }
            if (!last && (size != BLOCKS_PER_SEGMENT || previous != dataSize)) {
                throw IOException("Incomplete sealed segment: $file")
            }
            truncateTail(index, size.toLong() * RECORD_BYTES)
            truncateTail(file, previous)
            return if (size == BLOCKS_PER_SEGMENT) mapSealed(file, index) else Segment(file, index, ends, size)
        }

        private fun mapSealed(file: Path, index: Path): Segment {
            val mapped = FileChannel.open(index, READ).use {
                it.map(FileChannel.MapMode.READ_ONLY, 0, BLOCKS_PER_SEGMENT.toLong() * RECORD_BYTES)
            }
            return Segment(file, index, mapped.asLongBuffer(), BLOCKS_PER_SEGMENT)
        }

        private fun ensurePair(file: Path, index: Path, last: Boolean) {
            if (Files.exists(file) && Files.exists(index)) return
            if (!last || listOf(file, index).any { Files.exists(it) && Files.size(it) > 0 }) {
                throw IOException("Missing segment file or index for $file")
            }
            FileChannel.open(file, CREATE, WRITE).close()
            FileChannel.open(index, CREATE, WRITE).close()
            syncDirectory(file.parent)
        }

        private fun truncateTail(path: Path, committedBytes: Long) {
            if (Files.size(path) == committedBytes) return
            FileChannel.open(path, WRITE).use { it.truncate(committedBytes).force(true) }
        }
    }

    fun seal(): Segment = mapSealed(file, index)
}

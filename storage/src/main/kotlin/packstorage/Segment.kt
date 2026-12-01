package packstorage

import java.io.IOException
import java.nio.ByteBuffer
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
    private val ends: LongArray,
    var size: Int,
) {
    fun offset(slot: Int): Long = if (slot == 0) 0 else ends[slot - 1]

    fun append(bytes: ByteArray) {
        val start = offset(size)
        val end = Math.addExact(start, bytes.size.toLong())
        FileChannel.open(file, WRITE).use {
            it.writeFully(ByteBuffer.wrap(bytes), start)
            it.force(true)
        }
        val record = ByteBuffer.allocate(RECORD_BYTES).putLong(end).putLong(end.inv()).flip()
        FileChannel.open(index, WRITE).use {
            it.writeFully(record, size.toLong() * RECORD_BYTES)
            it.force(true)
        }
        ends[size] = end
        size++
    }

    fun read(slot: Int): ByteArray {
        val start = offset(slot)
        val bytes = ByteArray(Math.toIntExact(offset(slot + 1) - start))
        FileChannel.open(file, READ).use { it.readFully(ByteBuffer.wrap(bytes), start) }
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
            val records = ByteBuffer.wrap(Files.readAllBytes(index))
            val ends = LongArray(BLOCKS_PER_SEGMENT)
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
                ends[size++] = end
                previous = end
            }
            if (!last && (size != BLOCKS_PER_SEGMENT || previous != dataSize)) {
                throw IOException("Incomplete sealed segment: $file")
            }
            truncateTail(index, size.toLong() * RECORD_BYTES)
            truncateTail(file, previous)
            return Segment(file, index, ends, size)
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
}

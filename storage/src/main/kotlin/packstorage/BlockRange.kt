package packstorage

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ

internal data class FileSpan(val file: Path, val start: Long, val end: Long)

/** Boundaries and immutable file spans captured at the time of the read. */
class BlockRange internal constructor(
    val lengths: IntArray,
    private val spans: List<FileSpan>,
) {
    val byteCount: Long = spans.sumOf { it.end - it.start }

    /** Concatenates the original payloads, reading each segment in one forward pass. */
    fun writeTo(output: OutputStream) {
        if (byteCount == 0L) return
        val buffer = ByteBuffer.allocate(minOf(byteCount, 64L * 1024).toInt())
        for (span in spans) {
            FileChannel.open(span.file, READ).use { channel ->
                var position = span.start
                while (position < span.end) {
                    val size = minOf(buffer.capacity().toLong(), span.end - position).toInt()
                    buffer.clear().limit(size)
                    channel.readFully(buffer, position)
                    output.write(buffer.array(), 0, size)
                    position += size
                }
            }
        }
    }
}

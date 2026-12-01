package packstorage

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ

internal data class FileSpan(val file: Path, val start: Long, val end: Long)

/** A range may be streamed while its store is open and all requested blocks still exist. */
class BlockRange internal constructor(
    val lengths: IntArray,
    private val spans: List<FileSpan>,
    private val whileReadable: (() -> Unit) -> Unit,
) {
    val byteCount: Long = spans.sumOf { it.end - it.start }

    /** Concatenates the original payloads, reading each segment in one forward pass. */
    fun writeTo(output: OutputStream) = writeTo(output) {}

    /** Runs the response preamble only after revalidation, under the same read lock as the payload. */
    fun writeTo(output: OutputStream, beforeBody: () -> Unit) = whileReadable {
        beforeBody()
        copyTo(output)
    }

    private fun copyTo(output: OutputStream) {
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

package packstorage

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*

/** A logical range is contiguous until EOF, then continues at byte zero. */
internal class RingBody(private val path: Path, private val capacity: Long) {
    init {
        verifySize()
    }

    fun verifySize() {
        if (Files.size(path) != capacity) throw IOException("Incorrect ring body size: $path")
    }

    fun spans(start: Long, length: Long): List<FileSpan> {
        val first = minOf(length, capacity - start)
        val span = FileSpan(path, start, start + first)
        return if (length == first) listOf(span) else listOf(span, FileSpan(path, 0, length - first))
    }

    fun read(start: Long, length: Int): ByteArray {
        val buffer = ByteBuffer.allocate(length)
        FileChannel.open(path, READ).use { file ->
            transfer(buffer, start, file::readFully)
        }
        return buffer.array()
    }

    fun write(start: Long, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        FileChannel.open(path, WRITE).use { file ->
            transfer(ByteBuffer.wrap(bytes), start, file::writeFully)
            file.force(true)
        }
    }

    private inline fun transfer(buffer: ByteBuffer, start: Long, part: (ByteBuffer, Long) -> Unit) {
        val length = buffer.remaining()
        val available = capacity - start
        if (length > available) {
            buffer.limit(available.toInt())
            part(buffer, start)
            buffer.limit(length)
            part(buffer, 0)
        } else {
            part(buffer, start)
        }
    }

    companion object {
        fun create(path: Path, settings: RingSettings) {
            FileChannel.open(path, CREATE_NEW, WRITE).use { file ->
                if (settings.preallocate) {
                    if (!FileAllocation.reserve(path, settings.capacityBytes)) fill(file, settings.capacityBytes)
                } else {
                    file.writeFully(ByteBuffer.allocate(1), settings.capacityBytes - 1)
                }
                file.force(true)
            }
        }

        // Extending the length alone can leave holes. Initialize the file in bounded sequential writes.
        private fun fill(file: FileChannel, capacity: Long) {
            val zeros = ByteBuffer.allocateDirect(minOf(capacity, 1024L * 1024).toInt())
            var position = 0L
            while (position < capacity) {
                val length = minOf(zeros.capacity().toLong(), capacity - position).toInt()
                zeros.clear().limit(length)
                file.writeFully(zeros, position)
                position += length
            }
        }
    }
}

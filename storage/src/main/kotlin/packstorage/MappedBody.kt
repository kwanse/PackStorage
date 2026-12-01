package packstorage

import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.util.concurrent.ConcurrentHashMap

enum class SealedReadMode { POSITIONAL, MMAP }

/** Only immutable payloads are mapped. A block may cross the JVM buffer's window boundary. */
internal class MappedBody(private val file: Path) {
    private val fileSize = Files.size(file)
    private val windows = ConcurrentHashMap<Long, ByteBuffer>()

    fun read(start: Long, dst: ByteArray) {
        if (start > fileSize - dst.size) throw EOFException("Block extends past $file")
        var copied = 0
        while (copied < dst.size) {
            val position = start + copied
            val windowStart = position / WINDOW_BYTES * WINDOW_BYTES
            val window = windows.computeIfAbsent(windowStart, ::mapWindow)
            val local = (position - windowStart).toInt()
            val length = minOf(window.limit() - local, dst.size - copied)
            window.get(local, dst, copied, length)
            copied += length
        }
    }

    private fun mapWindow(start: Long): ByteBuffer = FileChannel.open(file, READ).use {
        it.map(FileChannel.MapMode.READ_ONLY, start, minOf(WINDOW_BYTES, fileSize - start))
    }

    private companion object {
        const val WINDOW_BYTES = 1L shl 30
    }
}

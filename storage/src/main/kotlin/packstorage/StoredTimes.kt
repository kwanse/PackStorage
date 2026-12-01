package packstorage

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*

internal object StoredTimes {
    private const val BYTES = 2 * Long.SIZE_BYTES

    fun record(path: Path, slot: Int, millis: Long) {
        val exists = Files.exists(path)
        FileChannel.open(path, CREATE, WRITE).use { channel ->
            val record = ByteBuffer.allocate(BYTES).putLong(millis).putLong(millis.inv()).flip()
            channel.writeFully(record, slot.toLong() * BYTES)
            channel.force(true)
        }
        if (!exists) syncDirectory(path.parent)
    }

    fun select(path: Path, count: Int, matches: (Long) -> Boolean, mark: (Int) -> Unit) {
        if (!Files.exists(path)) return
        FileChannel.open(path, READ).use { channel ->
            // Only the committed prefix matters. A legacy suffix or sparse legacy slot has no recorded age.
            val length = minOf(channel.size(), count.toLong() * BYTES).toInt()
            if (length % BYTES != 0) throw IOException("Incomplete stored time in $path")
            val records = ByteBuffer.allocate(length)
            channel.readFully(records, 0)
            records.flip()
            for (slot in 0 until length / BYTES) {
                val millis = records.long
                val inverse = records.long
                if (millis == 0L && inverse == 0L) continue
                if (millis.inv() != inverse) throw IOException("Invalid stored time at $path slot $slot")
                if (matches(millis)) mark(slot)
            }
        }
    }
}

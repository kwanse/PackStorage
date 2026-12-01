package packstorage

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.*
import java.util.BitSet
import java.util.zip.CRC32C

/** The pending count makes the two file replacements replayable before any later append. */
internal class SegmentDeletion(val slots: BitSet, val pending: Int = 0) {
    fun save(directory: Path, number: Long) {
        val bytes = ByteBuffer.allocate(FILE_BYTES)
        bytes.putInt(MAGIC).putInt(pending).put(slots.toByteArray())
        bytes.putInt(FILE_BYTES - 4, checksum(bytes.array()))
        replaceFile(directory.resolve("$number.del"), bytes.array())
    }

    fun finishReset(directory: Path, number: Long): SegmentDeletion {
        val index = ByteBuffer.allocate(pending * 2 * Long.SIZE_BYTES)
        repeat(pending) { index.putLong(0).putLong(-1L) }
        // Replace inodes, since readers may have mapped the previous generation.
        replaceFile(directory.resolve("$number.idx"), index.array())
        replaceFile(directory.resolve("$number.pack"), byteArrayOf())
        Files.deleteIfExists(directory.resolve("$number.time"))
        return SegmentDeletion(slots).also { it.save(directory, number) }
    }

    companion object {
        private const val MAGIC = 0x50534431
        private const val FILE_BYTES = 12 + BLOCKS_PER_SEGMENT / 8

        fun load(directory: Path, number: Long): SegmentDeletion {
            val path = directory.resolve("$number.del")
            val bytes = Files.readAllBytes(path)
            if (bytes.size != FILE_BYTES) throw IOException("Invalid deletion file: $path")
            val buffer = ByteBuffer.wrap(bytes)
            if (buffer.int != MAGIC || buffer.getInt(FILE_BYTES - 4) != checksum(bytes)) {
                throw IOException("Damaged deletion file: $path")
            }
            val pending = buffer.int
            val slots = BitSet.valueOf(bytes.copyOfRange(8, FILE_BYTES - 4))
            if (pending !in 0..BLOCKS_PER_SEGMENT || (pending > 0 && slots.nextClearBit(0) != pending)) {
                throw IOException("Invalid pending reset: $path")
            }
            return SegmentDeletion(slots, pending)
        }

        private fun checksum(bytes: ByteArray) = CRC32C().apply { update(bytes, 0, FILE_BYTES - 4) }.value.toInt()
    }
}

private fun replaceFile(file: Path, bytes: ByteArray) {
    val temp = file.resolveSibling(".${file.fileName}.new")
    FileChannel.open(temp, CREATE, WRITE, TRUNCATE_EXISTING).use {
        it.writeFully(ByteBuffer.wrap(bytes), 0)
        it.force(true)
    }
    Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING)
    syncDirectory(file.parent)
}

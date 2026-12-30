package packstorage

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.CRC32C

/** Replace both copies together so a damaged copy can never roll back a committed eviction. */
internal object RingSnapshot {
    private const val MAGIC = 0x50535231 // PSR1
    private const val HEADER = 40
    private const val ENTRY = 12
    private const val CHECKSUM = 4
    const val MAX_BLOCKS = (Int.MAX_VALUE / 2 - HEADER - CHECKSUM) / ENTRY

    fun save(file: Path, index: RingIndex) {
        val size = HEADER + index.count * ENTRY + CHECKSUM
        val buffer = ByteBuffer.allocate(size * 2)
        val settings = index.settings
        buffer.putInt(MAGIC).putInt(settings.maxBlocks).putLong(settings.capacityBytes)
        buffer.putInt(if (settings.preallocate) 1 else 0)
        buffer.putLong(index.first).putLong(index.head).putInt(index.count)
        for (number in index.first until index.next) {
            buffer.putInt(index.encodedSize(number)).putLong(index.storedMillis(number))
        }
        val bytes = buffer.array()
        buffer.putInt(checksum(bytes, 0, size))
        bytes.copyInto(bytes, size, 0, size)
        replaceFile(file, bytes)
    }

    fun load(file: Path, settings: RingSettings): RingIndex {
        val length = Files.size(file)
        val largest = 2L * (HEADER + settings.maxBlocks * ENTRY + CHECKSUM)
        if (length !in (2L * (HEADER + CHECKSUM))..largest || length % 2 != 0L) {
            throw IOException("Invalid ring index size or changed slot count: $file")
        }
        val bytes = Files.readAllBytes(file)
        val size = bytes.size / 2
        val buffer = validCopy(bytes, size) ?: throw IOException("Damaged ring index: $file")
        val mode = if (settings.preallocate) 1 else 0
        if (buffer.int != MAGIC || buffer.int != settings.maxBlocks ||
            buffer.long != settings.capacityBytes || buffer.int != mode) {
            throw IOException("Ring format, capacity, slot count or preallocation mismatch: $file")
        }
        val first = buffer.long
        val head = buffer.long
        val count = buffer.int
        if (count !in 0..settings.maxBlocks || size != HEADER + count * ENTRY + CHECKSUM ||
            first < 0 || first > Long.MAX_VALUE - count || head !in 0 until settings.capacityBytes) {
            throw IOException("Invalid ring bounds: $file")
        }
        val index = RingIndex(settings, first, head)
        repeat(count) {
            val encodedSize = buffer.int
            if ((it == 0 && encodedSize < 0) || !index.fits(RingIndex.lengthOf(encodedSize))) {
                throw IOException("Invalid ring entry $it: $file")
            }
            index.append(encodedSize, buffer.long)
        }
        return index
    }

    private fun validCopy(bytes: ByteArray, size: Int): ByteBuffer? {
        for (offset in intArrayOf(0, size)) {
            val buffer = ByteBuffer.wrap(bytes, offset, size)
            if (buffer.getInt(offset + size - CHECKSUM) == checksum(bytes, offset, size)) return buffer
        }
        return null
    }

    private fun checksum(bytes: ByteArray, start: Int, size: Int) =
        CRC32C().apply { update(bytes, start, size - CHECKSUM) }.value.toInt()
}

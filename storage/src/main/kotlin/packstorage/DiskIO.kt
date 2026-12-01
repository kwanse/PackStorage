package packstorage

import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ

internal fun FileChannel.readFully(buffer: ByteBuffer, start: Long) {
    var position = start
    while (buffer.hasRemaining()) {
        val count = read(buffer, position)
        if (count < 0) throw EOFException("Unexpected end of file at byte $position")
        position += count
    }
}

internal fun FileChannel.writeFully(buffer: ByteBuffer, start: Long) {
    var position = start
    while (buffer.hasRemaining()) position += write(buffer, position)
}

internal fun syncDirectory(directory: Path) {
    FileChannel.open(directory, READ).use { it.force(true) }
}

internal fun createDirectory(directory: Path) {
    if (Files.isDirectory(directory)) return
    val parent = directory.parent
    createDirectory(parent)
    try {
        Files.createDirectory(directory)
    } catch (exists: FileAlreadyExistsException) {
        if (!Files.isDirectory(directory)) throw exists
    }
    syncDirectory(parent)
}

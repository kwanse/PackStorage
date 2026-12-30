package packstorage

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Platform
import java.io.IOException
import java.nio.file.Path
import java.util.logging.Logger

/** Operates on an empty staging file. Other filesystems can fall back to sequential initialization. */
internal object FileAllocation {
    private const val O_RDWR = 2
    private const val F_PREALLOCATE = 42
    private const val F_ALLOCATECONTIG = 2
    private const val F_ALLOCATEALL = 4
    private const val F_PEOFPOSMODE = 3
    private val logger = Logger.getLogger(FileAllocation::class.java.name)
    private val libc by lazy { Native.load(Platform.C_LIBRARY_NAME, LibC::class.java) }

    fun reserve(path: Path, size: Long): Boolean {
        try {
            if (!Platform.is64Bit() || !(Platform.isMac() || Platform.isLinux())) return false
            val fd = libc.open(path.toString(), O_RDWR)
            if (fd < 0) return false
            try {
                return if (Platform.isMac()) macReserve(fd, size) else libc.posix_fallocate(fd, 0, size) == 0
            } finally {
                if (libc.close(fd) != 0) throw IOException("Cannot close preallocation descriptor for $path")
            }
        } catch (error: LinkageError) {
            logger.warning("Native preallocation unavailable: ${error.message}")
            return false
        }
    }

    private fun macReserve(fd: Int, size: Long): Boolean {
        // Darwin fstore_t contains two 32-bit flags followed by three 64-bit off_t fields.
        Memory(32).use { request ->
            request.clear()
            request.setInt(4, F_PEOFPOSMODE)
            request.setLong(16, size)
            for (flags in intArrayOf(F_ALLOCATEALL or F_ALLOCATECONTIG, F_ALLOCATEALL)) {
                request.setInt(0, flags)
                if (libc.fcntl(fd, F_PREALLOCATE, request) == 0) {
                    return libc.ftruncate(fd, size) == 0
                }
            }
            return false
        }
    }

    private interface LibC : Library {
        fun open(path: String, flags: Int): Int
        fun close(fd: Int): Int
        fun fcntl(fd: Int, operation: Int, vararg args: Any): Int
        fun ftruncate(fd: Int, length: Long): Int
        fun posix_fallocate(fd: Int, offset: Long, length: Long): Int
    }
}

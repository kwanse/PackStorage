package packstorage

import java.time.Instant

/** Logical block numbers keep increasing even after deletion or physical reuse. */
internal interface KeyLog {
    fun append(expected: Long, bytes: ByteArray): Boolean
    fun read(number: Long): ByteArray
    fun range(first: Long, count: Int, whileOpen: (() -> Unit) -> Unit): BlockRange
    fun delete(first: Long, count: Long): Long
    fun deleteStoredBetween(from: Instant?, before: Instant): Long
}

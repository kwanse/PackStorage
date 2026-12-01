package packstorage.client

import java.time.Instant
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class TimeBlockIndexTest {
    @Test fun `date and timezone map to a half open block window even with missing seconds`() {
        val index = TimeBlockIndex()
        val start = Instant.parse("2026-11-30T23:50:00Z").epochSecond
        val first = BlockWindow(7, start, start + 1003)
        index.record(first)
        index.record(first)
        index.record(BlockWindow(8, start + 1010, start + 2010))
        assertEquals(7L, index.find(Instant.parse("2026-12-01T09:00:00+09:00")))
        assertEquals(7L, index.find(Instant.ofEpochSecond(start + 1002, 999999999)))
        assertNull(index.find(Instant.ofEpochSecond(start + 1003)))
        assertEquals(8L, index.find(Instant.ofEpochSecond(start + 1010)))
        assertNull(index.find(Instant.ofEpochSecond(start + 2010)))
    }

    @Test fun `wide sparse windows and instants before the epoch resolve without filling the gap`() {
        val index = TimeBlockIndex()
        index.record(BlockWindow(0, -2500, -1400))
        index.record(BlockWindow(1, 55, 31536000000L))
        assertEquals(0L, index.find(Instant.ofEpochSecond(-1500)))
        assertNull(index.find(Instant.ofEpochSecond(-500)))
        assertEquals(1L, index.find(Instant.ofEpochSecond(86400)))
        assertThrows(IllegalArgumentException::class.java) { index.record(BlockWindow(2, 60, 70)) }
    }
}

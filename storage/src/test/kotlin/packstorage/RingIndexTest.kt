package packstorage

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class RingIndexTest {
    @TempDir lateinit var root: Path
    private val settings = RingSettings(capacityBytes = 10, maxBlocks = 3)

    @Test fun `slot reuse is independent of the byte wrap and preserves holes across restart`() {
        val index = RingIndex(settings)
        index.append(6, 100)
        index.append(2, 200)
        index.append(0, 300)
        assertFalse(index.fits(0))
        assertEquals(1L, index.delete(2, 1))
        assertFalse(index.fits(0))
        assertEquals(1L, index.delete(0, 1))
        index.append(5, 400)
        val file = root.resolve("index")
        RingSnapshot.save(file, index)
        val reopened = RingSnapshot.load(file, settings)
        assertEquals(1L, reopened.first)
        assertEquals(4L, reopened.next)
        assertEquals(3L, reopened.tail)
        assertEquals(7L, reopened.usedBytes)
        assertFalse(reopened.contains(0))
        assertFalse(reopened.contains(2))
        assertEquals(8L, reopened.offset(3))
        assertEquals(400L, reopened.storedMillis(3))
        assertEquals(1L, reopened.delete(1, 1))
        assertEquals(3L, reopened.first)
        assertEquals(5L, reopened.usedBytes)
        assertEquals(1L, reopened.delete(0, Long.MAX_VALUE))
        assertEquals(4L, reopened.next)
        assertEquals(0L, reopened.usedBytes)
    }

    @Test fun `a damaged copy never resurrects an older generation`() {
        val file = root.resolve("index")
        val index = RingIndex(settings)
        index.append(8, 100)
        RingSnapshot.save(file, index)
        index.delete(0, 1)
        index.append(10, 200)
        RingSnapshot.save(file, index)
        val damaged = Files.readAllBytes(file)
        damaged[0] = 0
        Files.write(file, damaged)
        val recovered = RingSnapshot.load(file, settings)
        assertFalse(recovered.contains(0))
        assertTrue(recovered.contains(1))
        assertEquals(10L, recovered.usedBytes)
        damaged[damaged.size / 2] = 0
        Files.write(file, damaged)
        assertThrows(IOException::class.java) { RingSnapshot.load(file, settings) }
    }

    @Test fun `layout is stable while warning and overflow policies can change`() {
        val file = root.resolve("index")
        RingSnapshot.save(file, RingIndex(settings))
        for (change in listOf(settings.copy(capacityBytes = 20), settings.copy(maxBlocks = 6),
            settings.copy(preallocate = false))) {
            assertThrows(IOException::class.java) { RingSnapshot.load(file, change) }
        }
        val changed = settings.copy(reservePercent = 30, overflow = OverflowPolicy.EVICT_OLDEST)
        assertEquals(7L, RingSnapshot.load(file, changed).settings.warningThreshold)
    }

    @Test fun `large offsets and numbers survive wrap and a saturated deletion bound`() {
        val capacity = Long.MAX_VALUE
        val index = RingIndex(RingSettings(capacity), Long.MAX_VALUE - 2, capacity - 2)
        index.append(4, 0)
        index.append(1, 1)
        assertEquals(2L, index.offset(Long.MAX_VALUE - 1))
        assertEquals(2L, index.delete(Long.MAX_VALUE - 2, Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, index.first)
    }
}

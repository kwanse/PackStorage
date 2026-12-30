package packstorage

enum class OverflowPolicy { REJECT, EVICT_OLDEST }

/** The reserve is part of this key's capacity. Crossing it raises a warning and still permits writes. */
data class RingSettings(
    val capacityBytes: Long = 3_000_000_000L,
    val maxBlocks: Int = 4096,
    val reservePercent: Int = 20,
    val preallocate: Boolean = true,
    val overflow: OverflowPolicy = OverflowPolicy.REJECT,
) {
    init {
        require(capacityBytes > 0) { "Ring capacity must be positive" }
        require(maxBlocks in 1..RingSnapshot.MAX_BLOCKS) { "Invalid ring slot count: $maxBlocks" }
        require(reservePercent in 0..99) { "Reserve percentage must be in 0..99" }
    }

    internal val warningThreshold: Long
        get() = capacityBytes - capacityBytes / 100 * reservePercent - capacityBytes % 100 * reservePercent / 100
}

class RingFull(message: String) : IllegalStateException(message)

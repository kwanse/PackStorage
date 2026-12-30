package packstorage.server

import org.springframework.boot.context.properties.ConfigurationProperties
import packstorage.OverflowPolicy
import packstorage.RingPolicy
import packstorage.RingSettings
import packstorage.UnlistedKeys

@ConfigurationProperties(prefix = "packstorage.ring", ignoreUnknownFields = false)
class RingProperties {
    var maxTotalBytes = Long.MAX_VALUE
    var minFreeBytes = 0L
    var unlisted: UnlistedKeys? = null
    var defaults = Options()
    var keys: List<Registration> = emptyList()

    fun policy(): RingPolicy {
        val base = defaults.resolve(RingSettings())
        val registered = keys.associate { it.name to it.resolve(base) }
        require(registered.size == keys.size) { "Duplicate ring key" }
        val fallback = if (keys.isEmpty()) UnlistedKeys.APPEND else UnlistedKeys.REJECT
        return RingPolicy(registered, unlisted ?: fallback, maxTotalBytes, minFreeBytes)
    }

    class Registration : Options() {
        var name: String = ""
    }

    open class Options {
        var capacityBytes: Long? = null
        var maxBlocks: Int? = null
        var reservePercent: Int? = null
        var preallocate: Boolean? = null
        var overflow: OverflowPolicy? = null

        fun resolve(base: RingSettings) = RingSettings(
            capacityBytes = capacityBytes ?: base.capacityBytes,
            maxBlocks = maxBlocks ?: base.maxBlocks,
            reservePercent = reservePercent ?: base.reservePercent,
            preallocate = preallocate ?: base.preallocate,
            overflow = overflow ?: base.overflow,
        )
    }
}

package packstorage

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.time.Clock
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

enum class UnlistedKeys { APPEND, REJECT }

class UnlistedKey : IllegalStateException("Key is not registered for writes")

class RingPolicy(
    keys: Map<String, RingSettings> = emptyMap(),
    val unlisted: UnlistedKeys = UnlistedKeys.APPEND,
    maxTotalBytes: Long = Long.MAX_VALUE,
    internal val minFreeBytes: Long = 0,
) {
    internal val keys = keys.toMap()

    init {
        require(maxTotalBytes >= 0 && minFreeBytes >= 0) { "Negative disk budget" }
        var remaining = maxTotalBytes
        for ((key, settings) in this.keys) {
            require(key.isNotEmpty()) { "An empty key cannot be registered" }
            require(settings.capacityBytes <= remaining) { "Configured rings exceed maxTotalBytes" }
            remaining -= settings.capacityBytes
        }
    }
}

internal fun keyDigest(key: String): String {
    val bytes = key.encodeToByteArray(throwOnInvalidSequence = true)
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return HexFormat.of().formatHex(digest)
}

/** Only registered keys can allocate rings. Existing layouts must agree with the configuration on restart. */
internal class RingStorage(root: Path, private val policy: RingPolicy, private val clock: Clock) {
    private val directory = root.resolve("rings")
    private val logs = ConcurrentHashMap<String, RingLog>()
    val active: Collection<RingLog> get() = logs.values

    init {
        val registered = policy.keys.keys.associateBy(::keyDigest)
        for (digest in registered.keys) {
            if (Files.exists(root.resolve(digest))) throw IOException("Cannot convert an append log to a ring: $digest")
        }
        if (Files.exists(directory)) {
            Files.newDirectoryStream(directory).use { entries ->
                for (path in entries) {
                    val name = path.fileName.toString()
                    if (name == STAGING) {
                        discardStaging(path)
                        continue
                    }
                    val key = registered[name] ?: throw IOException("Missing configuration for ring $path")
                    logs[key] = RingLog(path, policy.keys.getValue(key), clock)
                }
            }
        }
    }

    fun find(key: String): RingLog? = logs[key]

    fun forAppend(key: String, number: Long, length: Int): RingLog? {
        val settings = policy.keys[key]
        if (settings == null) {
            if (policy.unlisted == UnlistedKeys.REJECT) throw UnlistedKey()
            return null
        }
        return logs.computeIfAbsent(key) {
            if (number != 0L) throw BlockConflict(number, 0)
            if (length > settings.capacityBytes) throw RingFull("Block exceeds ring capacity")
            create(key, settings)
        }
    }

    @Synchronized
    private fun create(key: String, settings: RingSettings): RingLog {
        createDirectory(directory)
        val path = directory.resolve(keyDigest(key))
        if (!Files.exists(path)) {
            val staging = directory.resolve(STAGING)
            if (Files.exists(staging)) discardStaging(staging)
            val available = Files.getFileStore(directory).usableSpace
            if (settings.capacityBytes > available - policy.minFreeBytes) {
                throw RingFull("Not enough free space to provision ring")
            }
            Files.createDirectory(staging)
            try {
                RingBody.create(staging.resolve("ring.pack"), settings)
                RingSnapshot.save(staging.resolve("ring.idx"), RingIndex(settings))
                Files.move(staging, path, ATOMIC_MOVE)
                syncDirectory(directory)
            } catch (failure: IOException) {
                if (Files.exists(staging)) discardStaging(staging)
                throw failure
            }
        }
        return RingLog(path, settings, clock)
    }

    fun close() = logs.clear()

    private fun discardStaging(path: Path) {
        for (name in listOf("ring.pack", "ring.idx", ".ring.idx.new")) Files.deleteIfExists(path.resolve(name))
        Files.delete(path)
    }

    private companion object {
        const val STAGING = ".creating"
    }
}

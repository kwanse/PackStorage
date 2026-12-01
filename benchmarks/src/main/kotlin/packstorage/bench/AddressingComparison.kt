package packstorage.bench

import java.nio.ByteBuffer
import java.nio.LongBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.random.Random
import packstorage.BlockStore

private const val BYTES = 4096
private const val SAMPLES = 20_000
private const val WARMUP = 5_000
private const val SEALED_BLOCKS = 1024
@Volatile private var resultBytes = ByteArray(0)

fun main() {
    compare(keys = 526, blocks = 8)
    compare(keys = 1, blocks = SEALED_BLOCKS)
}

private data class Request(val key: String, val slot: Int)

private fun compare(keys: Int, blocks: Int) {
    val root = Files.createTempDirectory("packstorage-addressing-")
    try {
        BlockStore(root).use { store ->
            val files = prepare(store, root, keys, blocks)
            val requests = requests(files.keys.toList(), blocks)
            val scratch = ByteBuffer.allocate(64 * 1024)
            val readers = linkedMapOf<String, (Request) -> ByteArray>(
                "engine-direct" to { store.read(it.key, it.slot.toLong()) },
                "direct" to { files.getValue(it.key).direct(it.slot) },
                "sum-lengths" to { files.getValue(it.key).sumThenRead(it.slot) },
                "scan-body" to { files.getValue(it.key).scanBody(it.slot, scratch) },
            )
            for ((key, segment) in files) {
                repeat(blocks) { slot ->
                    val expected = store.read(key, slot.toLong())
                    check(segment.direct(slot).contentEquals(expected))
                    check(segment.sumThenRead(slot).contentEquals(expected))
                    check(segment.scanBody(slot, scratch).contentEquals(expected))
                }
            }
            val meanBlocks = requests.map { it.slot + 1 }.average()
            println("keys=$keys blocks/key=$blocks bytes=$BYTES samples=$SAMPLES warm-page-cache")
            println("scan-body mean prefix including target: %.2f blocks, %.2f KiB".format(meanBlocks, meanBlocks * 4))
            measureReaders(readers, requests)
        }
    } finally {
        Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }
}

private fun prepare(store: BlockStore, root: Path, keys: Int, blocks: Int): Map<String, SegmentFile> {
    val names = List(keys) { "key-$it" }
    val payload = ByteBuffer.wrap(Random(1).nextBytes(BYTES))
    repeat(blocks) { slot ->
        names.forEachIndexed { keyNo, key ->
            payload.putInt(0, keyNo).putInt(4, slot)
            store.append(key, slot.toLong(), payload.array())
        }
    }
    return names.associateWith { key ->
        val digest = MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray())
        SegmentFile(root.resolve(HexFormat.of().formatHex(digest)), blocks)
    }
}

private fun requests(keys: List<String>, blocks: Int): List<Request> {
    val random = Random(2)
    val keyOrder = IntArray(SAMPLES) { random.nextInt(keys.size) }
    return List(SAMPLES) { Request(keys[keyOrder[it]], random.nextInt(blocks)) }
}

private fun measureReaders(readers: Map<String, (Request) -> ByteArray>, requests: List<Request>) {
    val methods = readers.entries.toList()
    val results = readers.keys.associateWith { mutableListOf<LatencyMicros>() }
    repeat(WARMUP) { i -> for (method in methods) resultBytes = method.value(requests[i]) }
    // Each reader occupies each position once. Every pass replays the exact same requests.
    for (round in methods.indices) {
        for (i in methods.indices) {
            val method = methods[(round + i) % methods.size]
            results.getValue(method.key).add(measureLatency(requests.size) { resultBytes = method.value(requests[it]) })
        }
    }
    for ((name, times) in results) {
        val p99 = times.map { it.p99 }.sorted()
        val p50 = times.map { it.p50 }.sorted()
        fun median(values: List<Double>) = (values[1] + values[2]) / 2
        println("$name p50=%.2f us p99=%.2f us round-p99=%s".format(median(p50), median(p99),
            p99.joinToString("/") { "%.2f".format(it) }))
    }
}

/** All three comparison paths open the same payload file once per request and return a new byte array. */
private class SegmentFile(directory: Path, blocks: Int) {
    private val body = directory.resolve("0.pack")
    private val ends: LongBuffer
    private val lengths: IntArray

    init {
        val index = directory.resolve("0.idx")
        val records = if (blocks == SEALED_BLOCKS) {
            FileChannel.open(index, READ).use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) }
        } else {
            ByteBuffer.wrap(Files.readAllBytes(index))
        }
        ends = records.asLongBuffer()
        lengths = IntArray(blocks) { Math.toIntExact(boundary(it + 1) - boundary(it)) }
        check(boundary(blocks) == Files.size(body))
    }

    private fun boundary(slot: Int): Long {
        if (slot == 0) return 0L
        val index = (slot - 1) * 2
        val end = ends.get(index)
        check(ends.get(index + 1) == end.inv())
        return end
    }

    fun direct(slot: Int): ByteArray {
        val start = boundary(slot)
        return readAt(start, Math.toIntExact(boundary(slot + 1) - start))
    }

    private fun prefixLength(slot: Int): Long {
        var prefix = 0L
        for (i in 0 until slot) prefix += lengths[i]
        return prefix
    }

    fun sumThenRead(slot: Int): ByteArray = readAt(prefixLength(slot), lengths[slot])

    private fun readAt(start: Long, length: Int): ByteArray {
        val bytes = ByteArray(length)
        val dst = ByteBuffer.wrap(bytes)
        FileChannel.open(body, READ).use { channel ->
            while (dst.hasRemaining()) check(channel.read(dst, start + dst.position()) > 0)
        }
        return bytes
    }

    fun scanBody(slot: Int, scratch: ByteBuffer): ByteArray {
        val start = prefixLength(slot)
        val bytes = ByteArray(lengths[slot])
        val end = start + bytes.size
        FileChannel.open(body, READ).use { channel ->
            var position = 0L
            while (position < end) {
                val size = minOf(scratch.capacity().toLong(), end - position).toInt()
                scratch.clear().limit(size)
                while (scratch.hasRemaining()) check(channel.read(scratch) > 0)
                val from = maxOf(start - position, 0L)
                if (from < size) {
                    val dest = maxOf(position - start, 0L).toInt()
                    scratch.get(from.toInt(), bytes, dest, size - from.toInt())
                }
                position += size
            }
        }
        return bytes
    }
}

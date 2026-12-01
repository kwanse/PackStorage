package packstorage.bench

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.random.Random
import packstorage.BlockStore

private const val BYTES = 4096
private const val SAMPLES = 20_000
private const val WARMUP = 5_000
private const val ROUNDS = 4
@Volatile private var resultBytes = ByteArray(0)

fun main() {
    compare(keys = 526, blocks = 8)
    compare(keys = 1, blocks = 1024)
}

private data class Request(val key: String, val slot: Int)

private fun compare(keys: Int, blocks: Int) {
    val root = Files.createTempDirectory("packstorage-addressing-")
    try {
        val indexed = root.resolve("indexed")
        val bodies = Files.createDirectory(root.resolve("bodies"))
        BlockStore(indexed).use { store ->
            val names = List(keys) { "key-$it" }
            val random = Random(1)
            for (slot in 0 until blocks) {
                names.forEachIndexed { keyNo, key ->
                    val raw = random.nextBytes(BYTES)
                    ByteBuffer.wrap(raw).putInt(keyNo).putInt(slot)
                    store.append(key, slot.toLong(), frame(raw))
                }
            }
            for (key in names) {
                val hash = MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray())
                val pack = indexed.resolve(HexFormat.of().formatHex(hash)).resolve("0.pack")
                Files.createLink(bodies.resolve(key), pack)
            }

            val scanner = BoundaryReader()
            val direct: (Request) -> ByteArray = { store.read(it.key, it.slot.toLong()) }
            val scan: (Request) -> ByteArray = { request ->
                Files.newInputStream(bodies.resolve(request.key)).use { scanner.read(it, request.slot) }
            }
            for (key in names) {
                repeat(blocks) { slot ->
                    val request = Request(key, slot)
                    check(scan(request).contentEquals(direct(request)))
                }
            }
            val requests = requests(names, blocks)
            println("keys=$keys blocks/key=$blocks raw bytes=$BYTES reads=$SAMPLES rounds=$ROUNDS warm-page-cache")
            println("mean blocks examined=%.2f".format(requests.map { it.slot + 1 }.average()))
            measureReaders(linkedMapOf("indexed" to direct, "boundary-scan" to scan), requests)
        }
    } finally {
        Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }
}

// Escape both reserved bytes. Only a block terminator can contain a literal zero.
private fun frame(raw: ByteArray): ByteArray {
    val output = ByteArrayOutputStream(raw.size + 64)
    for (byte in raw) {
        when (byte.toInt()) {
            0 -> { output.write(255); output.write(1) }
            -1 -> { output.write(255); output.write(2) }
            else -> output.write(byte.toInt())
        }
    }
    output.write(0)
    return output.toByteArray()
}

/** A forward-only reader. The only reusable state is an I/O buffer. */
private class BoundaryReader {
    private val buffer = ByteArray(64 * 1024)

    fun read(input: InputStream, wanted: Int): ByteArray {
        var ordinal = 0
        var partial: ByteArrayOutputStream? = null
        while (true) {
            val count = input.read(buffer)
            if (count < 0) throw EOFException("Missing terminator for block $wanted")
            var start = 0
            for (i in 0 until count) {
                if (buffer[i] != 0.toByte()) continue
                if (ordinal == wanted) {
                    if (partial == null) return buffer.copyOfRange(start, i + 1)
                    partial.write(buffer, start, i + 1 - start)
                    return partial.toByteArray()
                }
                ordinal++
                start = i + 1
            }
            if (ordinal == wanted && start < count) {
                if (partial == null) partial = ByteArrayOutputStream()
                partial.write(buffer, start, count - start)
            }
        }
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
    repeat(ROUNDS) { round ->
        val order = if (round % 2 == 0) methods else methods.reversed()
        for (method in order) {
            val latency = measureLatency(requests.size) { resultBytes = method.value(requests[it]) }
            results.getValue(method.key).add(latency)
            println("round=${round + 1} ${method.key} p50=%.2f us p99=%.2f us".format(latency.p50, latency.p99))
        }
    }
    for ((name, times) in results) {
        val p50 = median(times.map { it.p50 })
        val p99 = median(times.map { it.p99 })
        println("$name median p50=%.2f us p99=%.2f us".format(p50, p99))
    }
}

private fun median(values: List<Double>): Double {
    val sorted = values.sorted()
    return (sorted[sorted.lastIndex / 2] + sorted[sorted.size / 2]) / 2
}

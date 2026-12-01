package packstorage.bench

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.random.Random
import packstorage.BlockStore
import packstorage.SealedReadMode

@Volatile private var consumed = ByteArray(0)

fun main(args: Array<String>) {
    val keyCount = args.getOrNull(0)?.toInt() ?: 526
    val blocks = args.getOrNull(1)?.toInt() ?: 8
    val bytes = args.getOrNull(2)?.toInt() ?: 4096
    val samples = args.getOrNull(3)?.toInt() ?: 20000
    val mode = args.getOrNull(4)?.uppercase()?.let(SealedReadMode::valueOf) ?: SealedReadMode.POSITIONAL
    require(keyCount > 0 && blocks > 0 && bytes in 1..(16 * 1024 * 1024) && samples >= 100)
    val directory = Files.createTempDirectory("packstorage-bench-")
    try {
        val keys = List(keyCount) { "key-$it" }
        val payload = Random(1).nextBytes(bytes)
        val random = Random(2)
        val keyOrder = IntArray(samples) { random.nextInt(keyCount) }
        val blockOrder = IntArray(samples) { random.nextInt(blocks) }
        println("keys=$keyCount blocks/key=$blocks bytes/block=$bytes reads=$samples mode=$mode warm-page-cache")
        BlockStore(directory.resolve("store"), mode).use { store ->
            repeat(blocks) { n -> for (key in keys) store.append(key, n.toLong(), payload) }
            val read: (Int) -> Unit = { i -> consumed = store.read(keys[keyOrder[i]], blockOrder[i].toLong()) }
            repeat(minOf(samples, 10000), read)
            sample("random", samples, read)
            sequential(store, keys.first(), blocks, bytes)
            mixed(store, keys, blocks, payload) { sample("random-during-append", samples, read) }
        }
        compareBodyReads(directory.resolve("body.pack"), bytes, samples)
    } finally {
        Files.walk(directory).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }
}

private fun sequential(store: BlockStore, key: String, blocks: Int, bytes: Int) {
    val total = blocks.toLong() * bytes
    val repeats = (64L * 1024 * 1024 / total).coerceIn(1, 4096).toInt()
    val start = System.nanoTime()
    repeat(repeats) { store.readRange(key, 0, blocks).writeTo(OutputStream.nullOutputStream()) }
    val seconds = (System.nanoTime() - start) / 1e9
    println("sequential range=$blocks blocks %.1f MiB/s".format(total * repeats / 1048576.0 / seconds))
}

private fun mixed(store: BlockStore, keys: List<String>, blocks: Int, bytes: ByteArray, reads: () -> Unit) {
    val running = AtomicBoolean(true)
    val started = CountDownLatch(1)
    Executors.newSingleThreadExecutor().use { pool ->
        val writer = pool.submit<Long> {
            var writes = 0L
            try {
                do {
                    val key = keys[(writes % keys.size).toInt()]
                    store.append(key, blocks + writes / keys.size, bytes)
                    writes++
                    started.countDown()
                } while (running.get())
            } finally {
                started.countDown()
            }
            writes
        }
        try {
            started.await()
            reads()
        } finally {
            running.set(false)
            println("concurrent writer completed ${writer.get()} appends")
        }
    }
}

private fun compareBodyReads(path: Path, bytes: Int, samples: Int) {
    val size = 16L * 1024 * 1024
    val block = Random(3).nextBytes(bytes)
    val count = (size / bytes).toInt()
    Files.newOutputStream(path).use { out -> repeat(count) { out.write(block) } }
    val random = Random(4)
    val offsets = IntArray(samples) { random.nextInt(count) * bytes }
    FileChannel.open(path, READ).use { channel ->
        val mapping = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size())
        val positional: (Int) -> Unit = { i ->
            val dst = ByteBuffer.allocate(bytes)
            while (dst.hasRemaining()) {
                check(channel.read(dst, offsets[i].toLong() + dst.position()) > 0)
            }
            consumed = dst.array()
        }
        val mapped: (Int) -> Unit = { i ->
            val dst = ByteArray(bytes)
            mapping.get(offsets[i], dst, 0, bytes)
            consumed = dst
        }
        repeat(minOf(samples, 10000)) {
            positional(it)
            mapped(it)
        }
        sample("body-only, reused channel", samples, positional)
        sample("body-only, reused mmap", samples, mapped)
    }
}

private fun sample(name: String, samples: Int, action: (Int) -> Unit) {
    val latency = measureLatency(samples, action)
    println("$name p50=%.2f us p99=%.2f us".format(latency.p50, latency.p99))
}

internal data class LatencyMicros(val p50: Double, val p99: Double)

internal fun measureLatency(samples: Int, action: (Int) -> Unit): LatencyMicros {
    val nanos = LongArray(samples)
    for (i in nanos.indices) {
        val start = System.nanoTime()
        action(i)
        nanos[i] = System.nanoTime() - start
    }
    nanos.sort()
    fun micros(p: Double) = nanos[ceil(p * samples).toInt() - 1] / 1000.0
    return LatencyMicros(micros(0.50), micros(0.99))
}

package packstorage.server

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.time.Instant
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType.APPLICATION_OCTET_STREAM_VALUE
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException
import packstorage.BlockConflict
import packstorage.BlockStore
import packstorage.MissingBlock
import packstorage.RingFull
import packstorage.UnlistedKey

@RestController
@RequestMapping("/v1/blocks")
class Blocks(
    private val store: BlockStore,
    @Value("\${packstorage.max-block-bytes:16777216}") private val maxBytes: Int,
) {
    init {
        require(maxBytes in 1 until Int.MAX_VALUE)
    }

    @PutMapping("/{number}", consumes = [APPLICATION_OCTET_STREAM_VALUE])
    fun append(
        @RequestParam("key") key: String,
        @PathVariable("number") number: Long,
        request: HttpServletRequest,
    ): ResponseEntity<Void> {
        val created = store.append(key, number, payload(request))
        return ResponseEntity.status(if (created) HttpStatus.CREATED else HttpStatus.NO_CONTENT).build()
    }

    @GetMapping("/{number}", produces = [APPLICATION_OCTET_STREAM_VALUE])
    fun read(@RequestParam("key") key: String, @PathVariable("number") number: Long) = store.read(key, number)

    @DeleteMapping("/{number}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun delete(@RequestParam("key") key: String, @PathVariable("number") number: Long) {
        store.delete(key, number)
    }

    @DeleteMapping(params = ["first", "count", "!before", "!from", "!all"])
    fun deleteRange(
        @RequestParam("key") key: String,
        @RequestParam("first") first: Long,
        @RequestParam("count") count: Int,
    ) = store.delete(key, first, count)

    @DeleteMapping(params = ["before", "!first", "!count", "!all"])
    fun deleteByTime(
        @RequestParam("key") key: String,
        @RequestParam("before") before: Instant,
        @RequestParam("from", required = false) from: Instant?,
    ) = store.deleteByStoredTime(key, before, from)

    @DeleteMapping(params = ["all=true", "!first", "!count", "!before", "!from"])
    fun deleteAll(@RequestParam("key") key: String) = store.deleteAll(key)

    @GetMapping(produces = [APPLICATION_OCTET_STREAM_VALUE])
    fun range(
        @RequestParam("key") key: String,
        @RequestParam("first") first: Long,
        @RequestParam("count") count: Int,
        response: HttpServletResponse,
    ) {
        require(count in 1..65536) { "count must be between 1 and 65536" }
        val range = store.readRange(key, first, count)
        val output = DataOutputStream(BufferedOutputStream(response.outputStream))
        range.writeTo(output) {
            response.contentType = APPLICATION_OCTET_STREAM_VALUE
            response.setContentLengthLong(range.byteCount + count.toLong() * Int.SIZE_BYTES)
            range.lengths.forEach(output::writeInt)
        }
        output.flush()
    }

    private fun payload(request: HttpServletRequest): ByteArray {
        val size = request.contentLengthLong
        if (size > maxBytes) throw ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE)
        if (size >= 0) return ByteArray(size.toInt()).also { DataInputStream(request.inputStream).readFully(it) }
        val bytes = request.inputStream.readNBytes(maxBytes + 1)
        if (bytes.size > maxBytes) throw ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE)
        return bytes
    }

    @ExceptionHandler(MissingBlock::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun missing() = Unit

    @ExceptionHandler(BlockConflict::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun conflict() = Unit

    @ExceptionHandler(RingFull::class)
    @ResponseStatus(HttpStatus.INSUFFICIENT_STORAGE)
    fun full() = Unit

    @ExceptionHandler(UnlistedKey::class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    fun unlisted() = Unit

    @ExceptionHandler(IllegalArgumentException::class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    fun invalid() = Unit
}

package ru.charikov.ytmcar.media

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InputStream

/**
 * Pure-Kotlin helpers for bounded-Range chunked HTTP streaming (unit-tested on JVM).
 */
object ChunkedRangeHelper {
    const val DEFAULT_CHUNK_SIZE_BYTES: Long = 524_288L // 512 KB per bounded Range request

    /**
     * Computes the inclusive byte end and formatted "bytes=start-end" Range header for the next chunk.
     * Always produces a bounded Range (never open-ended "bytes=start-").
     */
    fun buildBoundedRangeHeader(
        start: Long,
        chunkSize: Long = DEFAULT_CHUNK_SIZE_BYTES,
        totalLength: Long = -1L,
        requestedEndExclusive: Long = -1L
    ): Pair<String, Long> {
        require(start >= 0L) { "start must be >= 0" }
        require(chunkSize > 0L) { "chunkSize must be > 0" }
        var end = start + chunkSize - 1L
        if (totalLength > 0L) {
            val maxEnd = totalLength - 1L
            if (end > maxEnd) end = maxEnd
        }
        if (requestedEndExclusive > 0L) {
            val reqMaxEnd = requestedEndExclusive - 1L
            if (end > reqMaxEnd) end = reqMaxEnd
        }
        if (end < start) end = start
        return ("bytes=$start-$end") to (end - start + 1L)
    }

    /**
     * Parses total entity size from an HTTP Content-Range header like "bytes 0-524287/3456789".
     * Returns -1L if missing, wildcard ("*"), or malformed.
     */
    fun parseTotalLengthFromContentRange(header: String?): Long {
        if (header.isNullOrBlank()) return -1L
        val slash = header.lastIndexOf('/')
        if (slash < 0 || slash >= header.length - 1) return -1L
        val tail = header.substring(slash + 1).trim()
        if (tail == "*") return -1L
        return tail.toLongOrNull()?.takeIf { it > 0L } ?: -1L
    }
}

class ChunkedHttpStatusException(
    val responseCode: Int,
    val responseMessage: String,
    val headerFields: Map<String, List<String>>
) : IOException("HTTP $responseCode $responseMessage")

/**
 * Pure-Kotlin chunked bounded-Range reader (zero Android Uri dependency so it runs identically
 * in both Android ExoPlayer and JVM verification harnesses).
 */
class ChunkedRangeStreamReader(
    private val callFactory: Call.Factory,
    private val chunkSizeBytes: Long = ChunkedRangeHelper.DEFAULT_CHUNK_SIZE_BYTES
) {
    private var url: String = ""
    private var extraHeaders: Map<String, String> = emptyMap()
    private var currentPos: Long = 0L
    private var requestedEndExclusive: Long = -1L
    private var totalLength: Long = -1L
    private var currentResponse: Response? = null
    private var currentStream: InputStream? = null
    private var chunkBytesRead: Long = 0L

    @Throws(IOException::class)
    fun open(url: String, position: Long = 0L, length: Long = -1L, headers: Map<String, String> = emptyMap()): Long {
        close()
        this.url = url
        this.extraHeaders = headers
        this.currentPos = position.coerceAtLeast(0L)
        this.requestedEndExclusive = if (length > 0L) this.currentPos + length else -1L
        this.totalLength = -1L

        openNextChunk()
        return when {
            length > 0L -> if (totalLength > 0L) minOf(length, (totalLength - currentPos).coerceAtLeast(0L)) else length
            totalLength > 0L -> (totalLength - currentPos).coerceAtLeast(0L)
            else -> -1L
        }
    }

    @Throws(IOException::class)
    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (true) {
            if (isAtEnd()) return -1
            if (currentStream == null) openNextChunk()
            val stream = currentStream ?: return -1
            val maxToRead = computeMaxRead(length)
            if (maxToRead <= 0) return -1
            val n = stream.read(buffer, offset, maxToRead)
            if (n == -1) {
                val readInChunk = chunkBytesRead
                closeCurrentChunk()
                if (readInChunk == 0L) {
                    // Empty chunk (e.g. 206 with 0 bytes and unknown totalLength): treat as EOF
                    return -1
                }
                if (isAtEnd()) return -1
                continue
            }
            currentPos += n
            chunkBytesRead += n
            return n
        }
    }

    fun close() {
        closeCurrentChunk()
    }

    private fun isAtEnd(): Boolean {
        if (requestedEndExclusive > 0L && currentPos >= requestedEndExclusive) return true
        if (totalLength > 0L && currentPos >= totalLength) return true
        return false
    }

    private fun computeMaxRead(length: Int): Int {
        var cap = length.toLong()
        if (requestedEndExclusive > 0L) cap = minOf(cap, (requestedEndExclusive - currentPos).coerceAtLeast(0L))
        if (totalLength > 0L) cap = minOf(cap, (totalLength - currentPos).coerceAtLeast(0L))
        return cap.toInt().coerceAtLeast(0)
    }

    @Throws(IOException::class)
    private fun openNextChunk() {
        closeCurrentChunk()
        chunkBytesRead = 0L
        val (rangeHeader, _) = ChunkedRangeHelper.buildBoundedRangeHeader(
            start = currentPos,
            chunkSize = chunkSizeBytes,
            totalLength = totalLength,
            requestedEndExclusive = requestedEndExclusive
        )
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Range", rangeHeader)
        for ((k, v) in extraHeaders) {
            if (!k.equals("Range", ignoreCase = true)) reqBuilder.header(k, v)
        }
        val resp = callFactory.newCall(reqBuilder.build()).execute()
        val code = resp.code
        if (code != 206 && code != 200) {
            val hdrs = resp.headers.toMultimap()
            val msg = resp.message
            resp.close()
            throw ChunkedHttpStatusException(code, msg, hdrs)
        }
        val body = resp.body
        if (body == null) {
            resp.close()
            throw IOException("Empty response body for chunked range")
        }
        val parsedTotal = ChunkedRangeHelper.parseTotalLengthFromContentRange(resp.header("Content-Range"))
        if (parsedTotal > 0L) {
            totalLength = parsedTotal
        } else if (code == 200) {
            // HTTP 200 returns the full entity from byte 0, so Content-Length is the total entity length.
            val cl = body.contentLength()
            if (cl > 0L) totalLength = cl
        }
        val stream = body.byteStream()
        if (code == 200 && currentPos > 0L) {
            if (totalLength > 0L && currentPos >= totalLength) {
                try { stream.close() } catch (_: Exception) {}
                resp.close()
                return
            }
            try {
                skipExact(stream, currentPos)
            } catch (e: IOException) {
                try { stream.close() } catch (_: Exception) {}
                resp.close()
                throw e
            }
        }
        currentResponse = resp
        currentStream = stream
    }

    @Throws(IOException::class)
    private fun skipExact(stream: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val discard = ByteArray(8192)
        while (remaining > 0L) {
            val skipped = stream.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
                continue
            }
            val toRead = minOf(remaining, discard.size.toLong()).toInt()
            val n = stream.read(discard, 0, toRead)
            if (n == -1) {
                throw IOException("Premature EOF while skipping $bytesToSkip bytes on HTTP 200 response")
            }
            remaining -= n
        }
    }

    private fun closeCurrentChunk() {
        try { currentStream?.close() } catch (_: Exception) {}
        try { currentResponse?.close() } catch (_: Exception) {}
        currentStream = null
        currentResponse = null
        chunkBytesRead = 0L
    }
}

/**
 * Media3 [DataSource] that streams progressive audio URLs using sequential bounded HTTP Range
 * requests ("Range: bytes=start-end") instead of plain GET or open-ended "Range: bytes=0-".
 */
@UnstableApi
class ChunkedRangeHttpDataSource(
    callFactory: Call.Factory,
    chunkSizeBytes: Long = ChunkedRangeHelper.DEFAULT_CHUNK_SIZE_BYTES
) : BaseDataSource(/* isNetwork = */ true) {

    class Factory(
        private val callFactory: Call.Factory,
        private val chunkSizeBytes: Long = ChunkedRangeHelper.DEFAULT_CHUNK_SIZE_BYTES
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            ChunkedRangeHttpDataSource(callFactory, chunkSizeBytes)
    }

    private val reader = ChunkedRangeStreamReader(callFactory, chunkSizeBytes)
    private var activeDataSpec: DataSpec? = null
    private var currentUri: Uri? = null
    private var opened: Boolean = false

    override fun getUri(): Uri? = currentUri

    @Throws(HttpDataSource.HttpDataSourceException::class)
    override fun open(dataSpec: DataSpec): Long {
        activeDataSpec = dataSpec
        currentUri = dataSpec.uri
        transferInitializing(dataSpec)
        val reqLen = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else -1L
        val resolvedLen = try {
            reader.open(
                url = dataSpec.uri.toString(),
                position = dataSpec.position.coerceAtLeast(0L),
                length = reqLen,
                headers = dataSpec.httpRequestHeaders
            )
        } catch (e: ChunkedHttpStatusException) {
            throw HttpDataSource.InvalidResponseCodeException(
                e.responseCode, e.responseMessage, null, e.headerFields, dataSpec, ByteArray(0)
            )
        } catch (e: IOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                e, dataSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN
            )
        }
        opened = true
        transferStarted(dataSpec)
        return if (resolvedLen >= 0L) resolvedLen else C.LENGTH_UNSET.toLong()
    }

    @Throws(HttpDataSource.HttpDataSourceException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val spec = activeDataSpec ?: return C.RESULT_END_OF_INPUT
        val n = try {
            reader.read(buffer, offset, length)
        } catch (e: ChunkedHttpStatusException) {
            throw HttpDataSource.InvalidResponseCodeException(
                e.responseCode, e.responseMessage, null, e.headerFields, spec, ByteArray(0)
            )
        } catch (e: IOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                e, spec, HttpDataSource.HttpDataSourceException.TYPE_READ
            )
        }
        if (n == -1) return C.RESULT_END_OF_INPUT
        bytesTransferred(n)
        return n
    }

    override fun close() {
        reader.close()
        activeDataSpec = null
        currentUri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }
}

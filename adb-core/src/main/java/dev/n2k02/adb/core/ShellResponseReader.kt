package dev.n2k02.adb.core

import java.io.IOException
import java.io.Reader

/** Deterministic bound violation: reconnecting and repeating the same dump is not a remedy. */
internal class AdbShellFrameLimitException(phase: String) : IOException("ADB shell $phase frame exceeded safe limit")

/**
 * Reusable, allocation-light line framing for the existing authenticated exec:sh stream.
 * Android/libadb owns UTF-8 decoding and ADB packets. Do not inject protocol or auth changes
 * here. Only a complete, exact BEGIN/END marker line (trailing whitespace allowed, as before)
 * completes a command. Retain unread data after it for the next serialized command.
 */
internal class ShellResponseReader(
    private val input: Reader,
    private val maxPreambleChars: Int = MAX_PREAMBLE_CHARS,
    private val maxResponseChars: Int = MAX_RESPONSE_CHARS,
    bufferSize: Int = BUFFER_CHARS,
    private val useNativeScanner: Boolean = true,
) {
    companion object {
        const val MAX_PREAMBLE_CHARS = 1024 * 1024
        const val MAX_RESPONSE_CHARS = 8 * 1024 * 1024
        private const val BUFFER_CHARS = 8192
    }

    init {
        require(maxPreambleChars in 1..MAX_PREAMBLE_CHARS)
        require(maxResponseChars in 1..MAX_RESPONSE_CHARS)
        require(bufferSize in 1..BUFFER_CHARS)
    }

    private val buffer = CharArray(bufferSize)
    private var position = 0
    private var limit = 0
    private var skipLf = false
    private var eof = false
    // Optional stateless JNI line-break index, allocated only on a compatible ABI
    // and for meaningful full-size chunks. Kotlin owns all framing semantics.
    private var delimiters: ShortArray? = null
    private var delimiterCount = -1
    private var delimiterIndex = 0
    private var nativeChunks = 0L
    private var markedChunk: CharArray? = null
    private var nativeClassifiedLines = 0L

    fun nativeMarkerCountForTesting(): Long = nativeClassifiedLines

    /** Internal test evidence only: the number of actual accepted native chunk scans. */
    fun nativeScanCountForTesting(): Long = nativeChunks

    fun response(begin: String, end: String): String {
        require(begin.isNotEmpty() && end.isNotEmpty() && begin != end &&
            begin.none { it == '\r' || it == '\n' } && end.none { it == '\r' || it == '\n' })
        readUntil(begin, null, maxPreambleChars, "begin")
        val result = StringBuilder()
        readUntil(end, result, maxResponseChars, "end")
        // Match the old StringBuilder.toString().trimEnd() without allocating
        // a second complete String for output ending with whitespace/newlines.
        var last = result.length
        while (last > 0 && result[last - 1].isWhitespace()) last--
        result.setLength(last)
        return result.toString()
    }

    private fun available(marker: CharArray?): Boolean {
        if (position < limit) return true
        if (eof) return false
        repeat(8) {
            val n = input.read(buffer, 0, buffer.size)
            if (n < 0) {
                eof = true
                return false
            }
            if (n > 0) {
                if (n > buffer.size) throw IOException("Invalid ADB stream read length")
                position = 0
                limit = n
                delimiterIndex = 0
                delimiterCount = -1
                markedChunk = null
                if (useNativeScanner && n >= 1024 && NativeDelimiterScan.available) {
                    val indexes = delimiters ?: ShortArray(buffer.size).also { delimiters = it }
                    if (marker != null) {
                        delimiterCount = NativeDelimiterScan.scanMarked(buffer, n, indexes, marker)
                        if (delimiterCount >= 0) markedChunk = marker
                    }
                    if (delimiterCount < 0) delimiterCount = NativeDelimiterScan.scan(buffer, n, indexes)
                    if (delimiterCount >= 0 && nativeChunks < Long.MAX_VALUE) nativeChunks++
                }
                return true
            }
        }
        // A Reader with a positive requested size is expected to block or return
        // data/EOF. Fail safely instead of spinning a worker on repeated zero reads.
        throw IOException("ADB stream made no read progress")
    }

    private fun advanceToDelimiter() {
        val indexes = delimiters
        if (delimiterCount >= 0 && indexes != null) {
            // CRLF's skipped LF may have been indexed in this chunk.
            while (delimiterIndex < delimiterCount && (indexes[delimiterIndex].toInt() and 0x1fff) < position) delimiterIndex++
            val next = if (delimiterIndex < delimiterCount) (indexes[delimiterIndex].toInt() and 0x1fff) else limit
            if (next in position..limit && (next == limit || buffer[next] == '\r' || buffer[next] == '\n')) {
                position = next
                return
            }
            delimiterCount = -1
        }
        while (position < limit && buffer[position] != '\r' && buffer[position] != '\n') position++
    }

    /** Use only an aligned complete segment classified for this exact phase.
     * Continuations, shared chunks across BEGIN/END, and Unicode suffixes use Kotlin. */
    private fun markerClassification(from: Int, marker: CharArray?): Int {
        val indexes = delimiters ?: return 0
        if (marker == null || markedChunk !== marker || delimiterCount < 0 || delimiterIndex >= delimiterCount) return 0
        val encoded = indexes[delimiterIndex].toInt()
        val start = if (delimiterIndex == 0) 0 else (indexes[delimiterIndex - 1].toInt() and 0x1fff) + 1
        if (from != start || position != (encoded and 0x1fff)) return 0
        val result = encoded and 0x6000
        if (result == 0x2000 || result == 0x4000) {
            if (nativeClassifiedLines < Long.MAX_VALUE) nativeClassifiedLines++
            return result
        }
        return 0
    }

    private fun readUntil(marker: String, output: StringBuilder?, maxChars: Int, phase: String) {
        val markerChars = if (useNativeScanner && NativeDelimiterScan.available && buffer.size >= 1024 && marker.length <= 256)
            marker.toCharArray() else null
        var consumed = 0
        fun account(count: Int) {
            if (count > maxChars - consumed) throw AdbShellFrameLimitException(phase)
            consumed += count
        }
        while (true) {
            // BufferedReader.readLine() treats CRLF as one delimiter, including
            // when the LF is in a later chunk or follows the previous END marker.
            if (skipLf) {
                if (available(markerChars) && buffer[position] == '\n') position++
                skipLf = false
            }
            val lineStart = output?.length ?: 0
            var possible = true
            var matched = 0
            var sawContent = false
            var terminated = false
            while (available(markerChars)) {
                val from = position
                advanceToDelimiter()
                val count = position - from
                if (count != 0) {
                    val classification = if (possible && !sawContent) markerClassification(from, markerChars) else 0
                    sawContent = true
                    account(count)
                    // Copy a whole segment at once; avoid per-line Strings.
                    output?.append(buffer, from, count)
                    if (classification == 0x2000) possible = false
                    else if (classification == 0x4000) matched = marker.length
                    else if (possible) {
                        var i = from
                        while (i < position) {
                            val c = buffer[i++]
                            if (matched < marker.length) {
                                if (c != marker[matched]) { possible = false; break }
                                matched++
                            } else if (!c.isWhitespace()) { possible = false; break }
                        }
                    }
                }
                if (position < limit) {
                    account(1)
                    skipLf = buffer[position++] == '\r'
                    terminated = true
                    break
                }
            }
            if (!sawContent && !terminated) throw IOException("ADB stream closed before $phase marker")
            if (possible && matched == marker.length) {
                // A marker candidate may span several chunks. Never expose it as output.
                output?.setLength(lineStart)
                return
            }
            output?.append('\n')
            if (!terminated) throw IOException("ADB stream closed before $phase marker")
        }
    }
}

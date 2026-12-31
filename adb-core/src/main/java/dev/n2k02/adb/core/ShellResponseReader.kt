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

    private fun available(): Boolean {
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
                return true
            }
        }
        // A Reader with a positive requested size is expected to block or return
        // data/EOF. Fail safely instead of spinning a worker on repeated zero reads.
        throw IOException("ADB stream made no read progress")
    }

    private fun readUntil(marker: String, output: StringBuilder?, maxChars: Int, phase: String) {
        var consumed = 0
        fun account(count: Int) {
            if (count > maxChars - consumed) throw AdbShellFrameLimitException(phase)
            consumed += count
        }
        while (true) {
            // BufferedReader.readLine() treats CRLF as one delimiter, including
            // when the LF is in a later chunk or follows the previous END marker.
            if (skipLf) {
                if (available() && buffer[position] == '\n') position++
                skipLf = false
            }
            val lineStart = output?.length ?: 0
            var possible = true
            var matched = 0
            var sawContent = false
            var terminated = false
            while (available()) {
                val from = position
                while (position < limit && buffer[position] != '\r' && buffer[position] != '\n') position++
                val count = position - from
                if (count != 0) {
                    sawContent = true
                    account(count)
                    // Copy a whole segment at once; avoid per-line Strings.
                    output?.append(buffer, from, count)
                    if (possible) {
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

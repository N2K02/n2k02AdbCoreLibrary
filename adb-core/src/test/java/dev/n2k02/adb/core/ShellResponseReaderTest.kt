package dev.n2k02.adb.core

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.Reader
import java.io.StringReader
import java.lang.management.ManagementFactory
import kotlin.random.Random

class ShellResponseReaderTest {
    private val begin = "__adbcore_test-BEGIN"
    private val end = "__adbcore_test-END"

    private fun old(reader: java.io.BufferedReader): String {
        while (true) {
            if ((reader.readLine() ?: throw IOException("missing begin")).trimEnd() == begin) break
        }
        val output = StringBuilder()
        while (true) {
            val line = reader.readLine() ?: throw IOException("missing end")
            if (line.trimEnd() == end) break
            output.appendLine(line)
        }
        return output.toString().trimEnd()
    }

    @Test fun exactMarkersWithTrailingUnicodeWhitespaceAndAllLineEndings() {
        val text = "noise\r\n $begin\n$begin-invalid\r$begin \t\u00a0\r\n" +
            "one\r\n\t$end\n$end-extra\r\n café 😀  \r\n\n" +
            "$end\u2003\t\r\nunused"
        val expected = old(StringReader(text).buffered())
        assertEquals("one\n\t$end\n$end-extra\n café 😀", expected)
        for (size in 1..64) assertEquals(expected,
            ShellResponseReader(StringReader(text), bufferSize = size).response(begin, end))
    }

    @Test fun retainsReadAheadAcrossSerializedCommandsAndMarkerAtEof() {
        val text = "noise\r\n$begin\r\nfirst\r$end\r\nnoise\n$begin\nsecond\n$end"
        val reader = ShellResponseReader(StringReader(text))
        assertEquals("first", reader.response(begin, end))
        assertEquals("second", reader.response(begin, end))
        expectIo { reader.response(begin, end) }
    }

    @Test fun everyMarkerSplitAndEmptyOutputMatchBufferedReader() {
        for (size in 1..(begin.length + end.length + 5)) {
            for (separator in listOf("\r", "\n", "\r\n")) {
                val text = "$begin$separator$end$separator"
                assertEquals("", ShellResponseReader(StringReader(text), bufferSize = size).response(begin, end))
            }
        }
    }

    @Test fun deterministicMalformedAndUnicodeLinesMatchReference() {
        val random = Random(1264)
        repeat(400) {
            val separator = listOf("\n", "\r", "\r\n")
            val lines = buildList {
                add("prelude" + separator.random(random))
                add(begin + " \t" + separator.random(random))
                repeat(random.nextInt(1, 35)) { index ->
                    if (index % 5 == 0) add("$end x" + separator.random(random))
                    else add(buildString {
                        repeat(random.nextInt(0, 90)) { append(random.nextInt(65536).toChar()) }
                    } + separator.random(random))
                }
                add(end + " \t\u00a0" + separator.random(random))
            }.joinToString("")
            assertEquals(old(StringReader(lines).buffered()),
                ShellResponseReader(StringReader(lines), bufferSize = random.nextInt(1, 128)).response(begin, end))
        }
    }

    @Test fun partialOrOversizedFrameFailsClosedRatherThanReturningPartialOutput() {
        expectIo { ShellResponseReader(StringReader("missing"), maxPreambleChars = 3).response(begin, end) }
        expectIo { ShellResponseReader(StringReader("$begin\nunclosed")).response(begin, end) }
        val overLimit = runCatching {
            ShellResponseReader(StringReader("$begin\n" + "x".repeat(10_000)), maxResponseChars = 512).response(begin, end)
        }.exceptionOrNull()
        assertTrue(overLimit is AdbShellFrameLimitException)
        assertFalse(AdbDiagnosticRetryPolicy.disconnected(overLimit as Exception))
        expectIo { ShellResponseReader(StringReader("$begin\n" + "x\n".repeat(10_000)), maxResponseChars = 512).response(begin, end) }
        expectIo { ShellResponseReader(StringReader("$begin\n" + "x\n".repeat(1024) + end), maxResponseChars = 512).response(begin, end) }
        val response = "abc\n$end\n"
        assertEquals("abc", ShellResponseReader(StringReader("$begin\n$response"),
            maxResponseChars = response.length, bufferSize = 2).response(begin, end))
        expectIo { ShellResponseReader(StringReader("$begin\n$response"),
            maxResponseChars = response.length - 1, bufferSize = 2).response(begin, end) }
    }

    @Test fun zeroProgressCannotSpinAndTransientZeroReadStillWorks() {
        val doomed = object : Reader() {
            override fun read(cbuf: CharArray, off: Int, len: Int) = 0
            override fun close() = Unit
        }
        expectIo { ShellResponseReader(doomed).response(begin, end) }
        val delegate = StringReader("$begin\nokay\n$end")
        var first = true
        val transient = object : Reader() {
            override fun read(cbuf: CharArray, off: Int, len: Int): Int =
                if (first) { first = false; 0 } else delegate.read(cbuf, off, len)
            override fun close() = delegate.close()
        }
        assertEquals("okay", ShellResponseReader(transient).response(begin, end))
    }

    private inline fun expectIo(block: () -> Unit) {
        try { block(); fail("Expected incomplete frame failure") } catch (_: IOException) { }
    }

    private data class Sample(val wall: Long, val cpu: Long, val allocated: Long)

    @Test fun sameInputStreamingBenchmarkIncludesUtf8DecodeAndAllocation() {
        val thread = ManagementFactory.getThreadMXBean()
        if (thread.isCurrentThreadCpuTimeSupported) thread.isThreadCpuTimeEnabled = true
        val heap = (thread as? com.sun.management.ThreadMXBean)?.takeIf { it.isThreadAllocatedMemorySupported }
        if (heap != null && !heap.isThreadAllocatedMemoryEnabled) heap.isThreadAllocatedMemoryEnabled = true
        val id = Thread.currentThread().id
        fun timed(action: () -> Unit): Sample {
            val alloc = heap?.getThreadAllocatedBytes(id) ?: -1
            val cpu = thread.currentThreadCpuTime
            val start = System.nanoTime()
            action()
            val elapsed = System.nanoTime() - start
            val after = thread.currentThreadCpuTime
            val allocated = heap?.getThreadAllocatedBytes(id) ?: -1
            return Sample(elapsed, if (cpu < 0 || after < 0) -1 else after - cpu,
                if (alloc < 0 || allocated < 0) -1 else allocated - alloc)
        }
        for (count in listOf(1, 50, 500, 2000)) {
            val body = (0 until count).joinToString("\n") { i ->
                if (count == 1) "2000" else "1720012345.123 1000 42 43 I Synthetic: entry $i " +
                    if (i % 13 == 0) "café 😀" else "sample " + "a".repeat(50)
            }
            val fixture = "echo\r\n$begin\n$body\n$end\n"
            val repetitions = 72
            val bytes = fixture.repeat(repetitions).toByteArray(Charsets.UTF_8)
            val oldReader = ByteArrayInputStream(bytes).bufferedReader(Charsets.UTF_8)
            val newReader = ShellResponseReader(ByteArrayInputStream(bytes).reader(Charsets.UTF_8))
            val a = mutableListOf<Sample>(); val b = mutableListOf<Sample>()
            repeat(repetitions) { i ->
                var before = ""; var after = ""
                val oldRun = { before = old(oldReader) }; val newRun = { after = newReader.response(begin, end) }
                val x: Sample; val y: Sample
                if (i % 2 == 0) { x = timed(oldRun); y = timed(newRun) } else { y = timed(newRun); x = timed(oldRun) }
                assertEquals(body, before); assertEquals(body, after)
                if (i >= 24) { a += x; b += y }
            }
            fun median(samples: List<Sample>, value: (Sample) -> Long) = samples.map(value).sorted()[samples.size / 2]
            fun us(nanos: Long) = if (nanos < 0) "unavailable" else (nanos / 1000).toString()
            println("ADB frame same-input host rows=$count chars=${body.length} oldWallUs=${us(median(a, Sample::wall))} " +
                "newWallUs=${us(median(b, Sample::wall))} oldCpuUs=${us(median(a, Sample::cpu))} " +
                "newCpuUs=${us(median(b, Sample::cpu))} oldJvmAllocatedBytes=${median(a, Sample::allocated)} " +
                "newJvmAllocatedBytes=${median(b, Sample::allocated)}")
            // Informational only, never gate CI on a scheduler-sensitive timing threshold.
        }
    }
}

package dev.n2k02.adb.core

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.IOException
import java.io.StringReader
import kotlin.random.Random

class NativeDelimiterScanTest {
    private val begin = "__adbcore_native-BEGIN"
    private val end = "__adbcore_native-END"

    private fun requireNative() {
        if (System.getProperty("adb.frame.native.required") == "true") {
            assertTrue("CI must execute the native scanner, not fallback only", NativeDelimiterScan.available)
        } else assumeTrue(NativeDelimiterScan.available)
    }

    @Test fun nativeOffsetsMatchAllUtf16ValuesAndMalformedLengths() {
        requireNative()
        for (base in 0..65535 step 8192) {
            val data = CharArray(8192) { (base + it).toChar() }
            val offsets = ShortArray(data.size)
            val count = NativeDelimiterScan.scan(data, data.size, offsets)
            assertEquals(data.indices.filter { data[it] == '\r' || data[it] == '\n' },
                offsets.take(count).map { it.toInt() })
        }
        val random = Random(55)
        repeat(250) {
            val n = random.nextInt(1, 8193)
            val data = CharArray(n) {
                if (it % 7 == 0) '\r' else if (it % 11 == 0) '\n'
                else random.nextInt(65536).toChar()
            }
            val offsets = ShortArray(n)
            val count = NativeDelimiterScan.scan(data, n, offsets)
            assertEquals(data.indices.filter { data[it] == '\r' || data[it] == '\n' },
                offsets.take(count).map { it.toInt() })
        }
        assertEquals(-1, NativeDelimiterScan.scan(CharArray(1), 2, ShortArray(2)))
        assertEquals(-1, NativeDelimiterScan.scan(CharArray(2), 2, ShortArray(1)))
        assertEquals(-1, NativeDelimiterScan.scan(CharArray(8193), 8193, ShortArray(8193)))
        assertEquals(-1, NativeDelimiterScan.scan(CharArray(1), -1, ShortArray(1)))
    }

    @Test fun nativeScratchTiersPreserveExactPrefixAndUnusedOutput() {
        requireNative()
        val marker = "END".toCharArray()
        for (n in listOf(1, 1024, 2047, 2048, 2049, 4095, 4096, 4097, 8191, 8192)) {
            val data = CharArray(8192) { i -> "END \t\r\n"[i % 7] }
            val expected = data.indices.take(n).filter { data[it] == '\r' || data[it] == '\n' }
            val plain = ShortArray(8192) { -1 }
            val marked = plain.copyOf()
            val count = NativeDelimiterScan.scan(data, n, plain)
            assertEquals(expected.size, count)
            assertEquals(expected, plain.take(count).map { it.toInt() })
            assertEquals(count, NativeDelimiterScan.scanMarked(data, n, marked, marker))
            assertEquals(expected, marked.take(count).map { it.toInt() and 0x1fff })
            assertTrue(plain.drop(count).all { it == (-1).toShort() })
            assertTrue(marked.drop(count).all { it == (-1).toShort() })
        }
    }

    @Test fun nativeReaderMatchesKotlinFallbackOnLargeUnicodeFramesAndReadAhead() {
        requireNative()
        val random = Random(9081)
        repeat(60) {
            val body = buildString {
                repeat(random.nextInt(10_000, 24_000)) { i ->
                    append(if (i % 33 == 0) '\r' else if (i % 221 == 0) '\n' else random.nextInt(65536).toChar())
                }
            }
            val data = "echo\r\n$begin \t\u00a0\r\n$body\n$end\u2003\t\r\n$begin\nnext\n$end"
            val native = ShellResponseReader(StringReader(data), bufferSize = random.nextInt(1024, 8193))
            val fallback = ShellResponseReader(StringReader(data), useNativeScanner = false)
            assertEquals(fallback.response(begin, end), native.response(begin, end))
            assertEquals("next", native.response(begin, end))
            assertEquals("next", fallback.response(begin, end))
            assertTrue("Large frame must actually invoke JNI", native.nativeScanCountForTesting() > 0)
            assertEquals(0L, fallback.nativeScanCountForTesting())
        }
    }

    @Test fun markedOffsetsAndActualReaderParityForCompleteAndPartialLines() {
        requireNative()
        val data = "END\r\nEND \t\nEND\u00a0\nEND-x\nEN\nEND\nEND".toCharArray()
        val offsets = ShortArray(data.size)
        val n = NativeDelimiterScan.scanMarked(data, data.size, offsets, "END".toCharArray())
        assertEquals(7,n)
        assertEquals(data.indices.filter { data[it] == '\r' || data[it] == '\n' },
            offsets.take(n).map { it.toInt() and 0x1fff })
        assertEquals(listOf(0x4000,0x2000,0x4000,0,0x2000,0x2000,0x4000),
            offsets.take(n).map { it.toInt() and 0x6000 })
        assertEquals(-1,NativeDelimiterScan.scanMarked(data,data.size,offsets,CharArray(257)))
        val body = buildString {
            repeat(1000) { append("fixture $it\r\n$end-invalid\n") }
            append("x".repeat(9000)); append("\n")
        }
        for (size in listOf(1024,1025,2048,8192)) {
            val fixture="p".repeat(size-3)+"\r\n$begin \t\n"+body+"$end\u2003\r\n$begin\nnext\n$end"
            val actual=ShellResponseReader(StringReader(fixture),bufferSize=size)
            val managed=ShellResponseReader(StringReader(fixture),bufferSize=size,useNativeScanner=false)
            assertEquals(managed.response(begin,end),actual.response(begin,end))
            assertEquals(managed.response(begin,end),actual.response(begin,end))
            assertTrue(actual.nativeMarkerCountForTesting()>0)
            assertEquals(0L,managed.nativeMarkerCountForTesting())
        }
    }

    @Test fun nativeBoundAndFallbackBothFailClosedWithoutPartialOutput() {
        requireNative()
        val large = "$begin\n" + "x".repeat(10_000) + "\n$end"
        for (native in listOf(true, false)) {
            val e = runCatching {
                ShellResponseReader(StringReader(large), maxResponseChars = 4096, useNativeScanner = native)
                    .response(begin, end)
            }.exceptionOrNull()
            assertTrue(e is AdbShellFrameLimitException)
            val missing = runCatching {
                ShellResponseReader(StringReader("$begin\n" + "y".repeat(15_000)), useNativeScanner = native)
                    .response(begin, end)
            }.exceptionOrNull()
            assertTrue(missing is IOException)
        }
    }

    @Test fun kotlinFallbackExplicitlyPreservesCrLfMarkersLimitsAndReadAhead() {
        val data = "echo\r\n$begin \t\u00a0\r\none\r\n café 😀  \r\n$end\t\r\n$begin\nnext\n$end"
        val reader = ShellResponseReader(StringReader(data), bufferSize = 2, useNativeScanner = false)
        assertEquals("one\n café 😀", reader.response(begin, end))
        assertEquals("next", reader.response(begin, end))
        assertEquals(0L, reader.nativeScanCountForTesting())
    }
}

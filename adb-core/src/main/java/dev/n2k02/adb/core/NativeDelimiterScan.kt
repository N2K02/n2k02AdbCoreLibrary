package dev.n2k02.adb.core

/** Optional checked native UTF-16 delimiter locator. No transport, auth, marker state or output logging. */
internal object NativeDelimiterScan {
    @Volatile private var enabled = try {
        System.loadLibrary("adb_frame_scan")
        true
    } catch (_: LinkageError) {
        false
    } catch (_: SecurityException) {
        false
    }

    val available: Boolean get() = enabled

    @JvmStatic private external fun nativeTelemetry(input: LongArray, output: LongArray): Boolean

    /** No commands, identifiers or shell output cross this numerical JNI boundary. */
    @JvmStatic fun summarizeTelemetry(input: LongArray, output: LongArray): Boolean {
        if (!enabled || input.size > 1800 || input.size % 3 != 0 || output.size != 20) return false
        return try {
            nativeTelemetry(input, output)
        } catch (_: LinkageError) { false } catch (_: SecurityException) { false }
    }

    @JvmStatic private external fun nativeScan(input: CharArray, count: Int, offsets: ShortArray): Int

    @JvmStatic private external fun nativeScanMarked(input: CharArray, count: Int, offsets: ShortArray, marker: CharArray): Int

    /** Offset low 13 bits; high bits classify complete lines for this marker.
     * Zero classification means the reader must use its managed predicate. */
    fun scanMarked(input: CharArray, count: Int, offsets: ShortArray, marker: CharArray): Int {
        if (!enabled || marker.size !in 1..256 || count !in 1..8192 || count > input.size || count > offsets.size) return -1
        return try {
            nativeScanMarked(input, count, offsets, marker).takeIf { it in 0..count } ?: -1
        } catch (_: LinkageError) { -1 } catch (_: SecurityException) { -1 }
    }

    fun scan(input: CharArray, count: Int, offsets: ShortArray): Int {
        if (!enabled || count !in 1..8192 || count > input.size || count > offsets.size) return -1
        return try {
            nativeScan(input, count, offsets).takeIf { it in 0..count } ?: -1
        } catch (_: LinkageError) {
            enabled = false
            -1
        }
    }
}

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

    @JvmStatic private external fun nativeScan(input: CharArray, count: Int, offsets: ShortArray): Int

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

//! Stateless safe UTF-16 delimiter indexer for the existing authenticated ADB shell framing.
//! Bounded delimiter and complete-line marker classification. No transport, crypto or native handles.
#![cfg_attr(not(test), no_std)]
#![deny(unsafe_op_in_unsafe_fn)]
const MAX_CHARS: usize = 8192;
const MAX_MARKER: usize = 256;
const MISMATCH: i16 = 0x2000;
const MATCH: i16 = 0x4000;
const ONES: u64 = 0x0001000100010001;
const HIGHS: u64 = 0x8000800080008000;
const CR: u64 = 0x000d000d000d000d;
const LF: u64 = 0x000a000a000a000a;

#[inline(always)]
fn maybe_delimiter(word: u64, needle: u64) -> bool {
    let v = word ^ needle;
    (v.wrapping_sub(ONES) & !v & HIGHS) != 0
}

fn delimiters(input: &[u16], out: &mut [i16]) -> Option<usize> {
    if input.len() > MAX_CHARS || out.len() < input.len() { return None; }
    let mut count = 0;
    let chunks = input.chunks_exact(4);
    let tail = chunks.remainder();
    let body = input.len() - tail.len();
    for (i, chunk) in chunks.enumerate() {
        let word = u64::from(chunk[0]) | (u64::from(chunk[1]) << 16) |
            (u64::from(chunk[2]) << 32) | (u64::from(chunk[3]) << 48);
        if maybe_delimiter(word, CR) || maybe_delimiter(word, LF) {
            // SWAR can have an adjacent-lane false positive, never false negative.
            // Exact comparisons keep output identical for arbitrary unpaired surrogates.
            for (j, &c) in chunk.iter().enumerate() {
                if c == 13 || c == 10 {
                    out[count] = (i * 4 + j) as i16;
                    count += 1;
                }
            }
        }
    }
    for (i, &c) in tail.iter().enumerate() {
        if c == 13 || c == 10 { out[count] = (body + i) as i16; count += 1; }
    }
    Some(count)
}


// Complete lines can be classified within the existing chunk scan. Partial
// lines and non-ASCII trailing whitespace are handled by the JVM's exact
// Unicode predicate; no platform Unicode table is duplicated.
fn classify(line: &[u16], marker: &[u16]) -> i16 {
    let Some(tail) = line.strip_prefix(marker) else { return MISMATCH };
    for &c in tail {
        if c > 0x7f { return 0; }
        if !matches!(c, 9..=13 | 0x1c..=0x20) { return MISMATCH; }
    }
    MATCH
}

fn mark_lines(input: &[u16], offsets: &mut [i16], marker: &[u16]) {
    let mut start = 0;
    for offset in offsets {
        let end = *offset as usize;
        *offset |= classify(&input[start..end], marker);
        start = end + 1;
    }
}

use jni_sys::{JNIEnv, jcharArray, jclass, jint, jshortArray};

/// Raw JNI bindings avoid loading a second runtime or a high-level parsing library.
/// The caller is the JVM and supplies a thread-affine valid JNIEnv plus references
/// to Java char[]/short[]; all lengths and native buffer bounds are validated.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_n2k02_adb_core_NativeDelimiterScan_nativeScan(
    env: *mut JNIEnv, _: jclass, input: jcharArray, n: jint, offsets: jshortArray,
) -> jint {
    // SAFETY: same live JVM arguments as this entry; null selects plain offsets.
    unsafe { scan_impl(env, input, n, offsets, core::ptr::null_mut()) }
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_n2k02_adb_core_NativeDelimiterScan_nativeScanMarked(
    env: *mut JNIEnv, _: jclass, input: jcharArray, n: jint, offsets: jshortArray, marker: jcharArray,
) -> jint {
    if marker.is_null() { return -1; }
    // SAFETY: JVM passes live array references, validated in scan_impl.
    unsafe { scan_impl(env, input, n, offsets, marker) }
}

unsafe fn scan_impl(env: *mut JNIEnv, input: jcharArray, n: jint, offsets: jshortArray,
    marker: jcharArray) -> jint {
    if env.is_null() || input.is_null() || offsets.is_null() || !(1..=MAX_CHARS as jint).contains(&n) {
        return -1;
    }
    // SAFETY: JNI entry is invoked by JVM with a live per-thread JNIEnv. No
    // references/pointers are retained across calls. Null table fails safely.
    let Some(fns) = (unsafe { (*env).as_ref() }) else { return -1 };
    // SAFETY: Android API 26+ and the host test JVM provide JNI 1.2+.
    // The binding's versioned view has the ABI layout of that prefix; these
    // standard functions are non-null under the JVM's JNI table contract.
    let table = unsafe { &fns.v1_2 };
    let (length, read, write, exception) =
        (table.GetArrayLength, table.GetCharArrayRegion, table.SetShortArrayRegion, table.ExceptionCheck);

    // SAFETY: JVM-provided env and non-null Java references from the native
    // signature. ExceptionCheck avoids any JNI operation with pending exception.
    if unsafe { exception(env) } { return -1; }
    let input_len = unsafe { length(env, input) };
    if unsafe { exception(env) } { return -1; }
    let output_len = unsafe { length(env, offsets) };
    if unsafe { exception(env) } || n > input_len || n > output_len { return -1; }

    let mut marker_chars = [0_u16; MAX_MARKER];
    let marker_len = if marker.is_null() { 0 } else {
        // SAFETY: valid JVM array reference and bounded initialized local storage.
        let m = unsafe { length(env, marker) };
        if unsafe { exception(env) } || !(1..=MAX_MARKER as jint).contains(&m) { return -1; }
        unsafe { read(env, marker, 0, m, marker_chars.as_mut_ptr()) };
        if unsafe { exception(env) } { return -1; }
        m as usize
    };
    let len = n as usize;
    let mut chars = [0_u16; MAX_CHARS];
    let mut out = [0_i16; MAX_CHARS];
    // SAFETY: validated n is positive, <= both Java arrays and MAX_CHARS;
    // chars.as_mut_ptr points to writable initialized storage for n code units.
    unsafe { read(env, input, 0, n, chars.as_mut_ptr()) };
    if unsafe { exception(env) } { return -1; }
    let Some(count) = delimiters(&chars[..len], &mut out[..len]) else { return -1 };
    if marker_len != 0 { mark_lines(&chars[..len], &mut out[..count], &marker_chars[..marker_len]); }
    // SAFETY: scanner count <= validated len; out is live until synchronous
    // JNI region write completes. Existing JVM exceptions are never cleared.
    unsafe { write(env, offsets, 0, count as jint, out.as_ptr()) };
    if unsafe { exception(env) } { return -1; }
    count as jint
}

// All operations are bounded and checked. Never unwind across JNI; if an
// invariant is unexpectedly broken, fail closed instead of returning bad offsets.
#[cfg(not(test))]
#[link(name = "c")]
extern "C" { fn abort() -> !; }
#[cfg(not(test))]
#[panic_handler]
fn panic(_: &core::panic::PanicInfo<'_>) -> ! {
    // SAFETY: libc abort terminates this process without unwinding.
    unsafe { abort() }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn check(a: &[u16]) {
        let mut out=[0_i16;MAX_CHARS];
        let n=delimiters(a,&mut out).unwrap();
        let expected:Vec<i16>=a.iter().enumerate().filter(|(_,c)|**c==10||**c==13).map(|(i,_)|i as i16).collect();
        assert_eq!(&out[..n],&expected);
    }
    #[test]
    fn all_utf16_code_units_in_each_lane() {
        for c in 0..=u16::MAX {
            for lane in 0..4 {
                let mut a=[0xFFFF;7]; a[lane]=c; a[4]=10; a[5]=13; a[6]=c;
                check(&a);
            }
        }
    }
    #[test]
    fn lengths_and_adversarial_chunks() {
        let mut seed=1264_u64;
        for n in 0..=MAX_CHARS {
            if n<128 || n%97==0 || n==MAX_CHARS {
                let a:Vec<u16>=(0..n).map(|i| {
                    seed=seed.wrapping_mul(6364136223846793005).wrapping_add(1);
                    if i%11==0 {10} else if i%13==0 {13} else {(seed>>32) as u16}
                }).collect();
                check(&a);
            }
        }
        check(&[13;MAX_CHARS]);check(&[10;MAX_CHARS]);check(&[0xD800;MAX_CHARS]);
        assert!(delimiters(&[0;MAX_CHARS+1],&mut [0;MAX_CHARS+1]).is_none());
        assert!(delimiters(&[10;3],&mut [0;2]).is_none());
    }
}


#[cfg(test)]
mod marker_tests {
    use super::*;
    #[test]
    fn classify_complete_segments_and_leave_unicode_to_jvm() {
        let input: Vec<u16> = "END\r\nEND \t\nEND\u{a0}\nEND-x\nEN\nEND\nEND".encode_utf16().collect();
        let marker: Vec<u16> = "END".encode_utf16().collect();
        let mut offsets = [0i16; MAX_CHARS];
        let n = delimiters(&input, &mut offsets).unwrap();
        let original = offsets;
        mark_lines(&input, &mut offsets[..n], &marker);
        assert_eq!(n, 7);
        let expected = [MATCH, MISMATCH, MATCH, 0, MISMATCH, MISMATCH, MATCH];
        for i in 0..n {
            assert_eq!(offsets[i] & 0x1fff, original[i]);
            assert_eq!(offsets[i] & 0x6000, expected[i]);
        }
    }
    #[test]
    fn all_ascii_suffixes_and_last_offset() {
        for c in 0..=127u16 {
            assert_eq!(classify(&[65,c], &[65]), if matches!(c,9..=13|0x1c..=0x20){MATCH}else{MISMATCH});
        }
        let mut input = [65u16; MAX_CHARS]; input[MAX_CHARS-1]=10;
        let mut offsets=[0i16;MAX_CHARS];
        let n=delimiters(&input,&mut offsets).unwrap();
        mark_lines(&input,&mut offsets[..n], &[65]);
        assert_eq!(offsets[0]&0x1fff,8191);
        assert_eq!(offsets[0]&0x6000,MISMATCH);
    }
}


// Fixed bounded telemetry batch. Only stage, monotonic elapsed milliseconds
// and success bit are admitted. Nothing identifies a command or device.
const TELEMETRY_ROWS: usize = 600;
const TELEMETRY_STAGES: usize = 5;
const TELEMETRY_RESULT: usize = TELEMETRY_STAGES * 4;

fn telemetry_summary(rows: &[i64], result: &mut [i64; TELEMETRY_RESULT]) -> bool {
    if rows.len() % 3 != 0 || rows.len() / 3 > TELEMETRY_ROWS ||
        rows.chunks_exact(3).any(|r| !(0..TELEMETRY_STAGES as i64).contains(&r[0]) ||
            r[1] < 0 || !(0..=1).contains(&r[2])) {
        return false;
    }
    let mut scratch = [0i64; TELEMETRY_ROWS];
    for (stage, output) in result.chunks_exact_mut(4).enumerate() {
        let mut n = 0;
        let mut failures = 0;
        for row in rows.chunks_exact(3).filter(|r| r[0] == stage as i64) {
            scratch[n] = row[1];
            n += 1;
            failures += 1 - row[2];
        }
        if n == 0 {
            output.fill(0);
        } else {
            scratch[..n].sort_unstable();
            output.copy_from_slice(&[n as i64, failures,
                scratch[(n * 50 + 99) / 100 - 1],
                scratch[(n * 95 + 99) / 100 - 1]]);
        }
    }
    true
}

/// Safety: invoked by JVM with live thread-affine JNIEnv and long[] references.
/// Copies at most 1,800 numeric values; publishes output only after validation.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_n2k02_adb_core_NativeDelimiterScan_nativeTelemetry(
    env: *mut JNIEnv, _: jclass, input: jni_sys::jlongArray, output: jni_sys::jlongArray,
) -> jni_sys::jboolean {
    if env.is_null() || input.is_null() || output.is_null() { return false; }
    let Some(fns) = (unsafe { (*env).as_ref() }) else { return false };
    let table = unsafe { &fns.v1_2 };
    let (length, read, write, exception) =
        (table.GetArrayLength, table.GetLongArrayRegion, table.SetLongArrayRegion, table.ExceptionCheck);
    if unsafe { exception(env) } { return false; }
    let n = unsafe { length(env, input) };
    if unsafe { exception(env) } || !(0..=(TELEMETRY_ROWS * 3) as jint).contains(&n) || n % 3 != 0 {
        return false;
    }
    let m = unsafe { length(env, output) };
    if unsafe { exception(env) } || m != TELEMETRY_RESULT as jint { return false; }
    let mut rows = [0i64; TELEMETRY_ROWS * 3];
    let mut result = [0i64; TELEMETRY_RESULT];
    if n > 0 {
        unsafe { read(env, input, 0, n, rows.as_mut_ptr()) };
        if unsafe { exception(env) } { return false; }
    }
    if !telemetry_summary(&rows[..n as usize], &mut result) { return false; }
    unsafe { write(env, output, 0, m, result.as_ptr()) };
    !unsafe { exception(env) }
}

#[cfg(test)]
mod telemetry_tests {
    use super::*;
    #[test]
    fn nearest_rank_and_stage_counts() {
        let mut rows = Vec::new();
        for n in (1..=20).rev() { rows.extend([1, n, n % 2]); }
        rows.extend([3, i64::MAX, 1]);
        let mut out = [0; TELEMETRY_RESULT];
        assert!(telemetry_summary(&rows, &mut out));
        assert_eq!(&out[4..8], &[20, 10, 10, 19]);
        assert_eq!(&out[12..16], &[1, 0, i64::MAX, i64::MAX]);
        assert_eq!(&out[..4], &[0; 4]);
        assert!(telemetry_summary(&[], &mut out));
        assert_eq!(out, [0; TELEMETRY_RESULT]);
    }
    #[test]
    fn rejects_bad_rows_without_publishing_and_handles_capacity() {
        let mut out = [7; TELEMETRY_RESULT];
        for bad in [&[5,0,1][..], &[0,-1,1], &[0,0,2], &[0,0]] {
            assert!(!telemetry_summary(bad, &mut out));
            assert_eq!(out, [7; TELEMETRY_RESULT]);
        }
        assert!(!telemetry_summary(&[0,0,1].repeat(601), &mut out));
        assert!(telemetry_summary(&[4,5,0].repeat(600), &mut out));
        assert_eq!(&out[16..20], &[600,600,5,5]);
    }
}

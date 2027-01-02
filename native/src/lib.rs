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

// Visit exact delimiters in ascending order. The same SWAR kernel feeds
// plain offsets and marked offsets without a second walk of the output.
#[inline]
fn visit_delimiters(input: &[u16], mut emit: impl FnMut(usize)) {
    let chunks = input.chunks_exact(4);
    let tail = chunks.remainder();
    let body = input.len() - tail.len();
    for (i, chunk) in chunks.enumerate() {
        let word = u64::from(chunk[0]) | (u64::from(chunk[1]) << 16) |
            (u64::from(chunk[2]) << 32) | (u64::from(chunk[3]) << 48);
        if maybe_delimiter(word, CR) || maybe_delimiter(word, LF) {
            // SWAR can produce adjacent-lane false positives; exact code-unit
            // comparisons preserve arbitrary UTF-16 and delimiter ordering.
            for (j, &c) in chunk.iter().enumerate() {
                if c == 13 || c == 10 { emit(i * 4 + j); }
            }
        }
    }
    for (i, &c) in tail.iter().enumerate() {
        if c == 13 || c == 10 { emit(body + i); }
    }
}

fn delimiters(input: &[u16], out: &mut [i16]) -> Option<usize> {
    if input.len() > MAX_CHARS || out.len() < input.len() { return None; }
    let mut count = 0;
    visit_delimiters(input, |end| {
        out[count] = end as i16;
        count += 1;
    });
    Some(count)
}

fn delimiters_marked(input: &[u16], out: &mut [i16], marker: &[u16]) -> Option<usize> {
    if input.len() > MAX_CHARS || out.len() < input.len() ||
        marker.is_empty() || marker.len() > MAX_MARKER { return None; }
    let mut count = 0;
    let mut start = 0;
    visit_delimiters(input, |end| {
        out[count] = end as i16 | classify(&input[start..end], marker);
        count += 1;
        start = end + 1;
    });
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

#[cfg(test)]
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
    // Only reserve the scratch capacity needed for this scan. Separate
    // non-inlined frames avoid reserving the largest stack on every call.
    // SAFETY: the JNI entry supplied live references and n is validated.
    unsafe {
        if n <= 2048 {
            scan_scratch::<2048>(env, input, n, offsets, marker)
        } else if n <= 4096 {
            scan_scratch::<4096>(env, input, n, offsets, marker)
        } else {
            scan_scratch::<MAX_CHARS>(env, input, n, offsets, marker)
        }
    }
}

#[inline(never)]
unsafe fn scan_scratch<const CAPACITY: usize>(
    env: *mut JNIEnv, input: jcharArray, n: jint, offsets: jshortArray, marker: jcharArray,
) -> jint {
    let mut chars = [0_u16; CAPACITY];
    let mut out = [0_i16; CAPACITY];
    // SAFETY: same live JNI arguments; scratch is initialized, separate and
    // exclusively borrowed until the synchronous JNI copy completes.
    unsafe { scan_regions(env, input, n, offsets, marker, &mut chars, &mut out) }
}

#[inline(never)]
unsafe fn scan_regions(
    env: *mut JNIEnv, input: jcharArray, n: jint, offsets: jshortArray, marker: jcharArray,
    chars: &mut [u16], out: &mut [i16],
) -> jint {
    if n <= 0 || n as usize > chars.len() || n as usize > out.len() { return -1; }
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

    // SAFETY: validated n is positive, <= both Java arrays and MAX_CHARS;
    // chars.as_mut_ptr points to writable initialized storage for n code units.
    unsafe { read(env, input, 0, n, chars.as_mut_ptr()) };
    if unsafe { exception(env) } { return -1; }
    let result = if marker_len == 0 {
        delimiters(&chars[..len], &mut out[..len])
    } else {
        delimiters_marked(&chars[..len], &mut out[..len], &marker_chars[..marker_len])
    };
    let Some(count) = result else { return -1 };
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
    fn fused_marks_match_two_stage_reference_at_all_prefixes() {
        let marker: Vec<u16> = "END".encode_utf16().collect();
        let mut input: Vec<u16> = "END\r\nEND \t\nEND\u{a0}\nEND-x\nEN\nEND\nEND".encode_utf16().collect();
        input.extend([0xd800, 13, 0xdc00, 10, 10, 13]);
        for len in 0..=input.len() {
            let mut expected = [0i16; MAX_CHARS];
            let mut actual = expected;
            let count = delimiters(&input[..len], &mut expected).unwrap();
            mark_lines(&input[..len], &mut expected[..count], &marker);
            assert_eq!(delimiters_marked(&input[..len], &mut actual, &marker), Some(count));
            assert_eq!(actual, expected);
        }
    }

    #[test]
    fn fused_marks_match_dense_sparse_and_malformed_utf16() {
        let mut seed = 9u64;
        for len in [0, 1, 3, 4, 5, 127, 1024, MAX_CHARS] {
            for density in [1, 2, 7, 64, 1024] {
                let input: Vec<u16> = (0..len).map(|i| {
                    seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1);
                    if i % density == 0 { if i % 2 == 0 { 13 } else { 10 } }
                    else { (seed >> 32) as u16 }
                }).collect();
                for marker in [&[65u16][..], &[0xd800, 0xdc00][..], &[13u16; MAX_MARKER][..]] {
                    let mut expected = [0i16; MAX_CHARS];
                    let mut actual = expected;
                    let count = delimiters(&input, &mut expected).unwrap();
                    mark_lines(&input, &mut expected[..count], marker);
                    assert_eq!(delimiters_marked(&input, &mut actual, marker), Some(count));
                    assert_eq!(actual, expected);
                }
            }
        }
        assert_eq!(delimiters_marked(&[10], &mut [], &[65]), None);
        assert_eq!(delimiters_marked(&[10], &mut [0], &[]), None);
        assert_eq!(delimiters_marked(&[10], &mut [0], &[65; MAX_MARKER+1]), None);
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

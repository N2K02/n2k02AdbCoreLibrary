//! Stateless safe UTF-16 delimiter indexer for the existing authenticated ADB shell framing.
//! Uses only JNI array-region functions. No transport, crypto, marker matching or native handles.
#![cfg_attr(not(test), no_std)]
#![deny(unsafe_op_in_unsafe_fn)]
const MAX_CHARS: usize = 8192;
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


use jni_sys::{JNIEnv, jcharArray, jclass, jint, jshortArray};

/// Raw JNI bindings avoid loading a second runtime or a high-level parsing library.
/// The caller is the JVM and supplies a thread-affine valid JNIEnv plus references
/// to Java char[]/short[]; all lengths and native buffer bounds are validated.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_n2k02_adb_core_NativeDelimiterScan_nativeScan(
    env: *mut JNIEnv, _: jclass, input: jcharArray, n: jint, offsets: jshortArray,
) -> jint {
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

    let len = n as usize;
    let mut chars = [0_u16; MAX_CHARS];
    let mut out = [0_i16; MAX_CHARS];
    // SAFETY: validated n is positive, <= both Java arrays and MAX_CHARS;
    // chars.as_mut_ptr points to writable initialized storage for n code units.
    unsafe { read(env, input, 0, n, chars.as_mut_ptr()) };
    if unsafe { exception(env) } { return -1; }
    let Some(count) = delimiters(&chars[..len], &mut out[..len]) else { return -1 };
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

//! `SQLCipher`'s crypto provider on AWS-LC's FIPS module, in place of `OpenSSL`: page encryption
//! (AES-256-CBC), page MACs (HMAC-SHA256/512), key derivation (PBKDF2) and the random IVs and
//! salts all run inside the module.
//!
//! `SQLCipher` is built with `-DSQLCIPHER_CRYPTO_CUSTOM=leantavern_sqlcipher_setup`
//! (`.cargo/config.toml`), calls [`leantavern_sqlcipher_setup`] once to fill its provider table,
//! and from then on only goes through that table. Unless the module runs in FIPS mode, `SQLCipher`
//! refuses to start and no database opens. SHA-1 is refused.

use aws_lc_rs::cipher::{
    AES_256, DecryptingKey, DecryptionContext, EncryptingKey, EncryptionContext, UnboundCipherKey,
};
use aws_lc_rs::iv::FixedLength;
use aws_lc_rs::{hmac, pbkdf2, rand};
use std::ffi::{c_char, c_int, c_void};
use std::num::NonZeroU32;

const SQLITE_OK: c_int = 0;
const SQLITE_ERROR: c_int = 1;
/// `SQLCIPHER_DECRYPT`, `SQLCIPHER_ENCRYPT`.
const DECRYPT: c_int = 0;
const ENCRYPT: c_int = 1;
/// `SQLCIPHER_HMAC_SHA*` and `SQLCIPHER_PBKDF2_HMAC_SHA*`, which share their values.
const SHA256: c_int = 1;
const SHA512: c_int = 2;
const KEY_BYTES: c_int = 32;
const BLOCK_BYTES: c_int = 16;

type Ctx = *mut c_void;
type HmacFn = unsafe extern "C" fn(
    Ctx,
    c_int,
    *const u8,
    c_int,
    *const u8,
    c_int,
    *const u8,
    c_int,
    *mut u8,
) -> c_int;
type KdfFn = unsafe extern "C" fn(
    Ctx,
    c_int,
    *const u8,
    c_int,
    *const u8,
    c_int,
    c_int,
    c_int,
    *mut u8,
) -> c_int;
type CipherFn = unsafe extern "C" fn(
    Ctx,
    c_int,
    *const u8,
    c_int,
    *const u8,
    *const u8,
    c_int,
    *mut u8,
) -> c_int;

/// `SQLCipher`'s `struct sqlcipher_provider`, field for field, as the pinned libsqlite3-sys
/// bundles it.
#[repr(C)]
#[derive(Debug)]
pub struct Provider {
    init: Option<unsafe extern "C" fn() -> c_int>,
    shutdown: Option<unsafe extern "C" fn()>,
    get_provider_name: Option<unsafe extern "C" fn(Ctx) -> *const c_char>,
    add_random: Option<unsafe extern "C" fn(Ctx, *const c_void, c_int) -> c_int>,
    random: Option<unsafe extern "C" fn(Ctx, *mut c_void, c_int) -> c_int>,
    hmac: Option<HmacFn>,
    kdf: Option<KdfFn>,
    cipher: Option<CipherFn>,
    get_cipher: Option<unsafe extern "C" fn(Ctx) -> *const c_char>,
    get_key_sz: Option<unsafe extern "C" fn(Ctx) -> c_int>,
    get_iv_sz: Option<unsafe extern "C" fn(Ctx) -> c_int>,
    get_block_sz: Option<unsafe extern "C" fn(Ctx) -> c_int>,
    get_hmac_sz: Option<unsafe extern "C" fn(Ctx, c_int) -> c_int>,
    ctx_init: Option<unsafe extern "C" fn(*mut Ctx) -> c_int>,
    ctx_free: Option<unsafe extern "C" fn(*mut Ctx) -> c_int>,
    fips_status: Option<unsafe extern "C" fn(Ctx) -> c_int>,
    get_provider_version: Option<unsafe extern "C" fn(Ctx) -> *const c_char>,
    next: *mut Self,
}

/// Fills `SQLCipher`'s provider table. Called once by `SQLCipher` itself, before any database
/// opens; `SQLCipher` links the provider in after this returns.
///
/// # Safety
///
/// `provider` points to memory for one `sqlcipher_provider` that may be written.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn leantavern_sqlcipher_setup(provider: *mut Provider) -> c_int {
    if provider.is_null() {
        return SQLITE_ERROR;
    }
    let table = Provider {
        init: Some(init),
        shutdown: None,
        get_provider_name: Some(name),
        add_random: Some(add_random),
        random: Some(random),
        hmac: Some(hmac),
        kdf: Some(kdf),
        cipher: Some(cipher),
        get_cipher: Some(cipher_name),
        get_key_sz: Some(key_size),
        get_iv_sz: Some(block_size),
        get_block_sz: Some(block_size),
        get_hmac_sz: Some(hmac_size),
        ctx_init: Some(no_context),
        ctx_free: Some(no_context),
        fips_status: Some(fips_status),
        get_provider_version: Some(version),
        next: std::ptr::null_mut(),
    };
    // SAFETY: the caller's promise; `write` doesn't read what was there before.
    unsafe { provider.write(table) };
    SQLITE_OK
}

/// Called when `SQLCipher` registers the provider: failing it fails `SQLCipher`'s start.
extern "C" fn init() -> c_int {
    status(aws_lc_rs::try_fips_mode().is_ok())
}

const extern "C" fn name(_: Ctx) -> *const c_char {
    c"aws-lc-fips".as_ptr()
}

extern "C" fn version(_: Ctx) -> *const c_char {
    // SAFETY: returns a pointer to a static, NUL-terminated string.
    unsafe { aws_lc_fips_sys::awslc_version_string() }
}

extern "C" fn fips_status(_: Ctx) -> c_int {
    c_int::from(aws_lc_rs::try_fips_mode().is_ok())
}

/// The module's DRBG takes no outside entropy into its approved state: offered bytes are ignored.
const extern "C" fn add_random(_: Ctx, _: *const c_void, _: c_int) -> c_int {
    SQLITE_OK
}

/// AWS-LC keeps no per-database state, so there's no context to make or free.
const extern "C" fn no_context(_: *mut Ctx) -> c_int {
    SQLITE_OK
}

const extern "C" fn cipher_name(_: Ctx) -> *const c_char {
    c"aes-256-cbc".as_ptr()
}

const extern "C" fn key_size(_: Ctx) -> c_int {
    KEY_BYTES
}

const extern "C" fn block_size(_: Ctx) -> c_int {
    BLOCK_BYTES
}

extern "C" fn hmac_size(_: Ctx, algorithm: c_int) -> c_int {
    hmac_algorithm(algorithm)
        .and_then(|a| c_int::try_from(a.digest_algorithm().output_len()).ok())
        .unwrap_or(0)
}

/// # Safety
///
/// `buffer` holds `length` writable bytes.
unsafe extern "C" fn random(_: Ctx, buffer: *mut c_void, length: c_int) -> c_int {
    // SAFETY: the caller's promise.
    let Some(out) = (unsafe { bytes_mut(buffer.cast(), length) }) else {
        return SQLITE_ERROR;
    };
    status(rand::fill(out).is_ok())
}

/// The MAC of `input` followed by `suffix` (which may be null).
///
/// # Safety
///
/// Each pointer holds its length in bytes, and `out` the algorithm's MAC size, apart from the
/// others.
unsafe extern "C" fn hmac(
    _: Ctx,
    algorithm: c_int,
    key: *const u8,
    key_sz: c_int,
    input: *const u8,
    in_sz: c_int,
    suffix: *const u8,
    suffix_sz: c_int,
    out: *mut u8,
) -> c_int {
    let Some(algorithm) = hmac_algorithm(algorithm) else {
        return SQLITE_ERROR;
    };
    let suffix_sz = if suffix.is_null() { 0 } else { suffix_sz };
    // SAFETY: the caller's promise.
    let (Some(key), Some(input), Some(suffix)) = (unsafe {
        (
            bytes(key, key_sz),
            bytes(input, in_sz),
            bytes(suffix, suffix_sz),
        )
    }) else {
        return SQLITE_ERROR;
    };
    let mut context = hmac::Context::with_key(&hmac::Key::new(algorithm, key));
    context.update(input);
    context.update(suffix);
    let tag = context.sign();
    let Ok(len) = c_int::try_from(tag.as_ref().len()) else {
        return SQLITE_ERROR;
    };
    // SAFETY: the caller's promise; `out` overlaps none of the inputs.
    let Some(out) = (unsafe { bytes_mut(out, len) }) else {
        return SQLITE_ERROR;
    };
    out.copy_from_slice(tag.as_ref());
    SQLITE_OK
}

/// PBKDF2 of `pass` and `salt` into `key`.
///
/// # Safety
///
/// Each pointer holds its length in bytes, and `key` is apart from the others.
unsafe extern "C" fn kdf(
    _: Ctx,
    algorithm: c_int,
    pass: *const u8,
    pass_sz: c_int,
    salt: *const u8,
    salt_sz: c_int,
    workfactor: c_int,
    key_sz: c_int,
    key: *mut u8,
) -> c_int {
    let algorithm = match algorithm {
        SHA256 => pbkdf2::PBKDF2_HMAC_SHA256,
        SHA512 => pbkdf2::PBKDF2_HMAC_SHA512,
        _ => return SQLITE_ERROR,
    };
    let Some(iterations) = u32::try_from(workfactor).ok().and_then(NonZeroU32::new) else {
        return SQLITE_ERROR;
    };
    // SAFETY: the caller's promise.
    let (Some(pass), Some(salt), Some(key)) = (unsafe {
        (
            bytes(pass, pass_sz),
            bytes(salt, salt_sz),
            bytes_mut(key, key_sz),
        )
    }) else {
        return SQLITE_ERROR;
    };
    if key.is_empty() {
        return SQLITE_ERROR;
    }
    pbkdf2::derive(algorithm, iterations, salt, pass, key);
    SQLITE_OK
}

/// AES-256-CBC without padding, from `input` into `out`.
///
/// # Safety
///
/// `key` holds `key_sz` bytes, `iv` one block, and `input` and `out` `in_sz` bytes each; `out` is
/// apart from `key` and `iv`.
unsafe extern "C" fn cipher(
    _: Ctx,
    mode: c_int,
    key: *const u8,
    key_sz: c_int,
    iv: *const u8,
    input: *const u8,
    in_sz: c_int,
    out: *mut u8,
) -> c_int {
    let Ok(len) = usize::try_from(in_sz) else {
        return SQLITE_ERROR;
    };
    if len == 0 || !len.is_multiple_of(16) || input.is_null() || out.is_null() {
        return SQLITE_ERROR;
    }
    // SAFETY: the caller's promise.
    let (Some(key), Some(iv)) = (unsafe { (bytes(key, key_sz), bytes(iv, BLOCK_BYTES)) }) else {
        return SQLITE_ERROR;
    };
    let (Ok(key), Ok(iv)) = (
        UnboundCipherKey::new(&AES_256, key),
        <[u8; 16]>::try_from(iv),
    ) else {
        return SQLITE_ERROR;
    };
    // SAFETY: the caller's promise. `copy` allows `input` and `out` to overlap, and only `out`
    // is borrowed after it.
    let out = unsafe {
        std::ptr::copy(input, out, len);
        std::slice::from_raw_parts_mut(out, len)
    };
    let done = match mode {
        ENCRYPT => EncryptingKey::cbc(key)
            .and_then(|k| k.less_safe_encrypt(out, EncryptionContext::Iv128(FixedLength::from(iv))))
            .is_ok(),
        DECRYPT => DecryptingKey::cbc(key)
            .and_then(|k| k.decrypt(out, DecryptionContext::Iv128(FixedLength::from(iv))))
            .is_ok(),
        _ => false,
    };
    status(done)
}

const fn hmac_algorithm(algorithm: c_int) -> Option<hmac::Algorithm> {
    match algorithm {
        SHA256 => Some(hmac::HMAC_SHA256),
        SHA512 => Some(hmac::HMAC_SHA512),
        _ => None,
    }
}

const fn status(ok: bool) -> c_int {
    if ok { SQLITE_OK } else { SQLITE_ERROR }
}

/// # Safety
///
/// Unless `len` is 0, `ptr` is valid for reading `len` bytes for as long as the slice lives.
unsafe fn bytes<'a>(ptr: *const u8, len: c_int) -> Option<&'a [u8]> {
    let len = usize::try_from(len).ok()?;
    if len == 0 {
        return Some(&[]);
    }
    // SAFETY: the caller's promise; null is refused.
    (!ptr.is_null()).then(|| unsafe { std::slice::from_raw_parts(ptr, len) })
}

/// # Safety
///
/// Unless `len` is 0, `ptr` is valid for writing `len` bytes, and nothing else uses them, for as
/// long as the slice lives.
unsafe fn bytes_mut<'a>(ptr: *mut u8, len: c_int) -> Option<&'a mut [u8]> {
    let len = usize::try_from(len).ok()?;
    if len == 0 {
        return Some(&mut []);
    }
    // SAFETY: the caller's promise; null is refused.
    (!ptr.is_null()).then(|| unsafe { std::slice::from_raw_parts_mut(ptr, len) })
}

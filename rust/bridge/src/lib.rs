//! JNI exports for `org.leantavern.Core`. Calls block: Java must make them off the UI thread.
//! Errors and panics reach Java as a `RuntimeException`.

use engine::{Engine, KEY_BYTES};
use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jint, jlong};
use jni::{Env, EnvUnowned};
use std::fmt;
use std::path::PathBuf;
use zeroize::Zeroizing;

use zeroizing_alloc::ZeroAlloc;

#[global_allocator]
static ALLOC: ZeroAlloc<std::alloc::System> = ZeroAlloc(std::alloc::System);

// Concurrent calls share the engine through a raw handle, where the compiler can't check this.
const _: () = {
    const fn shared_across_threads<T: Sync>() {}
    shared_across_threads::<Engine>();
};

/// The most bytes one `nativeRandom` call hands out.
const MAX_RANDOM: usize = 1024;

#[derive(Debug)]
struct Failure(String);

impl fmt::Display for Failure {
    fn fmt(&self, f: &mut fmt::Formatter) -> fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for Failure {}

impl From<jni::errors::Error> for Failure {
    fn from(e: jni::errors::Error) -> Self {
        Self(e.to_string())
    }
}

impl From<engine::Error> for Failure {
    fn from(e: engine::Error) -> Self {
        Self(e.to_string())
    }
}

fn native<'local, T: Default>(
    env: &mut EnvUnowned<'local>,
    f: impl FnOnce(&mut Env<'local>) -> Result<T, Failure>,
) -> T {
    env.with_env(f).resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
extern "system" fn Java_org_leantavern_Core_nativeOpen<'local>(
    mut env: EnvUnowned<'local>,
    _: JClass<'local>,
    data_dir: JString<'local>,
    db_key: JByteArray<'local>,
) -> jlong {
    // Android's crash report of an abort (logcat, tombstone) carries the message, registers and
    // nearby memory: a panic ends the process without one instead. An image decoder's is the
    // exception, which the engine contains and turns into an error.
    std::panic::set_hook(Box::new(|_| {
        if !engine::panic_is_contained() {
            // SAFETY: `_exit` takes no pointers and never returns.
            unsafe { libc::_exit(70) }
        }
    }));
    native(&mut env, |env| {
        let dir = PathBuf::from(data_dir.try_to_string(env)?);
        let key = database_key(env, &db_key)?;
        let engine = Engine::open(&dir, &key)?;
        Ok(Box::into_raw(Box::new(engine)) as jlong)
    })
}

/// Restores a backup over the data while no engine has it open.
#[unsafe(no_mangle)]
extern "system" fn Java_org_leantavern_Core_nativeRestore<'local>(
    mut env: EnvUnowned<'local>,
    _: JClass<'local>,
    data_dir: JString<'local>,
    db_key: JByteArray<'local>,
    backup: JString<'local>,
) {
    native(&mut env, |env| {
        let dir = PathBuf::from(data_dir.try_to_string(env)?);
        let key = database_key(env, &db_key)?;
        let backup = PathBuf::from(backup.try_to_string(env)?);
        Ok(engine::restore(&dir, &key, &backup)?)
    });
}

fn database_key(
    env: &mut Env<'_>,
    db_key: &JByteArray<'_>,
) -> Result<Zeroizing<[u8; KEY_BYTES]>, Failure> {
    let bytes = Zeroizing::new(env.convert_byte_array(db_key)?);
    let key = bytes
        .as_slice()
        .try_into()
        .map_err(|_| Failure(format!("key must be {KEY_BYTES} bytes")))?;
    Ok(Zeroizing::new(key))
}

#[unsafe(no_mangle)]
extern "system" fn Java_org_leantavern_Core_nativeTrust<'local>(
    mut env: EnvUnowned<'local>,
    _: JClass<'local>,
    certificates: JByteArray<'local>,
) -> jint {
    native(&mut env, |env| {
        let framed = env.convert_byte_array(&certificates)?;
        let kept = engine::trust(&framed)?;
        Ok(jint::try_from(kept).unwrap_or(jint::MAX))
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_org_leantavern_Core_nativeRandom<'local>(
    mut env: EnvUnowned<'local>,
    _: JClass<'local>,
    length: jint,
) -> JByteArray<'local> {
    native(&mut env, |env| {
        let length = usize::try_from(length)
            .ok()
            .filter(|n| (1..=MAX_RANDOM).contains(n))
            .ok_or_else(|| Failure(format!("ask for 1 to {MAX_RANDOM} random bytes")))?;
        let mut bytes = Zeroizing::new(vec![0_u8; length]);
        engine::random(&mut bytes)?;
        Ok(env.byte_array_from_slice(&bytes)?)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_org_leantavern_Core_nativeCall<'local>(
    mut env: EnvUnowned<'local>,
    _: JClass<'local>,
    handle: jlong,
    method: JString<'local>,
    args: JString<'local>,
) -> JString<'local> {
    native(&mut env, |env| {
        if handle == 0 {
            return Err(Failure("engine is not open".into()));
        }
        // SAFETY: `handle` comes from nativeOpen. Java's lifetime lock lets calls overlap but keeps
        // nativeClose out until every call has returned.
        let engine = unsafe { &*(handle as *const Engine) };
        let result = engine.call(&method.try_to_string(env)?, &args.try_to_string(env)?)?;
        Ok(env.new_string(result.to_string())?)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_org_leantavern_Core_nativeImport<'local>(
    mut env: EnvUnowned<'local>,
    _: JClass<'local>,
    handle: jlong,
    method: JString<'local>,
    args: JString<'local>,
    data: JByteArray<'local>,
) -> JString<'local> {
    native(&mut env, |env| {
        if handle == 0 {
            return Err(Failure("engine is not open".into()));
        }
        // SAFETY: as in nativeCall.
        let engine = unsafe { &*(handle as *const Engine) };
        let bytes = Zeroizing::new(env.convert_byte_array(&data)?);
        let result = engine.import(
            &method.try_to_string(env)?,
            &args.try_to_string(env)?,
            &bytes,
        )?;
        Ok(env.new_string(result.to_string())?)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_org_leantavern_Core_nativeExport<'local>(
    mut env: EnvUnowned<'local>,
    _: JClass<'local>,
    handle: jlong,
    method: JString<'local>,
    args: JString<'local>,
) -> JByteArray<'local> {
    native(&mut env, |env| {
        if handle == 0 {
            return Err(Failure("engine is not open".into()));
        }
        // SAFETY: as in nativeCall.
        let engine = unsafe { &*(handle as *const Engine) };
        let bytes = engine.export(&method.try_to_string(env)?, &args.try_to_string(env)?)?;
        Ok(env.byte_array_from_slice(&bytes)?)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_org_leantavern_Core_nativeClose(
    _: EnvUnowned<'_>,
    _: JClass<'_>,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    // SAFETY: `handle` came from `Box::into_raw` in `nativeOpen` and Java takes it only once.
    let engine = unsafe { Box::from_raw(handle as *mut Engine) };
    engine.close();
}

#[unsafe(no_mangle)]
extern "system" fn Java_org_leantavern_Core_nativeCancel(
    _: EnvUnowned<'_>,
    _: JClass<'_>,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    // SAFETY: Java calls this before taking the exclusive lifetime lock; nativeClose cannot have
    // consumed the handle, and it waits for any call woken here before doing so.
    let engine = unsafe { &*(handle as *const Engine) };
    engine.cancel();
}

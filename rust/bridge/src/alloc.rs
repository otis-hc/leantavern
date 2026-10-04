//! Every heap block Rust frees in this library (the engine included) is wiped first, so plaintext never
//! outlives its owner in freed memory. C code (SQLCipher, OpenSSL) allocates with its own malloc;
//! SQLCipher wipes its memory through `PRAGMA cipher_memory_security`.

use std::alloc::{GlobalAlloc, Layout, System};
use zeroize::Zeroize;

pub struct ZeroizingAlloc;

// SAFETY: forwards to `System`; `dealloc` only writes inside the block it is about to free.
// `realloc` keeps the trait's default (alloc, copy, dealloc), so the old block is wiped too.
unsafe impl GlobalAlloc for ZeroizingAlloc {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        unsafe { System.alloc(layout) }
    }

    unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
        unsafe { System.alloc_zeroed(layout) }
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        unsafe {
            std::slice::from_raw_parts_mut(ptr, layout.size()).zeroize();
            System.dealloc(ptr, layout);
        }
    }
}

#[global_allocator]
static ALLOCATOR: ZeroizingAlloc = ZeroizingAlloc;

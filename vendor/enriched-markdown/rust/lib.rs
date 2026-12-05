//! libprism_markdown.so: the vendored enriched-markdown core (../cpp) and its
//! JNI adapter (../jni/PrismMarkdownJni.cpp), compiled by build.rs.
//!
//! A cdylib exports only the Rust symbols, so the one entry point the JVM
//! looks for, `JNI_OnLoad`, is here; it hands over to the adapter, which
//! registers every native method (`RegisterNatives`) by its Kotlin name.
//!
//! The C++ is compiled for Android targets, and on the host only with
//! `PRISM_MARKDOWN_HOST_JNI=1` (the app's JVM test, android/test/MarkdownTest.kt):
//! elsewhere (the workspace's own builds and tests) the crate is empty.

#[cfg(prism_markdown_native)]
mod jni {
    use std::ffi::c_void;

    unsafe extern "C" {
        fn prism_markdown_jni_onload(vm: *mut c_void) -> i32;
    }

    /// Called by the JVM when `System.loadLibrary("prism_markdown")` loads the library.
    ///
    /// # Safety
    ///
    /// Only the JVM calls it, with its own `JavaVM`.
    #[unsafe(no_mangle)]
    pub unsafe extern "system" fn JNI_OnLoad(vm: *mut c_void, _reserved: *mut c_void) -> i32 {
        // SAFETY: `vm` is the JavaVM the JVM passes to JNI_OnLoad.
        unsafe { prism_markdown_jni_onload(vm) }
    }
}

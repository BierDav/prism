//! Compiles the vendored core (cpp/: md4c as enrmrkd, the parser, streaming
//! repair, the code fence language names and LaTeX speech) and the JNI
//! adapter (jni/) into one static library that rust/lib.rs links.
//!
//! - Android (buildSrc/src/main/kotlin/buildNatives.kt): the NDK's clang, from
//!   CC_<target> (its clang++ next to it unless CXX_<target> says otherwise),
//!   with libc++ linked statically, so the APK needs no libc++_shared.so.
//! - The host, only with PRISM_MARKDOWN_HOST_JNI=1: the system's compiler and
//!   the JDK's jni.h (JAVA_HOME), for the app's JVM test.

use std::env;
use std::path::{Path, PathBuf};

fn main() {
    println!("cargo::rustc-check-cfg=cfg(prism_markdown_native)");
    println!("cargo::rerun-if-env-changed=PRISM_MARKDOWN_HOST_JNI");
    println!("cargo::rerun-if-env-changed=JAVA_HOME");
    println!("cargo::rerun-if-changed=cpp");
    println!("cargo::rerun-if-changed=jni");

    let target = env::var("TARGET").expect("TARGET");
    let android = env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("android");
    let host = env::var("PRISM_MARKDOWN_HOST_JNI").as_deref() == Ok("1");
    if !android && !host {
        return;
    }

    let root = PathBuf::from(env::var("CARGO_MANIFEST_DIR").expect("CARGO_MANIFEST_DIR"));
    let cpp = root.join("cpp");
    let includes = ["enrmrkd", "parser", "repair", "highlight", "latex"].map(|dir| cpp.join(dir));

    let mut c = cc::Build::new();
    c.files(sources(&cpp.join("enrmrkd"), "c"))
        .include(cpp.join("enrmrkd"))
        .define("ENRMRKD_USE_UTF8", "1")
        .flag_if_supported("-std=c11")
        .flag("-fvisibility=hidden")
        .warnings(false);
    let enrmrkd = c.compile_intermediates();

    let mut cxx = cc::Build::new();
    cxx.cpp(true)
        .std("c++17")
        .files(sources(&cpp.join("parser"), "cpp"))
        .files(sources(&cpp.join("repair"), "cpp"))
        .file(cpp.join("highlight/CodeBlockLanguages.cpp"))
        .file(cpp.join("latex/LatexSpeech.cpp"))
        .file(root.join("jni/PrismMarkdownJni.cpp"))
        .includes(&includes)
        .objects(enrmrkd)
        .define("ENRMRKD_USE_UTF8", "1")
        .flag("-fvisibility=hidden")
        .flag("-fvisibility-inlines-hidden")
        .warnings(false);

    if android {
        let variable = target.replace('-', "_");
        if env::var_os(format!("CXX_{variable}")).is_none()
            && let Ok(cc) = env::var(format!("CC_{variable}"))
            && cc.ends_with("clang")
        {
            cxx.compiler(format!("{cc}++"));
        }
        cxx.cpp_link_stdlib(Some("c++_static"));
    } else {
        let java = PathBuf::from(
            env::var("JAVA_HOME").expect("PRISM_MARKDOWN_HOST_JNI needs JAVA_HOME for jni.h"),
        );
        let platform = if target.contains("apple") {
            "darwin"
        } else if target.contains("windows") {
            "win32"
        } else {
            "linux"
        };
        cxx.include(java.join("include"))
            .include(java.join("include").join(platform));
    }

    cxx.compile("prism_markdown_core");
    if android {
        // libc++_static's ABI half, after it on the link line.
        println!("cargo::rustc-link-lib=c++abi");
        println!("cargo::rustc-link-lib=log");
    }
    println!("cargo::rustc-cfg=prism_markdown_native");
}

/// The files of [dir] with [extension], sorted, so the archive is the same from build to build.
fn sources(dir: &Path, extension: &str) -> Vec<PathBuf> {
    let mut files: Vec<PathBuf> = std::fs::read_dir(dir)
        .unwrap_or_else(|e| panic!("{}: {e}", dir.display()))
        .map(|entry| entry.expect("a directory entry").path())
        .filter(|path| path.extension().is_some_and(|e| e == extension))
        .collect();
    files.sort();
    files
}

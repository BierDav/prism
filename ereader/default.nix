# Prism for the e-reader (docs/ereader.md), built by Nix for a jailbroken
# Kindle (32-bit ARM, hard float): one directory fleet's enrollment copies
# over SSH.
#
# - bin/prism-ereader: the daemon (src/), a static musl binary, so it needs
#   nothing from the Kindle's own (old) glibc. Rust's prebuilt toolchain
#   (../rocky-prism-ffi, `rustToolchainWith`) with the target's prebuilt
#   standard library; zig, through cargo-zigbuild, compiles the C the crates
#   carry (Rocky's bundled SQLite, ring) and links.
# - share/koreader/plugins/prism.koplugin: the KOReader plugin (koreader/),
#   the screen.
{ pkgs, embedded }:
let
  ffi = import ../rocky-prism-ffi { inherit pkgs; };
  target = "armv7-unknown-linux-musleabihf";
  var = builtins.replaceStrings [ "-" ] [ "_" ] target;
  toolchain = ffi.rustToolchainWith {
    ${target} = "sha256-7cz675GVy3S1wzVB5Ydin5JDP1n7Xku7e4KT+Wbs1go=";
  };
  daemon = pkgs.stdenv.mkDerivation {
    pname = "prism-ereader-daemon";
    version = "0.1.0";
    inherit (ffi) src cargoDeps;
    nativeBuildInputs = [
      pkgs.rustPlatform.cargoSetupHook
      toolchain
      pkgs.cargo-zigbuild
      pkgs.zig
      pkgs.rustPlatform.bindgenHook
    ];
    buildPhase = ''
      runHook preBuild
      export LIBSQLITE3_SYS_USE_PKG_CONFIG=0
      # zig and cargo-zigbuild keep their caches under these.
      export HOME=$TMPDIR ZIG_GLOBAL_CACHE_DIR=$TMPDIR/zig-cache XDG_CACHE_HOME=$TMPDIR/cache
      # cargo-zigbuild adds a header to zig's libc headers (arm-features.h),
      # so zig gets a writable copy of its lib directory.
      cp -r ${pkgs.zig}/lib/zig $TMPDIR/zig-lib
      chmod -R u+w $TMPDIR/zig-lib
      export ZIG_LIB_DIR=$TMPDIR/zig-lib
      # SQLite's bindings for the target, with clang's own headers
      # (stdarg.h) from the hook's arguments.
      export BINDGEN_EXTRA_CLANG_ARGS_${var}="$BINDGEN_EXTRA_CLANG_ARGS --target=${target}"
      # Small: it lives on the Kindle's user storage.
      export CARGO_PROFILE_RELEASE_OPT_LEVEL=s CARGO_PROFILE_RELEASE_LTO=fat \
        CARGO_PROFILE_RELEASE_CODEGEN_UNITS=1 CARGO_PROFILE_RELEASE_STRIP=symbols
      cargo zigbuild --release --offline -p prism-ereader --target ${target}
      runHook postBuild
    '';
    installPhase = ''
      runHook preInstall
      install -Dm755 target/${target}/release/prism-ereader $out/bin/prism-ereader
      runHook postInstall
    '';
    # A Kindle's binary: no patchelf, no host strip.
    dontFixup = true;
  };
in
pkgs.runCommand "prism-ereader-${daemon.version}"
  {
    meta = {
      description = "Prism on a jailbroken Kindle: the daemon (armv7 musl) and the KOReader plugin";
      platforms = [
        "x86_64-linux"
        "x86_64-darwin"
        "aarch64-darwin"
      ];
    };
  }
  ''
    mkdir -p $out/bin $out/share/koreader/plugins
    cp ${daemon}/bin/prism-ereader $out/bin/
    plugin=$out/share/koreader/plugins/prism.koplugin
    cp -r ${./koreader/prism.koplugin} "$plugin"
    chmod u+w "$plugin"
    install -m755 ${embedded}/kindle/libprismdevice.so "$plugin/"
  ''

# Prism: the `prism` CLI (cli/), the worker (worker/, the server), the Mac
# app (macos/) and the Android app (android/). fleet installs
# packages.<system>.prism on every host it manages, builds lib.macosApp on the
# Macs, uploads the phone's settings with android-publish --settings-only and
# runs phone-enroll on david-mb (CI publishes the APK itself);
# fleet-prism bumps its pin automatically when main changes. The worker runs
# from its container image (CI), which also carries `prism` for the owner's
# admin commands.
{
  description = "Prism: the owner's companion apps (macOS, Android), their server and the prism CLI machines report with";

  inputs.nixpkgs.url = "github:nixos/nixpkgs/nixos-unstable";

  outputs =
    { self, nixpkgs }:
    let
      systems = [
        "x86_64-linux"
        "aarch64-linux"
        "x86_64-darwin"
        "aarch64-darwin"
      ];
      forAllSystems = f: nixpkgs.lib.genAttrs systems (system: f nixpkgs.legacyPackages.${system});

      # The cargo workspace's sources: the CLI, the worker, the schema crate
      # and the apps' bindings (rocky-prism-ffi, uniffi-bindgen), which
      # shared/ builds.
      workspaceSrc = nixpkgs.lib.fileset.toSource {
        root = ./.;
        fileset = nixpkgs.lib.fileset.unions [
          ./Cargo.toml
          ./Cargo.lock
          ./cli
          ./ereader
          # The worker's tests run the example automations.
          ./examples
          ./rocky-prism
          ./rocky-prism-ffi
          ./uniffi-bindgen
          ./worker
        ];
      };
      cargoLock = {
        lockFile = ./Cargo.lock;
        # Rocky (one git checkout for all its crates), hashed so evaluation
        # needs no git: the NixOS hosts' deploy service evaluates fleet, and
        # this CLI with it, without git on its PATH. A new Rocky rev in
        # Cargo.toml needs a new hash here and in rocky-prism-ffi/default.nix.
        outputHashes."rocky-core-0.1.0" = "sha256-A0RKlT4sUyklx3M78Tseg13orzlUo0jNhNCT4uoQ/xw=";
      };

      # What CI built of these sources for the hosts, so that they download
      # it (host-programs.json, which scripts/host-programs.py writes for
      # .github/workflows/worker.yaml and mac-programs.yaml): per system the
      # programs `prism` and `prism-worker`, for the Mac also
      # PrismShared.framework. Each names the sources it was built from; with
      # any others (a changed checkout, a commit CI hasn't built yet) Nix
      # compiles them itself.
      hostPrograms = builtins.fromJSON (builtins.readFile ./host-programs.json);
      hostSources =
        let
          key = src: builtins.unsafeDiscardStringContext (baseNameOf "${src}");
        in
        {
          programs = key workspaceSrc;
          framework = "${key workspaceSrc}+${
            key (
              nixpkgs.lib.fileset.toSource {
                root = ./.;
                fileset = nixpkgs.lib.fileset.unions [
                  ./shared
                  ./macos/build.gradle.kts
                  ./macos/src
                  ./gradle
                  ./gradle.properties
                  ./build.gradle.kts
                  ./settings.gradle.kts
                  ./libs.versions.toml
                  ./buildSrc
                ];
              }
            )
          }";
          embedded = key (
            nixpkgs.lib.fileset.toSource {
              root = ./.;
              fileset = nixpkgs.lib.fileset.unions [
                ./embedded
                ./shared/src/at/quickme/prism/shared/Display.kt
                ./shared/src/at/quickme/prism/shared/OverdubKey.kt
              ];
            }
          );
        };
      fromCI =
        system: what:
        let
          build = hostPrograms.${system}.${what} or { };
        in
        if build.source or null == hostSources.${what} then
          nixpkgs.legacyPackages.${system}.fetchurl { inherit (build) url hash; }
        else
          null;
      # Both 32-bit libraries come from the same DotKt host. Nix only
      # installs them with the launchers that know their C interface.
      embeddedFor =
        pkgs:
        let
          build = hostPrograms.armv7l-linux.embedded or { };
        in
        pkgs.runCommand "prism-embedded" { } (
          if build.source or null != hostSources.embedded then
            ''
              echo "Waiting for the matching Tizen and Kindle libraries build" >&2
              exit 1
            ''
          else
            ''
              mkdir $out
              tar -C $out -xzf ${
                pkgs.fetchurl { inherit (build) url hash; }
              } tizen/libprismdevice.so kindle/libprismdevice.so
            ''
        );
      programFromCI =
        pkgs: name: source:
        let
          src = fromCI pkgs.stdenv.hostPlatform.system "programs";
          inherit (pkgs.stdenv.hostPlatform) isLinux;
        in
        if src == null then
          source
        else
          pkgs.stdenvNoCC.mkDerivation {
            pname = name;
            version = "ci";
            inherit src;
            sourceRoot = ".";
            nativeBuildInputs = nixpkgs.lib.optional isLinux pkgs.autoPatchelfHook;
            buildInputs = nixpkgs.lib.optional isLinux (nixpkgs.lib.getLib pkgs.stdenv.cc.cc);
            dontConfigure = true;
            dontBuild = true;
            # It would break the Mac programs' signature.
            dontStrip = true;
            installPhase = "install -Dm755 ${name} $out/bin/${name}";
            inherit (source) meta;
          };

      # The `prism` CLI (cli/): machines report check results with it
      # (`prism run`, `prism report`), the owner pairs and lists machines.
      # It needs no Rocky, so no SQLite or bindgen.
      prism = pkgs: programFromCI pkgs "prism" (prismSource pkgs);
      prismSource =
        pkgs:
        pkgs.rustPlatform.buildRustPackage {
          pname = "prism";
          version = self.shortRev or self.dirtyShortRev or "dev";
          src = workspaceSrc;
          inherit cargoLock;
          cargoBuildFlags = [
            "-p"
            "prism-cli"
          ];
          cargoTestFlags = [
            "-p"
            "prism-cli"
          ];
          meta = {
            description = "Report machine check results to Prism (and, on a Mac, run the Prism app's subcommands)";
            mainProgram = "prism";
          };
        };

      # The Android SDK needs its licence accepted.
      androidPkgs =
        system:
        import nixpkgs {
          inherit system;
          config.android_sdk.accept_license = true;
          config.allowUnfree = true;
        };
      # The Prism worker (worker/) and shared schema crate (rocky-prism/):
      # Prism's server, its state replicated with Rocky (github:BierDav/rocky,
      # pinned by rev in Cargo.toml and Cargo.lock) over rocky-tcp.
      worker = pkgs: programFromCI pkgs "prism-worker" (workerSource pkgs);
      workerSource =
        pkgs:
        pkgs.rustPlatform.buildRustPackage {
          pname = "prism-worker";
          version = self.shortRev or self.dirtyShortRev or "dev";
          src = workspaceSrc;
          # The tests take hours on a dev host. CI runs them, and `checks`
          # below.
          doCheck = false;
          # The workspace also holds the CLI and the apps' bindings
          # (rocky-prism-ffi, uniffi-bindgen); the worker needs none of them.
          cargoBuildFlags = [
            "-p"
            "prism-worker"
          ];
          cargoTestFlags = [
            "-p"
            "prism-worker"
            "-p"
            "rocky-prism"
          ];
          # The coordinated sealing test hangs or fails now and then (see
          # .config/nextest.toml, which CI leaves it out of too).
          checkFlags = [
            "--skip"
            "trusted_workers_seal_and_every_replica_compacts_behind_the_coordinator"
          ];
          inherit cargoLock;
          # Rocky's SQLite (libsqlite3-sys) generates its bindings with bindgen.
          nativeBuildInputs = [
            pkgs.rustPlatform.bindgenHook
          ];
          # Rocky needs its bundled SQLite (built with the preupdate hook);
          # nixpkgs' cargo hook would link the system one instead.
          preBuild = ''
            export LIBSQLITE3_SYS_USE_PKG_CONFIG=0
          '';
          meta.mainProgram = "prism-worker";
        };

      # The Android app's prebuilt native code (android/default.nix); the app
      # itself builds with Gradle (android/build.gradle.kts).
      android = system: import ./android { pkgs = androidPkgs system; };
      # The code both apps share, Kotlin Multiplatform (shared/).
      shared = system: import ./shared { pkgs = nixpkgs.legacyPackages.${system}; };
    in
    {
      lib = {
        # The Mac app's sources with PrismShared.framework (shared/) next to
        # them; `install.sh` there builds the app. Apple Silicon only.
        macosApp = "${self.packages.aarch64-darwin.prism-macos-app}";
        # The sources of this commit's host programs, for CI to publish with
        # them, and whether it has published all of them: fleet-prism waits
        # for that, and so for the tests.
        inherit hostSources;
        hostProgramsReady =
          (hostPrograms.armv7l-linux.embedded.source or null) == hostSources.embedded
          && fromCI "aarch64-darwin" "framework" != null
          && builtins.all (system: fromCI system "programs" != null) [
            "x86_64-linux"
            "aarch64-linux"
            "aarch64-darwin"
          ];
      };

      packages = nixpkgs.lib.genAttrs systems (
        system:
        let
          cli = prism nixpkgs.legacyPackages.${system};
        in
        {
          prism = cli;
          default = cli;
          prism-worker = worker nixpkgs.legacyPackages.${system};
          # NetBird's client library and the shell starter, zipped as the
          # app's build downloads them (android/default.nix: prebuilts).
          android-prebuilts = (android system).prebuilts;
          netbird-android = (android system).netbird;
          # What fleet runs: publish.py (the phone's settings,
          # --settings-only) and enroll.py (david-mb), with the APK CI built
          # (android/default.nix).
          android-publish = (android system).android-publish;
          phone-enroll = (android system).phone-enroll;
          # rocky-prism for the apps (rocky-prism-ffi): the host's library
          # and bindgen, the Kotlin bindings, and the Android libraries
          # (arm64-v8a, x86_64).
          rocky-prism-ffi = (shared system).ffi.host;
          rocky-prism-bindings = (shared system).ffi.bindings;
          rocky-prism-ffi-android = (import ./rocky-prism-ffi { pkgs = androidPkgs system; }).android;
        }
        # Prism for a jailbroken Kindle (ereader/, docs/ereader.md): the
        # daemon cross-built for armv7 musl and the KOReader plugin, which
        # fleet's enrollment copies over SSH. Built where Rust's prebuilt
        # toolchain runs (rocky-prism-ffi/default.nix).
        // nixpkgs.lib.optionalAttrs (system != "aarch64-linux") {
          prism-ereader = import ./ereader {
            pkgs = nixpkgs.legacyPackages.${system};
            embedded = embeddedFor nixpkgs.legacyPackages.${system};
          };
        }
        # Prism for the owner's Samsung Tizen TV (tizen/, docs/tizen-tv.md):
        # the unsigned package, which tizen/enroll.py signs with the owner's
        # Samsung certificates and installs over sdb.
        // {
          prism-tizen = import ./tizen {
            pkgs = nixpkgs.legacyPackages.${system};
            embedded = embeddedFor nixpkgs.legacyPackages.${system};
          };
        }
        # PrismShared.framework (shared/), which macos/install.sh links into
        # Prism.app.
        // nixpkgs.lib.optionalAttrs (system == "aarch64-darwin") {
          macos-media-control = nixpkgs.legacyPackages.${system}.callPackage ./macos/media-control.nix { };
          macos-sentry = nixpkgs.legacyPackages.${system}.callPackage ./macos/sentry.nix { };
          prism-shared-framework =
            let
              src = fromCI system "framework";
            in
            if src == null then
              (shared system).framework
            else
              nixpkgs.legacyPackages.${system}.runCommand "prism-shared-framework" { } ''
                mkdir $out
                tar -C $out -xzf ${src}
              '';
          prism-macos-app = nixpkgs.legacyPackages.${system}.runCommand "prism-macos-app" { } ''
            cp -r ${./macos} $out
            chmod u+w $out
            ln -s ${
              self.packages.${system}.prism-shared-framework
            }/PrismShared.framework $out/PrismShared.framework
            ln -s ${self.packages.${system}.macos-sentry}/Sentry.framework $out/Sentry.framework
            ln -s ${self.packages.${system}.macos-media-control} $out/media-control
          '';
        }
      );

      overlays.default = final: _prev: { prism = prism final; };

      checks = forAllSystems (pkgs: {
        prism = prismSource pkgs;
        prism-worker = (workerSource pkgs).overrideAttrs { doCheck = true; };
      });

      formatter = forAllSystems (pkgs: pkgs.nixfmt-tree);
    };
}

# Prism: the `prism` CLI (cli/), the worker (worker/, the server), the Mac
# app (macos/) and the Android app (android/). fleet installs
# packages.<system>.prism on every host it manages, builds lib.macosApp on the
# Macs, uploads the phone's settings with android-publish --settings-only and
# runs phone-enroll on demo-mb (CI publishes the APK itself);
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

      # The cargo workspace's sources: the CLI, the worker, the local SQLite
      # store (prism-state) and the apps' bindings (prism-client,
      # uniffi-bindgen), which shared/ builds.
      workspaceSrc = nixpkgs.lib.fileset.toSource {
        root = ./.;
        fileset = nixpkgs.lib.fileset.unions [
          ./Cargo.toml
          ./Cargo.lock
          ./cli
          ./ereader
          # The worker's tests run the example automations.
          ./examples
          ./prism-state
          ./prism-client
          ./uniffi-bindgen
          ./worker
        ];
      };
      cargoLock = {
        lockFile = ./Cargo.lock;
      };

      # What CI built of these sources for the hosts, so that they download
      # it (host-programs.json, which scripts/host-programs.py writes for
      # .github/workflows/worker.yaml and mac-programs.yaml): per system the
      # programs `prism` and `prism-worker`, for the Mac also `app`, the
      # executable of Prism.app. Each names the sources it was built from;
      # with any others (a changed checkout, a commit CI hasn't built yet) Nix
      # compiles the programs itself. It can't do that for the app.
      hostPrograms = builtins.fromJSON (builtins.readFile ./host-programs.json);
      hostSources =
        let
          key = src: builtins.unsafeDiscardStringContext (baseNameOf "${src}");
        in
        {
          programs = key workspaceSrc;
          app = "${key workspaceSrc}+${
            key (
              nixpkgs.lib.fileset.toSource {
                root = ./.;
                fileset = nixpkgs.lib.fileset.unions [
                  ./shared
                  ./overdub-ui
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
      # It needs no SQLite or bindgen.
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
      # The Prism worker (worker/) and local SQLite store (prism-state/):
      # Prism's independent host daemon and server.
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
          # (prism-client, uniffi-bindgen); the worker needs none of them.
          cargoBuildFlags = [
            "-p"
            "prism-worker"
          ];
          cargoTestFlags = [
            "-p"
            "prism-worker"
            "-p"
            "prism-state"
          ];
          inherit cargoLock;
          # Use bundled SQLite so every host gets the same SQLite version and
          # compile flags; nixpkgs' cargo hook would link the system one instead.
          preBuild = ''
            export LIBSQLITE3_SYS_USE_PKG_CONFIG=0
          '';
          meta.mainProgram = "prism-worker";
        };

      # The Android app's prebuilt native code (android/default.nix); the app
      # itself builds with Gradle (android/build.gradle.kts).
      android = system: import ./android { pkgs = androidPkgs system; };
      # prism-client for the apps (prism-client/).
      ffi = system: import ./prism-client { pkgs = nixpkgs.legacyPackages.${system}; };
    in
    {
      lib = {
        # `install.sh`, which puts Prism.app together, with everything that
        # goes into it. Apple Silicon only.
        macosApp = "${self.packages.aarch64-darwin.prism-macos-app}";
        # The sources of this commit's host programs, for CI to publish with
        # them, and whether it has published all of them: fleet-prism waits
        # for that, and so for the tests.
        inherit hostSources;
        hostProgramsReady =
          (hostPrograms.armv7l-linux.embedded.source or null) == hostSources.embedded
          && fromCI "aarch64-darwin" "app" != null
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
          # --settings-only) and enroll.py (demo-mb), with the APK CI built
          # (android/default.nix).
          android-publish = (android system).android-publish;
          phone-enroll = (android system).phone-enroll;
          # prism-client for the apps (prism-client/): the host's library
          # and bindgen, the Kotlin bindings, and the Android libraries
          # (arm64-v8a, x86_64).
          prism-client = (ffi system).host;
          prism-client-bindings = (ffi system).bindings;
          prism-client-android = (import ./prism-client { pkgs = androidPkgs system; }).android;
        }
        # Prism for a jailbroken Kindle (ereader/, docs/ereader.md): the
        # daemon cross-built for armv7 musl and the KOReader plugin, which
        # fleet's enrollment copies over SSH. Built where Rust's prebuilt
        # toolchain runs (prism-client/default.nix).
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
        # The Mac app (macos/), which Gradle builds on CI's Mac.
        // nixpkgs.lib.optionalAttrs (system == "aarch64-darwin") {
          macos-media-control = nixpkgs.legacyPackages.${system}.callPackage ./macos/media-control.nix { };
          prism-macos-app =
            let
              pkgs = nixpkgs.legacyPackages.${system};
              app = fromCI system "app";
            in
            pkgs.runCommand "prism-macos-app" { } (
              if app == null then
                ''
                  echo "CI hasn't built the Mac app from these sources. In a checkout, run macos/install.sh." >&2
                  exit 1
                ''
              else
                ''
                  mkdir $out
                  tar -C $out -xzf ${app} Prism
                  cp ${./macos/install.sh} $out/install.sh
                  ln -s ${self.packages.${system}.macos-media-control} $out/media-control
                ''
            );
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

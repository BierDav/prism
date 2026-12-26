# Prism for the owner's Samsung Tizen TV (docs/tizen-tv.md): the unsigned
# package, $out/Prism.tpk. The owner's Samsung Partner certificates sign it
# and enroll.py installs it (docs/tizen-tv.md, "Install").
#
# - bin/PrismTv.dll: the app (src/), for the TV's own .NET 6 (no Tizen.NET
#   packages, so the only NuGet input is .NET 6's reference pack).
# - lib/netbird: NetBird's static client for 32-bit ARM, the build NetBird
#   publishes, at the fleet's version (fleet's e-reader runs the same file).
# - shared/res/prism.png: the launcher icon, from ../android/icon.py's
#   geometry.
{ pkgs, embedded }:
let
  inherit (pkgs) lib;

  netbirdVersion = "0.83.2";
  netbird = pkgs.fetchurl {
    url = "https://github.com/netbirdio/netbird/releases/download/v${netbirdVersion}/netbird_${netbirdVersion}_linux_armv6.tar.gz";
    hash = "sha256-QR0JpwMZ7LEA2SS93iBxROmgwYYoDdSUmYcQZBldFx8=";
  };

  # .NET 6's reference pack, the only package a portable build restores.
  refPack = pkgs.fetchurl {
    name = "microsoft.netcore.app.ref.6.0.36.nupkg";
    url = "https://api.nuget.org/v3-flatcontainer/microsoft.netcore.app.ref/6.0.36/microsoft.netcore.app.ref.6.0.36.nupkg";
    hash = "sha256-9LZgVoIFF8qNyUu8kdJrYGLutMF/cL2K82HN2ywwlx8=";
  };

  # Portable (no runtime identifier): the TV's dotnet-launcher doesn't run a
  # RID-specific build, which is all buildDotnetModule makes.
  app = pkgs.stdenvNoCC.mkDerivation {
    pname = "prism-tizen-app";
    version = "0.2.0";
    src = lib.fileset.toSource {
      root = ./.;
      fileset = lib.fileset.unions [
        ./PrismTv.csproj
        ./src
      ];
    };
    nativeBuildInputs = [ pkgs.dotnetCorePackages.sdk_8_0 ];
    buildPhase = ''
      runHook preBuild
      export HOME=$TMPDIR DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1 \
        DOTNET_SKIP_FIRST_TIME_EXPERIENCE=1 NUGET_PACKAGES=$TMPDIR/nuget
      mkdir feed
      cp ${refPack} feed/${refPack.name}
      dotnet restore PrismTv.csproj --source "$PWD/feed"
      dotnet build PrismTv.csproj -c Release --no-restore -o $out
      runHook postBuild
    '';
    dontInstall = true;
    dontFixup = true;
  };

  icon =
    pkgs.runCommand "prism-tizen-icon"
      {
        nativeBuildInputs = [ (pkgs.python3.withPackages (p: [ p.cairosvg ])) ];
      }
      ''
        python3 -I ${../android/icon.py} res preview > /dev/null
        mkdir -p $out
        cairosvg preview/normal.svg -W 512 -H 512 -o $out/prism.png
      '';
in
pkgs.runCommand "prism-tizen-${app.version}"
  {
    nativeBuildInputs = [ pkgs.python3 ];
    passthru = { inherit app netbird icon; };
    meta.description = "Prism on a Samsung Tizen TV: NetBird for the fleet and sdb over it (unsigned .tpk)";
  }
  ''
    mkdir -p $out nb
    tar xzf ${netbird} -C nb netbird
    python3 -I ${./package.py} ${app} nb/netbird ${icon}/prism.png ${embedded}/tizen/libprismdevice.so $out/Prism.tpk ${./tizen-manifest.xml}
  ''

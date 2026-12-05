{
  stdenvNoCC,
  fetchurl,
  unzip,
}:

stdenvNoCC.mkDerivation rec {
  pname = "sentry-cocoa";
  version = "9.36.1";

  src = fetchurl {
    url = "https://github.com/getsentry/sentry-cocoa/releases/download/${version}/Sentry.xcframework.zip";
    hash = "sha256-/rHrXDNQFa0gEcnqg+9anvtT7S5rL8wCFwAF2bLOwaw=";
  };

  nativeBuildInputs = [ unzip ];
  dontUnpack = true;
  dontFixup = true;

  installPhase = ''
    mkdir -p "$out"
    unzip -q "$src" "Sentry.xcframework/macos-arm64_arm64e_x86_64/Sentry.framework/*" -d "$TMPDIR"
    cp -a "$TMPDIR/Sentry.xcframework/macos-arm64_arm64e_x86_64/Sentry.framework" "$out/Sentry.framework"
  '';
}

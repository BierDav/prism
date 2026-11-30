{
  stdenv,
  fetchFromGitHub,
  cmake,
  darwin,
}:

stdenv.mkDerivation rec {
  pname = "media-control";
  version = "0.9.1";

  src = fetchFromGitHub {
    owner = "ungive";
    repo = "media-control";
    rev = "v${version}";
    fetchSubmodules = true;
    hash = "sha256-/WnCwVJ4tlc8z4TmMlRgWK3Z0YLIY7kgE2Ug73bPGPQ=";
  };

  nativeBuildInputs = [
    cmake
    darwin.sigtool
  ];
  # Keep the system Perl and the framework's ad-hoc signature.
  dontFixup = true;

  postPatch = ''
    substituteInPlace mediaremote-adapter/CMakeLists.txt \
      --replace-fail '"x86_64;arm64"' '"arm64"' \
      --replace-fail 'COMMAND codesign --force --deep --sign -' 'COMMAND true'
  '';

  postInstall = ''
    # CMake rewrites the install name, which invalidates the build's signature.
    codesign --force --sign - "$out/Frameworks/MediaRemoteAdapter.framework/Versions/A/MediaRemoteAdapter"
    mkdir -p "$out/share/licenses/media-control"
    cp ../mediaremote-adapter/LICENSE "$out/share/licenses/media-control/LICENSE"
  '';
}

#!/usr/bin/env bash
# Build the one Kotlin application twice with different ARM calling conventions.
# Use the same DotKt toolchain as Overdub, and Quay's Tizen .NET runtime pack.
set -euo pipefail
cd "$(dirname "$0")"
export DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1 DOTNET_ROLL_FORWARD=LatestMajor
work=$PWD/build
mkdir -p "$work/feed"
if [[ ${1:-} == patch ]]; then
    # Sideloaded devices can be several native releases behind. Rebuild
    # every cumulative update from its own original manifest.
    mkdir -p "$work/release" "$work/updates"
    for manifest in "$work"/hosts/*.manifest; do
        host=$(basename "$manifest" .manifest)
        [[ $host =~ ^[0-9a-f]{16}$ ]]
        test "$(head -1 "$manifest")" = $'H\t'"$host"
        rm -f "$work/release/refused.txt" "$work/updates/arm-$host.ovd"
        dotnet build app/Prism.ktproj -c Release -p:OverdubMode=patch -p:OverdubManifest="$manifest"
        if [[ -s $work/release/refused.txt ]]; then
            echo "Host $host needs a native build."
            cat "$work/release/refused.txt" >> "${GITHUB_STEP_SUMMARY:-/dev/stderr}"
            continue
        fi
        test -s "$work/release/update.ovd"
        cp "$work/release/update.ovd" "$work/updates/arm-$host.ovd"
    done
    exit
fi

fetch() {
    local dir=$work/$1
    mkdir -p "$dir"
    curl -fsSL --retry 3 "https://github.com/BierDav/$2/archive/$3.tar.gz" | tar -xz --strip-components=1 -C "$dir"
}

revision=075f7d5f80a19c4c833746e1bfe16c0efd5982c3
if [[ ! -s $work/feed/Overdub.DotKt.0.1.0-dev.1.nupkg || $(cat "$work/feed/revision" 2>/dev/null) != "$revision" ]]; then
    fetch overdub overdub "$revision"
    (
        cd "$work/overdub"
        ./gradlew :overdub-compiler:jar
        cd modules/dotkt
        dotnet pack runtime/Overdub.csproj -c Release -p:DebugType=none -p:PackageVersion=0.1.0-dev.1 -o "$work/feed"
    )
    echo "$revision" > "$work/feed/revision"
fi
dotnet build app/Prism.ktproj -c Release
host=$(awk 'NR == 1 && $1 == "H" {print $2}' "$work/release/manifest")
[[ $host =~ ^[0-9a-f]{16}$ ]]
mkdir -p "$work/hosts"
cp "$work/release/manifest" "$work/hosts/$host.manifest"

fetch sdk dotktx.compose.tizen 4c0d817b2acc589f3e2ba1e150f92b36b97941ce
(
    cd "$work"
    curl -fsSL --retry 3 https://github.com/BierDav/dotktx.compose.tizen/releases/download/ci-nativeaot-armel/nativeaot-linux-armel-11.0.1.tar.gz -o aot.tar.gz
    echo '5cf630177b00426c7ea7ae4dbccb38da71d92942f0cf7332ec77b7ed8a068d9f  aot.tar.gz' | sha256sum -c
    mkdir -p armel
    tar -C armel -xzf aot.tar.gz
    sed -i 's|http://download.tizen.org|https://download.tizen.org|' sdk/eng/tizen-rootfs.py
    python3 sdk/eng/tizen-rootfs.py 9.0 tv-root gcc gcc-devel-static glibc glibc-devel libicu-devel libatomic \
        linux-glibc-devel libgcc libstdc++-devel libunwind-devel lttng-ust-devel userspace-rcu-devel \
        zlib-devel libopenssl11 libopenssl1.1-devel krb5-devel libcom_err-devel keyutils-devel tizen-release
    while read -r hash file; do
        curl -fsSL --retry 3 "https://deb.debian.org/debian/$file" -o pkg.deb
        echo "$hash  pkg.deb" | sha256sum -c
        dpkg-deb -x pkg.deb reader-root
    done < ../armhf.sha256
    for link in reader-root/usr/lib/arm-linux-gnueabihf/*.so; do
        target=$(readlink "$link") || continue
        if [[ $target == /lib/* ]]; then ln -sfn "$work/reader-root$target" "$link"; fi
    done
)

publish() {
    local platform=$1 root=$2
    shift 2
    dotnet publish native/PrismNative.csproj -c Release -r linux-arm -o "$work/$platform" \
        -p:TizenSdk="$work/sdk" -p:SysRoot="$root" -p:BaseIntermediateOutputPath="obj/$platform/" "$@"
    ./check.sh "$platform" "$root"
}
publish tizen "$work/tv-root" -p:Armel=true -p:ArmelPackDir="$work/armel"
"$work/sdk/eng/check-armel.sh" "$work/tizen/libprismdevice.so"
publish kindle "$work/reader-root"
tar -czf "$work/embedded.tar.gz" -C "$work" feed hosts tizen/libprismdevice.so kindle/libprismdevice.so

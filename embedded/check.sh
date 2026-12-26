#!/usr/bin/env bash
# check.sh PLATFORM SYSROOT
set -euo pipefail
out="$PWD/build/$1"
root=$2
case "$1" in
  tizen) triple=armv7l-tizen-linux-gnueabi; loader=ld-linux.so.3 ;;
  kindle) triple=arm-linux-gnueabihf; loader=ld-linux-armhf.so.3 ;;
  *) exit 2 ;;
esac
clang --target="$triple" --sysroot="$root" -fuse-ld=lld -march=armv7-a -o "$out/check" check.c \
  -L"$out" -lprismdevice -Wl,--allow-shlib-undefined
state=$(mktemp -d)
trap 'rm -rf "$state"' EXIT
ulimit -c 0
qemu-arm -L "$root" -E LD_LIBRARY_PATH="$out:$root/usr/lib:$root/usr/lib/arm-linux-gnueabihf:$root/lib/arm-linux-gnueabihf" \
  "$root/lib/$loader" "$out/check" "$state"

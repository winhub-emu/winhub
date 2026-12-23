#!/bin/sh
# Builds the small Linux base of the in-app Steam client screen (steamclient/SteamRuntime) out of
# the app's full Linux runtime: only the files in files.list, which is what Valve's Steam was
# measured to open in that mode (a file-access log on a device through sign-in, home, library,
# store and settings), minus the OpenGL stack the app's own stand-in replaces.
#
# usage: build.sh <linuxfs.tar.zst> <steamfs.tar.zst>
set -eu
src=$1 out=$2 here=$(cd "$(dirname "$0")" && pwd) work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir "$work/full" "$work/base"
zstd -dc "$src" | tar -xf - -C "$work/full"
missing=0
while IFS= read -r path; do
  [ -n "$path" ] || continue
  if [ -e "$work/full/$path" ] || [ -L "$work/full/$path" ]; then
    mkdir -p "$work/base/$(dirname "$path")"
    cp -a -P "$work/full/$path" "$work/base/$path"
  else
    echo "not in the runtime: $path" >&2; missing=$((missing + 1))
  fi
done < "$here/files.list"
[ "$missing" -eq 0 ] || { echo "$missing listed files are missing; the list belongs to another runtime build" >&2; exit 1; }
# The licence texts of the packages the files come from ride along (the runtime's whole set, less firmware).
mkdir -p "$work/base/usr/share"
cp -a "$work/full/usr/share/licenses" "$work/base/usr/share/licenses"
rm -rf "$work/base/usr/share/licenses"/linux-firmware*
for dir in tmp root proc sys dev run var/lib/xkb var/cache usr/local/bin usr/local/lib etc/winhub/empty; do
  mkdir -p "$work/base/$dir"
done
chmod -R u+rwX,go+rX "$work/base"
tar --sort=name --owner=0 --group=0 --numeric-owner --mtime=@0 -C "$work/base" -cf - . | zstd -19 -T0 -q -o "$out"
ls -l "$out"; sha256sum "$out"

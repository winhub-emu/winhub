#!/bin/sh
# usage: build.sh <compiler> <output libGL.so.1>
# Exports every name in names.txt; those glstub.c does not write out become aliases of bl_gl_nothing.
set -eu
cc=$1 out=$2 here=$(dirname "$0") tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
"$cc" -fPIC -O2 -c "$here/glstub.c" -o "$tmp/glstub.o"
defined=$("${cc%gcc}nm" --defined-only "$tmp/glstub.o" | awk '{print $NF}')
{ echo 'extern long bl_gl_nothing(void);'
  while read -r name; do
    echo "$defined" | grep -qx "$name" || echo "long $name(void) __attribute__((alias(\"bl_gl_nothing\")));"
  done < "$here/names.txt"; } > "$tmp/rest.c"
cat "$here/glstub.c" "$tmp/rest.c" > "$tmp/all.c"
"$cc" -shared -fPIC -O2 -w -Wl,-soname,libGL.so.1 -o "$out" "$tmp/all.c" -ldl

#!/bin/sh
# Install a built Steam checkout, or remove the files it installed.
set -eu

fail() { echo "steam installer: $*" >&2; exit 1; }
mode=install
if [ "${1:-}" = --uninstall ]; then
    mode=uninstall
    shift
fi
[ "$#" -le 1 ] || fail "usage: $0 [--uninstall] [absolute prefix]"
prefix=${1-"${HOME:?set HOME or supply a prefix}/.local"}
case "$prefix" in /*) ;; *) fail "prefix must be an absolute path";; esac
bin=$prefix/bin
app=$prefix/libexec/teramoby-steam
marker=$app/.installed-by-steam
owner=teramoby/steam
link=../libexec/teramoby-steam/steam

# Relative bin links require these directories to live under the same prefix.
for dir in "$bin" "$prefix/libexec" "$app"; do
    [ ! -L "$dir" ] || fail "refusing to use symlinked directory $dir"
done
if [ -e "$app" ] && { [ ! -f "$marker" ] || [ -L "$marker" ] || [ "$(cat "$marker")" != "$owner" ]; }; then
    # An earlier uninstall may have left other files in this directory.
    [ "$mode" = uninstall ] && exit 0
    fail "installation directory already exists and is not owned by Steam: $app"
fi

if [ "$mode" = uninstall ]; then
    for name in steam st; do
        if [ -L "$bin/$name" ] && [ "$(readlink "$bin/$name")" = "$link" ]; then
            rm "$bin/$name"
        fi
    done
    if [ -d "$app" ]; then
        rm -f "$app/steam" "$app/steam.jar" "$marker"
        # Leave any other files a user placed in this directory intact.
        rmdir "$app" 2>/dev/null || :
    fi
    exit 0
fi

root=$(CDPATH='' cd -P "$(dirname "$0")/.." && pwd)
[ -f "$root/target/steam.jar" ] || fail "run mvn -B clean package in the checkout first"
for name in steam st; do
    path=$bin/$name
    if [ -L "$path" ]; then
        [ "$(readlink "$path")" = "$link" ] || fail "existing command: $path"
    elif [ -e "$path" ]; then
        fail "existing command: $path"
    fi
done
for file in "$app/steam.jar" "$app/steam"; do
    [ ! -L "$file" ] && [ ! -d "$file" ] || fail "unexpected file: $file"
done

mkdir -p "$bin" "$prefix/libexec"
if [ ! -d "$app" ]; then
    mkdir "$app"
    printf '%s\n' "$owner" > "$marker"
fi
# Stage on the same filesystem so a running command never sees a half-written jar.
stage=$(mktemp -d "$app/.install.XXXXXX")
trap 'rm -rf "$stage"' EXIT
trap 'exit 1' HUP INT TERM
install -m 644 "$root/target/steam.jar" "$stage/steam.jar"
install -m 755 "$root/bin/steam" "$stage/steam"
mv -f "$stage/steam.jar" "$app/steam.jar"
mv -f "$stage/steam" "$app/steam"
for name in steam st; do
    [ -L "$bin/$name" ] || ln -s "$link" "$bin/$name"
done
printf 'Installed steam and st in %s\n' "$bin"

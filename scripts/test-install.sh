#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
installer=$root/scripts/install.sh
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
export HOME="$tmp/home with spaces"
export XDG_CONFIG_HOME="$HOME/.config"
prefix=$HOME/.local
bin=$prefix/bin
mkdir -p "$XDG_CONFIG_HOME/steam" "$tmp/project/.steam"
echo saved > "$XDG_CONFIG_HOME/steam/keep"
cd "$tmp/project"
echo saved > .steam/keep

sh "$installer"
export PATH="$bin:$PATH"
test -x "$bin/steam"
test -x "$bin/st"
test "$bin/steam" -ef "$bin/st"
help=$(steam --help)
test -n "$help"
test "$help" = "$(st --help)"
version=$(steam --version)
test -n "$version"
test "$version" = "$(st --version)"
for name in steam st; do
    status=0
    "$name" agents --definitely-invalid-option >/dev/null 2>&1 || status=$?
    test "$status" = 2
done

# Quote-sensitive arguments and the exact process exit status survive both links.
mkdir -p "$tmp/fake jdk/bin"
cat > "$tmp/fake jdk/bin/java" <<'JAVA'
#!/bin/sh
set -eu
test "$#" = 6
test "$1" = --enable-native-access=ALL-UNNAMED
test "$2" = -jar
test -f "$3"
test "$4" = "two words"
test -z "$5"
test "$6" = '*.jar'
exit 37
JAVA
chmod +x "$tmp/fake jdk/bin/java"
for name in steam st; do
    status=0
    JAVA_HOME="$tmp/fake jdk" "$name" "two words" "" '*.jar' || status=$?
    test "$status" = 37
done

: > "$prefix/libexec/teramoby-steam/steam.jar"
sh "$installer"
test "$version" = "$(st --version)"
sh "$installer" --uninstall
sh "$installer" --uninstall
for name in steam st; do
    test ! -L "$bin/$name"
    test ! -e "$bin/$name"
done
test ! -e "$prefix/libexec/teramoby-steam"
test "$(cat "$XDG_CONFIG_HOME/steam/keep")" = saved
test "$(cat .steam/keep)" = saved

# Refuse the whole installation before touching an existing command.
mkdir -p "$tmp/other/bin"
echo unrelated > "$tmp/other/bin/st"
if sh "$installer" "$tmp/other"; then exit 1; fi
test "$(cat "$tmp/other/bin/st")" = unrelated
test ! -L "$tmp/other/bin/steam"

# Preserve both a replacement executable and unrelated files next to the jar.
sh "$installer"
rm "$bin/st"
echo replacement > "$bin/st"
echo user-data > "$prefix/libexec/teramoby-steam/keep"
sh "$installer" --uninstall
sh "$installer" --uninstall
test "$(cat "$bin/st")" = replacement
test "$(cat "$prefix/libexec/teramoby-steam/keep")" = user-data

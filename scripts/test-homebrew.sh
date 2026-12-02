#!/usr/bin/env bash
# Run on a clean GitHub-hosted runner. Exercise the PR's formula before merge.
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true && ${RUNNER_ENVIRONMENT:-} == github-hosted ]] ||
    { echo 'This lifecycle test needs a disposable GitHub-hosted runner.' >&2; exit 1; }

tap=teramoby/steam
formula=$tap/steam
prefix=$(brew --prefix)
if brew tap | grep -Fxq "$tap"; then echo "Tap already exists: $tap" >&2; exit 1; fi
for path in "$(brew --cellar)/steam" "$prefix/bin/steam" "$prefix/bin/st"; do
    if [[ -e $path || -L $path ]]; then echo "Already in use: $path" >&2; exit 1; fi
done
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
source_root=$(cd "$(dirname "$0")/.." && pwd)
origin=$tmp/tap
mkdir -p "$origin/Formula" "$tmp/project/.steam"
mkdir -p "$HOME/.config/steam"
touch "$HOME/.config/steam/issue-4-fixture" "$tmp/project/.steam/keep"
cp "$source_root/Formula/steam.rb" "$origin/Formula/"
git -C "$origin" init -q
git -C "$origin" config user.name "Smoke test"
git -C "$origin" config user.email "smoke@example.invalid"
git -C "$origin" add Formula
git -C "$origin" commit -qm "Install formula snapshot"

export HOMEBREW_NO_AUTO_UPDATE=1
unset JAVA_HOME HOMEBREW_NO_INSTALL_CLEANUP
cd "$tmp/project"
brew tap "$tap" "file://$origin"
if brew command trust >/dev/null 2>&1; then brew trust --formula "$formula"; fi
brew install "$formula"
export PATH="$prefix/bin:$PATH"
verify() {
    test "$prefix/bin/steam" -ef "$prefix/bin/st"
    test "$(command -v steam)" = "$prefix/bin/steam"
    test "$(command -v st)" = "$prefix/bin/st"
    brew test "$formula"
    version=$(steam --version)
    test -n "$version"
    test "$version" = "$(st --version)"
}
verify

# Advance only the local test tap, then exercise a real brew upgrade.
awk '{ print } /^  version / { print "  revision 1" }' "$origin/Formula/steam.rb" > "$tmp/bumped.rb"
mv "$tmp/bumped.rb" "$origin/Formula/steam.rb"
git -C "$origin" commit -qam "Bump test formula revision"
git -C "$(brew --repo "$tap")" pull --ff-only
brew upgrade "$formula"
brew list --versions "$formula" | grep -Eq '_1([[:space:]]|$)'
verify
brew uninstall "$formula"
brew untap "$tap"
for name in steam st; do
    test ! -e "$prefix/bin/$name"
    test ! -L "$prefix/bin/$name"
done
test -e "$HOME/.config/steam/issue-4-fixture"
test -e .steam/keep

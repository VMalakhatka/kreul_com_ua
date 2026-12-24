#!/bin/bash
# Export the reviewed revision only. Never use a developer's working tree as a Docker context.
set -euo pipefail
umask 077
cd "$(git rev-parse --show-toplevel)"
branch=refs/heads/codex/kreul-vps-full
sha=$(git rev-parse --verify "$branch^{commit}")
if [ "$#" != 2 ] || [ "$1" != "$sha" ]; then
    echo "Expected the exact $branch commit ($sha) and a new output file." >&2
    exit 2
fi
test ! -e "$2" && test ! -L "$2" || exit 3
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
git archive --format=tar "$sha" -- pom.xml src/main src/test vps/Dockerfile | tar -xf - -C "$tmp"
test -z "$(find "$tmp" -type l -print -quit)"
test -z "$(find "$tmp" -type f \( -name '.env*' -o -name '*.pem' -o -name '*.key' -o -name '*.p12' -o -name '*.pfx' \) -print -quit)"
mv "$tmp/vps/Dockerfile" "$tmp/Dockerfile"
printf '%s\n' "$sha" >"$tmp/GIT_REVISION"
export COPYFILE_DISABLE=1
set -C
tar -C "$tmp" -czf - Dockerfile GIT_REVISION pom.xml src >"$2"
printf 'Commit %s\n' "$sha"

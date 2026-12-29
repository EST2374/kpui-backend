#!/usr/bin/env bash
# Prints the notes of a server release: that version's part of CHANGELOG.md, the contract versions
# it serves and the image's name. Fails when the version is not one, or the changelog has no part
# for it. .github/workflows/release.yml runs it before anything is built.
#
#   scripts/release-notes.sh 1.2.0
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

version="${1:-}"
if [[ ! "$version" =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(-(beta|rc)\.[1-9][0-9]*)?$ ]]; then
  echo "'$version' is not a version such as 1.2.0 or 1.2.0-rc.1" >&2
  exit 1
fi

# From the version's heading to the next one, without the empty lines around it.
changes="$(awk -v heading="## $version" '
  $0 == heading || index($0, heading " ") == 1 { inside = 1; next }
  inside && /^## / { exit }
  inside { print }
' CHANGELOG.md | sed -e '/./,$!d')"
if [[ -z "$changes" ]]; then
  echo "CHANGELOG.md has no part \"## $version\"" >&2
  exit 1
fi

contract() {
  sed -nE "s/.*val $1: ContractVersion = ContractVersion\(([0-9]+), ([0-9]+), ([0-9]+)\).*/\1.\2.\3/p" \
    server/src/main/kotlin/dev/kpui/backend/server/ContractVersions.kt
}
newest="$(contract CURRENT)"
oldest="$(contract OLDEST)"
if [[ -z "$newest" || -z "$oldest" ]]; then
  echo "ContractVersions.kt does not say which contracts the server serves" >&2
  exit 1
fi

cat <<NOTES
$changes

**Image:** \`ghcr.io/est2374/kpui-backend:$version\` (amd64, arm64). Setting a server up and updating one: [docs/DEPLOYMENT.md](https://github.com/EST2374/kpui-backend/blob/server-v$version/docs/DEPLOYMENT.md).

**Apps:** serves the API contracts $oldest to $newest. An app that needs a newer one waits for the server's next release.
NOTES

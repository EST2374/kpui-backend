#!/usr/bin/env bash
# Fails when a commit carries an AI tool's name: as author, as committer or in a trailer. GitHub
# lists whoever a commit names there as a contributor, and what is on main stays there.
#
#   commit-identity.sh <base> <head>     the commits of <head> that <base> does not have
#
# CI runs it on every pull request, .claude/hooks/guard_main.py before an agent's push.
set -euo pipefail

# rev-list reads the commits alone; git show would fetch the files of every merge in CI's bare clone.
named=$(git rev-list --no-commit-header --format='%x01%h %an <%ae>, committed by %cn <%ce>: %s%n%x02%an <%ae>%n%x02%cn <%ce>%n%B' "$1..$2" |
  awk '
    /^\001/ { commit = substr($0, 2); next }
    { line = tolower($0) }
    line ~ /^\002(claude <|.*@anthropic\.com>)/ ||
    line ~ /^co-authored-by:.*(claude|anthropic)/ ||
    line ~ /^claude-session:/ ||
    line ~ /generated (with|by) \[claude/ { if (commit != "") print commit; commit = "" }
  ')
if [ -n "$named" ]; then
  echo "$named"
  echo "These commits name an AI tool. Give them your own name and take out the trailer" \
    "(git commit --amend --reset-author)." >&2
  exit 1
fi

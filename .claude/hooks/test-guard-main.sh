#!/usr/bin/env bash
# Self-test for the hooks here and for .github/scripts/commit-identity.sh. It works in a throwaway
# repository and pushes nothing: .claude/hooks/test-guard-main.sh
set -uo pipefail

hooks=$(cd "$(dirname "$0")" && pwd)
repo=$(mktemp -d)
trap 'rm -rf "$repo"' EXIT
failures=0

unset CLAUDE_PROJECT_DIR
export GIT_CONFIG_GLOBAL=/dev/null
git -C "$repo" init --quiet --initial-branch=main
git -C "$repo" remote add origin https://github.com/EST2374/kpui-backend
(cd "$repo" && CLAUDE_CODE_REMOTE=true "$hooks/cloud-identity.sh")

branch() { # name, message, further options of git
  git -C "$repo" switch --quiet -c "$1" main
  git -C "$repo" "${@:3}" commit --quiet --allow-empty -m "$2"
}
git -C "$repo" commit --quiet --allow-empty -m "chore: start"
git -C "$repo" update-ref refs/remotes/origin/main main
claude=(-c user.name=Claude -c user.email=noreply@anthropic.com)
branch feat/claude "feat: x" "${claude[@]}"
branch feat/trailer $'feat: x\n\nCo-Authored-By: Claude Opus <noreply@anthropic.com>'
branch feat/session $'feat: x\n\nClaude-Session: https://claude.ai/code/session_1'
branch feat/stranger "feat: x" -c user.name=Someone -c user.email=someone@example.org
branch feat/x "feat: x, which mentions Claude Code"

check() {
  local expected=$1 description=$2 command=$3
  python3 -c 'import json, sys; print(json.dumps({"cwd": sys.argv[2], "tool_input": {"command": sys.argv[1]}}))' \
    "$command" "$repo" | "$hooks/guard-main.sh" 2>/dev/null
  local actual=$?
  if [ "$actual" = "$expected" ]; then
    echo "ok    $description"
  else
    echo "FAIL  $description (expected $expected, got $actual)"
    failures=$((failures + 1))
  fi
}

check 0 "commit on a feature branch" 'git commit -m "feat: x"'
check 0 "push a feature branch" 'git push -u origin feat/x'
check 0 "push with its output piped" 'git push -u origin feat/x 2>&1 | tail -3'
check 0 "push from another directory" "cd /tmp && git -C $repo push origin feat/x"
check 2 "push main" 'cd . && git push origin main'
check 2 "push onto main" 'git push origin feat/x:main'
check 2 "push without a branch" 'git push'
check 2 "push another kind of branch" 'git push -u origin claude/thread'
check 2 "push two branches" 'git push origin feat/x feat/claude'
check 2 "push with force" 'git push --force origin feat/x'
check 2 "push with a forced refspec" 'git push origin +feat/x'
check 2 "push with an option of git before it" 'git -c a.b=c push -f origin feat/x'
check 2 "push tags" 'git push origin --tags'
check 2 "push a release's tag" 'git push origin v1.0.0'
check 2 "delete a branch" 'git push origin --delete feat/x'
check 2 "push a commit by Claude" 'git push -u origin feat/claude'
check 2 "push a commit with a co-author trailer" 'git push -u origin feat/trailer'
check 2 "push a commit with a session trailer" 'git push -u origin feat/session'
check 2 "push a commit by someone else" 'git push -u origin feat/stranger'
check 2 "push a branch that is not there" 'git push -u origin feat/missing'
check 0 "open a pull request" 'gh pr create --base main --fill'
check 2 "merge a pull request" 'gh pr merge 1 --squash'
check 2 "merge through the API" 'gh api -X PUT repos/EST2374/kpui-backend/pulls/1/merge'
check 2 "make a tag through the API" 'gh api repos/EST2374/kpui-backend/git/refs -f ref=refs/tags/v1 -f sha=1'
check 2 "change a ruleset" 'gh api --method PUT repos/EST2374/kpui-backend/rulesets/1 --input x.json'
check 0 "read a ruleset" 'gh api repos/EST2374/kpui-backend/rulesets/1'
check 0 "read a pull request" 'gh pr view 1'
check 0 "documentation that mentions the commands" $'cat > notes.md <<EOF\n5. run `git push origin main`\nEOF'
check 0 "unrelated command" 'ls -la'
git -C "$repo" switch --quiet main
check 2 "commit on main" 'git commit -m "feat: x"'

exit "$failures"

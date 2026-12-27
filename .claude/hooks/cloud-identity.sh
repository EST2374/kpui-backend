#!/usr/bin/env bash
# SessionStart hook: a Claude Code cloud container commits as "Claude <noreply@anthropic.com>" and
# signs with a key of that account, and so Claude became a contributor of kpui once.
# The maintainer's cloud sessions commit under the maintainer's name instead, unsigned.
[ "${CLAUDE_CODE_REMOTE:-}" = true ] || exit 0
cd "${CLAUDE_PROJECT_DIR:-.}" || exit 0
git remote get-url origin 2>/dev/null | grep -qiE '[/:]EST2374/kpui-backend(\.git)?$' || exit 0
git config user.name EST
git config user.email 161933841+EST2374@users.noreply.github.com
git config commit.gpgsign false

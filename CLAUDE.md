@AGENTS.md

## Claude Code specifics

- Agents in `.claude/agents/`: `backend-reviewer` reviews a branch against this repository's
  architecture and conventions; `security-reviewer` checks authentication, input handling,
  rate limits and the GDPR rules of `docs/PRIVACY.md`. The workspace (`~/Work/kpui`) adds
  `architect` (slices across both repositories) and `api-contract` (contract changes).
- A `PreToolUse` hook (`.claude/hooks/guard-main.sh`) rejects `git commit` on `main`, every merge,
  and each `git push` that is not `git push -u origin <type>/<name>` with commits under the
  maintainer's name. Do not work around it. It inspects the start of each command line, so write
  files that quote such commands with the Write tool rather than a shell heredoc.
- `.claude/settings.json` turns commit and PR attribution off; do not add it by hand either.
- Never read `.env` or `data/`: they hold secrets and the development database.

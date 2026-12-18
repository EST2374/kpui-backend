#!/usr/bin/env bash
# PreToolUse hook for Bash. It enforces the two rules agents work under in this repository:
#   - nothing is committed while `main` is checked out (work happens on feature branches), and
#   - agents never publish: `git push`, `gh pr create` and `gh pr merge` are the maintainer's.
# Exit code 2 rejects the tool call and shows the message to the agent.
#
# Only lines that start a command are inspected; text that merely mentions these commands
# (a heredoc writing documentation, a commit message) passes. The hook runs for agent sessions
# only, so it never gets in the way of the maintainer's own terminal.
#
# The branch that counts is the one of the checkout the commit runs in: the session's working
# directory, or where a `cd` or `git -C` before it points. Worktrees under .claude/worktrees/
# have their own branches, whatever the main checkout has checked out.
set -euo pipefail

python3 -c '
import json, os, re, subprocess, sys

try:
    data = json.load(sys.stdin)
except Exception:
    sys.exit(0)
command = data.get("tool_input", {}).get("command", "") or ""
cwd = data.get("cwd") or os.environ.get("CLAUDE_PROJECT_DIR") or "."

# A command at the start of a line or right after a shell separator.
START = r"(?:^|[;&|(]\s*|&&\s*|\|\|\s*)\s*"
GIT = START + r"git\s+(?:-C\s+(\S+)\s+)?"

if re.search(GIT + r"push\b", command, re.M) or re.search(START + r"gh\s+pr\s+(?:create|merge)\b", command, re.M):
    print("kpui-backend: agents do not push, open pull requests or merge here; the maintainer does. "
          "Commit locally, then tell them the command to run.", file=sys.stderr)
    sys.exit(2)

def resolve(base, path):
    path = os.path.expanduser(path.strip("\"'\''"))
    return path if os.path.isabs(path) else os.path.join(base, path)

def branch(directory):
    try:
        result = subprocess.run(["git", "-C", directory, "symbolic-ref", "--quiet", "--short", "HEAD"],
                                capture_output=True, text=True, timeout=5)
        return result.stdout.strip()
    except Exception:
        return ""

for commit in re.finditer(GIT + r"commit\b", command, re.M):
    directory = cwd
    for cd in re.finditer(START + r"cd\s+(\S+)", command[:commit.start() + 1], re.M):
        directory = resolve(directory, cd.group(1))
    if commit.group(1):
        directory = resolve(directory, commit.group(1))
    if branch(directory) == "main":
        print("kpui-backend: do not commit on main. Create a feature branch first: "
              "git switch -c feat/<name>", file=sys.stderr)
        sys.exit(2)
'

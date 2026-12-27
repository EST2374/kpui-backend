"""PreToolUse hook for Bash. It enforces the rules agents work under in this repository:

- nothing is committed while `main` is checked out (work happens on feature branches),
- agents push one feature branch at a time, named in the command, without force, and only when its
  commits carry the maintainer's identity, and
- agents never merge, tag, delete branches or change rulesets: those are the maintainer's.

Exit code 2 rejects the tool call and shows the message to the agent.

Only lines that start a command are inspected; text that merely mentions these commands (a heredoc
writing documentation, a commit message) passes. The hook runs for agent sessions only, so it never
gets in the way of the maintainer's own terminal. It catches slips, not intent: what protects main
is the ruleset on GitHub.

The checkout that counts is the one the command runs in: the session's working directory, or where
a `cd` or `git -C` before it points. Worktrees have their own branches, whatever the main checkout
has checked out.
"""
import json
import os
import re
import subprocess
import sys

MAINTAINER = "161933841+EST2374@users.noreply.github.com"
COMMITTERS = {MAINTAINER, "noreply@github.com"}  # the second one is a merge made on github.com
BRANCH = re.compile(r"(feat|fix|chore|docs|refactor|test|perf)/[A-Za-z0-9._-]+")

# A command at the start of a line or right after a shell separator, with variables set for it.
START = r"(?:^|[;&|(])\s*(?:\w+=\S*\s+)*"
GIT = START + r"(?:\S*/)?git((?:\s+-[cC]\s+\S+|\s+--?[\w-]+(?:=\S+)?)*)\s+"
GH = START + r"(?:\S*/)?gh\s+"
REST = r"([^;&|\n)]*)"


def reject(message):
    print("kpui-backend: " + message, file=sys.stderr)
    sys.exit(2)


def git(directory, *arguments):
    return subprocess.run(["git", "-C", directory, *arguments], capture_output=True, text=True, timeout=20)


def directory_of(command, match, cwd):
    """Where the git command in [match] runs."""
    directory = cwd
    steps = [cd.group(1) for cd in re.finditer(START + r"cd\s+([^\s;&|)]+)", command[:match.start() + 1], re.M)]
    steps += re.findall(r"-C\s+(\S+)", match.group(1))
    for step in steps:
        directory = os.path.join(directory, os.path.expanduser(step.strip("\"'")))
    return directory


def check_push(arguments, directory):
    words = [word.strip("\"'") for word in re.sub(r"\d*>+\s*\S*", " ", arguments).split()]
    options = [word for word in words if word.startswith("-")]
    names = [word for word in words if not word.startswith("-")]
    if set(options) - {"-u", "--set-upstream", "-q", "--quiet"}:
        reject("agents push without force, tags or deletions: git push -u origin <type>/<name>")
    if len(names) != 2 or names[0] != "origin" or not BRANCH.fullmatch(names[1]):
        reject("name one feature branch: git push -u origin <type>/<name>, with type feat, fix, chore, docs, "
               "refactor, test or perf. main and tags are the maintainer's.")
    branch = "refs/heads/" + names[1]
    log = git(directory, "log", "--format=%h %ce", "refs/remotes/origin/main.." + branch)
    if log.returncode:
        reject("cannot compare " + names[1] + " with origin/main, so its commits cannot be checked: "
               + log.stderr.strip())
    others = [line for line in log.stdout.splitlines() if line.split(" ", 1)[1] not in COMMITTERS]
    script = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../.github/scripts/commit-identity.sh")
    named = subprocess.run([script, "refs/remotes/origin/main", branch], cwd=directory,
                           capture_output=True, text=True, timeout=60)
    if others or named.returncode:
        reject("commits must carry the maintainer's identity (git config user.name EST; git config user.email "
               + MAINTAINER + ") and no trailer of a tool:\n" + "\n".join(others) + "\n" + named.stdout + named.stderr)


def main():
    try:
        data = json.load(sys.stdin)
    except ValueError:
        return
    command = (data.get("tool_input", {}).get("command", "") or "").replace("\\\n", " ")
    cwd = data.get("cwd") or os.environ.get("CLAUDE_PROJECT_DIR") or "."

    for commit in re.finditer(GIT + r"commit\b", command, re.M):
        head = git(directory_of(command, commit, cwd), "symbolic-ref", "--quiet", "--short", "HEAD")
        if head.stdout.strip() == "main":
            reject("do not commit on main. Create a feature branch first: git switch -c feat/<name>")
    for push in re.finditer(GIT + r"push\b" + REST, command, re.M):
        check_push(push.group(2), directory_of(command, push, cwd))
    if re.search(GH + r"pr\s+merge\b", command, re.M):
        reject("the maintainer merges.")
    for call in re.finditer(GH + r"api\b" + REST, command, re.M):
        arguments = call.group(1)
        if re.search(r"pulls/\d+/(merge|ccr/auto_merge)\b|/merges\b", arguments):
            reject("the maintainer merges.")
        writes = re.search(r"\s(-X|--method)[\s=]*[\"']?(POST|PUT|PATCH|DELETE)|\s(-[fF]|--(raw-)?field|--input)\b",
                           arguments, re.I)
        if writes and re.search(r"/(rulesets|git/refs|branches|releases)\b", arguments):
            reject("branches go up with git push; rulesets, tags and releases are the maintainer's.")


main()

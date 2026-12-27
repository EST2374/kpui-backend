#!/usr/bin/env bash
# PreToolUse hook for Bash; the rules and the reasons are in guard_main.py beside it.
exec python3 "$(dirname "$0")/guard_main.py"

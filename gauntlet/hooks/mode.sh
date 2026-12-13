#!/usr/bin/env bash
# The mode of a Claude Code session, read before any interpreter starts (gauntlet/README.md, section 1):
#   GAUNTLET_MODE unset or exactly `daily`  - daily work: the kit's PreToolUse, Stop and SubagentStop hooks end here
#                                             with exit code 0 and no output;
#   any other value                         - refactor: the hook command after this script runs as in 4.22. A value
#                                             that is neither daily nor refactor (an empty one, another letter case,
#                                             a blank) keeps the checks on; session_start.sh warns about it.
# Usage in .claude/settings.json: bash "$CLAUDE_PROJECT_DIR/gauntlet/hooks/mode.sh" python3 "<hook script>" [args...]
# The Antigravity adapter does not go through this script: agy_hooks.py calls the guard and the Stop hook directly.
if [ "${GAUNTLET_MODE-daily}" = daily ]; then
  # the event JSON Claude Code writes to stdin is read to its end, so the writer never meets a closed pipe
  cat >/dev/null 2>&1
  exit 0
fi
exec "$@"

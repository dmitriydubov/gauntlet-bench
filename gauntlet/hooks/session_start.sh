#!/usr/bin/env bash
# SessionStart hook (local and cloud sessions).
#  1. In a cloud session make sure the base branch is reachable: the scoped checks need the merge base,
#     and a fresh clone may not have fetched it (or may be shallow).
#  2. Record the working tree so the Stop gate knows what this session changed.
#  3. remote.publicRepositories=true (gauntlet.properties) in a Claude Code cloud session: hand
#     ORG_GRADLE_PROJECT_publicRepositories=true to the session's commands (CLAUDE_ENV_FILE; the Stop hook sets it for
#     the Gradle it starts itself).
#  4. Ask gauntlet/tools/turbo.py whether Turbo mode may be offered here (subagents.md, section 5): its one line goes
#     into the status. With subagents.turbo=off or subagents.route=own it answers from gauntlet.properties alone.
#  5. Print a one-line status that lands in the agent's context.
# The mode, with --mode (Claude Code, .claude/settings.json) or --agy (Antigravity, agy_hooks.py); without either
# flag the 4.22 behaviour stays. As in gauntlet/hooks/mode.sh: GAUNTLET_MODE unset or exactly `daily` - daily work
# (in Claude Code: 1, the session id, 3 and Docker, no tree record, no sizing, no Turbo; in agy: also records the tree
# for the active Stop hook and prints the agy daily status on line 1, environment details on line 2); any other value
# - refactor, everything as in 4.22, with a WARNING for a value that is neither daily nor refactor.
input=$(cat)
if [ "${1-}" = --mode ]; then
  if [ "${GAUNTLET_MODE-daily}" = daily ]; then
    mode=daily
    mode_part=""
  else
    mode=refactor
    mode_part="; mode: refactor; process: gauntlet/REFACTOR.md"
    if [ "$GAUNTLET_MODE" != refactor ]; then
      shown=$(printf '%s' "$GAUNTLET_MODE" | tr -d '\000-\037')
      mode_part="$mode_part; WARNING: GAUNTLET_MODE='$shown' is neither daily nor refactor, the checks stay on"
    fi
  fi
elif [ "${1-}" = --agy ]; then
  if [ "${GAUNTLET_MODE-daily}" = daily ]; then
    mode=agy_daily
    mode_part=""
  else
    mode=agy_refactor
    mode_part=""
    if [ "$GAUNTLET_MODE" != refactor ]; then
      shown=$(printf '%s' "$GAUNTLET_MODE" | tr -d '\000-\037')
      mode_part="; WARNING: GAUNTLET_MODE='$shown' is neither daily nor refactor, the checks stay on"
    fi
  fi
else
  mode=kit
  mode_part=""
fi
cd "${CLAUDE_PROJECT_DIR:-.}" 2>/dev/null || exit 0
# baseRef through the Stop hook's own reader of gauntlet.properties (`=`, `:` or blanks end the key, as for
# java.util.Properties in gauntlet.gradle and in CI): a reader of its own took only `=`, and `baseRef: origin/x`
# fetched and reported the wrong branch. -I keeps modules of the project directory out of the import, -B keeps
# bytecode out of gauntlet/.
# The same call places the base as guard.py and the Stop hook do (stop_gate.session_base): its full ref name, the
# remote that holds it - the longest configured remote that fits - and the branch there. Cutting baseRef at its first
# `/` made the remote `refs` of refs/remotes/origin/main and `up` of up/stream/main (a remote named up/stream): the
# fetch below fetched nothing, and the WARNING named a command that could not work. No remote = a local branch, or a
# name no configured remote holds: nothing to fetch.
{ IFS= read -r base; IFS= read -r full; IFS= read -r remote; IFS= read -r branch; } < <(
  python3 -I -B -c 'import sys; sys.path.insert(0, "gauntlet/hooks"); import stop_gate; print("\n".join(stop_gate.session_base()))' 2>/dev/null)
# the reader failed (it printed nothing): the default base
[ -n "$full" ] || { base=origin/main; full=$base; remote=origin; branch=main; }

# The cloud flag is read in one way here and in stop_gate.py (strip, lower): true / TRUE / " true " alike.
normal() { printf '%s' "$1" | tr -d '[:space:]' | tr '[:upper:]' '[:lower:]'; }
cloud=$(normal "${CLAUDE_CODE_REMOTE:-}")

# by its full name: a branch or a tag named origin/main does not stand in for the remote-tracking branch
reachable() { git merge-base HEAD "$full" >/dev/null 2>&1; }

# An explicit refspec: a single-branch clone's configured refspec would not create origin/<base>.
fetch_base() { git fetch --quiet "$remote" "+refs/heads/$branch:refs/remotes/$remote/$branch" >/dev/null 2>&1; }

if [ "$cloud" = "true" ] && [ -n "$remote" ] && ! reachable; then
  fetch_base || true
  if ! reachable && [ "$(git rev-parse --is-shallow-repository 2>/dev/null)" = "true" ]; then
    git fetch --quiet --unshallow "$remote" >/dev/null 2>&1 || git fetch --quiet --deepen=1000 "$remote" >/dev/null 2>&1 || true
    fetch_base || true
  fi
fi

# the Stop hook's record of the tree: the Stop hook runs in refactor only
[ "$mode" = daily ] || printf '%s' "$input" | python3 gauntlet/hooks/stop_gate.py --record-start

if [ -n "${CLAUDE_ENV_FILE:-}" ]; then
  sid_export=$(printf '%s' "$input" | python3 -I -B -c 'import json, shlex, sys
try: s = json.load(sys.stdin).get("session_id")
except Exception: s = None
if isinstance(s, str) and s.strip() and not any(c in s for c in "\r\n\0"):
    print("export GAUNTLET_SESSION_ID=" + shlex.quote(s))' 2>/dev/null)
  [ -n "$sid_export" ] && printf '%s\n' "$sid_export" >> "$CLAUDE_ENV_FILE" 2>/dev/null || true
fi

# The session's own commands (Bash) source CLAUDE_ENV_FILE before they run; without that mechanism the status line
# says what to export. A value the environment already has is the human's and stays.
public=$(python3 -I -B -c 'import sys; sys.path.insert(0, "gauntlet/hooks"); import stop_gate; print(stop_gate.properties().get("remote.publicRepositories", ""))' 2>/dev/null)
public_part=""
public_written=0
if [ "$cloud" = "true" ] && [ "$(normal "$public")" = "true" ] \
    && [ -z "${ORG_GRADLE_PROJECT_publicRepositories+set}" ]; then
  if [ -n "${CLAUDE_ENV_FILE:-}" ] && echo 'export ORG_GRADLE_PROJECT_publicRepositories=true' >> "$CLAUDE_ENV_FILE" 2>/dev/null; then
    public_part="; publicRepositories: true (session environment)"
    public_written=1
  else
    public_part="; publicRepositories: run 'export ORG_GRADLE_PROJECT_publicRepositories=true' in every Gradle command"
  fi
fi

# Tests with a database or a broker run on Testcontainers and fail without Docker. In a cloud session the
# daemon is not running after the container starts (processes are not part of the environment snapshot), and
# `service docker start` fails on ulimit there, so start dockerd directly (as root or via passwordless sudo -n)
# and wait at most about 30 s for it. GAUNTLET_DOCKER=off skips the start (the hooks' selftest sets it);
# GAUNTLET_DOCKER=force enables the same start in non-Claude cloud VMs.
docker_up() { timeout 5 docker info >/dev/null 2>&1; }
docker_status=unavailable
shim_up=0
if docker_up; then
  docker_status=up
elif pgrep -x dockerd >/dev/null 2>&1; then
  docker_status="starting (dockerd is running but not answering yet)"
elif { [ "$cloud" = "true" ] || [ "${GAUNTLET_DOCKER:-}" = "force" ]; } \
    && [ "${GAUNTLET_DOCKER:-on}" != "off" ] \
    && command -v dockerd >/dev/null 2>&1 && command -v setsid >/dev/null 2>&1 \
    && { [ "$(id -u)" = 0 ] || sudo -n true 2>/dev/null; }; then
  # setsid + closed stdio: the daemon outlives the hook and does not hold its output open
  if [ "$(id -u)" = 0 ]; then
    setsid nohup dockerd --host=unix:///var/run/docker.sock </dev/null >>/tmp/dockerd.log 2>&1 &
  else
    setsid nohup sudo -n dockerd --host=unix:///var/run/docker.sock </dev/null >>/tmp/dockerd.log 2>&1 &
  fi
  daemon=$!
  docker_status="not started (see /tmp/dockerd.log)"
  deadline=$((SECONDS + 30))
  while [ "$SECONDS" -lt "$deadline" ]; do
    if [ "$(id -u)" != 0 ] && [ -S /var/run/docker.sock ] && [ ! -w /var/run/docker.sock ]; then
      sudo -n chgrp "$(id -gn)" /var/run/docker.sock 2>/dev/null && sudo -n chmod 660 /var/run/docker.sock 2>/dev/null || true
    fi
    if docker_up; then docker_status=up; break; fi
    kill -0 "$daemon" 2>/dev/null || break
    sleep 1
  done
fi
if [ "$docker_status" = up ] && [ "${GAUNTLET_DOCKER:-on}" != "off" ] \
    && [ "$(timeout 5 docker info --format '{{.CgroupDriver}}' 2>/dev/null)" = "none" ]; then
  shim_sock="${GAUNTLET_DOCKER_SHIM_SOCK:-/tmp/docker-pause-shim.sock}"
  shim_alive() { [ -S "$shim_sock" ] && timeout 3 docker --host "unix://$shim_sock" info >/dev/null 2>&1; }
  if ! shim_alive && command -v setsid >/dev/null 2>&1; then
    rm -f "$shim_sock" 2>/dev/null || true
    setsid nohup python3 -I -B gauntlet/hooks/docker_pause_shim.py "$shim_sock" </dev/null >>/tmp/docker-pause-shim.log 2>&1 &
    for _ in 1 2 3 4 5 6; do shim_alive && break; sleep 0.5; done
  fi
  shim_alive && docker_status="up (pause-shim: $shim_sock)" && shim_up=1
fi

# what to run when the merge base cannot be found (both modes)
if [ -n "$remote" ]; then
  hint="Run 'git fetch $remote +refs/heads/$branch:refs/remotes/$remote/$branch' (after 'git fetch --unshallow $remote' in a shallow clone)"
else
  hint="No configured remote holds $base (a local branch, or a name git cannot place here), so there is nothing to fetch: check baseRef in gauntlet/config/gauntlet.properties and the remotes of this clone (in a shallow clone run 'git fetch --unshallow' first)"
fi

if [ "$mode" = daily ]; then
  # the line of daily work; what the build cannot do without (the base branch, publicRepositories) is added to it
  daily="[gauntlet] daily - rules: gauntlet/RULES.md; gate: ./gradlew gauntletFast; guard and stop hook: off (GAUNTLET_MODE=refactor turns them on)"
  [ "$public_written" = 1 ] || daily="$daily$public_part"
  # The Stop hook hands the pause shim to its own Gradle (stop_gate.py); in daily work the session runs Gradle
  # itself, so its commands get the address the same way - unless the owner set DOCKER_HOST
  if [ "$shim_up" = 1 ] && [ -z "${DOCKER_HOST:-}" ] && [ -n "${CLAUDE_ENV_FILE:-}" ]; then
    printf 'export DOCKER_HOST=%q\n' "unix://$shim_sock" >> "$CLAUDE_ENV_FILE" 2>/dev/null || true
  fi
  if reachable; then
    echo "$daily"
  else
    echo "$daily. WARNING: cannot find the merge base of HEAD and $base, so the scoped checks will fail. $hint or use -Pgauntlet.scope=all."
  fi
  exit 0
fi

if [ "$mode" = agy_daily ]; then
  if [ "$(printf '%s' "${GAUNTLET_GUARD:-}" | tr '[:upper:]' '[:lower:]')" = "off" ]; then
    guard_word=off
  else
    guard_word=daily
  fi
  if [ "$(printf '%s' "${GAUNTLET_STOP_HOOK:-}" | tr '[:upper:]' '[:lower:]')" = "off" ]; then
    stop_word=off
  else
    stop_word=gauntletFast
  fi
  echo "[gauntlet] daily - rules: gauntlet/RULES.md; gate: gauntletFast; guard: $guard_word; stop: $stop_word"
  if reachable; then
    echo "scope: changed vs $base; docker: $docker_status$public_part"
  else
    echo "WARNING: cannot find the merge base of HEAD and $base, so the scoped checks will fail. $hint or use -Pgauntlet.scope=all.; docker: $docker_status$public_part"
  fi
  exit 0
fi

sizing_status=$(python3 -I -B gauntlet/hooks/host_sizing.py --project-dir . --status-field 2>/dev/null)
sizing_part=""
[ -n "$sizing_status" ] && sizing_part="; sizing: $sizing_status"

# Turbo: `turbo: off`, `turbo: unavailable (<reason>)` or `turbo: grok <version>, ask|on`. The probe starts the vendor's
# CLI only for its version (10 s at most) and never touches the network; a kit without the tool says nothing.
turbo_status=$(python3 -I -B gauntlet/tools/turbo.py probe 2>/dev/null | head -n 1)
turbo_part=""
case "$turbo_status" in "turbo: "*) turbo_part="; $turbo_status" ;; esac

if [ "$mode" = agy_refactor ]; then
  echo "[gauntlet] refactor - process: gauntlet/PROCESS.md and gauntlet/adapters/antigravity/refactor.md; hooks: full$mode_part"
  if reachable; then
    echo "[gauntlet] active - scope: changed vs $base; guard: ${GAUNTLET_GUARD:-on}; stop hook: ${GAUNTLET_STOP_HOOK:-on}; docker: $docker_status$sizing_part$public_part$turbo_part. Process: gauntlet/PROCESS.md"
  else
    echo "[gauntlet] WARNING: cannot find the merge base of HEAD and $base, so the scoped checks will fail. $hint or use -Pgauntlet.scope=all.${public_part:+ ${public_part#; }.}${turbo_part:+ ${turbo_part#; }.}"
  fi
  exit 0
fi

if reachable; then
  echo "[gauntlet] active - scope: changed vs $base; guard: ${GAUNTLET_GUARD:-on}; stop hook: ${GAUNTLET_STOP_HOOK:-on}; docker: $docker_status$sizing_part$public_part$turbo_part. Process: gauntlet/PROCESS.md$mode_part"
else
  echo "[gauntlet] WARNING: cannot find the merge base of HEAD and $base, so the scoped checks will fail. $hint or use -Pgauntlet.scope=all.${public_part:+ ${public_part#; }.}${turbo_part:+ ${turbo_part#; }.}${mode_part:+ ${mode_part#; }.}"
fi
exit 0

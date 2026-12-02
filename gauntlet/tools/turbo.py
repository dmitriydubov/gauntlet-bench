#!/usr/bin/env python3
"""Turbo mode: read-only cards and the second reviewer in parallel on another vendor's CLI (gauntlet/subagents.md,
section 5, «Режим Турбо»). Python 3 standard library only.

  python3 gauntlet/tools/turbo.py probe                  # one status line: is Turbo available here
  python3 gauntlet/tools/turbo.py run --plan <plan.json>  # run the items of the plan, accept or return each report

Turbo is the owner's decision: the keys of gauntlet/config/gauntlet.properties (a human-owned file) switch it on.
  subagents.turbo          = ask (default) | on | off
  subagents.turbo.vendor   = grok
  subagents.turbo.parallel = 4
  subagents.turbo.reviewer = on (default) | off
subagents.route=own switches it off whatever the keys say. With `ask` the plan must carry "owner_approved": true -
the main agent sets it only after the owner said yes.

probe prints `turbo: off`, `turbo: unavailable (<reason>)` or `turbo: grok <version>, ask|on` and exits 0 when Turbo
may be offered, 1 otherwise. With subagents.turbo=off or subagents.route=own it answers from the properties alone and
never starts the CLI. Otherwise the CLI must be on PATH, answer --version within 10 s with a version of at least
1.0.97, and a login must exist in one of the CLI's sources (no network): the auth file ($GROK_AUTH_PATH, else
${GROK_HOME:-~/.grok}/auth.json) holding a login record, a non-empty XAI_API_KEY, GROK_CODE_XAI_API_KEY or
GROK_AUTH_PROVIDER_COMMAND, or auth_provider_command / a model key in ${GROK_HOME:-~/.grok}/config.toml.

run reads the plan:
  {"vendor": "grok", "revision": "<commit>", "parallel": 4, "call_timeout_s": 1800, "total_timeout_s": 3600,
   "max_returns": 2, "owner_approved": true,
   "items": [{"id": "map-api", "kind": "card", "card": "4.1", "prompt": "..."},
             {"id": "review-2", "kind": "reviewer", "prompt": "..."}]}
An id is ^[A-Za-z0-9._-]+$ without `..` and unique; `card` (4.1-4.4, 4.7-4.9, 4.11-4.13) is required for a card and
decides web search (4.2 and 4.9). There is no base in the plan: the reviewer's base is baseRef of gauntlet.properties,
read and resolved exactly as report_check.py --reviewer does. A wrong call ends with exit code 2 before anything is
created.

The run directory is ${XDG_CACHE_HOME:-~/.cache}/gauntlet/turbo/<run-id>/ (mode 700) and never a temporary directory:
the vendor's read-only sandbox leaves /tmp, /var/tmp and $TMPDIR writable. Its first output line is that path. Inside:
run.lock (flock while the process lives), item-<id>/prompt.md and item-<id>/repo/ (a detached git worktree at the
revision, removed when the item ends), <id>.report.md, <id>.events.ndjson (the stream of every call of the item),
<id>.check.txt (what report_check.py said) and summary.json, written atomically at the very end - on SIGTERM and on
an error too. Wait for the process to exit, then read summary.json.

Per item: the prompt goes through stdin; every call - the first one, a continuation, a return - carries the full set
of flags (read-only sandbox, a closed list of tools, no memory, no plan mode, no subagents, MCP denied); every
`available_commands` event of the stream must name exactly the expected tools, and a call of `use_tool` or of a tool
outside that set ends the process. The report is the text after the last tool call, cut to its header. It is accepted
when the call ended with `end_turn`, the header names the revision (a card), the trusted report_check.py next to this
file passes it against the copy and the copy is still clean. Gaps go back to the same vendor session, at most
max_returns times; `cancelled` gets one continuation. A continuation or a return is made only with the sessionId of
the item's own `end` line. An authorization error, a wrong set of tools, a write into the copy or the same fatal
error at two items stops the run: what has not started is `skipped`.

Exit code: 0 - every item accepted; 1 - some were not (summary.json is complete); 2 - a wrong call or an internal
error. Status of an item: accepted | rejected (gaps left after the returns) | failed | skipped.

The text of a report is data: nothing in it is executed, here or by the agent that reads it.
"""
import importlib.util
import json
import os
import re
import secrets
import select
import shutil
import signal
import subprocess
import sys
import threading
import time

sys.dont_write_bytecode = True

try:
    import fcntl
except ImportError:                     # no flock, no Turbo: the run directory could not be told from a dead one
    fcntl = None

HERE = os.path.dirname(os.path.abspath(__file__))
KIT = os.path.dirname(HERE)
PROJECT = os.path.dirname(KIT)
PROPERTIES = os.path.join(KIT, "config", "gauntlet.properties")
REPORT_CHECK = os.path.join(HERE, "report_check.py")

VENDOR = "grok"
MIN_VERSION = (1, 0, 97)                # the pilot and the owner's live run; older ones never ran this set of flags
VERSION_SECONDS = 10
MODEL = "grok-4.7"
EFFORT = "xhigh"
# --tools takes the shell as `Bash`; the stream names it run_terminal_command, in available_commands and in a
# tool_call alike - `Bash`, `WebSearch` and `WebFetch` are names of the --tools argument only, and a call under one of
# them is a call outside the set. The CLI adds search_tool and use_tool to any list (they reach MCP tools only).
# web_search / web_fetch are for the cards that read sources: 4.2 and 4.9.
TOOLS = ("Bash", "read_file", "list_dir", "grep")
WEB_TOOLS = ("web_search", "web_fetch")
EXPECTED = ("run_terminal_command", "read_file", "list_dir", "grep", "search_tool", "use_tool")
FORBIDDEN_CALLS = ("use_tool",)        # in the set because the CLI adds it, never to be called: it reaches MCP servers
WEB_CARDS = ("4.2", "4.9")
CARDS = ("4.1", "4.2", "4.3", "4.4", "4.7", "4.8", "4.9", "4.11", "4.12", "4.13")   # read-only cards; 4.6 and 4.10 write
MODES = ("ask", "on", "off")
DEFAULT_PARALLEL = 4
DEFAULT_CALL_TIMEOUT = 1800
DEFAULT_TOTAL_TIMEOUT = 3600
MAX_RETURNS = 2
CHECK_SECONDS = 900                    # report_check.py --run re-runs up to 60 s per command
KILL_GRACE = 3
FRESH_SECONDS = 60                     # a run directory this young may belong to a neighbour that has no lock yet
KEEP_SECONDS = 72 * 3600
ID = re.compile(r"[A-Za-z0-9._-]+")
VERSION = re.compile(r"(\d+)\.(\d+)\.(\d+)")
NO_TOOL_WARNING = re.compile(r"names no tool", re.I)
NOT_SIGNED_IN = re.compile(r"not signed in", re.I)
# a header starts its line: at most three blanks before it (four are a code block), nothing else
CARD_HEADER = re.compile(r"[ \t]{0,3}##(?!#)[ \t]*Карточка\b.*;[ \t]*ревизия[ \t]+\S")
REVIEWER_HEADER = re.compile(r"[ \t]{0,3}VERDICT: (?:APPROVED|CHANGES REQUESTED)[ \t]*$")
CARD_SECTIONS = (re.compile(r"(?m)^##(?!#)[ \t]*Итог\b"), re.compile(r"(?m)^##(?!#)[ \t]*Проверено\b"))
REVIEWER_SECTIONS = (re.compile(r"(?m)^Осмотрено:"), re.compile(r"(?m)^Residual risks:"))
# what the body of a report holds: a header found after one of these lies inside a report, it does not start one
CARD_BODY = re.compile(r"(?m)^[ \t]{0,3}##(?!#)[ \t]*(?:Итог|Проверено)\b")
REVIEWER_BODY = re.compile(r"(?m)^[ \t]{0,3}(?:\d+[.)][ \t]+\[|Осмотрено:|Residual risks:)")
SEVERAL_HEADERS = {
    "card": "в итоговой реплике несколько шапок «## Карточка …», и последняя стоит внутри отчёта (после «## Итог» или "
            "«## Проверено»): какой отчёт твой, неясно - верни его один раз, целиком",
    "reviewer": "в итоговой реплике несколько строк «VERDICT: …», и последняя стоит внутри отчёта (после находок или "
                "строки «Осмотрено:»): какой вердикт твой, неясно - верни итог один раз, с одной строкой VERDICT",
}
TOKEN_KEYS = ("input_tokens", "cache_read_input_tokens", "cache_creation_input_tokens", "output_tokens",
              "reasoning_tokens", "total_tokens")
PLAN_KEYS = {"vendor", "revision", "parallel", "call_timeout_s", "total_timeout_s", "max_returns", "owner_approved",
             "items"}
ITEM_KEYS = {"id", "kind", "card", "prompt"}
WRONG_TOOLS = "набор инструментов не тот"
OUTSIDE_CALL = "вызов вне набора"
CONTINUE_PROMPT = "Продолжи и верни отчёт целиком.\n"

WORKTREES = threading.Lock()           # every `git worktree add` and `remove` of this process, one at a time


class CallError(Exception):
    """A wrong call or an environment the run cannot start in: exit code 2, nothing created."""


# ------------------------------------------------------------------------------------------------- the settings

_report_check = {}


def report_check():
    """The trusted report_check.py next to this file, as a module: the reader of gauntlet.properties and the base of
    the reviewer are its own, so this tool and the check it calls cannot read them differently."""
    if "module" not in _report_check:
        if not os.path.isfile(REPORT_CHECK):
            raise CallError(f"нет {REPORT_CHECK}: turbo.py работает только в составе набора")
        spec = importlib.util.spec_from_file_location("gauntlet_report_check", REPORT_CHECK)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        _report_check["module"] = module
    return _report_check["module"]


class Settings:
    """The owner's keys. A value outside the list reads as `ask`: the most careful one that still lets Turbo be
    offered. A properties file that cannot be read by the rules of java.util.Properties gives no Turbo at all."""

    def __init__(self):
        if not os.path.isfile(PROPERTIES):
            raise CallError(f"нет {PROPERTIES}: turbo.py работает только в установленном наборе")
        self.mode = self.value("subagents.turbo", "ask").lower()
        self.unknown_mode = None if self.mode in MODES else self.mode
        if self.unknown_mode:
            self.mode = "ask"
        self.route = self.value("subagents.route", "ask").lower()
        self.vendor = self.value("subagents.turbo.vendor", VENDOR).lower()
        self.reviewer = self.value("subagents.turbo.reviewer", "on").lower()
        raw = self.value("subagents.turbo.parallel", str(DEFAULT_PARALLEL))
        self.parallel = int(raw) if re.fullmatch(r"[1-9]\d{0,2}", raw) else None
        self.parallel_raw = raw

    def problem(self):
        """What is wrong with a key, in the words of the status line, or None. probe and run ask the same question:
        a value run would refuse makes Turbo unavailable, and the owner is not asked about a mode that cannot start."""
        if self.vendor != VENDOR:
            return f"subagents.turbo.vendor={self.vendor}: only {VENDOR} runs Turbo"
        if self.parallel is None:
            return f"subagents.turbo.parallel={self.parallel_raw}: a whole number from 1"
        if self.reviewer not in ("on", "off"):
            return f"subagents.turbo.reviewer={self.reviewer}: on or off"
        return None

    @staticmethod
    def value(key, default):
        try:
            found = report_check().property_value(PROPERTIES, key)
        except (OSError, ValueError) as e:
            raise CallError(f"gauntlet.properties: {key} не читается ({getattr(e, 'strerror', None) or e})")
        return (found or "").strip() or default

    @property
    def off(self):
        return self.mode == "off" or self.route == "own"

    def why_off(self):
        return "subagents.route=own" if self.route == "own" else "subagents.turbo=off"


# ------------------------------------------------------------------------------------------------------- probe

def cli_version(program, env):
    """((major, minor, patch), None) of `<program> --version`, or (None, why)."""
    try:
        r = subprocess.run([program, "--version"], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                           stderr=subprocess.STDOUT, timeout=VERSION_SECONDS, env=env)
    except subprocess.TimeoutExpired:
        return None, f"grok --version did not answer in {VERSION_SECONDS} s"
    except OSError as e:
        return None, f"grok --version cannot run: {e.strerror or e}"
    said = r.stdout.decode("utf-8", "replace").strip()
    m = VERSION.search(said)
    if r.returncode != 0 or not m:
        return None, f"grok --version failed (exit {r.returncode}): {said[:80] or 'no output'}"
    return tuple(int(n) for n in m.groups()), None


def login_record(path):
    """True when the auth file holds a login: a JSON object with an entry that is not empty ({} is no login)."""
    try:
        with open(path, encoding="utf-8") as f:
            data = json.load(f)
    except (OSError, ValueError):
        return False
    return isinstance(data, dict) and any(isinstance(v, (dict, list, str)) and v for v in data.values())


def config_login(path, env):
    """True when the CLI's config.toml names auth_provider_command or gives a model its key: api_key, or env_key
    naming a variable that is set. Read with tomllib where Python has it (3.11), else line by line."""
    try:
        with open(path, "rb") as f:
            raw = f.read()
    except OSError:
        return False
    try:
        import tomllib
    except ImportError:
        tomllib = None
    if tomllib is not None:
        try:
            data = tomllib.loads(raw.decode("utf-8", "replace"))
        except ValueError:
            return False
        if isinstance(data.get("auth_provider_command"), str) and data["auth_provider_command"].strip():
            return True
        models = data.get("model")
        for model in models.values() if isinstance(models, dict) else ():
            if not isinstance(model, dict):
                continue
            if isinstance(model.get("api_key"), str) and model["api_key"].strip():
                return True
            names = model.get("env_key")
            for name in [names] if isinstance(names, str) else names if isinstance(names, list) else ():
                if isinstance(name, str) and env.get(name, "").strip():
                    return True
        return False
    table = ""
    for line in raw.decode("utf-8", "replace").splitlines():
        line = line.strip()
        header = re.fullmatch(r"\[+\s*([^\]]*?)\s*\]+\s*(?:#.*)?", line)
        if header:
            table = header.group(1)
            continue
        m = re.match(r"([A-Za-z0-9_-]+)\s*=\s*(['\"])(.*?)\2", line)
        if not m or not m.group(3).strip():
            continue
        if (not table and m.group(1) == "auth_provider_command") or (table.startswith("model.") and m.group(1) == "api_key"):
            return True
        if table.startswith("model.") and m.group(1) == "env_key" and env.get(m.group(3), "").strip():
            return True
    return False


def signed_in(env):
    home = env.get("GROK_HOME", "").strip() or os.path.join(os.path.expanduser("~"), ".grok")
    if login_record(env.get("GROK_AUTH_PATH", "").strip() or os.path.join(home, "auth.json")):
        return True
    if any(env.get(name, "").strip() for name in ("XAI_API_KEY", "GROK_CODE_XAI_API_KEY", "GROK_AUTH_PROVIDER_COMMAND")):
        return True
    return config_login(os.path.join(home, "config.toml"), env)


def availability(settings, env):
    """(program, version text, None) when the vendor's CLI can run a card here, else (None, None, why)."""
    if settings.problem():
        return None, None, settings.problem()
    if fcntl is None:
        return None, None, "no flock on this platform: Turbo runs on Linux and macOS"
    program = shutil.which(VENDOR, path=env.get("PATH"))
    if not program:
        return None, None, "grok not found in PATH"
    version, why = cli_version(program, env)
    if why:
        return None, None, why
    shown = ".".join(str(n) for n in version)
    if version < MIN_VERSION:
        return None, None, f"grok {shown} is older than {'.'.join(str(n) for n in MIN_VERSION)}"
    if not signed_in(env):
        return None, None, "grok not signed in, run grok login"
    return program, shown, None


def probe():
    try:
        settings = Settings()
    except CallError as e:
        print(f"turbo: unavailable ({e})")
        return 1
    if settings.off:                   # the properties alone: SessionStart spends no time on a CLI nobody will use
        print("turbo: off")
        return 1
    _, version, why = availability(settings, os.environ)
    if why:
        print(f"turbo: unavailable ({why})")
        return 1
    note = f" (subagents.turbo={settings.unknown_mode} is none of ask, on, off: read as ask)" if settings.unknown_mode else ""
    print(f"turbo: {VENDOR} {version}, {settings.mode}{note}")
    return 0


# --------------------------------------------------------------------------------------------- the run directory

def temporary_roots(env):
    """What the vendor's read-only sandbox leaves writable: a run directory there could be written by a card."""
    roots = ["/tmp", "/var/tmp"]
    if env.get("TMPDIR", "").strip():
        roots.append(env["TMPDIR"].strip())
    if sys.platform == "darwin":
        roots.append("/private/var/folders")
    return [os.path.realpath(r) for r in roots]


def is_temporary(path, env):
    real = os.path.realpath(path)
    return any(real == root or real.startswith(root.rstrip(os.sep) + os.sep) for root in temporary_roots(env))


def turbo_root(env):
    """${XDG_CACHE_HOME:-~/.cache}/gauntlet/turbo - or ~/.cache/gauntlet/turbo when the first resolves into a temporary
    directory (XDG_CACHE_HOME=/tmp/... in a container). Both temporary: no run."""
    home = os.path.expanduser("~")
    cache = env.get("XDG_CACHE_HOME", "").strip()
    first = os.path.join(cache if os.path.isabs(cache) else os.path.join(home, ".cache"), "gauntlet", "turbo")
    if not is_temporary(first, env):
        return first
    second = os.path.join(home, ".cache", "gauntlet", "turbo")
    if not is_temporary(second, env):
        return second
    raise CallError(f"каталог запусков {first} и запасной {second} лежат во временном каталоге, который песочница "
                    f"вендора оставляет записываемым: задайте XDG_CACHE_HOME вне /tmp, /var/tmp и $TMPDIR")


def git(directory, *args, check=False):
    """(exit code, stdout stripped) of git in `directory`; a git that cannot start answers like one that failed."""
    try:
        r = subprocess.run(["git", "-C", directory, *args], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                           stderr=subprocess.PIPE)
    except OSError as e:
        if check:
            raise CallError(f"git не запускается: {e.strerror or e}")
        return 127, ""
    if check and r.returncode != 0:
        raise CallError(f"git {' '.join(args)}: {r.stderr.decode('utf-8', 'replace').strip()[:300]}")
    return r.returncode, r.stdout.decode("utf-8", "replace").strip()


def common_dir(directory):
    """The git directory the work trees of a repository share, by its real path, or None outside git."""
    code, said = git(directory, "rev-parse", "--git-common-dir")
    if code != 0 or not said:
        return None
    return os.path.realpath(said if os.path.isabs(said) else os.path.join(directory, said))


def remove_copy(copy, repos):
    """Removes one worktree copy and remembers its repository for the prune. The copy knows its repository itself
    (its .git file), so an orphan of another project's run is removed from that project."""
    with WORKTREES:
        common = common_dir(copy)
        if common:
            repos.add(common)
            git(common, "worktree", "remove", "--force", copy)
        if os.path.lexists(copy):
            shutil.rmtree(copy, ignore_errors=True)


def prune(repos):
    with WORKTREES:
        for common in sorted(repos):
            git(common, "worktree", "prune")


def lock_run(directory):
    """The run's lock, held while this process lives (the descriptor stays open), or None when another process holds
    it. The file names the process, for a human who looks."""
    fd = os.open(os.path.join(directory, "run.lock"), os.O_RDWR | os.O_CREAT, 0o600)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        os.close(fd)
        return None
    return fd


def sweep(root, own=None):
    """Start-up cleaning of the runs directory: only directories without a live run.lock and older than a minute - a
    neighbour may have just made its directory and not locked it yet. There: orphaned copies are removed and their
    repositories pruned; a directory older than 72 hours goes whole. A directory with a live lock is never touched."""
    repos = set()
    try:
        names = sorted(os.listdir(root))
    except OSError:
        return
    now = time.time()
    for name in names:
        directory = os.path.join(root, name)
        if directory == own or os.path.islink(directory) or not os.path.isdir(directory):
            continue
        lock = os.path.join(directory, "run.lock")
        try:
            newest = max(os.stat(p).st_mtime for p in (directory, lock) if os.path.exists(p))
        except (OSError, ValueError):
            continue
        if now - newest < FRESH_SECONDS:
            continue
        try:
            fd = lock_run(directory) if os.path.exists(lock) else -1
        except OSError:
            continue                                # not ours to judge: left as it is
        if fd is None:
            continue                                # alive
        try:
            for entry in sorted(os.listdir(directory)):
                copy = os.path.join(directory, entry, "repo")
                if entry.startswith("item-") and os.path.lexists(copy):
                    remove_copy(copy, repos)
            if now - newest > KEEP_SECONDS:
                shutil.rmtree(directory, ignore_errors=True)
        except OSError:
            pass
        finally:
            if fd >= 0:
                os.close(fd)
    prune(repos)


# ------------------------------------------------------------------------------------------------------ the plan

class Item:
    def __init__(self, raw):
        self.id = raw["id"]
        self.kind = raw["kind"]
        self.card = raw.get("card")
        self.prompt = raw["prompt"]
        self.web = self.kind == "card" and self.card in WEB_CARDS
        self.expected = frozenset(EXPECTED + (WEB_TOOLS if self.web else ()))
        self.status = None
        self.reason = ""
        self.stop_reason = None
        self.returns = 0
        self.continuations = 0
        self.calls = 0
        self.seconds = 0.0
        self.gaps = []
        self.usage = {}
        self.trimmed_prefix_chars = 0
        self.check_code = None
        self.unparsed_lines = 0
        self.tool_calls = {"total": 0, "completed": 0, "failed": 0, "other": 0, "diff_proposed": 0, "edits_applied": 0}
        self.fatal = None                # the message of an error that may be the same at another item

    def summary(self):
        out = {"id": self.id, "kind": self.kind}
        if self.card:
            out["card"] = self.card
        out.update(status=self.status, reason=self.reason, returns=self.returns, continuations=self.continuations,
                   calls=self.calls, stop_reason=self.stop_reason, seconds=round(self.seconds, 3), usage=self.usage,
                   gaps=self.gaps, trimmed_prefix_chars=self.trimmed_prefix_chars, check_code=self.check_code,
                   tool_calls=self.tool_calls, unparsed_lines=self.unparsed_lines)
        return out


def whole_number(plan, key, default, low, high):
    value = plan.get(key, default)
    if isinstance(value, bool) or not isinstance(value, int) or not low <= value <= high:
        raise CallError(f"план: {key} = {value!r} - нужно целое от {low} до {high}")
    return value


def read_plan(path, settings):
    """The plan, checked whole before any directory is made: an id goes into paths, and a bad one would write outside
    the run directory or over another item's report."""
    try:
        with open(path, encoding="utf-8") as f:
            plan = json.load(f)
    except OSError as e:
        raise CallError(f"план {path} не читается: {e.strerror or e}")
    except ValueError as e:
        raise CallError(f"план {path} - не JSON: {e}")
    if not isinstance(plan, dict):
        raise CallError("план - не JSON-объект")
    unknown = sorted(set(plan) - PLAN_KEYS)
    if unknown:
        raise CallError(f"план: неизвестные ключи {', '.join(unknown)} (базы в плане нет: она из gauntlet.properties)")
    if plan.get("vendor", settings.vendor) != settings.vendor:
        raise CallError(f"план: vendor = {plan.get('vendor')!r}, а subagents.turbo.vendor = {settings.vendor}")
    if not isinstance(plan.get("revision"), str) or not plan["revision"].strip():
        raise CallError("план: нет revision (коммит, на котором работают копии)")
    plan["parallel"] = min(whole_number(plan, "parallel", settings.parallel, 1, 999), settings.parallel)
    plan["call_timeout_s"] = whole_number(plan, "call_timeout_s", DEFAULT_CALL_TIMEOUT, 1, 24 * 3600)
    plan["total_timeout_s"] = whole_number(plan, "total_timeout_s", DEFAULT_TOTAL_TIMEOUT, 1, 7 * 24 * 3600)
    plan["max_returns"] = whole_number(plan, "max_returns", MAX_RETURNS, 0, MAX_RETURNS)
    if "owner_approved" in plan and not isinstance(plan["owner_approved"], bool):
        raise CallError("план: owner_approved - true или false")
    raw_items = plan.get("items")
    if not isinstance(raw_items, list) or not raw_items:
        raise CallError("план: items - непустой список пунктов")
    items, seen = [], set()
    for n, raw in enumerate(raw_items, 1):
        if not isinstance(raw, dict):
            raise CallError(f"план: пункт {n} - не объект")
        unknown = sorted(set(raw) - ITEM_KEYS)
        if unknown:
            raise CallError(f"план: пункт {n}: неизвестные ключи {', '.join(unknown)}")
        ident = raw.get("id")
        if not isinstance(ident, str) or not ID.fullmatch(ident) or ".." in ident:
            raise CallError(f"план: пункт {n}: id {ident!r} - только буквы, цифры, точка, дефис и подчёркивание, без «..»")
        if ident in seen:
            raise CallError(f"план: id {ident} повторяется")
        seen.add(ident)
        if raw.get("kind") not in ("card", "reviewer"):
            raise CallError(f"план: пункт {ident}: kind = {raw.get('kind')!r} - card или reviewer")
        if raw["kind"] == "card" and raw.get("card") not in CARDS:
            raise CallError(f"план: пункт {ident}: card = {raw.get('card')!r} - номер карточки только для чтения "
                            f"({', '.join(CARDS)}); по нему решается веб-поиск")
        if raw["kind"] == "reviewer" and raw.get("card") is not None:
            raise CallError(f"план: пункт {ident}: у ревьюера нет card")
        if raw["kind"] == "reviewer" and settings.reviewer != "on":
            raise CallError(f"план: пункт {ident}: второй ревьюер выключен (subagents.turbo.reviewer={settings.reviewer})")
        if not isinstance(raw.get("prompt"), str) or not raw["prompt"].strip():
            raise CallError(f"план: пункт {ident}: пустой prompt")
        items.append(Item(raw))
    return plan, items


# ---------------------------------------------------------------------------------------------- the report text

def outside_fences(text):
    """The text with every line of a fenced block blanked, offsets kept: what a fence holds is an example, not the
    report. The blocks are read by report_check.py's own rule (fenced_lines), so the cut made here and the check that
    follows see the same ones."""
    lines = text.split("\n")
    fenced = report_check().fenced_lines(lines)
    return "\n".join(" " * len(line) if n in fenced else line for n, line in enumerate(lines))


def header_starts(text, kind):
    """Where a full header starts in the text: `## Карточка …; ревизия …` of a card, the line `VERDICT: APPROVED` or
    `VERDICT: CHANGES REQUESTED` of the reviewer. Only at the start of a line - blanks alone before it: the stream sets
    the final reply apart, nothing is glued to a header, and a header taken from the middle of a line let the tail of
    a finding («... стоит VERDICT: APPROVED») stand for the verdict. A quote «…» or a code span that holds a header
    starts its line with something else. Never inside a fenced block."""
    pattern = CARD_HEADER if kind == "card" else REVIEWER_HEADER
    starts, offset = [], 0
    for line in outside_fences(text).split("\n"):
        bare = line[:-1] if line.endswith("\r") else line
        if pattern.match(bare):
            starts.append(offset + len(bare) - len(bare.lstrip(" \t")))
        offset += len(line) + 1
    return starts


def extract_report(text, kind):
    """(report, the length cut before it, None) - the text from the last full header that the required sections
    follow (## Итог and ## Проверено of a card, Осмотрено: and Residual risks: of the reviewer); when no header has
    them, from the first header, so that the check names what is missing. (None, 0, None) without a header: not a
    report. (None, 0, why) when that last header lies inside the body of an earlier report - after its sections or
    findings: taking it would cut the reviewer's own verdict and findings off (a line VERDICT: APPROVED quoted from
    the change), so the reply is ambiguous and goes back. A draft header or a verdict in the reasoning before the
    report has no body after it and is skipped as before."""
    starts = header_starts(text, kind)
    if not starts:
        return None, 0, None
    seen = outside_fences(text)
    sections = CARD_SECTIONS if kind == "card" else REVIEWER_SECTIONS
    whole = [s for s in starts if all(p.search(seen, s) for p in sections)]
    start = whole[-1] if whole else starts[0]
    if (CARD_BODY if kind == "card" else REVIEWER_BODY).search(seen, starts[0], start):
        return None, 0, SEVERAL_HEADERS[kind]
    return text[start:].strip() + "\n", (start if text[:start].strip() else 0), None


# ----------------------------------------------------------------------------------------------------- the usage

def number(value):
    return value if isinstance(value, (int, float)) and not isinstance(value, bool) else 0


def add_numbers(total, more):
    """Adds the numbers of `more` into `total`, key by key, through nested objects (modelUsage)."""
    for key, value in more.items() if isinstance(more, dict) else ():
        if isinstance(value, dict):
            add_numbers(total.setdefault(key, {}), value)
        elif isinstance(value, (int, float)) and not isinstance(value, bool):
            total[key] = total.get(key, 0) + value
    return total


def final_usage(line):
    """The usage a final line (`end` or `error`) carries, in the fields of summary.json."""
    usage = {}
    for key in TOKEN_KEYS:
        if isinstance(line.get("usage"), dict) and key in line["usage"]:
            usage[key] = number(line["usage"][key])
    for key in ("total_cost_usd", "num_turns"):
        if key in line:
            usage[key] = number(line[key])
    if isinstance(line.get("modelUsage"), dict):
        usage["modelUsage"] = add_numbers({}, line["modelUsage"])
    return usage


def call_usage(end, error, intermediate):
    """What one call spent, from ONE source, so that nothing is counted twice: the `end` line; else the `error` line
    when it has usage; else the sum of the intermediate `usage` events - one per messageId when they carry one (those
    without it are per-turn totals then and do not count), all of them when none does - with total_tokens added up
    from the input, cached and output tokens."""
    if end is not None:
        return final_usage(end)
    if error is not None and isinstance(error.get("usage"), dict):
        return final_usage(error)
    by_message, plain = {}, []
    for event in intermediate:
        body = event["usage"] if isinstance(event.get("usage"), dict) else event
        message = event.get("messageId") or body.get("messageId")
        if message:
            by_message[str(message)] = body
        else:
            plain.append(body)
    usage = {}
    for body in by_message.values() if by_message else plain:
        for key in TOKEN_KEYS[:-1]:
            if key in body:
                usage[key] = usage.get(key, 0) + number(body[key])
    if usage:
        usage["total_tokens"] = sum(usage.get(key, 0) for key in ("input_tokens", "cache_read_input_tokens",
                                                                  "cache_creation_input_tokens", "output_tokens"))
    return usage


# ------------------------------------------------------------------------------------------------------ one call

def tool_names(tools):
    """The tools an `available_commands` event names, or None when it names them in no form this reader knows."""
    if not isinstance(tools, list):
        return None
    names = []
    for tool in tools:
        name = tool if isinstance(tool, str) else (tool.get("name") if isinstance(tool, dict) else None)
        if not isinstance(name, str) or not name:
            return None
        names.append(name)
    return names


class Child:
    """A process of the run that the run can end - a call of the vendor's CLI, a check of a report: started in a
    session of its own, so the whole group goes, and kept in the run's list of live ones while it works."""

    proc = None
    interrupted = None                   # "timeout" | the reason the whole run stops

    def alive(self):
        return self.proc is not None and self.proc.poll() is None

    def send(self, sig):
        try:
            os.killpg(self.proc.pid, sig)
        except OSError:
            pass

    def kill(self, until=None):
        """Ends the process and what it started: the group, politely, then - at `until`, by default after the grace of
        a kill - for good. True when there was something to end."""
        if not self.alive():
            return False
        self.send(signal.SIGTERM)
        try:
            self.proc.wait(timeout=max(0.0, (time.monotonic() + KILL_GRACE if until is None else until) - time.monotonic()))
        except subprocess.TimeoutExpired:
            self.send(signal.SIGKILL)
            try:
                self.proc.wait(timeout=KILL_GRACE)
            except subprocess.TimeoutExpired:
                pass
        return True

    def interrupt(self, reason, until=None):
        """From another thread: the timer of a call, the run that stops. A process that has ended is left as it is."""
        if self.alive() and self.interrupted is None:
            self.interrupted = reason
        self.kill(until)


class Check(Child):
    """The trusted report_check.py on one report. It re-runs the commands of the report - up to a minute each -, so
    it is a child like a call: the run that stops, by a signal, a fail-fast or its deadline, ends it too."""

    def __init__(self, run):
        self.run = run

    def execute(self, command, deadline):
        """(exit code, stdout, stderr); the process is ended at the deadline."""
        try:
            self.proc = subprocess.Popen(command, cwd=self.run.directory, stdin=subprocess.DEVNULL,
                                         stdout=subprocess.PIPE, stderr=subprocess.PIPE, start_new_session=True)
        except OSError as e:
            return 2, "", f"report_check.py не запустился: {e.strerror or e}"
        self.run.started(self)
        try:
            try:
                out, err = self.proc.communicate(timeout=max(0.0, deadline - time.monotonic()))
            except subprocess.TimeoutExpired:
                self.interrupt("timeout")
                out, err = self.proc.communicate()
        finally:
            self.kill()
            self.run.finished(self)
        return self.proc.returncode, out.decode("utf-8", "replace"), err.decode("utf-8", "replace")


class Call(Child):
    """One run of the vendor's CLI for an item: the stream read line by line, the set of tools verified, the process
    ended on what a card never needs."""

    def __init__(self, run, item, mode, prompt_path, session):
        self.run, self.item, self.mode, self.prompt_path, self.session = run, item, mode, prompt_path, session
        self.violation = None            # (kind, detail): "tools" | "call"
        self.texts, self.usage_events, self.journal = [], [], {}
        self.available_seen = False
        self.end = self.error = None
        self.code = None
        self.stderr_tail = []
        self.unparsed = 0
        self.diffs = 0

    def argv(self):
        """The full set of flags, on every call: a continuation that dropped one would run with the sandbox, the
        memory or the tools of the owner's defaults."""
        item, args = self.item, [self.run.program]
        if self.session:
            args += ["-r", self.session]
        args += ["-p", "-", "--cwd", self.run.copy_of(item), "--sandbox", "read-only", "--always-approve",
                 "--no-subagents", "--no-memory", "--no-plan", "--tools", ",".join(TOOLS + (WEB_TOOLS if item.web else ()))]
        if not item.web:
            args.append("--disable-web-search")
        args += ["--deny", "MCPTool", "-m", MODEL, "--effort", EFFORT, "--output-format", "streaming-json",
                 "--no-auto-update"]
        return args

    def breach(self, kind, detail):
        if self.violation is None:
            self.violation = (kind, detail)
        self.kill()

    def execute(self, events, deadline):
        argv = self.argv()
        events.write(json.dumps({"type": "turbo_call", "item": self.item.id, "mode": self.mode,
                                 "call": self.item.calls, "argv": argv}, ensure_ascii=False) + "\n")
        env = dict(os.environ, GROK_SANDBOX="read-only")
        with open(self.prompt_path, "rb") as prompt:
            try:
                self.proc = subprocess.Popen(argv, stdin=prompt, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                             cwd=self.run.copy_of(self.item), env=env, start_new_session=True)
            except OSError as e:
                self.error = {"type": "error", "message": f"cannot start {argv[0]}: {e.strerror or e}"}
                self.code = 127
                return self
        self.run.started(self)
        timer = threading.Timer(max(0.0, deadline - time.monotonic()), self.interrupt, ("timeout",))
        timer.daemon = True
        timer.start()
        try:
            self.read(events)
            self.code = self.proc.wait()
        finally:
            timer.cancel()
            self.kill()                                 # a reading that broke off must not leave the CLI running
            self.run.finished(self)
            for stream in (self.proc.stdout, self.proc.stderr):
                try:
                    stream.close()
                except OSError:
                    pass
        events.write(json.dumps({"type": "turbo_exit", "item": self.item.id, "code": self.code,
                                 "violation": self.violation, "interrupted": self.interrupted,
                                 "stderr": self.stderr_tail}, ensure_ascii=False) + "\n")
        events.flush()
        return self

    def read(self, events):
        """stdout and stderr, each on its own: the stream is stdout only, line by line, into the events file and
        through `event`; stderr is kept by its last lines and watched for the warning of --tools. Once the process is
        gone the pipes are read only while they give data: a child that outlived the kill and holds one open must not
        hold the item."""
        out, err = self.proc.stdout.fileno(), self.proc.stderr.fileno()
        pending, handlers, quiet = {out: b"", err: b""}, {out: lambda raw: self.line(raw, events), err: self.stderr_line}, 0
        while pending:
            ready, _, _ = select.select(list(pending), [], [], 0.2)
            if not ready:
                if self.proc.poll() is not None:
                    quiet += 1
                    if quiet > 5:
                        break
                continue
            quiet = 0
            for fd in ready:
                try:
                    chunk = os.read(fd, 1 << 16)
                except OSError:
                    chunk = b""
                *lines, rest = (pending[fd] + chunk).split(b"\n")
                for raw in lines:
                    handlers[fd](raw)
                if chunk:
                    pending[fd] = rest
                else:                                   # the end of this pipe
                    if rest.strip():
                        handlers[fd](rest)
                    del pending[fd]
        for fd, rest in pending.items():
            if rest.strip():
                handlers[fd](rest)

    def stderr_line(self, raw):
        line = raw.decode("utf-8", "replace").rstrip()
        self.stderr_tail = (self.stderr_tail + [line[:500]])[-20:]
        if NO_TOOL_WARNING.search(line):                # --tools did not know a name and left every tool available
            self.breach("tools", "предупреждение CLI: " + line[:200])

    def line(self, raw, events):
        text = raw.decode("utf-8", "replace").rstrip("\r")
        if not text.strip():
            return
        try:
            event = json.loads(text)
        except ValueError:
            event = None
        if not isinstance(event, dict):                 # counted and kept, never a reason to stop reading
            self.unparsed += 1
            events.write(json.dumps({"type": "turbo_unparsed", "raw": text[:2000]}, ensure_ascii=False) + "\n")
            return
        events.write(text + "\n")
        self.event(event)

    def event(self, event):
        kind = event.get("type")
        if kind == "available_commands":
            names = tool_names(event.get("tools"))
            if names is None or set(names) != self.item.expected or len(names) != len(set(names)):
                extra = sorted(set(names or ()) - self.item.expected)
                missing = sorted(self.item.expected - set(names or ()))
                self.breach("tools", "available_commands: " + (
                    "набор не читается" if names is None else
                    f"лишние {', '.join(extra) or 'нет'}; недостаёт {', '.join(missing) or 'нет'}"))
            self.available_seen = True
        elif kind in ("tool_call", "tool_call_update"):
            if kind == "tool_call":                     # the report is what the model says after its last tool call;
                self.texts = []                         # an update of an earlier call may come after that reply
            name = event.get("toolName")
            call = self.journal.setdefault(str(event.get("toolCallId")), {"tool": None, "status": None, "diff": False})
            if kind == "tool_call" or name:
                if kind == "tool_call" and self.mode == "first" and not self.available_seen:
                    self.breach("tools", "tool_call раньше первого available_commands")
                if name in FORBIDDEN_CALLS or name not in self.item.expected:
                    self.breach("call", f"{name!r}")
                call["tool"] = name
            if event.get("status"):
                call["status"] = event["status"]        # the outcome is the last update that names one
            content = event.get("content")
            if any(isinstance(c, dict) and c.get("type") == "diff" for c in (content if isinstance(content, list) else ())):
                call["diff"] = True                     # a proposed edit, not a made one: the status tells
        elif kind == "diff":
            self.diffs += 1
        elif kind == "text":
            if isinstance(event.get("data"), str):
                self.texts.append(event["data"])
        elif kind == "usage":
            self.usage_events.append(event)
        elif kind == "end":
            self.end = event
        elif kind == "error":
            self.error = event

    def tally(self):
        """This call into the item's counters: the usage (one source per call), the tool calls by outcome."""
        item = self.item
        add_numbers(item.usage, call_usage(self.end, self.error, self.usage_events))
        item.unparsed_lines += self.unparsed
        counts = item.tool_calls
        counts["diff_proposed"] += self.diffs
        for call in self.journal.values():
            counts["total"] += 1
            status = str(call["status"] or "").lower()
            bucket = "completed" if status in ("completed", "success", "done") else "failed" if status == "failed" else "other"
            counts[bucket] += 1
            if call["diff"]:
                counts["diff_proposed"] += 1
                if bucket == "completed":
                    counts["edits_applied"] += 1

    def error_message(self):
        if self.error is not None:
            return str(self.error.get("message") or self.error)[:500]
        return (self.stderr_tail[-1] if self.stderr_tail else "")[:500]


# ------------------------------------------------------------------------------------------------------- the run

class Run:
    def __init__(self, settings, plan, items, revision, program, version):
        self.settings, self.plan, self.items, self.program, self.version = settings, plan, items, program, version
        self.rc = report_check()
        self.revision = revision
        self.directory = None
        self.repos = set()
        self.lock = threading.RLock()
        self.live = set()
        self.signalled = None
        self.stop = None                 # why no further call starts: fail-fast, the total timeout, a signal
        self.fail_fast = None
        self.fatal_seen = {}             # normalised fatal message -> the item that had it
        self.queue = list(items)
        self.started_at = time.time()
        self.clock = time.monotonic()
        self.deadline = self.clock + plan["total_timeout_s"]
        self.error = None

    # -- bookkeeping shared by the workers

    def copy_of(self, item):
        return os.path.join(self.directory, f"item-{item.id}", "repo")

    def path(self, item, suffix):
        return os.path.join(self.directory, item.id + suffix)

    def started(self, child):
        with self.lock:
            self.live.add(child)
            stop = self.stop
        if stop:                                        # the run stopped between the check and the start
            child.interrupt(stop)

    def finished(self, child):
        with self.lock:
            self.live.discard(child)

    def halt(self, reason, fail_fast=False):
        """No further call starts; the running ones - calls of the CLI and checks of reports - are ended, all within
        one grace of a kill. Control goes back to the agent at once."""
        with self.lock:
            if self.stop is None:
                self.stop = reason
            if fail_fast and self.fail_fast is None:
                self.fail_fast = reason
            live = [child for child in self.live if child.alive()]
        for child in live:                              # the word to all of them first, then one wait for all
            if child.interrupted is None:
                child.interrupted = reason
            child.send(signal.SIGTERM)
        until = time.monotonic() + KILL_GRACE
        for child in live:
            child.kill(until)

    def fatal(self, item, message):
        """An error of the CLI itself at an item that ended. Authorization stops the run at once. Any other one stops
        it when a second ended item has the same - in either order: with four workers items end as they come."""
        if NOT_SIGNED_IN.search(message):
            return self.halt(f"авторизация: {message[:200]}", fail_fast=True)
        key = re.sub(r"[0-9a-f]{8,}|\d+", "#", " ".join(message.lower().split()))
        with self.lock:
            other = self.fatal_seen.setdefault(key, item.id)
        if other != item.id:
            self.halt(f"одна и та же ошибка у {other} и {item.id}: {message[:200]}", fail_fast=True)

    # -- one item

    def work(self):
        while True:
            with self.lock:
                if not self.queue:
                    return
                item = self.queue.pop(0)
            started = time.monotonic()
            try:
                if self.stop or time.monotonic() >= self.deadline:
                    if not self.stop:
                        self.halt("общий таймаут")
                    item.status, item.reason = "skipped", f"не запускался: {self.stop}"
                else:
                    self.process(item)
            except Exception as e:                       # one item's failure is that item's, not the run's
                item.status, item.reason = "failed", f"внутренняя ошибка turbo.py: {type(e).__name__}: {e}"
            finally:
                copy = self.copy_of(item)
                if os.path.lexists(copy):
                    remove_copy(copy, self.repos)
                item.seconds = time.monotonic() - started
                self.say(f"{item.id}: {item.status}" + (f" ({item.reason})" if item.reason else "")
                         + f"; возвратов {item.returns}, {item.seconds:.1f} с")

    def say(self, text):
        with self.lock:
            try:
                print(text, flush=True)
            except OSError:                             # nobody reads the progress any more: the run goes on
                pass

    def fail(self, item, reason, stop_reason=None):
        item.status, item.reason = "failed", reason
        if stop_reason is not None:
            item.stop_reason = stop_reason

    def process(self, item):
        folder = os.path.join(self.directory, f"item-{item.id}")
        os.makedirs(folder, mode=0o700)
        copy = self.copy_of(item)
        with WORKTREES:
            code, _ = git(PROJECT, "worktree", "add", "--detach", copy, self.revision)
        if code != 0:
            return self.fail(item, "git worktree add не создал копию")
        trailer = self.trailer(item, copy)
        if trailer is None:
            return                                      # the reviewer's base cannot be told: failed already
        # the prompt lies next to the copy, never inside it: the copy stays clean at every moment
        prompt = os.path.join(folder, "prompt.md")
        with open(prompt, "w", encoding="utf-8", newline="\n") as f:
            f.write(item.prompt.rstrip("\n") + "\n" + trailer)
        session, mode = None, "first"
        with open(self.path(item, ".events.ndjson"), "a", encoding="utf-8", newline="\n") as events:
            while True:
                if self.stop and item.calls:
                    return self.fail(item, f"прерван: {self.stop}")
                if self.stop:
                    item.status, item.reason = "skipped", f"не запускался: {self.stop}"
                    return
                item.calls += 1
                limit = min(time.monotonic() + self.plan["call_timeout_s"], self.deadline)
                call = Call(self, item, mode, prompt, session).execute(events, limit)
                call.tally()
                verdict = self.judge(item, call, copy)
                if verdict is None:
                    return
                mode, text = verdict
                # a continuation and a return go only into the item's own session: -r without an id resumes the
                # latest session - with a pool of workers, somebody else's
                session = call.end.get("sessionId") if call.end else None
                if not isinstance(session, str) or not session.strip():
                    return self.fail(item, "в строке end нет sessionId: продолжить сессию нечем")
                prompt = os.path.join(folder, f"prompt-{item.calls + 1}-{mode}.md")
                with open(prompt, "w", encoding="utf-8", newline="\n") as f:
                    f.write(text)

    def judge(self, item, call, copy):
        """What follows a call: None - the item has its status; ("continue" | "return", prompt) - one more call."""
        if call.end is not None:
            item.stop_reason = call.end.get("stopReason")
        if call.violation and call.violation[0] == "tools":
            # a setting, the same for every item: the others would fail the same way
            self.fail(item, f"{WRONG_TOOLS}: {call.violation[1]}")
            self.halt(f"{WRONG_TOOLS} ({item.id}: {call.violation[1]})", fail_fast=True)
            return None
        if self.dirty(item, copy):
            return None
        if call.violation:                              # the model's doing, not a setting: no fail-fast
            return self.fail(item, f"{OUTSIDE_CALL}: {call.violation[1]}")
        if call.interrupted == "timeout":
            if time.monotonic() >= self.deadline:
                self.halt("общий таймаут")
                return self.fail(item, "общий таймаут")
            return self.fail(item, f"таймаут вызова ({self.plan['call_timeout_s']} с)")
        if call.interrupted:
            return self.fail(item, f"прерван: {call.interrupted}")
        if call.code != 0:
            message = call.error_message()
            self.fail(item, f"код выхода {call.code}" + (f": {message}" if message else ""))
            if call.error is not None or NOT_SIGNED_IN.search(" ".join(call.stderr_tail)):
                self.fatal(item, message or " ".join(call.stderr_tail)[:500])
            return None
        if call.end is None:
            return self.fail(item, "в потоке нет строки end: вызов не завершён")
        if not call.available_seen:
            # a card with every input in its prompt calls no tool, a continuation may name its tools late: a call that
            # ended without one available_commands ran with a set nobody compared
            detail = "в вызове нет ни одного события available_commands: набор не сверен"
            self.fail(item, f"{WRONG_TOOLS}: {detail}")
            self.halt(f"{WRONG_TOOLS} ({item.id}: {detail})", fail_fast=True)
            return None
        stop = call.end.get("stopReason")
        if stop == "cancelled":
            if item.continuations >= 1:
                return self.fail(item, "второй cancelled")
            item.continuations += 1
            return "continue", CONTINUE_PROMPT
        if stop != "end_turn":
            return self.fail(item, f"stopReason {stop!r}: вызов не завершён")
        gaps = self.accept(item, "".join(call.texts), copy)
        if gaps is None:
            return None
        item.gaps = gaps
        if self.stop:                                   # a run that stops accepts nothing more
            return self.fail(item, f"прерван: {self.stop}")
        if not gaps:
            item.status = "accepted"
            return None
        if item.returns >= self.plan["max_returns"]:
            item.status, item.reason = "rejected", f"пробелы остались после {item.returns} возвратов"
            return None
        item.returns += 1
        return "return", self.return_prompt(item, gaps)

    def accept(self, item, text, copy):
        """The gaps of the final reply as a report ([] - accepted), or None when the item failed for a reason a
        return cannot mend."""
        report, trimmed, several = extract_report(text, item.kind) if text.strip() else (None, 0, None)
        path = self.path(item, ".report.md")
        with open(path, "w", encoding="utf-8", newline="\n") as f:
            f.write(text if report is None else report)      # without a header: what came, for the one who reads
        if report is None:
            gap = several or ("отчёт пуст: последнее сообщение - отчёт целиком" if not text.strip() else "нет шапки отчёта: " + (
                "«## Карточка <номер, название>; ревизия <коммит>; модель <…>; лимит среды: <…>» с начала строки"
                if item.kind == "card" else "с начала строки «VERDICT: APPROVED» или «VERDICT: CHANGES REQUESTED»"))
            with open(self.path(item, ".check.txt"), "w", encoding="utf-8", newline="\n") as f:
                f.write(gap + "\n[report_check.py не запускался]\n")
            item.check_code = None
            return [gap]
        item.trimmed_prefix_chars = trimmed
        gaps = self.header_gaps(report, copy) if item.kind == "card" else []
        mode = ["--run"] if item.kind == "card" else ["--reviewer", "--json"]
        command = [sys.executable, "-I", "-B", REPORT_CHECK, *mode, "--repo", copy, path]
        check = Check(self)
        code, out, err = check.execute(command, min(time.monotonic() + CHECK_SECONDS, self.deadline))
        with open(self.path(item, ".check.txt"), "w", encoding="utf-8", newline="\n") as f:
            f.write(f"$ report_check.py {' '.join(mode)} --repo <копия> {os.path.basename(path)}\n{out}"
                    + (f"\n[stderr]\n{err}" if err.strip() else "") + f"\n[код выхода {code}]"
                    + (f"\n[прерван: {check.interrupted}]" if check.interrupted else "") + "\n")
        item.check_code = code
        if check.interrupted == "timeout":
            if time.monotonic() >= self.deadline:
                self.halt("общий таймаут")
                return self.fail(item, "общий таймаут (шла проверка отчёта)")
            return self.fail(item, f"report_check.py не уложился в {CHECK_SECONDS} с")
        if check.interrupted:
            return self.fail(item, f"прерван: {check.interrupted} (шла проверка отчёта)")
        if self.dirty(item, copy):
            return None
        if item.kind == "reviewer":
            try:
                said = json.loads(out)
            except ValueError:
                said = None
            if code not in (0, 1) or not isinstance(said, dict) or not isinstance(said.get("gaps"), list):
                self.fail(item, f"report_check.py --reviewer: код {code}: {(err or out).strip()[:300]}")
                return None
            return gaps + [str(g) for g in said["gaps"]]
        if code in (0, 3):                  # 3: nothing mismatches, not every command was re-run - the agent's part
            return gaps
        if code != 1:
            self.fail(item, f"report_check.py --run: код {code}: {(err or out).strip()[:300]}")
            return None
        found = [line.strip() for line in out.splitlines() if re.match(r"\s*(ОШИБКА ФОРМЫ|РАСХОЖДЕНИЕ)\b", line)]
        return gaps + (found or [f"report_check.py --run: код 1 ({os.path.basename(self.path(item, '.check.txt'))})"])

    def dirty(self, item, copy):
        """True when the copy is not clean: the item failed, and the run stops - a write into a copy means the
        read-only sandbox does not hold, and that is the same for every item."""
        code, said = git(copy, "status", "--porcelain")
        if code == 0 and not said:
            return False
        what = ", ".join(line[3:] for line in said.splitlines()[:5]) if code == 0 else "git status не выполнился"
        self.fail(item, f"копия изменена: {what}")
        self.halt(f"запись в копию ({item.id}: {what}): песочница только для чтения не держит", fail_fast=True)
        return True

    def header_gaps(self, report, copy):
        """The header of a card names a commit, and it is the run's revision - compared as full SHAs. «рабочее дерево»
        is refused: a Turbo card works on a fixed commit."""
        rc = self.rc
        m = rc.REVISION.search(report.split("\n", 1)[0])
        value = m.group(1).strip().strip("`").strip() if m else ""
        if value.strip("«»\"' ") == rc.WORKTREE:
            return [f"ревизия в шапке - «{rc.WORKTREE}»: карточка Турбо работает на коммите {self.revision}"]
        if not rc.SHA.fullmatch(value):
            return []                                   # report_check.py names this error itself
        code, full = git(copy, "rev-parse", "--verify", "--quiet", "--end-of-options", value + "^{commit}")
        if code != 0 or full != self.revision:
            return [f"ревизия в шапке {value} - не ревизия запуска {self.revision}"]
        return []

    def trailer(self, item, copy):
        """What the run itself adds to a prompt: the revision, the form of the last message and, for the reviewer,
        the base - baseRef of the copy's gauntlet.properties by its full ref name, as report_check.py --reviewer
        takes it, so the reviewer and the check cannot differ in the base."""
        lines = ["", "---", "Запуск Турбо (добавлено turbo.py, не часть задания):",
                 f"- ты работаешь в копии репозитория на коммите {self.revision}; она только для чтения: файлы не "
                 f"меняй, у команд оболочки может не быть сети;"]
        if item.kind == "card":
            lines += [f"- ревизия в шапке отчёта - {self.revision} (`git rev-parse HEAD` в этой копии);",
                      "- правило тщательности и формат отчёта - `gauntlet/subagents.md`, разделы 1 и 3, в этой копии; "
                      "пути в отчёте - от корня копии;",
                      "- последнее сообщение - отчёт целиком по разделу 3, с шапки «## Карточка …», без текста до неё."]
            return "\n".join(lines) + "\n"
        base, why = self.rc._reviewer_base(copy)
        code, merge_base = git(copy, "merge-base", base, "HEAD") if base else (1, "")
        if why or code != 0 or not merge_base:
            self.fail(item, "база ревьюера не определена: " + (why or f"у {base} нет merge base с {self.revision}"))
            return None
        lines += [f"- база: {base} (baseRef из gauntlet/config/gauntlet.properties), merge base: {merge_base};",
                  f"- M и список файлов диффа: `python3 -B gauntlet/hooks/stop_gate.py --diff-digest {base} --list`; "
                  f"дифф: `git diff {merge_base} {self.revision}`;",
                  "- в копии можно запускать `python3 -B gauntlet/tools/symbol_map.py` и `python3 -B "
                  "gauntlet/tools/prose_check.py`: они только читают и сети не требуют;",
                  "- последнее сообщение - итог ровно в форме «Output (exactly this shape)» из "
                  "`.claude/agents/reviewer.md`, с первой строки «VERDICT: …», без текста до неё."]
        return "\n".join(lines) + "\n"

    @staticmethod
    def return_prompt(item, gaps):
        form = ("отчёт целиком по разделу 3 `gauntlet/subagents.md`, с шапки «## Карточка …»" if item.kind == "card"
                else "итог целиком в форме «Output (exactly this shape)» из `.claude/agents/reviewer.md`, с первой "
                     "строки «VERDICT: …»")
        return ("Отчёт не принят. Пробелы:\n" + "\n".join(f"- {gap}" for gap in gaps)
                + f"\n\nИсправь их и верни последним сообщением {form}, без текста до неё. Файлы не меняй. "
                  "Доказательства - только то, что ты сам прочитал или запустил в этой копии.\n")

    # -- the whole run

    def execute(self):
        root = turbo_root(os.environ)
        os.makedirs(root, mode=0o700, exist_ok=True)
        sweep(root)
        previous = {}
        for sig in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):  # only a flag: the loop below ends the run
            previous[sig] = signal.signal(sig, lambda signum, frame: setattr(self, "signalled", signum))
        stamp = time.strftime("%Y%m%d-%H%M%S", time.localtime(self.started_at))
        self.directory = os.path.join(root, f"{stamp}-{os.getpid()}-{secrets.token_hex(3)}")
        os.makedirs(self.directory, mode=0o700)
        fd = lock_run(self.directory)
        if fd is None:
            raise CallError(f"{self.directory}: run.lock занят")
        os.write(fd, json.dumps({"pid": os.getpid(), "repository": PROJECT, "started": stamp}).encode() + b"\n")
        self.say(self.directory)                        # the first line, before any worker starts
        try:
            workers = [threading.Thread(target=self.work, daemon=True)
                       for _ in range(min(self.plan["parallel"], len(self.items)))]
            for worker in workers:
                worker.start()
            while any(worker.is_alive() for worker in workers):
                if self.signalled is not None and not self.stop:
                    self.halt(f"сигнал {signal.Signals(self.signalled).name}")
                if not self.stop and time.monotonic() >= self.deadline:
                    self.halt("общий таймаут")
                for worker in workers:
                    worker.join(timeout=0.05)
        except Exception as e:
            self.error = f"{type(e).__name__}: {e}"
            self.halt("внутренняя ошибка turbo.py")
        finally:
            for item in self.items:
                if item.status is None:
                    item.status, item.reason = "skipped", f"не запускался: {self.stop or 'запуск прерван'}"
                copy = self.copy_of(item)
                if os.path.lexists(copy):
                    remove_copy(copy, self.repos)
            # once, after every worker: never beside a `worktree add` of a neighbouring item
            prune(self.repos | {d for d in [common_dir(PROJECT)] if d})
            code = self.write_summary()
            for sig, handler in previous.items():
                signal.signal(sig, handler)
        self.say(f"summary: {os.path.join(self.directory, 'summary.json')}")
        return code

    def write_summary(self):
        items = [item.summary() for item in self.items]
        usage = {}
        for item in self.items:
            add_numbers(usage, item.usage)
        counts = {status: sum(1 for i in self.items if i.status == status)
                  for status in ("accepted", "rejected", "failed", "skipped")}
        # a run that was stopped never exits with 0, whatever it had accepted by then
        code = 2 if self.error else (0 if counts["accepted"] == len(self.items) and not self.stop else 1)
        summary = {
            "run_dir": self.directory, "repository": PROJECT, "revision": self.revision,
            "vendor": VENDOR, "vendor_version": self.version, "model": MODEL, "effort": EFFORT,
            "parallel": min(self.plan["parallel"], len(self.items)), "max_returns": self.plan["max_returns"],
            "started": time.strftime("%Y-%m-%dT%H:%M:%S%z", time.localtime(self.started_at)),
            "wall_seconds": round(time.monotonic() - self.clock, 3),
            "sum_seconds": round(sum(i.seconds for i in self.items), 3),
            "counts": dict(counts, total=len(self.items),
                           accepted_first_pass=sum(1 for i in self.items if i.status == "accepted" and not i.returns),
                           returns=sum(i.returns for i in self.items),
                           continuations=sum(i.continuations for i in self.items)),
            "usage": usage, "cost_usd_total": usage.get("total_cost_usd", 0),
            "fail_fast": self.fail_fast, "stopped": self.stop, "error": self.error, "exit_code": code,
            "items": items,
        }
        path = os.path.join(self.directory, "summary.json")
        with open(path + ".tmp", "w", encoding="utf-8", newline="\n") as f:
            json.dump(summary, f, ensure_ascii=False, indent=2)
            f.write("\n")
            f.flush()
            os.fsync(f.fileno())
        os.replace(path + ".tmp", path)                 # never a partial summary.json
        return code


def run(plan_path):
    if fcntl is None:
        raise CallError("нет fcntl.flock: Турбо работает на Linux и macOS")
    settings = Settings()
    if settings.off:
        raise CallError(f"Турбо выключен ({settings.why_off()} в gauntlet.properties): запуск не выполняется")
    if settings.problem():
        raise CallError(f"gauntlet.properties: {settings.problem()}")
    plan, items = read_plan(plan_path, settings)
    if settings.mode == "ask" and plan.get("owner_approved") is not True:
        raise CallError("subagents.turbo=ask, а в плане нет \"owner_approved\": true - Турбо включает только владелец "
                        "(ответом на вопрос о маршруте или ключом subagents.turbo=on)")
    code, toplevel = git(PROJECT, "rev-parse", "--show-toplevel")
    if code != 0 or os.path.realpath(toplevel) != os.path.realpath(PROJECT):
        raise CallError(f"{PROJECT} - не корень рабочего дерева git: копии делать не из чего")
    # the full SHA: the header of a card may name the commit shorter, and the two are compared whole
    _, revision = git(PROJECT, "rev-parse", "--verify", "--quiet", "--end-of-options", plan["revision"].strip() + "^{commit}")
    if not re.fullmatch(r"[0-9a-f]{40,64}", revision):
        raise CallError(f"план: revision {plan['revision']!r} - не коммит этого репозитория")
    program, version, why = availability(settings, os.environ)
    if why:
        raise CallError(f"Турбо недоступен: {why}")
    return Run(settings, plan, items, revision, program, version).execute()


def main(argv=None):
    args = sys.argv[1:] if argv is None else list(argv)
    usage = "usage: turbo.py probe | turbo.py run --plan <plan.json>"
    try:
        if args == ["probe"]:
            return probe()
        if args[:1] != ["run"]:
            raise CallError(usage)
        rest, plan = args[1:], None
        while rest:
            word = rest.pop(0)
            if word == "--plan" and rest:
                value = rest.pop(0)
            elif word.startswith("--plan="):
                value = word[len("--plan="):]
            else:
                raise CallError(f"{usage} (лишнее: {word}; параметра --out нет: каталог запуска turbo.py создаёт сам)")
            if plan is not None:
                raise CallError("--plan задан дважды: один план на запуск")
            plan = value
        if not plan:
            raise CallError(usage)
        return run(plan)
    except CallError as e:
        print(f"turbo: {e}", file=sys.stderr)
        return 2
    except Exception as e:                              # no traceback with exit code 1: 1 means "not every item accepted"
        print(f"turbo: внутренняя ошибка: {type(e).__name__}: {e}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())

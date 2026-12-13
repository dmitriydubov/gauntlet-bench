#!/usr/bin/env python3
"""Read-only prose and Markdown integrity check for repository documentation (gauntlet/PROCESS.md, rule 15).

  python3 gauntlet/tools/prose_check.py [--repo DIR] [--base REF] [--json] [FILE ...]

Checks passed documentation files - or documentation files changed since `git merge-base <base> HEAD` plus untracked
files (with diff-scoped link/anchor verification across contour Markdown files) when no FILE arguments are given - while
excluding non-contour paths (`gauntlet/`, `.claude/`, `.github/`, vendor agent directories, `build/`, `.gradle/` at
the repository root or `<module>/`, root agent rule files `CLAUDE.md`/`AGENTS.md`/`AGENTS.override.md`/`GEMINI.md`/
`QWEN.md`, and `[<module>/]src/acceptanceTest/**`):
  1. out-of-contour development traces (rule 15) outside fenced and 4-space indented code blocks: GitHub process URLs
     and mentions, PR/Issue numbers and references, branch references (`origin/main`, `merge-base`, `` `feat/...` ``,
     `ветка ...`), `gauntlet` and gate/role names, agent CLI names and config files (inspected in inline code spans too,
     with exemptions for file paths carrying extensions such as `` `release/notes.md` `` and code identifiers such as
     ``Поле `checker` ``), plus «решение владельца» / review-round / plan-step prose traces (masked across inline code)
     - without false positives on ordinary technical prose (`commit`, `merge`, `origin/destination`, `fix/workaround`,
     `Checker Framework`, `permission checker`, `владельца счёта`, `владельца процесса`, `сессии шага авторизации`,
     `шаг плана миграции`, OSS repo URLs);
  2. local relative Markdown links `[...](path)`, `[...](#anchor)`, `[...](path#anchor)` and nested clickable images
     `[![alt](img)](target)` across wrapped paragraph lines (and per-row in Markdown tables) against real files and
     ATX (`#`) / Setext (`===`, `---`) / HTML headings with Unicode/Cyrillic GitHub-slug anchor resolution
     (collision-safe `-1`, `-2` suffixes, URL unquoting, `(#)` and `(path#)` top-of-file anchors), skipping fenced and
     4-space indented code blocks and inline code spans (`...`); in `--base` mode, untouched documents report only links
     whose target path is touched by the branch diff, and links to git-ignored build outputs are skipped when absent;
  3. optional maximum character length of `<module>/README.md` (or root `README.md` for a root build) only when
     `readme.maxChars` is explicitly set in `gauntlet/config/gauntlet.properties` (or `gauntlet/config/<module>/gauntlet.properties`);
  4. the fixed maximum length of `gauntlet/RULES.md`, the rules every session reads: 6000 characters (`rules.maxChars`,
     the same finding as `readme.maxChars`) - checked when the file is named, and in the `--base` mode when it changed.

Exit code: 0 - no findings; 1 - one or more findings; 2 - usage or environment error. Never modifies files or `.git`.
"""
import argparse
import bisect
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unicodedata
import urllib.parse

sys.dont_write_bytecode = True

PROPERTIES_REL = "gauntlet/config/gauntlet.properties"
RULES_REL = "gauntlet/RULES.md"
RULES_MAX_CHARS = 6000
DEFAULT_BASE = "origin/main"
DOC_EXTENSIONS = (".md", ".markdown")
ROOT_AGENT_DOCS = frozenset({"claude.md", "agents.md", "agents.override.md", "gemini.md", "qwen.md"})
EXCLUDED_PREFIXES = (
    "gauntlet/",
    ".claude/",
    ".github/",
    ".codex/",
    ".gemini/",
    ".agents/",
    ".grok/",
    ".kimi-code/",
    ".qwen/",
    ".git/",
    "build/",
    ".gradle/",
    "node_modules/",
    "__pycache__/",
    "src/acceptanceTest/",
)
EXCLUDED_SEGMENTS = ("/src/acceptancetest/", "/node_modules/", "/__pycache__/", "/.git/")
GIT_SAFE_PREFIX = (
    "git",
    "--no-optional-locks",
    "-c", "core.fsmonitor=false",
    "-c", "core.quotePath=false",
    "-c", "diff.external=",
    "-c", "diff.noprefix=false",
)

PROPERTY_RE = re.compile(r"([^=:\s]+)\s*[=:]?\s*(.*)$")
BQ_STEP_RE = re.compile(r"^ {0,3}> ?")
FENCE_BODY_RE = re.compile(r"^(`{3,}|~{3,})([^\r\n]*)$")
ATX_HEADING_RE = re.compile(r"^[ ]{0,3}(#{1,6})(?:[ \t]+(.*?))?(?:[ \t]+#+[ \t]*)?$")
ATX_STRIPPED_RE = re.compile(r"^(#{1,6})(?:[ \t]+(.*?))?(?:[ \t]+#+[ \t]*)?$")
SETEXT_UNDERLINE_RE = re.compile(r"^[ ]{0,3}(=+|-+)[ \t]*$")
SETEXT_STRIPPED_RE = re.compile(r"^(=+|-+)[ \t]*$")
THEMATIC_BREAK_RE = re.compile(r"^[ ]{0,3}(?:-\s*){3,}$|^[ ]{0,3}(?:\*\s*){3,}$|^[ ]{0,3}(?:_\s*){3,}$")
THEMATIC_STRIPPED_RE = re.compile(r"^(?:-\s*){3,}$|^(?:\*\s*){3,}$|^(?:_\s*){3,}$")
LIST_ITEM_RE = re.compile(r"^[ ]{0,3}(?:[-+*]|\d{1,9}[.)])[ \t]+")
LIST_MARKER_STRIPPED_RE = re.compile(r"^([-+*]|\d{1,9}[.)])(?:([ \t]+)(.*)|$)")
HTML_ANCHOR_RE = re.compile(r"""<(?:a|span|h[1-6])\b[^>]*\b(?:id|name)\s*=\s*["']([^"']+)["']""", re.I)
CUSTOM_ID_RE = re.compile(r"\{#([^\s}]+)\}\s*$")
SCHEME_RE = re.compile(r"^[A-Za-z][A-Za-z0-9+.-]*:")
MD_LINK_IN_HEADING_RE = re.compile(r"!?\[([^\]]*)\]\([^)]*\)")
HTML_TAG_RE = re.compile(r"<[^>]+>")
CODE_IDENT_PREFIX_RE = re.compile(
    r"(?<!\w)(?:пол[еяюий]\w*|класс\w*|пакет\w*|модул\w*|тип\w*|метод\w*|интерфейс\w*|"
    r"свойств\w*|параметр\w*|колонк\w*|таблиц\w*|переменн\w*|констант\w*|атрибут\w*|ключ\w*)\s+$",
    re.I,
)

TRACE_RULES = (
    (
        "out-of-contour:github",
        "ссылка или упоминание GitHub вне рабочего контура (правило 15)",
        re.compile(
            r"https?://(?:www\.)?github\.com/[^/\s)>\]\"'`]+/[^/\s)>\]\"'`]+/"
            r"(?:pull|issues|actions|commit|commits|compare|discussions)(?:/|\b)"
            r"|\bGitHub\s+(?:Actions|PR|Pull\s+Requests?|Issues?)\b"
            r"|(?<!\w)(?:в|на|через|из)\s+GitHub\b",
            re.I,
        ),
        False,
    ),
    (
        "out-of-contour:pr",
        "упоминание PR / Pull Request / Issue вне рабочего контура (правило 15)",
        re.compile(
            r"\b(?:PR|Pull\s+Requests?)\s*#\d+\b"
            r"|\bissues?\s*#\d+\b"
            r"|(?<!\w)(?:в|из|после|до|через|этот|этом|этого|этому|текущ\w*|открыт\w*)\s+(?-i:PR)(?![\w-])"
            r"|\bgh\s+pr\b",
            re.I,
        ),
        False,
    ),
    (
        "out-of-contour:branch",
        "упоминание ветки разработки или merge-base вне рабочего контура (правило 15)",
        re.compile(
            r"(?<![/\w.-])origin/(?:main|master|develop|trunk|HEAD|"
            r"(?:release|hotfix|feat|fix|chore)[/-][A-Za-z0-9_-]+(?:[./-][A-Za-z0-9_-]+)*)(?![/\w-])(?!\.\w)"
            r"|\bmerge-base\b"
            r"|(?<!\w)(?:ветк\w*|branch\w*)\s+`?[A-Za-z0-9._-]+/[A-Za-z0-9._/-]+`?"
            r"|`(?:feat|fix|chore|hotfix|release|claude|codex|kit)/(?![A-Za-z0-9._/-]*\.[A-Za-z]{2,10}`)[A-Za-z0-9._/-]+`"
            r"|(?<![/\w])(?:claude|codex)/[A-Za-z0-9._-]+(?![/\w])",
            re.I,
        ),
        False,
    ),
    (
        "out-of-contour:gauntlet",
        "упоминание gauntlet или имени гейта вне рабочего контура (правило 15)",
        re.compile(
            r"\b(?:gauntlet|gauntletFast|mutationGate|gherkinMutation|gherkinMutants|gherkinMutantsRun|"
            r"integrityCheck|checkstyleGate|pmdGate|crapGate|dryGate|testCensus|acceptanceCheck|riskCensus|riskProbes|"
            r"pitSummary|gauntletScope|gauntletInfo)\b",
            re.I,
        ),
        False,
    ),
    (
        "out-of-contour:role",
        "упоминание роли сабагента вне рабочего контура (правило 15)",
        re.compile(
            r"(?<!\w)(?:рол\w*|сабагент\w*|субагент\w*)\s+`?(?:specifier|hardener|reviewer|checker|coder)`?"
            r"(?![-\w/])(?!\.\w)"
            r"|(?-i:\bBy)\s+(?:coder|specifier|hardener|reviewer|checker)\b"
            r"|`(?:specifier|hardener)`"
            r"|(?<=[А-Яа-яЁё])\s+(?:specifier|hardener|reviewer|checker)(?![-\w/])(?!\.\w)(?!\s+[A-Za-z])"
            r"|(?<![A-Za-z]\s)(?<![-\w/.`])(?:specifier|hardener|reviewer|checker)(?=\s+[А-Яа-яЁё])",
            re.I,
        ),
        False,
    ),
    (
        "out-of-contour:agent-cli",
        "упоминание агентного CLI или файла правил агента вне рабочего контура (правило 15)",
        re.compile(
            r"\b(?:Claude\s+Code|Claude\s+CLI|Codex\s+CLI|OpenAI\s+Codex|Google\s+Antigravity|"
            r"Antigravity|Gemini\s+CLI|Grok\s+Build|Kimi\s+Code|Qwen\s+Code)\b"
            r"|\b(?:CLAUDE|AGENTS|GEMINI|QWEN)\.md\b"
            r"|\bAGENTS\.override\.md\b"
            r"|(?<![\w/])(?:\.claude|\.codex|\.gemini|\.agents|\.grok|\.kimi-code|\.qwen)/"
        ),
        False,
    ),
    (
        "out-of-contour:owner-decision",
        "упоминание «решения владельца», шага плана или раунда ревью вне рабочего контура (правило 15)",
        re.compile(
            r"(?<!\w)(?:(?:по\s+)?решени\w*|апрув\w*|одобрени\w*|согласовани\w*)\s+владельца(?!\w)"
            r"(?!(?:\s+(?:сч[её]т\w*|карт\w*|договор\w*|ключ\w*|сертификат\w*|токен\w*|ресурс\w*|"
            r"аккаунт\w*|профил\w*|данн\w*|запис\w*|объект\w*|устройств\w*|каталог\w*|кошельк\w*|"
            r"номер\w*|полис\w*|заказ\w*|подписк\w*|товар\w*|бизнес\w*|систем\w*|домен\w*|процесс\w*))\b)"
            r"|(?<!\w)шаг\w*\s+плана(?!\w)"
            r"(?!(?:\s+(?:миграци\w*|выполнени\w*|запрос\w*|откат\w*|восстановлени\w*|переключени\w*|"
            r"обслуживани\w*|разв[её]ртывани\w*|аварийн\w*|нагрузочн\w*|тестировани\w*))\b)"
            r"|(?<!\w)сесси\w*\s+шага(?!\w)"
            r"(?!(?:\s+(?:авторизаци\w*|аутентификаци\w*|оплат\w*|подтверждени\w*|"
            r"регистраци\w*|проверк\w*|миграци\w*|верификаци\w*|оформлени\w*|подписани\w*))\b)"
            r"|(?<!\w)(?:раунд\w*\s+ревью|пред-проверк\w*)(?!\w)",
            re.I,
        ),
        True,
    ),
)


def git_env(extra_index=None):
    env = dict(os.environ)
    env.update(GIT_OPTIONAL_LOCKS="0", GIT_TERMINAL_PROMPT="0", GIT_PAGER="cat", PAGER="cat", GIT_NO_LAZY_FETCH="1")
    if extra_index:
        env["GIT_INDEX_FILE"] = extra_index
    return env


def run_git(cwd, *args, extra_index=None):
    return subprocess.run(
        [*GIT_SAFE_PREFIX, *args],
        cwd=cwd,
        env=git_env(extra_index),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )


def parse_properties(text):
    props = {}
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line[0] in "#!":
            continue
        m = PROPERTY_RE.match(line)
        if m:
            props[m.group(1)] = m.group(2).strip()
    return props


def read_text(path):
    try:
        with open(path, encoding="utf-8-sig") as f:
            return f.read()
    except UnicodeDecodeError:
        with open(path, encoding="utf-8-sig", errors="replace") as f:
            return f.read()


def module_dirs(value):
    dirs = []
    for entry in (value or "").split(","):
        d = os.path.normpath(entry.strip()).replace(os.sep, "/").strip("/") if entry.strip() else ""
        if d and d not in dirs:
            dirs.append(d)
    return [] if dirs == ["."] else dirs


def validate_readme_max_chars(raw, source_label):
    val = (raw or "").strip()
    if not val:
        return None
    if not val.isdigit() or int(val) < 1:
        return f"prose_check: invalid readme.maxChars={val!r} in {source_label} (expected integer >= 1)"
    return None


def load_repo_config(repo_root):
    prop_path = os.path.join(repo_root, *PROPERTIES_REL.split("/"))
    common = parse_properties(read_text(prop_path)) if os.path.isfile(prop_path) else {}
    err = validate_readme_max_chars(common.get("readme.maxChars", ""), PROPERTIES_REL)
    if err:
        return None, None, None, err
    modules = module_dirs(common.get("module", ""))
    overlays = {}
    for mod in modules:
        if mod != ".":
            ov_rel = f"gauntlet/config/{mod}/gauntlet.properties"
            ov_path = os.path.join(repo_root, *ov_rel.split("/"))
            merged = dict(common)
            if os.path.isfile(ov_path):
                ov_props = parse_properties(read_text(ov_path))
                err = validate_readme_max_chars(ov_props.get("readme.maxChars", ""), ov_rel)
                if err:
                    return None, None, None, err
                merged.update(ov_props)
            overlays[mod] = merged
    return common, modules, overlays, None


def is_excluded_doc(rel_path, modules=()):
    norm = rel_path.replace("\\", "/").lstrip("/")
    while norm.startswith("./"):
        norm = norm[2:]
    if not norm:
        return True
    low = norm.lower()
    if low in ROOT_AGENT_DOCS:
        return True
    if any(low == p.rstrip("/").lower() or low.startswith(p.lower()) for p in EXCLUDED_PREFIXES):
        return True
    for mod in modules:
        if mod and mod != ".":
            mlow = mod.lower().strip("/")
            if low.startswith(f"{mlow}/build/") or low.startswith(f"{mlow}/.gradle/"):
                return True
    wrapped = "/" + low
    if any(seg in wrapped for seg in EXCLUDED_SEGMENTS):
        return True
    if low.endswith("/src/acceptancetest/readme.md") or low == "src/acceptancetest/readme.md":
        return True
    return False


def is_markdown_doc(rel_path):
    return rel_path.lower().endswith(DOC_EXTENSIONS)


def strip_blockquote(line):
    s = line
    depth = 0
    while True:
        m = BQ_STEP_RE.match(s)
        if not m:
            break
        depth += 1
        s = s[m.end():]
    return depth, s


def leading_indent(s):
    col = 0
    for ch in s:
        if ch == " ":
            col += 1
        elif ch == "\t":
            col += 4 - (col % 4)
        else:
            break
    return col


def list_item_content_indent(indent, rest):
    m = LIST_MARKER_STRIPPED_RE.match(rest)
    if not m:
        return None
    mw = len(m.group(1))
    sp = m.group(2) or ""
    after = m.group(3) or ""
    if not after.strip():
        return indent + mw + 1
    col = indent + mw
    for ch in sp:
        col += 1 if ch == " " else (4 - (col % 4))
    return (indent + mw + 1) if (col - (indent + mw)) > 4 else col


def iter_non_fenced_lines(text):
    """Yield (1-based line_no, bq_depth, body_after_bq) outside fenced and 4-space indented code blocks."""
    fence_char = None
    fence_len = 0
    fence_bq = 0
    fence_container_indent = 0
    list_stack = []
    in_para = False
    prev_bq = 0
    for idx, raw in enumerate(text.splitlines(), 1):
        line = raw[:-1] if raw.endswith("\r") else raw
        bq_depth, body = strip_blockquote(line)
        if bq_depth != prev_bq:
            in_para = False
            while list_stack and list_stack[-1][0] > bq_depth:
                list_stack.pop()
            prev_bq = bq_depth
        indent = leading_indent(body)
        stripped = body.lstrip(" \t")
        if fence_char is not None:
            if bq_depth < fence_bq:
                fence_char = None
                fence_len = 0
                fence_bq = 0
                fence_container_indent = 0
            else:
                if (
                    indent <= fence_container_indent + 3
                    and stripped.startswith(fence_char * fence_len)
                    and not stripped.lstrip(fence_char).strip(" \t")
                ):
                    fence_char = None
                    fence_len = 0
                    fence_bq = 0
                    fence_container_indent = 0
                in_para = False
                continue
        if not stripped:
            in_para = False
            yield idx, bq_depth, body
            continue
        while list_stack and list_stack[-1][0] == bq_depth and indent < list_stack[-1][1]:
            list_stack.pop()
        container_indent = list_stack[-1][1] if (list_stack and list_stack[-1][0] == bq_depth) else 0
        if not in_para and indent >= container_indent + 4:
            continue
        if indent <= container_indent + 3:
            m_fence = FENCE_BODY_RE.match(stripped)
            if m_fence:
                marker, info = m_fence.group(1), m_fence.group(2)
                if marker[0] == "~" or "`" not in info:
                    fence_char = marker[0]
                    fence_len = len(marker)
                    fence_bq = bq_depth
                    fence_container_indent = container_indent
                    in_para = False
                    continue
            if ATX_STRIPPED_RE.match(stripped):
                in_para = False
                yield idx, bq_depth, body
                continue
            if in_para and SETEXT_STRIPPED_RE.match(stripped):
                in_para = False
                yield idx, bq_depth, body
                continue
            if THEMATIC_STRIPPED_RE.match(stripped):
                in_para = False
                yield idx, bq_depth, body
                continue
            item_indent = list_item_content_indent(indent, stripped)
            if item_indent is not None:
                list_stack.append((bq_depth, item_indent))
                after_marker = LIST_MARKER_STRIPPED_RE.match(stripped).group(3) or ""
                in_para = bool(after_marker.strip())
                yield idx, bq_depth, body
                continue
        if stripped.startswith("|"):
            in_para = False
            yield idx, bq_depth, body
            continue
        in_para = True
        yield idx, bq_depth, body


def mask_inline_code(text):
    """Replace inline code spans (`...`, ``...``) across a block with spaces (keeping newlines) to preserve offsets."""
    out = list(text)
    i, n = 0, len(text)
    while i < n:
        if text[i] == "\\" and i + 1 < n:
            i += 2
            continue
        if text[i] == "`":
            ticks = 1
            while i + ticks < n and text[i + ticks] == "`":
                ticks += 1
            j = i + ticks
            found = -1
            while j < n:
                if text[j] == "`":
                    close_ticks = 1
                    while j + close_ticks < n and text[j + close_ticks] == "`":
                        close_ticks += 1
                    if close_ticks == ticks:
                        found = j
                        break
                    j += close_ticks
                else:
                    j += 1
            if found >= 0:
                end = found + ticks
                for k in range(i, end):
                    if out[k] != "\n":
                        out[k] = " "
                i = end
                continue
            i += ticks
            continue
        i += 1
    return "".join(out)


def parse_link_target(raw_inside):
    s = raw_inside.strip()
    if not s:
        return ""
    if s.startswith("<"):
        close = s.find(">")
        if close > 0:
            return s[1:close].strip()
    m = re.match(r"""^(\S+?)(?:\s+(?:"[^"]*"|'[^']*'|\([^)]*\)))?\s*$""", s, re.S)
    return m.group(1) if m else s.split()[0]


def iter_markdown_links(masked_text):
    """Yield (char_offset, target_str, target_span) for inline Markdown links `[label](target)` / `![alt](target)`."""
    i, n = 0, len(masked_text)
    while i < n:
        if masked_text[i] == "\\" and i + 1 < n:
            i += 2
            continue
        start = i
        if masked_text[i] == "!" and i + 1 < n and masked_text[i + 1] == "[":
            bracket_open = i + 1
        elif masked_text[i] == "[":
            bracket_open = i
        else:
            i += 1
            continue
        depth, j = 1, bracket_open + 1
        while j < n and depth > 0:
            if masked_text[j] == "\\" and j + 1 < n:
                j += 2
                continue
            if masked_text[j] == "[":
                depth += 1
            elif masked_text[j] == "]":
                depth -= 1
            j += 1
        if depth != 0 or j >= n or masked_text[j] != "(":
            i = bracket_open + 1
            continue
        paren_open = j
        pdepth, k, in_angle, quote = 1, paren_open + 1, False, None
        while k < n and pdepth > 0:
            ch = masked_text[k]
            if ch == "\\" and k + 1 < n:
                k += 2
                continue
            if quote:
                if ch == quote:
                    quote = None
            elif in_angle:
                if ch == ">":
                    in_angle = False
            else:
                if ch == "<" and k == paren_open + 1:
                    in_angle = True
                elif ch in ('"', "'") and masked_text[k - 1] in " \t\n":
                    quote = ch
                elif ch == "(":
                    pdepth += 1
                elif ch == ")":
                    pdepth -= 1
            k += 1
        if pdepth != 0:
            i = paren_open + 1
            continue
        if masked_text[start] != "!":
            label_start = bracket_open + 1
            label_end = paren_open - 1
            if "![" in masked_text[label_start:label_end]:
                for sub_off, sub_target, sub_span in iter_markdown_links(masked_text[label_start:label_end]):
                    yield label_start + sub_off, sub_target, (label_start + sub_span[0], label_start + sub_span[1])
        raw_inside = masked_text[paren_open + 1:k - 1]
        target = parse_link_target(raw_inside)
        yield start, target, (paren_open + 1, k - 1)
        i = k


def iter_non_fenced_blocks(text):
    """Group non-fenced lines into Markdown blocks/paragraphs so wrapped links and inline code spans stay whole."""
    current = []

    def flush():
        if current:
            block = list(current)
            current.clear()
            return block
        return None

    for line_no, bq_depth, body in iter_non_fenced_lines(text):
        stripped = body.lstrip(" \t")
        if not stripped:
            b = flush()
            if b:
                yield b
            continue
        if ATX_HEADING_RE.match(body) or stripped.startswith("|"):
            b = flush()
            if b:
                yield b
            yield [(line_no, bq_depth, body)]
            continue
        if SETEXT_UNDERLINE_RE.match(body) or THEMATIC_BREAK_RE.match(body):
            b = flush()
            if b:
                yield b
            continue
        if current and (current[-1][1] != bq_depth or LIST_ITEM_RE.match(body)):
            b = flush()
            if b:
                yield b
        current.append((line_no, bq_depth, body))
    b = flush()
    if b:
        yield b


def github_slug(heading_text):
    """GitHub (github-slugger) heading slug with full Unicode / Cyrillic support."""
    text = CUSTOM_ID_RE.sub("", heading_text)
    text = MD_LINK_IN_HEADING_RE.sub(r"\1", text)
    text = HTML_TAG_RE.sub("", text)
    text = text.replace("`", "")
    text = re.sub(r"(\*\*|__)(.*?)\1", r"\2", text)
    text = re.sub(r"(?<!\w)(\*|_)(?!\s)(.+?)(?<!\s)\1(?!\w)", r"\2", text)
    text = re.sub(r"~~(.*?)~~", r"\1", text)
    text = unicodedata.normalize("NFC", text).strip().lower()
    chars = []
    for ch in text:
        if ch in ("-", "_"):
            chars.append(ch)
        elif ch in (" ", "\t"):
            chars.append(" ")
        else:
            cat = unicodedata.category(ch)
            if cat[0] in ("L", "N") or cat in ("Mn", "Mc"):
                chars.append(ch)
    return "".join(chars).replace(" ", "-")


def register_heading(raw_heading, anchors, seen_counts):
    heading = (raw_heading or "").strip()
    if not heading:
        return
    custom = CUSTOM_ID_RE.search(heading)
    if custom:
        anchors.add(unicodedata.normalize("NFC", custom.group(1)).lower())
    base = github_slug(heading)
    if not base:
        return
    if base not in seen_counts and base not in anchors:
        seen_counts[base] = 0
        anchors.add(base)
    else:
        n = seen_counts.get(base, 0) + 1
        while f"{base}-{n}" in anchors:
            n += 1
        seen_counts[base] = n
        anchors.add(f"{base}-{n}")


def can_start_setext_paragraph(body):
    if not body.strip():
        return False
    if body.startswith("    ") or body.startswith("\t"):
        return False
    if LIST_ITEM_RE.match(body) or THEMATIC_BREAK_RE.match(body) or ATX_HEADING_RE.match(body):
        return False
    return True


def collect_anchors(md_abs_path, cache):
    real = os.path.realpath(md_abs_path)
    if real in cache:
        return cache[real]
    anchors = set()
    seen_counts = {}
    try:
        text = read_text(real)
    except OSError:
        cache[real] = anchors
        return anchors
    para_lines = []
    para_bq = None
    for _, bq_depth, body in iter_non_fenced_lines(text):
        for html_id in HTML_ANCHOR_RE.findall(body):
            norm_id = unicodedata.normalize("NFC", html_id.strip()).lower()
            if norm_id:
                anchors.add(norm_id)
        if not body.strip():
            para_lines.clear()
            para_bq = None
            continue
        m_atx = ATX_HEADING_RE.match(body)
        if m_atx:
            para_lines.clear()
            para_bq = None
            register_heading(m_atx.group(2) or "", anchors, seen_counts)
            continue
        if para_lines and para_bq == bq_depth and SETEXT_UNDERLINE_RE.match(body):
            register_heading(" ".join(s.strip() for s in para_lines), anchors, seen_counts)
            para_lines.clear()
            para_bq = None
            continue
        if THEMATIC_BREAK_RE.match(body):
            para_lines.clear()
            para_bq = None
            continue
        if para_lines and para_bq == bq_depth and not LIST_ITEM_RE.match(body):
            para_lines.append(body)
        elif can_start_setext_paragraph(body):
            para_lines = [body]
            para_bq = bq_depth
        else:
            para_lines.clear()
            para_bq = None
    cache[real] = anchors
    return anchors


def blank_spans(text, spans):
    chars = list(text)
    for s, e in spans:
        for k in range(s, e):
            if chars[k] != "\n":
                chars[k] = " "
    return "".join(chars)


def target_is_touched(t_rel, touched_paths):
    if not t_rel or t_rel == "." or t_rel.startswith("../"):
        return False
    norm = t_rel.replace("\\", "/").strip("/")
    if not norm:
        return False
    if norm in touched_paths:
        return True
    parts = norm.split("/")
    for i in range(1, len(parts)):
        if "/".join(parts[:i]) in touched_paths:
            return True
    prefix = norm + "/"
    return any(tp.startswith(prefix) for tp in touched_paths)


def is_git_ignored(repo_root, target_rel, ignore_cache):
    if not target_rel or target_rel == "." or target_rel.startswith("../"):
        return False
    if target_rel not in ignore_cache:
        try:
            proc = run_git(repo_root, "check-ignore", "-q", "--", target_rel)
            ignore_cache[target_rel] = proc.returncode == 0
        except OSError:
            ignore_cache[target_rel] = False
    return ignore_cache[target_rel]


def check_link_target(
    repo_root, real_repo, rel_path, abs_path, line_no, target, anchor_cache,
    touched_paths=None, in_base_mode=False, ignore_cache=None,
):
    if not target or SCHEME_RE.match(target) or target.startswith(("//", "/")):
        return None
    path_part, has_hash, anchor_part = target.partition("#")
    raw_path = path_part.split("?", 1)[0]
    path_decoded = urllib.parse.unquote(raw_path)
    anchor_raw_decoded = urllib.parse.unquote(anchor_part)
    if "\x00" in path_decoded or "\x00" in anchor_raw_decoded:
        if touched_paths is not None:
            return None
        return {
            "file": rel_path,
            "line": line_no,
            "rule": "broken-link",
            "message": f"недопустимый NUL-байт в относительной ссылке «{target}»",
        }
    anchor_decoded = unicodedata.normalize("NFC", anchor_raw_decoded).strip().lower()
    if path_decoded == "":
        if touched_paths is not None:
            return None
        if not has_hash or anchor_part == "":
            return None
        if not anchor_decoded:
            return {
                "file": rel_path,
                "line": line_no,
                "rule": "broken-anchor",
                "message": f"пустой якорь в локальной ссылке «{target}»",
            }
        valid_anchors = collect_anchors(abs_path, anchor_cache)
        if anchor_decoded not in valid_anchors:
            return {
                "file": rel_path,
                "line": line_no,
                "rule": "broken-anchor",
                "message": f"якорь «#{anchor_part}» не найден среди заголовков {rel_path}",
            }
        return None
    try:
        resolved = os.path.normpath(os.path.join(os.path.dirname(abs_path), path_decoded))
        real_target = os.path.realpath(resolved)
        exists = os.path.exists(resolved)
        is_reg = os.path.isfile(resolved) if exists else False
    except (OSError, ValueError):
        if touched_paths is not None:
            return None
        return {
            "file": rel_path,
            "line": line_no,
            "rule": "broken-link",
            "message": f"недопустимый путь в относительной ссылке «{target}»",
        }
    lex_rel = os.path.relpath(resolved, repo_root).replace(os.sep, "/")
    if real_target != real_repo and not real_target.startswith(real_repo + os.sep):
        if touched_paths is not None and not target_is_touched(lex_rel, touched_paths):
            return None
        return {
            "file": rel_path,
            "line": line_no,
            "rule": "broken-link",
            "message": f"относительная ссылка «{target}» выходит за пределы репозитория",
        }
    target_rel = os.path.relpath(real_target, real_repo).replace(os.sep, "/")
    if touched_paths is not None and not (
        target_is_touched(target_rel, touched_paths) or target_is_touched(lex_rel, touched_paths)
    ):
        return None
    if not exists:
        if in_base_mode and ignore_cache is not None and (
            is_git_ignored(repo_root, target_rel, ignore_cache) or is_git_ignored(repo_root, lex_rel, ignore_cache)
        ):
            return None
        return {
            "file": rel_path,
            "line": line_no,
            "rule": "broken-link",
            "message": f"целевой файл относительной ссылки «{target}» не существует ({path_decoded})",
        }
    if has_hash:
        if not is_reg:
            return {
                "file": rel_path,
                "line": line_no,
                "rule": "broken-anchor",
                "message": f"якорь «#{anchor_part}» указан для каталога, а не Markdown-файла ({target})",
            }
        if anchor_part == "":
            return None
        if not anchor_decoded:
            return {
                "file": rel_path,
                "line": line_no,
                "rule": "broken-anchor",
                "message": f"пустой якорь в относительной ссылке «{target}»",
            }
        if is_markdown_doc(resolved):
            valid_anchors = collect_anchors(resolved, anchor_cache)
            if anchor_decoded not in valid_anchors:
                return {
                    "file": rel_path,
                    "line": line_no,
                    "rule": "broken-anchor",
                    "message": f"якорь «#{anchor_part}» не найден среди заголовков {target_rel}",
                }
    return None


def check_file_traces_and_links(
    repo_root, rel_path, abs_path, anchor_cache,
    check_traces=True, check_links=True, touched_paths=None, in_base_mode=False, ignore_cache=None,
):
    findings = []
    real_repo = os.path.realpath(repo_root)
    text = read_text(abs_path)
    for block in iter_non_fenced_blocks(text):
        offsets = []
        line_nos = []
        parts = []
        pos = 0
        for line_no, _, body in block:
            offsets.append(pos)
            line_nos.append(line_no)
            parts.append(body)
            pos += len(body) + 1
        block_text = "\n".join(parts)
        masked_block = mask_inline_code(block_text)
        local_spans = []
        links = list(iter_markdown_links(masked_block))
        for start, target, span in links:
            if target and not SCHEME_RE.match(target) and not target.startswith("//"):
                local_spans.append(span)
            if check_links:
                idx = bisect.bisect_right(offsets, start) - 1
                link_line = line_nos[max(0, idx)]
                finding = check_link_target(
                    repo_root, real_repo, rel_path, abs_path, link_line, target, anchor_cache,
                    touched_paths=touched_paths, in_base_mode=in_base_mode, ignore_cache=ignore_cache,
                )
                if finding:
                    findings.append(finding)
        if check_traces:
            raw_clean = blank_spans(block_text, local_spans)
            masked_clean = blank_spans(masked_block, local_spans)
            raw_lines = raw_clean.split("\n")
            masked_lines = masked_clean.split("\n")
            for idx, line_no in enumerate(line_nos):
                r_line = raw_lines[idx]
                m_line = masked_lines[idx]
                for rule_id, desc, pattern, skip_inline in TRACE_RULES:
                    haystack = m_line if skip_inline else r_line
                    for m in pattern.finditer(haystack):
                        if rule_id == "out-of-contour:role" and CODE_IDENT_PREFIX_RE.search(haystack[:m.start()]):
                            continue
                        snippet = m.group(0).strip()
                        findings.append({
                            "file": rel_path,
                            "line": line_no,
                            "rule": rule_id,
                            "message": f"{desc}: «{snippet}»",
                        })
                        break
    return findings


def readme_max_chars_for(rel_path, common_props, modules, overlays):
    """Configured readme.maxChars raw value if rel_path is a guarded module README and the key is explicitly set."""
    norm = rel_path.replace("\\", "/")
    if not modules:
        if norm.lower() == "readme.md":
            return common_props.get("readme.maxChars", "").strip()
        return ""
    for mod in modules:
        expected = "readme.md" if mod == "." else f"{mod.lower()}/readme.md"
        if norm.lower() == expected:
            props = common_props if mod == "." else overlays.get(mod, common_props)
            return props.get("readme.maxChars", "").strip()
    return ""


def check_readme_length(rel_path, abs_path, common_props, modules, overlays):
    raw_limit = readme_max_chars_for(rel_path, common_props, modules, overlays)
    if not raw_limit:
        return []
    if not raw_limit.isdigit() or int(raw_limit) < 1:
        return [{
            "file": rel_path,
            "line": 1,
            "rule": "readme.maxChars",
            "message": f"некорректное значение readme.maxChars={raw_limit!r} (ожидается целое число >= 1)",
        }]
    limit = int(raw_limit)
    actual = len(read_text(abs_path))
    if actual > limit:
        return [{
            "file": rel_path,
            "line": 1,
            "rule": "readme.maxChars",
            "message": f"длина {rel_path} составляет {actual} симв., что превышает readme.maxChars={limit}",
        }]
    return []


def check_rules_length(repo_root):
    """gauntlet/RULES.md longer than RULES_MAX_CHARS: a finding of the readme.maxChars form. A link out of the
    repository is not followed."""
    path = os.path.join(repo_root, *RULES_REL.split("/"))
    real = os.path.realpath(path)
    if not real.startswith(repo_root + os.sep) or not os.path.isfile(real):
        return []
    actual = len(read_text(real))
    if actual > RULES_MAX_CHARS:
        return [{
            "file": RULES_REL,
            "line": 1,
            "rule": "rules.maxChars",
            "message": f"длина {RULES_REL} составляет {actual} симв., что превышает rules.maxChars={RULES_MAX_CHARS}",
        }]
    return []


def names_rules(repo_root, file_args, orig_cwd):
    """True when one of the FILE arguments is gauntlet/RULES.md (the contour checks leave gauntlet/ out)."""
    for raw in file_args:
        cand = raw if os.path.isabs(raw) else os.path.join(orig_cwd, raw)
        if not os.path.lexists(cand):
            cand = os.path.join(repo_root, raw)
        rel = os.path.relpath(os.path.realpath(cand), repo_root).replace(os.sep, "/")
        if rel == RULES_REL:
            return True
    return False


def resolve_repo_root(repo_arg):
    if repo_arg is not None:
        if "\x00" in repo_arg or not repo_arg.strip() or not os.path.isdir(repo_arg):
            return None, f"prose_check: --repo {repo_arg!r} is not an existing directory"
        return os.path.realpath(repo_arg), None
    cwd = os.getcwd()
    try:
        proc = run_git(cwd, "rev-parse", "--show-toplevel")
        top = proc.stdout.decode("utf-8", "replace").strip() if proc.returncode == 0 else ""
        if top and os.path.isdir(top):
            return os.path.realpath(top), None
    except OSError:
        pass
    return os.path.realpath(cwd), None


def filter_git_doc_paths(repo_root, raw_bytes, modules):
    """Return (sorted_in_repo_rel_paths, sorted_escaped_rel_paths) for contour Markdown paths."""
    kept = set()
    escaped = set()
    for chunk in raw_bytes.split(b"\0"):
        if not chunk:
            continue
        rel = chunk.decode("utf-8", "replace").replace("\\", "/").strip("/")
        if "\x00" in rel or not rel or not is_markdown_doc(rel) or is_excluded_doc(rel, modules):
            continue
        full = os.path.join(repo_root, *rel.split("/"))
        if not os.path.lexists(full):
            continue
        real_full = os.path.realpath(full)
        if real_full != repo_root and not real_full.startswith(repo_root + os.sep):
            escaped.add(rel)
            continue
        if os.path.isfile(real_full):
            kept.add(rel)
    return sorted(kept), sorted(escaped)


def decode_git_paths(raw_bytes):
    paths = set()
    for chunk in raw_bytes.split(b"\0"):
        if not chunk:
            continue
        rel = chunk.decode("utf-8", "replace").replace("\\", "/").strip("/")
        if rel and "\x00" not in rel:
            paths.add(rel)
    return paths


def discover_docs_for_base(repo_root, base_ref, modules):
    """Return (changed_docs, all_contour_docs, touched_paths, escaped_changed, err) without modifying `.git/index`."""
    base = (base_ref or "").strip()
    if not base or base.startswith("-") or "\x00" in base:
        return None, None, None, None, f"prose_check: invalid --base ref: {base_ref!r}"
    try:
        mb_proc = run_git(repo_root, "merge-base", base, "HEAD")
    except OSError as e:
        return None, None, None, None, f"prose_check: cannot run git: {e}"
    mb = mb_proc.stdout.decode("utf-8", "replace").strip() if mb_proc.returncode == 0 else ""
    if not mb:
        err = mb_proc.stderr.decode("utf-8", "replace").strip()
        return None, None, None, None, (
            f"prose_check: cannot resolve merge-base of {base} and HEAD" + (f" ({err})" if err else "")
        )

    idx_proc = run_git(repo_root, "rev-parse", "--git-path", "index")
    idx_rel = idx_proc.stdout.decode("utf-8", "replace").strip() if idx_proc.returncode == 0 else ""
    idx_src = os.path.join(repo_root, idx_rel) if idx_rel else ""

    tmp_dir_path = None
    tmp_idx = None
    try:
        if idx_src and os.path.isfile(idx_src):
            try:
                tmp_dir_path = tempfile.mkdtemp(prefix="gauntlet-prose-idx-")
                tmp_idx = os.path.join(tmp_dir_path, "index")
                shutil.copy2(idx_src, tmp_idx)      # with the index's timestamps: git's check of racily clean entries
            except OSError:
                if tmp_dir_path:
                    shutil.rmtree(tmp_dir_path, ignore_errors=True)
                    tmp_dir_path = None
                tmp_idx = None
        diff_proc = run_git(
            repo_root, "diff", "-z", "--name-only", "--relative", "--no-renames", "--diff-filter=ACMRT", mb,
            extra_index=tmp_idx,
        )
        diff_all_proc = run_git(
            repo_root, "diff", "-z", "--name-only", "--relative", "--no-renames", "--ignore-submodules=none", mb,
            extra_index=tmp_idx,
        )
        untracked_proc = run_git(
            repo_root, "ls-files", "-z", "--others", "--exclude-standard", extra_index=tmp_idx
        )
        all_proc = run_git(
            repo_root, "ls-files", "-z", "--cached", "--others", "--exclude-standard", extra_index=tmp_idx
        )
    finally:
        if tmp_dir_path:
            shutil.rmtree(tmp_dir_path, ignore_errors=True)

    if (
        diff_proc.returncode != 0
        or diff_all_proc.returncode != 0
        or untracked_proc.returncode != 0
        or all_proc.returncode != 0
    ):
        return None, None, None, None, "prose_check: git diff / ls-files failed"
    changed_raw = diff_proc.stdout + b"\0" + untracked_proc.stdout
    changed_docs, escaped_changed = filter_git_doc_paths(repo_root, changed_raw, modules)
    all_docs, escaped_all = filter_git_doc_paths(repo_root, all_proc.stdout + b"\0" + changed_raw, modules)
    escaped_changed_set = set(escaped_changed)
    for rel in escaped_all:
        if rel not in escaped_changed_set:
            sys.stderr.write(f"prose_check: warning: skipping symlink outside repository root: {rel}\n")
    touched_paths = decode_git_paths(diff_all_proc.stdout + b"\0" + untracked_proc.stdout)
    return changed_docs, all_docs, touched_paths, escaped_changed, None


def resolve_explicit_files(repo_root, file_args, orig_cwd, modules):
    targets = []
    seen = set()
    for raw in file_args:
        if "\x00" in raw:
            return None, f"prose_check: invalid file path containing NUL: {raw!r}"
        cand = raw if os.path.isabs(raw) else os.path.join(orig_cwd, raw)
        if not os.path.lexists(cand):
            cand_repo = os.path.join(repo_root, raw)
            if os.path.lexists(cand_repo):
                cand = cand_repo
            else:
                return None, f"prose_check: file does not exist: {raw}"
        real_cand = os.path.realpath(cand)
        if real_cand != repo_root and not real_cand.startswith(repo_root + os.sep):
            return None, f"prose_check: file lies outside repository root ({repo_root}): {raw}"
        if not os.path.isfile(real_cand):
            return None, f"prose_check: not a regular file: {raw}"
        rel = os.path.relpath(real_cand, repo_root).replace(os.sep, "/")
        if is_excluded_doc(rel, modules) or rel in seen:
            continue
        seen.add(rel)
        targets.append(rel)
    return targets, None


def main(argv=None):
    orig_cwd = os.getcwd()
    ap = argparse.ArgumentParser(
        description="Read-only documentation trace, link/anchor and README length check.",
        allow_abbrev=False,
    )
    ap.add_argument("--repo", help="repository root directory (default: git top-level from cwd)")
    ap.add_argument("--base", help="git base ref when no FILE arguments are given (default: baseRef or origin/main)")
    ap.add_argument("--json", action="store_true", help="emit findings as JSON")
    ap.add_argument("files", nargs="*", metavar="FILE", help="documentation files to check")
    opts = ap.parse_args(argv)

    try:
        repo_root, err = resolve_repo_root(opts.repo)
        if err:
            sys.stderr.write(err + "\n")
            return 2

        common_props, modules, overlays, cfg_err = load_repo_config(repo_root)
        if cfg_err:
            sys.stderr.write(cfg_err + "\n")
            return 2

        findings = []
        in_base_mode = not bool(opts.files)
        touched_paths = None
        if opts.files:
            explicit_targets, err = resolve_explicit_files(repo_root, opts.files, orig_cwd, modules)
            if err:
                sys.stderr.write(err + "\n")
                return 2
            trace_set = set(explicit_targets)
            readable_targets = explicit_targets
            checked_targets = explicit_targets
            rules = names_rules(repo_root, opts.files, orig_cwd)
        else:
            base_ref = opts.base if opts.base is not None else (common_props.get("baseRef", "").strip() or DEFAULT_BASE)
            changed_docs, all_docs, touched_paths, escaped_changed, err = discover_docs_for_base(
                repo_root, base_ref, modules
            )
            if err:
                sys.stderr.write(err + "\n")
                return 2
            trace_set = set(changed_docs)
            readable_targets = all_docs
            checked_targets = sorted(set(all_docs) | set(escaped_changed))
            rules = RULES_REL in touched_paths
            for esc_rel in escaped_changed:
                findings.append({
                    "file": esc_rel,
                    "line": 1,
                    "rule": "broken-link",
                    "message": f"символическая ссылка документа выходит за пределы репозитория: {esc_rel}",
                })

        anchor_cache = {}
        ignore_cache = {}
        for rel in readable_targets:
            abs_path = os.path.join(repo_root, *rel.split("/"))
            do_traces = rel in trace_set
            findings.extend(
                check_file_traces_and_links(
                    repo_root,
                    rel,
                    abs_path,
                    anchor_cache,
                    check_traces=do_traces,
                    check_links=True,
                    touched_paths=None if do_traces else touched_paths,
                    in_base_mode=in_base_mode,
                    ignore_cache=ignore_cache,
                )
            )
            if do_traces:
                findings.extend(check_readme_length(rel, abs_path, common_props, modules, overlays))
        if rules:
            findings.extend(check_rules_length(repo_root))
            checked_targets = sorted(set(checked_targets) | {RULES_REL})
    except (OSError, ValueError) as e:
        sys.stderr.write(f"prose_check: {e}\n")
        return 2

    findings.sort(key=lambda f: (f["file"], f["line"], f["rule"], f["message"]))
    if opts.json:
        print(json.dumps({"ok": not findings, "checked": checked_targets, "findings": findings}, ensure_ascii=False))
    elif findings:
        for f in findings:
            print(f"{f['file']}:{f['line']}: [{f['rule']}] {f['message']}")
        print(f"PROSE CHECK FAILED: {len(findings)} finding(s) in {len(checked_targets)} file(s)")
    else:
        print(f"PROSE CHECK OK ({len(checked_targets)} file(s))")
    return 1 if findings else 0


if __name__ == "__main__":
    sys.exit(main())

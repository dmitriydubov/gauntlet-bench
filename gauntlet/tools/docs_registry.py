#!/usr/bin/env python3
"""Read-only verification and querying of build-version-bound documentation facts (Card 4.2).

  python3 gauntlet/tools/docs_registry.py --verify <REGISTRY_MD> --gauntlet-info <FILE> [--dependencies <FILE>...] [--json]
  python3 gauntlet/tools/docs_registry.py --query <SUBSTR> --registry <REGISTRY_MD> --gauntlet-info <FILE> [--dependencies <FILE>...] [--json]

Never writes to the working tree or `.git/`.
Exit codes:
  0 - all entries VALID (for --verify), or query completed (for --query; STALE/INVALID entries are never returned)
  1 - at least one STALE or INVALID entry found (for --verify)
  2 - invalid CLI arguments or unreadable input file
"""
import argparse
import json
import os
import re
import sys

sys.dont_write_bytecode = True

MAX_FILE_BYTES = 16 << 20  # 16 MiB safety cap
PLACEHOLDER_VALUES = frozenset({"", "-", "--", "—", "n/a", "none", "null", "нет", "todo", "tbd"})

INFO_KV_RE = re.compile(r"^\s*([A-Za-z0-9_.-]+)\s*=\s*(\S.*?)\s*$")
INFO_CUCUMBER_RE = re.compile(r"^\s*cucumber\s*:\s*([^\s]+)\b")
INFO_TOOLS_RE = re.compile(r"^\s*tools\s*:\s*(.+)$")
INFO_GATE_JVM_RE = re.compile(r"^\s*gate\s+JVM\s*:\s*version=([^;\s]+)", re.I)
TOOL_TOKEN_MAP = {
    "pit": "pit.version",
    "archunit": "archunit.version",
    "checkstyle": "checkstyle.version",
    "pmd": "pmd.version",
    "jacoco": "jacoco.version",
}

DEP_SECTION_RE = re.compile(r"^([A-Za-z0-9_]+)\s+-\s+")
IGNORED_DEP_CONFIGS = frozenset({
    "checkstyle",
    "pmd",
    "pitest",
    "jacocoagent",
    "jacocoant",
    "spotbugs",
    "gauntletcheckstyle",
    "gauntletcpd",
})
DEP_TREE_PREFIX_RE = re.compile(r"^(?:[| ]*[+\\]-+\s+)+")
DEP_ARROW_RE = re.compile(
    r"^([A-Za-z0-9._-]+:[A-Za-z0-9._-]+)(?::(?:\{[^}]+\}|[^\s]+))?\s+->\s+([^\s()]+)(?:\s+\(\*\))?$"
)
DEP_DIRECT_RE = re.compile(r"^([A-Za-z0-9._-]+:[A-Za-z0-9._-]+):([^\s():{}]+)(?:\s+\(\*\))?$")
DEP_EQ_RE = re.compile(r"^([A-Za-z0-9._-]+:[A-Za-z0-9._-]+)=([^\s]+)$")

TABLE_SEP_RE = re.compile(r"^\s*\|?(?:\s*:?-{3,}:?\s*\|)+\s*:?-{3,}:?\s*\|?\s*$")
BLOCK_FIELD_RE = re.compile(
    r"^\s*(?:([-*])\s+)?(\*\*)?(version_key|version|key|topic|claim|fact|source|quote|verified_date|date)"
    r"(?:\*\*\s*:\s*|:\s*\*\*\s*|:\s*)(.*)$",
    re.I,
)
LIST_ITEM_RE = re.compile(r"^\s*[-*]\s+")
HEADING_RE = re.compile(r"^\s*#{2,6}\s+(.*\S)\s*$")
FENCE_RE = re.compile(r"^\s*(```+|~~~+)")

HEADER_ALIASES = {
    "version_key": "version_key",
    "version": "version_key",
    "key": "version_key",
    "topic": "topic",
    "claim": "claim",
    "fact": "claim",
    "source": "source",
    "quote": "quote",
    "verified_date": "verified_date",
    "date": "verified_date",
}


class UsageError(Exception):
    pass


class StrictParser(argparse.ArgumentParser):
    def error(self, message):
        raise UsageError(message)


def read_input_file(path, label):
    if not path or "\x00" in path:
        raise UsageError(f"invalid {label} path: {path!r}")
    if not os.path.exists(path):
        raise UsageError(f"{label} file not found: {path}")
    if not os.path.isfile(path):
        raise UsageError(f"{label} path is not a regular file: {path}")
    try:
        st = os.stat(path)
        if st.st_size > MAX_FILE_BYTES:
            raise UsageError(f"{label} file exceeds size limit ({MAX_FILE_BYTES} bytes): {path}")
        with open(path, encoding="utf-8-sig", errors="replace") as f:
            return f.read()
    except OSError as e:
        raise UsageError(f"cannot read {label} file {path}: {e}") from e


def clean_scalar(raw):
    text = (raw or "").strip()
    if len(text) >= 2 and text[0] == "`" and text[-1] == "`":
        text = text[1:-1].strip()
    return text


def is_meaningful(raw):
    val = clean_scalar(raw)
    if len(val) >= 2 and ((val[0] == '"' and val[-1] == '"') or (val[0] == "«" and val[-1] == "»")
                          or (val[0] == "'" and val[-1] == "'")):
        val = val[1:-1].strip()
    return val.lower() not in PLACEHOLDER_VALUES and any(ch.isalnum() for ch in val)
def parse_gauntlet_info(text):
    """Extract resolved version keys from `./gradlew gauntletInfo` output."""
    versions = {}
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith("> Task") or line.startswith("BUILD "):
            continue
        m_kv = INFO_KV_RE.match(line)
        if m_kv and "." in m_kv.group(1):
            versions.setdefault(m_kv.group(1), set()).add(m_kv.group(2).strip())
            continue
        m_cuc = INFO_CUCUMBER_RE.match(line)
        if m_cuc:
            versions.setdefault("cucumber.version", set()).add(m_cuc.group(1).strip())
            continue
        m_tools = INFO_TOOLS_RE.match(line)
        if m_tools:
            for item in m_tools.group(1).split(","):
                parts = item.strip().split()
                if len(parts) >= 2:
                    key = TOOL_TOKEN_MAP.get(parts[0].lower())
                    if key:
                        versions.setdefault(key, set()).add(parts[1].strip())
            continue
        m_gate = INFO_GATE_JVM_RE.match(line)
        if m_gate:
            ver = m_gate.group(1).strip()
            if ver and not ver.startswith("("):
                versions.setdefault("gate.java.version", set()).add(ver)
    return versions


def parse_dependencies(text):
    """Extract actually resolved `group:artifact -> version` coordinates from `./gradlew dependencies`."""
    versions = {}
    current_config = None
    for raw in text.splitlines():
        line = raw.rstrip()
        if not line.strip():
            continue
        m_sec = DEP_SECTION_RE.match(line)
        if m_sec:
            current_config = m_sec.group(1).lower()
            continue
        if line == line.lstrip() and line.lower() in IGNORED_DEP_CONFIGS:
            current_config = line.lower()
            continue
        if current_config in IGNORED_DEP_CONFIGS:
            continue
        stripped = DEP_TREE_PREFIX_RE.sub("", line).strip()
        if not stripped or stripped.startswith("project "):
            continue
        if stripped.endswith(" FAILED") or stripped.endswith(" (n)") or stripped.endswith(" (c)"):
            continue
        m_arrow = DEP_ARROW_RE.match(stripped)
        if m_arrow:
            coord, ver = m_arrow.group(1), m_arrow.group(2)
            if ver != "project" and not ver.startswith(":"):
                versions.setdefault(coord, set()).add(ver)
            continue
        m_direct = DEP_DIRECT_RE.match(stripped)
        if m_direct:
            versions.setdefault(m_direct.group(1), set()).add(m_direct.group(2))
            continue
        m_eq = DEP_EQ_RE.match(stripped)
        if m_eq:
            versions.setdefault(m_eq.group(1), set()).add(m_eq.group(2))
    return versions


def merge_versions(*maps):
    merged = {}
    for mp in maps:
        for k, vals in mp.items():
            merged.setdefault(k, set()).update(vals)
    return merged


def split_md_row(line):
    """Split a Markdown table row on unescaped `|` characters."""
    s = line.strip()
    if s.startswith("|"):
        s = s[1:]
    if s.endswith("|") and not s.endswith(r"\|"):
        s = s[:-1]
    cells, buf, esc = [], [], False
    for ch in s:
        if esc:
            buf.append(ch if ch == "|" else "\\" + ch)
            esc = False
        elif ch == "\\":
            esc = True
        elif ch == "|":
            cells.append("".join(buf).strip())
            buf = []
        else:
            buf.append(ch)
    if esc:
        buf.append("\\")
    cells.append("".join(buf).strip())
    return cells


def parse_registry(text):
    """Parse verified-docs.md entries from Markdown tables and/or structured heading/list blocks."""
    lines = text.splitlines()
    entries = []
    in_fence = None
    i = 0
    block = None
    block_heading = ""
    block_line = 0
    last_field = None
    after_blank = False

    def flush_block():
        nonlocal block, block_heading, block_line, last_field, after_blank
        if block:
            if not block.get("topic") and block_heading:
                block["topic"] = block_heading
            entries.append({
                "line": block_line,
                "version_key": block.get("version_key", ""),
                "topic": block.get("topic", ""),
                "claim": block.get("claim", ""),
                "source": block.get("source", ""),
                "quote": block.get("quote", ""),
                "verified_date": block.get("verified_date", ""),
            })
        block = None
        block_heading = ""
        block_line = 0
        last_field = None
        after_blank = False

    while i < len(lines):
        raw = lines[i]
        m_fence = FENCE_RE.match(raw)
        if m_fence:
            flush_block()
            marker = m_fence.group(1)[0]
            if in_fence is None:
                in_fence = marker
            elif in_fence == marker:
                in_fence = None
            i += 1
            continue
        if in_fence is not None:
            i += 1
            continue

        # Markdown table detection: header row + separator row
        if "|" in raw and i + 1 < len(lines) and TABLE_SEP_RE.match(lines[i + 1]):
            raw_headers = [HEADER_ALIASES.get(clean_scalar(c).lower().replace(" ", "_"), "") for c in split_md_row(raw)]
            if "version_key" in raw_headers:
                flush_block()
                i += 2
                while i < len(lines):
                    row_line = lines[i]
                    if not row_line.strip() or "|" not in row_line:
                        break
                    cells = split_md_row(row_line)
                    rec = {"line": i + 1, "version_key": "", "topic": "", "claim": "",
                           "source": "", "quote": "", "verified_date": ""}
                    for col_idx, field in enumerate(raw_headers):
                        if field and col_idx < len(cells):
                            rec[field] = clean_scalar(cells[col_idx])
                    entries.append(rec)
                    i += 1
                continue

        if raw.strip() in ("---", "***", "___"):
            flush_block()
            i += 1
            continue

        m_head = HEADING_RE.match(raw)
        if m_head:
            flush_block()
            block_heading = m_head.group(1).strip()
            block_line = i + 1
            i += 1
            continue

        m_field = BLOCK_FIELD_RE.match(raw)
        if m_field:
            has_list = bool(m_field.group(1))
            has_bold = bool(m_field.group(2))
            raw_field = m_field.group(3).lower()
            field = HEADER_ALIASES.get(raw_field, raw_field)
            val = clean_scalar(m_field.group(4))
            is_structured = (
                has_list
                or has_bold
                or raw_field == "version_key"
                or (field == "version_key" and bool(re.match(r"^\S+=\S+$", val)))
            )
            if block is not None and after_blank:
                if (has_list or has_bold) and field not in block:
                    block[field] = val
                    last_field = field
                    after_blank = False
                else:
                    flush_block()
                    if is_structured:
                        block = {field: val}
                        block_line = i + 1
                        last_field = field
            elif block is not None and field in block:
                flush_block()
                if is_structured:
                    block = {field: val}
                    block_line = i + 1
                    last_field = field
            elif block is not None:
                block[field] = val
                last_field = field
            elif is_structured:
                block = {field: val}
                if not block_line:
                    block_line = i + 1
                last_field = field
            i += 1
            continue

        if block is not None:
            if not raw.strip():
                last_field = None
                after_blank = True
            elif after_blank:
                flush_block()
            elif LIST_ITEM_RE.match(raw):
                last_field = None
            elif raw[0] in (" ", "\t") and last_field is not None:
                block[last_field] = (block[last_field] + " " + raw.strip()).strip()
            else:
                flush_block()

        i += 1

    flush_block()
    return entries


def evaluate_entry(entry, resolved_versions):
    """Evaluate one parsed registry entry against resolved build versions -> VALID | STALE | INVALID."""
    vk = clean_scalar(entry.get("version_key", ""))
    source = clean_scalar(entry.get("source", ""))
    quote = clean_scalar(entry.get("quote", ""))
    topic = clean_scalar(entry.get("topic", ""))
    claim = clean_scalar(entry.get("claim", ""))
    verified_date = clean_scalar(entry.get("verified_date", ""))

    invalid_reasons = []
    stale_reasons = []
    key = ""
    expected = ""
    actual = None

    if "=" not in vk:
        invalid_reasons.append("malformed version_key (expected <key>=<version>)")
    else:
        key, expected = [part.strip() for part in vk.split("=", 1)]
        if not key or not expected:
            invalid_reasons.append("empty key or version in version_key")

    if not is_meaningful(source):
        invalid_reasons.append("empty source")
    if not is_meaningful(quote):
        invalid_reasons.append("empty quote")
    if not is_meaningful(topic) and not is_meaningful(claim):
        invalid_reasons.append("empty topic/claim")

    if key and expected:
        found = resolved_versions.get(key)
        if not found:
            stale_reasons.append(f"version key '{key}' not found in build output")
        elif len(found) > 1:
            actual = sorted(found)
            stale_reasons.append(
                f"ambiguous resolved versions for '{key}': {', '.join(actual)} (expected {expected})"
            )
        else:
            actual_ver = next(iter(found))
            actual = actual_ver
            if actual_ver != expected:
                stale_reasons.append(
                    f"version mismatch for '{key}': registry has {expected}, build resolved {actual_ver}"
                )

    if invalid_reasons:
        status = "INVALID"
        reasons = invalid_reasons + stale_reasons
    elif stale_reasons:
        status = "STALE"
        reasons = stale_reasons
    else:
        status = "VALID"
        reasons = []

    return {
        "line": entry.get("line", 0),
        "status": status,
        "version_key": vk,
        "key": key,
        "expected_version": expected,
        "resolved_version": actual,
        "topic": topic,
        "claim": claim,
        "source": source,
        "quote": quote,
        "verified_date": verified_date,
        "reasons": reasons,
    }
def matches_query(rec, substr):
    needle = substr.casefold()
    haystack = "\n".join([
        rec.get("version_key", ""),
        rec.get("topic", ""),
        rec.get("claim", ""),
        rec.get("source", ""),
        rec.get("quote", ""),
    ]).casefold()
    return needle in haystack


def format_entry_label(rec):
    parts = [p for p in (rec.get("topic"), rec.get("claim")) if p]
    return " — ".join(parts) if parts else "(no topic/claim)"


def run_verify(evaluated, as_json):
    valid = [r for r in evaluated if r["status"] == "VALID"]
    bad = [r for r in evaluated if r["status"] != "VALID"]
    is_ok = len(evaluated) > 0 and len(bad) == 0
    payload = {
        "mode": "verify",
        "ok": is_ok,
        "total": len(evaluated),
        "valid": len(valid),
        "stale": sum(1 for r in bad if r["status"] == "STALE"),
        "invalid": sum(1 for r in bad if r["status"] == "INVALID"),
        "entries": evaluated,
    }
    if as_json:
        print(json.dumps(payload, ensure_ascii=False, indent=2))
    else:
        suffix = " — empty registry (no entries parsed)" if not evaluated else ""
        print(f"docs_registry: {payload['valid']}/{payload['total']} VALID"
              f" (stale={payload['stale']}, invalid={payload['invalid']}){suffix}")
        for rec in bad:
            print(f"  [{rec['status']}] line {rec['line']}: {rec['version_key'] or '(empty)'} | "
                  f"{format_entry_label(rec)} — {'; '.join(rec['reasons'])}")
    return 0 if is_ok else 1


def run_query(evaluated, query, as_json):
    matched = [r for r in evaluated if matches_query(r, query)]
    valid_matches = [r for r in matched if r["status"] == "VALID"]
    skipped_stale = sum(1 for r in matched if r["status"] != "VALID")
    total_stale = sum(1 for r in evaluated if r["status"] != "VALID")
    payload = {
        "mode": "query",
        "query": query,
        "matched": len(valid_matches),
        "skipped_stale": skipped_stale,
        "total_stale": total_stale,
        "matches": valid_matches,
    }
    if as_json:
        print(json.dumps(payload, ensure_ascii=False, indent=2))
    else:
        print(f"docs_registry: {len(valid_matches)} valid match(es) for {query!r} "
              f"(skipped {skipped_stale} stale entries)")
        for rec in valid_matches:
            date_suffix = f" [verified {rec['verified_date']}]" if rec.get("verified_date") else ""
            print(f"- {rec['version_key']} | {format_entry_label(rec)}{date_suffix}")
            print(f"  source: {rec['source']}")
            print(f"  quote: {rec['quote']}")
    return 0


def build_parser():
    ap = StrictParser(prog="docs_registry.py", allow_abbrev=False, description=__doc__.splitlines()[0])
    mode = ap.add_mutually_exclusive_group(required=True)
    mode.add_argument("--verify", metavar="REGISTRY_MD", help="verify every entry in REGISTRY_MD")
    mode.add_argument("--query", metavar="SUBSTR", help="return only VALID entries matching SUBSTR")
    ap.add_argument("--registry", metavar="REGISTRY_MD", help="registry Markdown file (required with --query)")
    ap.add_argument("--gauntlet-info", required=True, metavar="FILE", help="output of `./gradlew gauntletInfo`")
    ap.add_argument("--dependencies", action="append", default=[], metavar="FILE",
                    help="output of `./gradlew dependencies` (may be repeated)")
    ap.add_argument("--json", action="store_true", help="emit machine-readable JSON")
    return ap


def main(argv=None):
    try:
        opts = build_parser().parse_args(argv)
        if opts.verify is not None:
            if opts.registry is not None:
                raise UsageError("--registry cannot be combined with --verify")
            registry_path = opts.verify
        else:
            if not opts.registry:
                raise UsageError("--query requires --registry <REGISTRY_MD>")
            if not opts.query.strip():
                raise UsageError("--query substring must not be empty")
            registry_path = opts.registry

        reg_text = read_input_file(registry_path, "registry")
        info_text = read_input_file(opts.gauntlet_info, "gauntlet-info")
        version_maps = [parse_gauntlet_info(info_text)]
        for dep_path in opts.dependencies:
            version_maps.append(parse_dependencies(read_input_file(dep_path, "dependencies")))
        resolved = merge_versions(*version_maps)
        entries = parse_registry(reg_text)
        evaluated = [evaluate_entry(e, resolved) for e in entries]
        if opts.verify is not None:
            return run_verify(evaluated, opts.json)
        return run_query(evaluated, opts.query, opts.json)
    except UsageError as e:
        sys.stderr.write(f"docs_registry: {e}\n")
        return 2


if __name__ == "__main__":
    sys.exit(main())

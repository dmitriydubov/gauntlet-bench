#!/usr/bin/env python3
"""Deterministic read-only symbol, caller, package and endpoint index for Java/Kotlin repositories.

  python3 gauntlet/tools/symbol_map.py [--repo DIR] [--module REL_DIR]... [--package PKG]
      [--symbol QUERY | --callers SYMBOL | --endpoints] [--max-items N] [--json]

Never writes to the working tree or `.git/`. Masks comments and string/text-block literals before
scanning declarations, imports, annotations and references. External symlinks are skipped with a
warning on stderr.

--callers Type.member (any dotted query) reports two kinds of hits, one per line:
  * qualified - the line contains the whole query literally (`Type.member`, `Type::member`); text output
    `file:line [source_set/kind] context`, JSON item `"qualified": true`;
  * name-only - a call or method reference of the last segment `member` with no qualifier or another one
    (`repo.member(x)`, `this.repo.member(x)`, a self-call `member(x)`, `obj::member`); the receiver type is
    NOT resolved, so confirm each by reading the code. Text output `file:line [source_set/kind] [name-only]
    context`, JSON item `"qualified": false`; listed after all qualified hits. Declarations of `member` are
    not hits.
  A query without a dot matches the name itself, so all its hits are qualified. `0 matches` means neither
  kind was found.
--endpoints emits one HTTP entry per path: `@*Mapping` with several paths (`value`/`path` or the bare value
as `{"/a", "/b"}`, Kotlin `["/a", "/b"]` or vararg) yields every path, combined with every class-level path.

Exit codes: 0 - success (including 0 matches); 2 - invalid CLI arguments or path outside --repo.
"""
import argparse
import json
import os
import re
import sys

sys.dont_write_bytecode = True

DEFAULT_MAX_ITEMS = 200
MAX_ITEMS_LIMIT = 2000
MAX_FILE_BYTES = 8 << 20  # 8 MiB safety cap per source file
SUPPORTED_EXTS = (".java", ".kt")
ALWAYS_IGNORED_DIRS = frozenset({
    ".git",
    ".gradle",
    ".venv",
    "__pycache__",
    ".idea",
    ".vscode",
})
OUTSIDE_SRC_IGNORED_DIRS = frozenset({
    "build",
    "target",
    "gauntlet",
    "node_modules",
})
CALLERS_IDENT_RE = re.compile(r"^[\w$]+(?:\.[\w$]+)*$")
PROPERTIES_REL = "gauntlet/config/gauntlet.properties"
PROPERTY_RE = re.compile(r"([^=:\s]+)\s*[=:]?\s*(.*)$")


class UsageError(Exception):
    pass


class StrictParser(argparse.ArgumentParser):
    def error(self, message):
        raise UsageError(message)


def is_inside(real_path, repo_real):
    return real_path == repo_real or real_path.startswith(repo_real + os.sep)


def read_text_safe(path):
    try:
        st = os.stat(path)
        if st.st_size > MAX_FILE_BYTES:
            return None
        with open(path, encoding="utf-8-sig", errors="replace") as f:
            return f.read()
    except OSError:
        return None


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


def read_base_package(repo_real, modules):
    def load_prop(rel):
        p = os.path.join(repo_real, *rel.split("/"))
        if not os.path.isfile(p):
            return {}
        rp = os.path.realpath(p)
        if not is_inside(rp, repo_real):
            return {}
        txt = read_text_safe(rp)
        return parse_properties(txt) if txt is not None else {}

    props = load_prop(PROPERTIES_REL)
    if len(modules) == 1:
        ov = load_prop(f"gauntlet/config/{modules[0]}/gauntlet.properties")
        props.update(ov)
    return (props.get("basePackage") or "").strip()


def validate_module_dir(repo_real, raw_mod):
    if not raw_mod or "\x00" in raw_mod:
        raise UsageError(f"invalid --module path: {raw_mod!r}")
    if os.path.isabs(raw_mod):
        raise UsageError(f"--module must be relative to --repo: {raw_mod!r}")
    norm = os.path.normpath(raw_mod.replace("\\", "/")).replace("\\", "/")
    if norm == ".." or norm.startswith("../"):
        raise UsageError(f"--module escapes repository root: {raw_mod!r}")
    candidate = repo_real if norm == "." else os.path.join(repo_real, norm)
    if not os.path.exists(candidate):
        raise UsageError(f"--module does not exist: {raw_mod!r}")
    real = os.path.realpath(candidate)
    if not is_inside(real, repo_real):
        raise UsageError(f"--module resolves outside repository root: {raw_mod!r}")
    if not os.path.isdir(real):
        raise UsageError(f"--module is not a directory: {raw_mod!r}")
    rel = "." if real == repo_real else os.path.relpath(real, repo_real).replace(os.sep, "/")
    return rel, real


def discover_sources(repo_real, scan_roots):
    """Return sorted list of (rel_posix_path, real_path) inside repo_real, skipping external symlinks."""
    found = {}
    warned = set()
    for root in scan_roots:
        for dirpath, dirs, filenames in os.walk(root, topdown=True, followlinks=False):
            rel_parent = "" if dirpath == repo_real else os.path.relpath(dirpath, repo_real).replace(os.sep, "/")
            in_src = bool(rel_parent) and ("src" in rel_parent.split("/"))
            kept_dirs = []
            for d in sorted(dirs):
                if d in ALWAYS_IGNORED_DIRS or (not in_src and d in OUTSIDE_SRC_IGNORED_DIRS):
                    continue
                full_d = os.path.join(dirpath, d)
                rel_d = os.path.relpath(full_d, repo_real).replace(os.sep, "/")
                if os.path.islink(full_d):
                    real_d = os.path.realpath(full_d)
                    if not is_inside(real_d, repo_real):
                        if rel_d not in warned:
                            warned.add(rel_d)
                            sys.stderr.write(f"symbol_map: warning: skipping symlink outside repository root: {rel_d}\n")
                    continue
                kept_dirs.append(d)
            dirs[:] = kept_dirs
            for name in sorted(filenames):
                if not name.endswith(SUPPORTED_EXTS):
                    continue
                full_f = os.path.join(dirpath, name)
                rel_f = os.path.relpath(full_f, repo_real).replace(os.sep, "/")
                real_f = os.path.realpath(full_f)
                if not is_inside(real_f, repo_real):
                    if rel_f not in warned:
                        warned.add(rel_f)
                        sys.stderr.write(f"symbol_map: warning: skipping symlink outside repository root: {rel_f}\n")
                    continue
                if os.path.isfile(real_f):
                    found[rel_f] = real_f
    return sorted(found.items())


def mask_code(raw, is_kotlin=False):
    """Replace comments and string/char/text-block literals with spaces while keeping exact offsets and newlines."""
    n = len(raw)
    out = list(raw)
    i = 0
    while i < n:
        c = raw[i]
        nxt = raw[i + 1] if i + 1 < n else ""
        if c == "/" and nxt == "/":
            out[i] = " "
            out[i + 1] = " "
            i += 2
            while i < n and raw[i] != "\n":
                if raw[i] != "\r":
                    out[i] = " "
                i += 1
            continue
        if c == "/" and nxt == "*":
            out[i] = " "
            out[i + 1] = " "
            i += 2
            depth = 1
            while i < n and depth > 0:
                if is_kotlin and raw[i] == "/" and i + 1 < n and raw[i + 1] == "*":
                    out[i] = " "
                    out[i + 1] = " "
                    depth += 1
                    i += 2
                elif raw[i] == "*" and i + 1 < n and raw[i + 1] == "/":
                    out[i] = " "
                    out[i + 1] = " "
                    depth -= 1
                    i += 2
                else:
                    if raw[i] not in ("\n", "\r"):
                        out[i] = " "
                    i += 1
            continue
        if c == '"' and i + 2 < n and raw[i + 1] == '"' and raw[i + 2] == '"':
            out[i] = out[i + 1] = out[i + 2] = " "
            i += 3
            while i < n:
                if not is_kotlin and raw[i] == "\\" and i + 1 < n:
                    out[i] = " "
                    if raw[i + 1] not in ("\n", "\r"):
                        out[i + 1] = " "
                    i += 2
                    continue
                if raw[i] == '"' and i + 2 < n and raw[i + 1] == '"' and raw[i + 2] == '"':
                    while i + 3 < n and raw[i + 3] == '"':
                        out[i] = " "
                        i += 1
                    out[i] = out[i + 1] = out[i + 2] = " "
                    i += 3
                    break
                if raw[i] not in ("\n", "\r"):
                    out[i] = " "
                i += 1
            continue
        if c in ('"', "'"):
            delim = c
            out[i] = " "
            i += 1
            while i < n:
                if raw[i] == "\\" and i + 1 < n:
                    out[i] = " "
                    if raw[i + 1] not in ("\n", "\r"):
                        out[i + 1] = " "
                    i += 2
                    continue
                if raw[i] == delim:
                    out[i] = " "
                    i += 1
                    break
                if raw[i] == "\n":
                    break
                if raw[i] != "\r":
                    out[i] = " "
                i += 1
            continue
        i += 1
    return "".join(out)


def build_line_offsets(text):
    offsets = [0]
    pos = text.find("\n")
    while pos != -1:
        offsets.append(pos + 1)
        pos = text.find("\n", pos + 1)
    return offsets


def line_of(offsets, pos):
    lo, hi = 0, len(offsets)
    while lo < hi:
        mid = (lo + hi) // 2
        if offsets[mid] <= pos:
            lo = mid + 1
        else:
            hi = mid
    return max(1, lo)


def source_set_of(rel_path):
    norm = "/" + rel_path.replace("\\", "/").lstrip("/")
    if "/src/main/" in norm:
        return "main"
    if "/src/acceptanceTest/" in norm:
        return "acceptanceTest"
    if "/src/test/" in norm:
        return "test"
    return "other"


def is_test_path(rel_path):
    return source_set_of(rel_path) in ("test", "acceptanceTest")


def package_matches(pkg, prefix):
    if not prefix:
        return True
    return pkg == prefix or pkg.startswith(prefix + ".")


def skip_ws(text, i):
    n = len(text)
    while i < n and text[i] in " \t\r\n":
        i += 1
    return i


def match_balanced(text, i, open_ch, close_ch):
    """Return index right after matching close_ch, or len(text) if unclosed."""
    n = len(text)
    if i >= n or text[i] != open_ch:
        return i
    depth = 0
    while i < n:
        c = text[i]
        if c == open_ch:
            depth += 1
        elif c == close_ch:
            depth -= 1
            if depth == 0:
                return i + 1
        i += 1
    return n


def read_ident(text, i):
    n = len(text)
    start = i
    if i < n and (text[i].isalpha() or text[i] in "_$"):
        i += 1
        while i < n and (text[i].isalnum() or text[i] in "_$"):
            i += 1
    return text[start:i], i


def parse_leading_annotations(masked, raw, offsets, pos, end):
    """Parse consecutive @Ann(...) annotations starting at pos; return (annotations, new_pos)."""
    anns = []
    i = skip_ws(masked, pos)
    while i < end and masked[i] == "@":
        if masked[i : i + 10] == "@interface" and (i + 10 >= end or not (masked[i + 10].isalnum() or masked[i + 10] in "_$")):
            break
        start = i
        i += 1
        name_parts = []
        while i < end:
            part, ni = read_ident(masked, i)
            if not part:
                break
            name_parts.append(part)
            i = ni
            if i < end and masked[i] == ".":
                i += 1
            else:
                break
        if not name_parts:
            i = start + 1
            continue
        simple = name_parts[-1]
        j = skip_ws(masked, i)
        args_raw = ""
        ann_end = i
        if j < end and masked[j] == "(":
            close_after = match_balanced(masked, j, "(", ")")
            args_raw = " ".join(raw[j + 1 : close_after - 1].split())
            ann_end = close_after
            i = close_after
        anns.append({
            "name": simple,
            "full_name": ".".join(name_parts),
            "args": args_raw,
            "line": line_of(offsets, start),
            "raw": " ".join(raw[start:ann_end].split()),
        })
        i = skip_ws(masked, i)
    return anns, i


PACKAGE_RE = re.compile(r"(?m)^[ \t]*package[ \t]+([A-Za-z_][\w.]*)[ \t]*;?")
IMPORT_RE = re.compile(r"(?m)^[ \t]*import[ \t]+(static[ \t]+)?([A-Za-z_][\w.*]*)(?:[ \t]+as[ \t]+\w+)?[ \t]*;?")

JAVA_MODS = frozenset({
    "public", "protected", "private", "abstract", "final", "static",
    "sealed", "non-sealed", "strictfp", "synchronized", "native", "default",
    "transient", "volatile",
})
KT_MODS = frozenset({
    "public", "private", "protected", "internal", "abstract", "final", "open",
    "sealed", "data", "inner", "value", "inline", "enum", "annotation",
    "expect", "actual", "external", "companion", "override", "suspend",
    "infix", "operator", "tailrec", "const", "lateinit", "noinline", "crossinline", "vararg",
})
TYPE_KEYWORDS_JAVA = frozenset({"class", "interface", "record", "enum", "@interface"})
TYPE_KEYWORDS_KT = frozenset({"class", "interface", "object"})
CONTROL_KEYWORDS = frozenset({"if", "for", "while", "switch", "catch", "synchronized", "return", "throw", "new", "when"})


def clean_sig(raw_slice):
    """Collapse whitespace and strip comments from a short declaration header."""
    s = re.sub(r"/\*.*?\*/", " ", raw_slice, flags=re.S)
    s = re.sub(r"//[^\n]*", " ", s)
    s = " ".join(s.split())
    return s[:180] + ("..." if len(s) > 180 else "")


def read_token(masked, i, end):
    """Read one identifier/keyword token (including @interface or non-sealed), returning (tok, start, next_i)."""
    i = skip_ws(masked, i)
    if i >= end:
        return "", i, i
    if masked[i : i + 10] == "@interface" and (i + 10 >= end or not (masked[i + 10].isalnum() or masked[i + 10] in "_$")):
        return "@interface", i, i + 10
    if masked[i : i + 10] == "non-sealed" and (i + 10 >= end or not (masked[i + 10].isalnum() or masked[i + 10] in "_$")):
        return "non-sealed", i, i + 10
    tok, ni = read_ident(masked, i)
    return tok, i, ni


def build_generic_spans(masked):
    """Map each '<' that balances with a matching '>' (without crossing '{', '}', ';') to index after '>'. O(n)."""
    spans = {}
    stack = []
    for idx, c in enumerate(masked):
        if c == "<":
            stack.append(idx)
        elif c == ">":
            if idx > 0 and masked[idx - 1] == "-":
                continue
            if stack:
                spans[stack.pop()] = idx + 1
        elif c in "{};":
            stack.clear()
    return spans


def skip_generic_angles(masked, i, end, spans=None):
    if i >= end or masked[i] != "<":
        return i
    if spans is not None:
        ni = spans.get(i, i)
        return ni if ni <= end else i
    depth = 0
    j = i
    while j < end:
        c = masked[j]
        if c == "<":
            depth += 1
        elif c == ">":
            if j > i and masked[j - 1] == "-":
                j += 1
                continue
            depth -= 1
            if depth == 0:
                return j + 1
        elif c in "{};":
            return i
        j += 1
    return i


def skip_statement(masked, i, end, is_kotlin):
    """Advance past a single member/field/statement at current brace depth."""
    n = end
    while i < n:
        c = masked[i]
        if c == ";":
            return i + 1
        if c == "}":
            return i
        if c == "{":
            return match_balanced(masked, i, "{", "}")
        if c == "(":
            i = match_balanced(masked, i, "(", ")")
            continue
        if c == "[":
            i = match_balanced(masked, i, "[", "]")
            continue
        if is_kotlin and c == "\n":
            j = skip_ws(masked, i + 1)
            if j >= n or masked[j] not in "{.?:+-*/":
                return i + 1
        i += 1
    return n


def find_header_end(masked, i, end, is_kotlin, generic_spans=None):
    """Scan a type header up to '{', ';', or (Kotlin) end of bodyless declaration."""
    while i < end:
        c = masked[i]
        if c in "{;}":
            return i
        if c == "(":
            i = match_balanced(masked, i, "(", ")")
            continue
        if c == "<":
            ni = skip_generic_angles(masked, i, end, generic_spans)
            i = ni if ni > i else i + 1
            continue
        if is_kotlin and c == "\n":
            prev = masked[:i].rstrip(" \t\r")
            nxt = skip_ws(masked, i + 1)
            if (not prev.endswith((",", ":", "(", "<", "where"))) and (nxt >= end or masked[nxt] != "{"):
                return i
        i += 1
    return end


def parse_file(rel_path, raw):
    is_kotlin = rel_path.endswith(".kt")
    masked = mask_code(raw, is_kotlin=is_kotlin)
    offsets = build_line_offsets(raw)
    generic_spans = build_generic_spans(masked)
    pkg_m = PACKAGE_RE.search(masked)
    pkg = pkg_m.group(1) if pkg_m else ""
    imports = [m.group(2) for m in IMPORT_RE.finditer(masked)]
    decls = []
    n = len(masked)
    i = 0
    depth = 0
    type_stack = []
    mod_set = KT_MODS if is_kotlin else JAVA_MODS
    type_kws = TYPE_KEYWORDS_KT if is_kotlin else TYPE_KEYWORDS_JAVA

    while i < n:
        i = skip_ws(masked, i)
        if i >= n:
            break
        if masked[i] == ";":
            if type_stack and not type_stack[-1].get("enum_constants_done", True):
                type_stack[-1]["enum_constants_done"] = True
            i += 1
            continue
        if masked[i] == "," and type_stack and not type_stack[-1].get("enum_constants_done", True):
            i += 1
            continue
        if masked[i] == "}":
            depth = max(0, depth - 1)
            while type_stack and depth < type_stack[-1]["body_depth"]:
                type_stack.pop()
            i += 1
            continue
        if masked[i] == "{":
            i = match_balanced(masked, i, "{", "}")
            continue
        anns, j = parse_leading_annotations(masked, raw, offsets, i, n)
        if j >= n:
            break
        tok, tok_start, tok_end = read_token(masked, j, n)
        if tok in ("package", "import"):
            if is_kotlin:
                nl = masked.find("\n", tok_end)
                semi = masked.find(";", tok_end)
                stops = [x + 1 for x in (nl, semi) if x >= 0]
                i = min(stops) if stops else n
            else:
                semi = masked.find(";", tok_end)
                i = (semi + 1) if semi >= 0 else n
            continue
        mods = []
        cur = j
        while True:
            t, ts, te = read_token(masked, cur, n)
            if t in mod_set:
                mods.append(t)
                cur = te
            else:
                break
        kw, kw_start, kw_end = read_token(masked, cur, n)
        owner = type_stack[-1] if type_stack else None
        owner_q = owner["qualified_name"] if owner else pkg
        owner_anns = owner["annotations"] if owner else []

        if not is_kotlin and owner is not None and owner["role"] == "enum" and not owner.get("enum_constants_done", True):
            if kw and not mods:
                scan = skip_ws(masked, kw_end)
                sig_end = kw_end
                if scan < n and masked[scan] == "(":
                    after_p = match_balanced(masked, scan, "(", ")")
                    sig_end = after_p
                    scan = skip_ws(masked, after_p)
                if scan < n and masked[scan] == "{":
                    scan = skip_ws(masked, match_balanced(masked, scan, "{", "}"))
                qname = f"{owner_q}.{kw}" if owner_q else kw
                decls.append({
                    "file": rel_path, "line": line_of(offsets, kw_start), "package": pkg,
                    "name": kw, "qualified_name": qname, "role": "constant",
                    "modifiers": ["public", "static", "final"], "signature": clean_sig(raw[j:sig_end]),
                    "annotations": anns, "owner": owner["name"], "owner_annotations": owner_anns,
                })
                if scan < n and masked[scan] == ",":
                    i = scan + 1
                elif scan < n and masked[scan] == ";":
                    owner["enum_constants_done"] = True
                    i = scan + 1
                else:
                    i = scan if scan > i else i + 1
                continue

        if is_kotlin and kw == "fun":
            peek, peek_start, peek_end = read_token(masked, kw_end, n)
            if peek == "interface" and (skip_ws(masked, peek_end) >= n or masked[skip_ws(masked, peek_end)] != "("):
                mods.append("fun")
                kw, kw_start, kw_end = peek, peek_start, peek_end

        if kw in type_kws:
            name, name_start, name_end = read_token(masked, kw_end, n)
            if not name and is_kotlin and kw == "object" and "companion" in mods:
                name, name_start, name_end = "Companion", kw_start, kw_end
            if name:
                role = kw
                if kw == "@interface":
                    role = "interface"
                elif is_kotlin and kw == "class" and "enum" in mods:
                    role = "enum"
                elif is_kotlin and kw == "class" and "annotation" in mods:
                    role = "interface"
                qname = f"{owner_q}.{name}" if owner_q else name
                hend = find_header_end(masked, name_end, n, is_kotlin, generic_spans)
                sig = clean_sig(raw[j:hend])
                entry = {
                    "file": rel_path, "line": line_of(offsets, kw_start), "package": pkg,
                    "name": name, "qualified_name": qname, "role": role,
                    "modifiers": mods, "signature": sig, "annotations": anns,
                    "owner": owner["name"] if owner else "", "owner_annotations": owner_anns,
                }
                decls.append(entry)
                if hend < n and masked[hend] == "{":
                    depth += 1
                    type_stack.append({
                        "name": name, "qualified_name": qname, "role": role,
                        "body_depth": depth, "annotations": anns,
                        "enum_constants_done": (is_kotlin or role != "enum"),
                    })
                    i = hend + 1
                else:
                    i = hend + 1 if hend < n and masked[hend] == ";" else hend
                continue

        if is_kotlin and kw == "fun":
            p = skip_ws(masked, kw_end)
            if p < n and masked[p] == "<":
                p = skip_ws(masked, skip_generic_angles(masked, p, n, generic_spans))
            if p < n and masked[p] == "(":
                p = skip_ws(masked, match_balanced(masked, p, "(", ")"))
                if p < n and masked[p] == "?":
                    p = skip_ws(masked, p + 1)
                if p < n and masked[p] == ".":
                    p = skip_ws(masked, p + 1)
            fn_name, fn_start, fn_end = read_token(masked, p, n)
            while fn_name:
                after = skip_ws(masked, fn_end)
                if after < n and masked[after] == "<":
                    after = skip_ws(masked, skip_generic_angles(masked, after, n, generic_spans))
                if after < n and masked[after] == "?":
                    after = skip_ws(masked, after + 1)
                if after < n and masked[after] == ".":
                    fn_name, fn_start, fn_end = read_token(masked, after + 1, n)
                else:
                    fn_end = after
                    break
            lp = skip_ws(masked, fn_end)
            if fn_name and lp < n and masked[lp] == "(":
                after_p = match_balanced(masked, lp, "(", ")")
                scan = after_p
                while scan < n and masked[scan] not in "{=;\n}":
                    scan += 1
                sig = clean_sig(raw[j:scan])
                qname = f"{owner_q}.{fn_name}" if owner_q else fn_name
                decls.append({
                    "file": rel_path, "line": line_of(offsets, fn_start), "package": pkg,
                    "name": fn_name, "qualified_name": qname, "role": "method",
                    "modifiers": mods, "signature": sig, "annotations": anns,
                    "owner": owner["name"] if owner else "", "owner_annotations": owner_anns,
                })
                if scan < n and masked[scan] == "{":
                    i = match_balanced(masked, scan, "{", "}")
                else:
                    i = skip_statement(masked, scan, n, True)
                continue

        if is_kotlin and kw == "val" and ("const" in mods or owner is None or owner["role"] == "object"):
            cname, cstart, cend = read_token(masked, kw_end, n)
            if cname and ("const" in mods or cname.isupper()):
                scan = cend
                while scan < n and masked[scan] not in ";\n}":
                    if masked[scan] == "(":
                        scan = match_balanced(masked, scan, "(", ")")
                        continue
                    scan += 1
                qname = f"{owner_q}.{cname}" if owner_q else cname
                decls.append({
                    "file": rel_path, "line": line_of(offsets, cstart), "package": pkg,
                    "name": cname, "qualified_name": qname, "role": "constant",
                    "modifiers": mods, "signature": clean_sig(raw[j:scan]), "annotations": anns,
                    "owner": owner["name"] if owner else "", "owner_annotations": owner_anns,
                })
                i = skip_statement(masked, cend, n, True)
                continue

        if not is_kotlin and owner is not None:
            parsed_next = _try_parse_java_member(
                masked, raw, offsets, rel_path, pkg, owner, owner_q, owner_anns, anns, mods, j, cur, n, decls, generic_spans
            )
            if parsed_next is not None:
                i = parsed_next
                continue

        nxt = skip_statement(masked, cur, n, is_kotlin)
        i = nxt if nxt > i else i + 1

    return {
        "file": rel_path, "package": pkg, "imports": imports,
        "decls": decls, "raw": raw, "masked": masked, "offsets": offsets,
    }


def _try_parse_java_member(masked, raw, offsets, rel_path, pkg, owner, owner_q, owner_anns, anns, mods, j, cur, n, decls,
                           generic_spans=None):
    p = skip_ws(masked, cur)
    if p < n and masked[p] == "<":
        p = skip_ws(masked, skip_generic_angles(masked, p, n, generic_spans))
    tokens = []
    scan = p
    while scan < n:
        c = masked[scan]
        if c in "({;=}":
            break
        if c == "<":
            ni = skip_generic_angles(masked, scan, n, generic_spans)
            scan = ni if ni > scan else scan + 1
            continue
        if c == "[":
            scan = match_balanced(masked, scan, "[", "]")
            continue
        if c == "@":
            _, next_scan = parse_leading_annotations(masked, raw, offsets, scan, n)
            scan = next_scan if next_scan > scan else scan + 1
            continue
        if c.isalpha() or c in "_$":
            t, ni = read_ident(masked, scan)
            tokens.append((t, scan, ni))
            scan = ni
            continue
        scan += 1
    if scan >= n:
        return None
    stop = masked[scan]
    if stop == "(" and tokens:
        mname, mstart, _ = tokens[-1]
        if mname in CONTROL_KEYWORDS:
            return None
        after_p = match_balanced(masked, scan, "(", ")")
        bpos = after_p
        while bpos < n and masked[bpos] not in "{;}":
            if masked[bpos] == "(":
                bpos = match_balanced(masked, bpos, "(", ")")
                continue
            bpos += 1
        if bpos >= n or masked[bpos] == "}":
            return None
        has_ret = len(tokens) >= 2 or mname != owner["name"]
        if has_ret:
            qname = f"{owner_q}.{mname}" if owner_q else mname
            decls.append({
                "file": rel_path, "line": line_of(offsets, mstart), "package": pkg,
                "name": mname, "qualified_name": qname, "role": "method",
                "modifiers": mods, "signature": clean_sig(raw[j:bpos]), "annotations": anns,
                "owner": owner["name"], "owner_annotations": owner_anns,
            })
        return match_balanced(masked, bpos, "{", "}") if masked[bpos] == "{" else bpos + 1
    if stop in ("=", ";") and tokens and (("static" in mods and "final" in mods) or owner["role"] == "interface"):
        cname, cstart, _ = tokens[-1]
        end_stmt = skip_statement(masked, scan, n, False)
        sig_end = end_stmt - 1 if end_stmt > j and masked[end_stmt - 1] == ";" else end_stmt
        qname = f"{owner_q}.{cname}" if owner_q else cname
        decls.append({
            "file": rel_path, "line": line_of(offsets, cstart), "package": pkg,
            "name": cname, "qualified_name": qname, "role": "constant",
            "modifiers": mods, "signature": clean_sig(raw[j:sig_end]), "annotations": anns,
            "owner": owner["name"], "owner_annotations": owner_anns,
        })
        return end_stmt
    return None


TYPE_ROLES = frozenset({"class", "interface", "record", "enum", "object"})
QUAL_REF_RE = re.compile(r"\b([a-z_][a-z0-9_]*(?:\.[a-z_][a-z0-9_]*)+)\.([A-Z][A-Za-z0-9_$]*)\b")


def infer_base_package(parsed_files, configured_base, pkg_filter):
    if pkg_filter:
        return pkg_filter
    if configured_base:
        return configured_base
    pkgs = sorted({pf["package"] for pf in parsed_files if pf["package"]})
    if not pkgs:
        return ""
    if len(pkgs) == 1:
        return pkgs[0]
    parts = [p.split(".") for p in pkgs]
    common = []
    for segs in zip(*parts):
        if len(set(segs)) == 1:
            common.append(segs[0])
        else:
            break
    return ".".join(common) if len(common) >= 2 else ""


def run_packages(parsed_files, configured_base, pkg_filter, max_items):
    prod_files = [pf for pf in parsed_files if not is_test_path(pf["file"])]
    base = infer_base_package(prod_files, configured_base, pkg_filter)
    known_pkgs = {pf["package"] for pf in prod_files if pf["package"]}
    by_pkg = {}
    for pf in prod_files:
        pkg = pf["package"]
        if not package_matches(pkg, pkg_filter):
            continue
        info = by_pkg.setdefault(pkg, {"package": pkg or "(default)", "types": [], "depends_on": set()})
        for d in pf["decls"]:
            if d["role"] in TYPE_ROLES:
                info["types"].append({
                    "name": d["name"],
                    "role": d["role"],
                    "location": f"{d['file']}:{d['line']}",
                })
        for imp in pf["imports"]:
            parts = imp.split(".")
            dep_pkg = ""
            if parts[-1] == "*":
                first_upper = next((idx for idx, seg in enumerate(parts[:-1]) if seg and seg[0].isupper()), len(parts) - 1)
                dep_pkg = ".".join(parts[:first_upper])
            else:
                first_upper = next((idx for idx, seg in enumerate(parts) if seg and seg[0].isupper()), -1)
                if first_upper > 0:
                    dep_pkg = ".".join(parts[:first_upper])
                else:
                    for k in range(len(parts) - 1, 0, -1):
                        cand = ".".join(parts[:k])
                        if cand in known_pkgs:
                            dep_pkg = cand
                            break
            if dep_pkg and dep_pkg != pkg and (not base or package_matches(dep_pkg, base)):
                info["depends_on"].add(dep_pkg)
        for m in QUAL_REF_RE.finditer(pf["masked"]):
            dep_pkg = m.group(1)
            if dep_pkg != pkg and (dep_pkg in known_pkgs or (base and package_matches(dep_pkg, base))):
                info["depends_on"].add(dep_pkg)
    rows = []
    for pkg in sorted(by_pkg):
        entry = by_pkg[pkg]
        entry["types"].sort(key=lambda t: (t["name"], t["location"]))
        entry["depends_on"] = sorted(entry["depends_on"])
        if entry["types"] or entry["depends_on"]:
            rows.append(entry)
    total = len(rows)
    shown = rows[:max_items]
    return {"mode": "packages", "base_package": base, "total": total, "shown": len(shown),
            "truncated": total > len(shown), "items": shown}


def run_symbol(parsed_files, query, pkg_filter, max_items):
    q_low = query.lower()
    matches = []
    for pf in parsed_files:
        if not package_matches(pf["package"], pkg_filter):
            continue
        for d in pf["decls"]:
            name_low = d["name"].lower()
            qname_low = d["qualified_name"].lower()
            owner_member = f"{d['owner']}.{d['name']}".lower() if d["owner"] else name_low
            if "." in q_low:
                exact = (qname_low == q_low) or (owner_member == q_low)
                sub = exact or (q_low in owner_member) or (q_low in qname_low)
            else:
                exact = name_low == q_low
                sub = exact or (q_low in name_low)
            if not sub:
                continue
            matches.append({
                "_rank": 0 if exact else 1,
                "file": d["file"],
                "line": d["line"],
                "location": f"{d['file']}:{d['line']}",
                "package": d["package"],
                "name": d["name"],
                "qualified_name": d["qualified_name"],
                "owner": d["owner"],
                "role": d["role"],
                "modifiers": d["modifiers"],
                "signature": d["signature"],
            })
    matches.sort(key=lambda m: (m["_rank"], m["file"], m["line"], m["name"]))
    for m in matches:
        del m["_rank"]
    total = len(matches)
    shown = matches[:max_items]
    return {"mode": "symbol", "query": query, "total": total, "shown": len(shown),
            "truncated": total > len(shown), "items": shown}


KT_TYPE_DECL_RE = re.compile(r"\b(?:class|interface|object)\b")


def kt_after_supertype_colon(before):
    """True when `before` ends inside a Kotlin type supertype list (`:` outside `(...)` and `<...>`)."""
    last = None
    for m in KT_TYPE_DECL_RE.finditer(before):
        last = m
    if last is None:
        return False
    pdepth = 0
    adepth = 0
    for ch in before[last.end():]:
        if ch == "(":
            pdepth += 1
        elif ch == ")":
            pdepth = max(0, pdepth - 1)
        elif ch == "<":
            adepth += 1
        elif ch == ">":
            adepth = max(0, adepth - 1)
        elif ch == ":" and pdepth == 0 and adepth == 0:
            return True
    return False


KT_FUN_DECL_BEFORE_RE = re.compile(r"\bfun\b[^(){}=]*$")
JAVA_NEW_BEFORE_RE = re.compile(r"\bnew\s*$")


def _is_declaration_site(masked, name_end, before, is_kotlin):
    """True when a bare `name(` ending at offset name_end declares a method/constructor instead of calling it."""
    if is_kotlin:
        return bool(KT_FUN_DECL_BEFORE_RE.search(before))
    if before.endswith((".", "::")) or JAVA_NEW_BEFORE_RE.search(before):
        return False
    p = skip_ws(masked, name_end)
    if p >= len(masked) or masked[p] != "(":
        return False
    q = skip_ws(masked, match_balanced(masked, p, "(", ")"))
    if masked.startswith("{", q):
        return True
    return masked.startswith("throws", q) and (q + 6 >= len(masked) or not (masked[q + 6].isalnum() or masked[q + 6] in "_$"))


def _name_only_match(name_pat, mline, line_start, masked, skip_first_bare, is_kotlin):
    """First call/method reference of the member name on a masked line that is not its declaration, as (match, kind)."""
    for nm in name_pat.finditer(mline):
        before = mline[:nm.start()].rstrip()
        after = mline[nm.end():].lstrip()
        if skip_first_bare and not before.endswith((".", "::")):
            # The first bare occurrence on a declaration line of the member is the declaration itself
            skip_first_bare = False
            continue
        if before.endswith("::"):
            kind = "method_ref"
        elif after.startswith("("):
            if _is_declaration_site(masked, line_start + nm.end(), before, is_kotlin):
                continue
            kind = "call"
        else:
            continue
        return nm, kind
    return None, None


def run_callers(parsed_files, symbol, pkg_filter, max_items):
    name_pat = None
    member = None
    if "." in symbol:
        segs = [p for p in symbol.split(".") if p]
        parts = [re.escape(p) for p in segs]
        pat = re.compile(r"(?<![A-Za-z0-9_$])" + r"\s*(?:\.|::)\s*".join(parts) + r"(?![A-Za-z0-9_$])")
        member = segs[-1]
        name_pat = re.compile(r"(?<![A-Za-z0-9_$])" + re.escape(member) + r"(?![A-Za-z0-9_$])")
    else:
        pat = re.compile(r"(?<![A-Za-z0-9_$])" + re.escape(symbol) + r"(?![A-Za-z0-9_$])")
    hits = []
    for pf in parsed_files:
        if not package_matches(pf["package"], pkg_filter):
            continue
        decl_lines = {
            d["line"] for d in pf["decls"]
            if d["name"] == symbol or d["qualified_name"] == symbol
            or (d["owner"] and f"{d['owner']}.{d['name']}" == symbol)
        }
        member_decl_lines = {d["line"] for d in pf["decls"] if d["name"] == member} if name_pat else set()
        is_kotlin = pf["file"].endswith(".kt")
        masked = pf["masked"]
        offsets = pf["offsets"]
        masked_lines = masked.split("\n")
        raw_lines = pf["raw"].split("\n")
        sset = source_set_of(pf["file"])
        for lineno, mline in enumerate(masked_lines, 1):
            stripped = mline.strip()
            m = pat.search(mline)
            qualified = True
            if m:
                if lineno in decl_lines:
                    # Skip the symbol's own declaration line unless it also appears a second time on that line
                    if not pat.search(mline, m.end()):
                        continue
                if stripped.startswith("package "):
                    continue
                after = mline[m.end():].lstrip()
                before = mline[:m.start()].rstrip()
                if stripped.startswith("import "):
                    kind = "import"
                elif re.search(r"\bimplements\b", before) or (
                    is_kotlin and kt_after_supertype_colon(before)
                ):
                    kind = "implements"
                elif re.search(r"\bextends\b", before):
                    kind = "extends"
                elif before.endswith("::") or after.startswith("::"):
                    kind = "method_ref"
                elif after.startswith("("):
                    kind = "call"
                else:
                    kind = "ref"
            elif name_pat is not None and not stripped.startswith(("package ", "import ")):
                m, kind = _name_only_match(name_pat, mline, offsets[lineno - 1], masked,
                                           lineno in member_decl_lines, is_kotlin)
                if not m:
                    continue
                qualified = False
            else:
                continue
            ctx = raw_lines[lineno - 1].rstrip("\r").strip() if lineno - 1 < len(raw_lines) else stripped
            hits.append({
                "file": pf["file"],
                "line": lineno,
                "location": f"{pf['file']}:{lineno}",
                "source_set": sset,
                "kind": kind,
                "context": ctx,
                "qualified": qualified,
            })
    # Literal (qualified) hits first so that --max-items never truncates them in favour of name-only hits
    hits.sort(key=lambda h: (not h["qualified"], h["file"], h["line"]))
    total = len(hits)
    shown = hits[:max_items]
    return {"mode": "callers", "symbol": symbol, "total": total, "shown": len(shown),
            "truncated": total > len(shown), "items": shown}


HTTP_METHOD_ANNS = {
    "GetMapping": "GET",
    "PostMapping": "POST",
    "PutMapping": "PUT",
    "DeleteMapping": "DELETE",
    "PatchMapping": "PATCH",
    "RequestMapping": "REQUEST",
}
CONTROLLER_ANNS = frozenset({"RestController", "Controller"})
LISTENER_ANNS = frozenset({"RabbitListener", "KafkaListener", "JmsListener"})
ENDPOINT_ORDER = {"http": 0, "listener": 1, "scheduler": 2, "transactional": 3, "config": 4}
FIRST_STR_RE = re.compile(r'"([^"]*)"')
LEAD_STR_RE = re.compile(r'\s*"([^"]*)"')
LEAD_REF_RE = re.compile(r'\s*([A-Za-z_$][\w$.]*)')
BARE_REF_RE = re.compile(r'^\s*(?:\{\s*)?([A-Za-z_$][\w$.]*)\s*(?:\})?\s*$')
NAMED_ARG_RE = re.compile(r'\s*([A-Za-z_$][\w$]*)\s*=(?!=)')
CONST_STR_RE = re.compile(r'\bString\s+([A-Za-z_$][\w$]*)\s*=\s*"([^"]*)"')


def _resolve_type_qname(type_ref, pkg, imports, known_qnames):
    ref = (type_ref or "").lstrip("@").strip()
    if not ref:
        return ""
    if "." in ref:
        if ref in known_qnames:
            return ref
        head, tail = ref.split(".", 1)
        resolved_head = _resolve_type_qname(head, pkg, imports, known_qnames)
        if resolved_head:
            cand = f"{resolved_head}.{tail}"
            if cand in known_qnames:
                return cand
    for imp in (imports or ()):
        if imp.endswith("." + ref) and imp in known_qnames:
            return imp
    same = f"{pkg}.{ref}" if pkg else ref
    if same in known_qnames:
        return same
    for imp in (imports or ()):
        if imp.endswith(".*"):
            cand = imp[:-2] + "." + ref
            if cand in known_qnames:
                return cand
    matches = [q for q in known_qnames if q.rsplit(".", 1)[-1] == ref]
    return matches[0] if len(matches) == 1 else ""


def _resolve_const_ref(ref, string_consts, owner_q="", pkg="", imports=(), known_types=frozenset()):
    parts = ref.split(".")
    if len(parts) >= 2:
        type_part = ".".join(parts[:-1])
        cname = parts[-1]
        if type_part in known_types and (type_part, cname) in string_consts:
            return string_consts[(type_part, cname)]
        rq = _resolve_type_qname(type_part, pkg, imports, known_types)
        if rq and (rq, cname) in string_consts:
            return string_consts[(rq, cname)]
        val = string_consts.get((parts[-2], cname))
        if val is not None:
            return val
    cname = parts[-1]
    if owner_q and (owner_q, cname) in string_consts:
        return string_consts[(owner_q, cname)]
    for imp in (imports or ()):
        if imp.endswith("." + cname):
            owner_imp = imp[: -(len(cname) + 1)]
            if (owner_imp, cname) in string_consts:
                return string_consts[(owner_imp, cname)]
        elif imp.endswith(".*"):
            owner_imp = imp[:-2]
            if (owner_imp, cname) in string_consts:
                return string_consts[(owner_imp, cname)]
    if owner_q:
        simple_owner = owner_q.rsplit(".", 1)[-1]
        val = string_consts.get((simple_owner, cname))
        if val is not None:
            return val
    return string_consts.get(("", cname), "")


def _split_top_level(masked, lo, hi):
    """Split masked[lo:hi] on commas outside (), [] and {}; return the (start, end) spans."""
    spans = []
    depth = 0
    s = lo
    for k in range(lo, hi):
        c = masked[k]
        if c in "([{":
            depth += 1
        elif c in ")]}":
            depth = max(0, depth - 1)
        elif c == "," and depth == 0:
            spans.append((s, k))
            s = k + 1
    spans.append((s, hi))
    return spans


def _value_elements(masked, raw, lo, hi):
    """Element spans of one annotation value: a `{a, b}` / Kotlin `[a, b]` array is expanded, a scalar is one element."""
    k = skip_ws(masked, lo)
    if k < hi and masked[k] in "{[":
        close = "}" if masked[k] == "{" else "]"
        end = min(match_balanced(masked, k, masked[k], close), hi)
        inner_hi = end - 1 if end > k + 1 and masked[end - 1] == close else end
        return [sp for sp in _split_top_level(masked, k + 1, inner_hi) if raw[sp[0]:sp[1]].strip()]
    return [(lo, hi)]


def _element_path(text, positional, resolve):
    """Literal or constant-resolved path of one value element, or None when it yields nothing."""
    if positional:
        m = FIRST_STR_RE.search(text)
        if m:
            return m.group(1)
        mr = BARE_REF_RE.match(text)
    else:
        m = LEAD_STR_RE.match(text)
        if m:
            return m.group(1)
        mr = LEAD_REF_RE.match(text)
    if mr and resolve is not None:
        return resolve(mr.group(1)) or None
    return None


def extract_mapping_paths(args_raw, string_consts=None, owner_q="", pkg="", imports=(), known_types=frozenset()):
    """All paths of a mapping annotation (`path=`/`value=` or the bare value; scalar, `{...}`, `[...]` or Kotlin
    vararg), in source order without duplicates; `[""]` when it declares none."""
    if not args_raw:
        return [""]
    masked = mask_code(args_raw)
    resolve = None
    if string_consts:
        def resolve(ref):
            return _resolve_const_ref(ref, string_consts, owner_q, pkg, imports, known_types)
    named = []
    positional = []
    for lo, hi in _split_top_level(masked, 0, len(masked)):
        na = NAMED_ARG_RE.match(masked, lo, hi)
        if na:
            if na.group(1) in ("path", "value"):
                named.append((na.end(), hi))
        elif args_raw[lo:hi].strip():
            positional.append((lo, hi))
    paths = []
    for lo, hi in (named or positional):
        for elo, ehi in _value_elements(masked, args_raw, lo, hi):
            p = _element_path(args_raw[elo:ehi], not named, resolve)
            if p is not None and p not in paths:
                paths.append(p)
    return paths or [""]


def join_http_paths(base_path, sub_path):
    if not base_path:
        return sub_path
    if not sub_path:
        return base_path
    return base_path.rstrip("/") + "/" + sub_path.lstrip("/")


def join_http_path_sets(base_paths, sub_paths):
    """Every base x sub path combination in source order, without duplicates."""
    out = []
    for b in base_paths:
        for s in sub_paths:
            p = join_http_paths(b, s)
            if p not in out:
                out.append(p)
    return out


def _collect_meta_controllers(parsed_files):
    string_consts = {}
    unambig_simple_owner = {}
    unambig_bare = {}
    known_types = set()

    def _record_const(owner_q, owner_simple, cname, cval):
        if owner_q:
            string_consts[(owner_q, cname)] = cval
            known_types.add(owner_q)
        if owner_simple:
            sk = (owner_simple, cname)
            unambig_simple_owner[sk] = None if sk in unambig_simple_owner and unambig_simple_owner[sk] != cval else cval
        unambig_bare[cname] = None if cname in unambig_bare and unambig_bare[cname] != cval else cval

    for pf in parsed_files:
        if is_test_path(pf["file"]):
            continue
        pkg = pf.get("package", "")
        raw_text = pf.get("raw", "")
        type_decls = [d for d in pf["decls"] if d["role"] in TYPE_ROLES]
        for td in type_decls:
            if td.get("qualified_name"):
                known_types.add(td["qualified_name"])
        primary_simple = type_decls[0]["name"] if type_decls else ""
        primary_q = type_decls[0]["qualified_name"] if type_decls else ""
        if raw_text:
            for m in CONST_STR_RE.finditer(raw_text):
                cname, cval = m.group(1), m.group(2)
                _record_const(primary_q, primary_simple, cname, cval)
        for d in pf["decls"]:
            if d["role"] in ("field", "constant") and d.get("signature"):
                m = re.search(r'=\s*"([^"]*)"', d["signature"])
                if m:
                    cval = m.group(1)
                    ow_simple = d.get("owner") or ""
                    dq = d.get("qualified_name") or ""
                    ow_q = dq[: -(len(d["name"]) + 1)] if dq.endswith("." + d["name"]) else (f"{pkg}.{ow_simple}" if pkg and ow_simple else ow_simple)
                    _record_const(ow_q, ow_simple, d["name"], cval)
    for sk, cval in unambig_simple_owner.items():
        if cval is not None and sk not in string_consts:
            string_consts[sk] = cval
    for cname, cval in unambig_bare.items():
        if cval is not None:
            string_consts[("", cname)] = cval

    meta_controllers = {}
    for pf in parsed_files:
        if is_test_path(pf["file"]):
            continue
        pkg = pf.get("package", "")
        imps = pf.get("imports", ())
        for d in pf["decls"]:
            if d["role"] in ("annotation", "interface") and (
                "@interface" in d.get("signature", "") or "annotation" in d.get("modifiers", ())
            ):
                has_ctrl = any(a["name"] in CONTROLLER_ANNS for a in d["annotations"])
                req = next((a for a in d["annotations"] if a["name"] == "RequestMapping"), None)
                if has_ctrl or req is not None:
                    dq = d.get("qualified_name") or (f"{pkg}.{d['name']}" if pkg else d["name"])
                    known_types.add(dq)
                    bpaths = extract_mapping_paths(req["args"], string_consts, dq, pkg, imps, known_types) if req else [""]
                    meta_controllers[dq] = (has_ctrl, bpaths)
    return string_consts, meta_controllers, known_types


def _resolve_meta_controller(ann, pkg, imports, meta_controllers):
    cand_ref = ann.get("full_name") or ann["name"]
    rq = _resolve_type_qname(cand_ref, pkg, imports, meta_controllers)
    return meta_controllers.get(rq) if rq else None


def _owner_base_paths(anns, owner_q, pkg, imports, string_consts, meta_controllers, known_types):
    req = next((a for a in anns if a["name"] == "RequestMapping"), None)
    if req is not None:
        return extract_mapping_paths(req["args"], string_consts, owner_q, pkg, imports, known_types)
    for a in anns:
        mc = _resolve_meta_controller(a, pkg, imports, meta_controllers)
        if mc is not None:
            return mc[1]
    return [""]


def run_endpoints(parsed_files, pkg_filter, max_items):
    string_consts, meta_controllers, known_types = _collect_meta_controllers(parsed_files)
    entries = []
    for pf in parsed_files:
        if is_test_path(pf["file"]) or not package_matches(pf["package"], pkg_filter):
            continue
        pkg = pf.get("package", "")
        imps = pf.get("imports", ())
        controllers = {}
        mapped_owners = set()
        for d in pf["decls"]:
            target = f"{d['owner']}.{d['name']}" if d["owner"] else d["name"]
            if d["role"] in TYPE_ROLES:
                dq = d.get("qualified_name") or (f"{pkg}.{d['name']}" if pkg else d["name"])
                ctrl_ann = next(
                    (a for a in d["annotations"]
                     if a["name"] in CONTROLLER_ANNS or (_resolve_meta_controller(a, pkg, imps, meta_controllers) or (False, ""))[0]),
                    None,
                )
                if ctrl_ann is not None:
                    controllers[d["name"]] = (d, ctrl_ann, _owner_base_paths(d["annotations"], dq, pkg, imps, string_consts, meta_controllers, known_types))
            base_paths = [""]
            ow_q = ""
            if d["role"] == "method":
                dq = d.get("qualified_name") or ""
                ow_q = dq[: -(len(d["name"]) + 1)] if dq.endswith("." + d["name"]) else (f"{pkg}.{d['owner']}" if pkg and d["owner"] else (d["owner"] or ""))
                base_paths = _owner_base_paths(d["owner_annotations"], ow_q, pkg, imps, string_consts, meta_controllers, known_types)
            for ann in d["annotations"]:
                aname = ann["name"]
                if d["role"] == "method" and aname in HTTP_METHOD_ANNS:
                    mapped_owners.add(d["owner"])
                    verb = HTTP_METHOD_ANNS[aname]
                    if aname == "RequestMapping":
                        mm = re.search(r"\bRequestMethod\.([A-Z]+)\b", ann["args"])
                        if mm:
                            verb = mm.group(1)
                    sub_paths = extract_mapping_paths(ann["args"], string_consts, ow_q, pkg, imps, known_types)
                    for path in join_http_path_sets(base_paths, sub_paths):
                        entries.append({
                            "category": "http", "annotation": aname, "http_method": verb, "path": path,
                            "target": target, "file": d["file"], "line": d["line"],
                            "location": f"{d['file']}:{d['line']}", "detail": ann["raw"],
                        })
                elif aname in LISTENER_ANNS:
                    entries.append({
                        "category": "listener", "annotation": aname,
                        "target": target, "file": d["file"], "line": d["line"],
                        "location": f"{d['file']}:{d['line']}", "detail": ann["raw"],
                    })
                elif aname == "Scheduled":
                    entries.append({
                        "category": "scheduler", "annotation": aname,
                        "target": target, "file": d["file"], "line": d["line"],
                        "location": f"{d['file']}:{d['line']}", "detail": ann["raw"],
                    })
                elif aname == "Transactional":
                    entries.append({
                        "category": "transactional", "annotation": aname,
                        "target": target, "file": d["file"], "line": d["line"],
                        "location": f"{d['file']}:{d['line']}", "detail": ann["raw"],
                    })
                elif aname == "ConfigurationProperties":
                    entries.append({
                        "category": "config", "annotation": aname,
                        "target": target, "file": d["file"], "line": d["line"],
                        "location": f"{d['file']}:{d['line']}", "detail": ann["raw"],
                    })
        for cname, (d, ctrl_ann, base_paths) in controllers.items():
            if cname not in mapped_owners:
                for base_path in base_paths:
                    entries.append({
                        "category": "http", "annotation": ctrl_ann["name"], "http_method": "CONTROLLER",
                        "path": base_path, "target": cname, "file": d["file"], "line": d["line"],
                        "location": f"{d['file']}:{d['line']}", "detail": ctrl_ann["raw"],
                    })
    entries.sort(key=lambda e: (ENDPOINT_ORDER[e["category"]], e["file"], e["line"], e["annotation"], e["target"]))
    total = len(entries)
    shown = entries[:max_items]
    return {"mode": "endpoints", "total": total, "shown": len(shown),
            "truncated": total > len(shown), "items": shown}


def format_text(result):
    mode = result["mode"]
    items = result["items"]
    if result["total"] == 0:
        return "0 matches"
    lines = []
    if mode == "packages":
        for pkg in items:
            types_s = ", ".join(f"{t['name']} [{t['role']}] ({t['location']})" for t in pkg["types"])
            deps_s = ", ".join(pkg["depends_on"]) if pkg["depends_on"] else "none"
            lines.append(f"{pkg['package']} | types: {types_s or 'none'} | deps: {deps_s}")
    elif mode == "symbol":
        for it in items:
            mods = " ".join(it["modifiers"]) if it["modifiers"] else "package-private"
            lines.append(f"{it['location']} [{it['role']}] {mods} | {it['signature']}")
    elif mode == "callers":
        for it in items:
            mark = "" if it.get("qualified", True) else " [name-only]"
            lines.append(f"{it['location']} [{it['source_set']}/{it['kind']}]{mark} {it['context']}")
    elif mode == "endpoints":
        for it in items:
            if it["category"] == "http":
                path_part = f" {it['path']}" if it.get("path") else ""
                lines.append(f"[http] {it['http_method']}{path_part} -> {it['target']} ({it['location']}) {it['detail']}")
            else:
                lines.append(f"[{it['category']}] {it['target']} ({it['location']}) {it['detail']}")
    if result["truncated"]:
        lines.append(f"truncated: shown {result['shown']} of {result['total']}")
    return "\n".join(lines)


def build_parser():
    ap = StrictParser(
        prog="symbol_map.py",
        description="Read-only Java/Kotlin symbol, caller, package and endpoint index.",
        allow_abbrev=False,
    )
    ap.add_argument("--repo", default=".", help="repository or project root directory (default: .)")
    ap.add_argument("--module", action="append", default=[], help="relative module subdirectory (repeatable)")
    ap.add_argument("--package", dest="package_prefix", default="", help="filter by package prefix")
    ap.add_argument("--symbol", default=None, help="find type, method or constant declarations matching query")
    ap.add_argument("--callers", default=None,
                    help="find references, calls, imports and implementations of symbol; for Type.member also calls "
                         "of member through any other receiver or none, marked [name-only] (JSON \"qualified\": false)")
    ap.add_argument("--endpoints", action="store_true",
                    help="list HTTP (one entry per mapped path), listener, scheduled, transactional and config points")
    ap.add_argument("--max-items", type=int, default=DEFAULT_MAX_ITEMS,
                    help=f"maximum items to print (1..{MAX_ITEMS_LIMIT}, default {DEFAULT_MAX_ITEMS})")
    ap.add_argument("--json", action="store_true", help="emit deterministic JSON with sorted keys")
    return ap


def emit_error(message, as_json):
    if as_json:
        print(json.dumps({"error": message, "exit_code": 2}, ensure_ascii=False, indent=2, sort_keys=True))
    print(f"symbol_map: {message}", file=sys.stderr)
    return 2


def main(argv=None):
    raw_argv = list(sys.argv[1:] if argv is None else argv)
    wants_json = "--json" in raw_argv
    ap = build_parser()
    try:
        opts = ap.parse_args(raw_argv)
        wants_json = bool(opts.json)
        if not opts.repo or "\x00" in opts.repo or not os.path.isdir(opts.repo):
            raise UsageError(f"--repo is not an existing directory: {opts.repo!r}")
        if "\x00" in (opts.package_prefix or ""):
            raise UsageError("invalid --package value containing NUL")
        if opts.max_items < 1 or opts.max_items > MAX_ITEMS_LIMIT:
            raise UsageError(f"--max-items must be between 1 and {MAX_ITEMS_LIMIT} (got {opts.max_items})")
        modes = [name for name, active in (
            ("--symbol", opts.symbol is not None),
            ("--callers", opts.callers is not None),
            ("--endpoints", opts.endpoints),
        ) if active]
        if len(modes) > 1:
            raise UsageError(f"specify at most one query mode (got {', '.join(modes)})")
        if opts.symbol is not None and (not opts.symbol.strip() or "\x00" in opts.symbol):
            raise UsageError("--symbol must be a non-empty query without NUL")
        if opts.callers is not None:
            sym = opts.callers.strip()
            if not sym or "\x00" in opts.callers or not CALLERS_IDENT_RE.fullmatch(sym) or not any(ch.isalnum() for ch in sym):
                raise UsageError(f"--callers must name a valid symbol identifier (got {opts.callers!r})")

        repo_real = os.path.realpath(opts.repo)
        mod_rels = []
        scan_roots = []
        seen_roots = set()
        for raw_mod in opts.module:
            rel, real = validate_module_dir(repo_real, raw_mod)
            if real not in seen_roots:
                seen_roots.add(real)
                mod_rels.append(rel)
                scan_roots.append(real)
        if not scan_roots:
            scan_roots = [repo_real]
    except UsageError as e:
        return emit_error(str(e), wants_json)

    pkg_filter = (opts.package_prefix or "").strip()
    sources = discover_sources(repo_real, scan_roots)
    parsed = []
    for rel_path, real_path in sources:
        txt = read_text_safe(real_path)
        if txt is not None:
            parsed.append(parse_file(rel_path, txt))

    if opts.symbol is not None:
        result = run_symbol(parsed, opts.symbol.strip(), pkg_filter, opts.max_items)
    elif opts.callers is not None:
        result = run_callers(parsed, opts.callers.strip(), pkg_filter, opts.max_items)
    elif opts.endpoints:
        result = run_endpoints(parsed, pkg_filter, opts.max_items)
    else:
        base_pkg = read_base_package(repo_real, mod_rels)
        result = run_packages(parsed, base_pkg, pkg_filter, opts.max_items)

    if opts.json:
        print(json.dumps(result, ensure_ascii=False, indent=2, sort_keys=True))
    else:
        print(format_text(result))
    return 0


if __name__ == "__main__":
    sys.exit(main())

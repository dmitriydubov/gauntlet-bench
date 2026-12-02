#!/usr/bin/env python3
"""Mechanical stream check of a headless Antigravity CLI card or reviewer run (gauntlet/subagents.md, 2.2 & 5.5–5.6).

  agy -p "$(cat card.task.md)" --sandbox --agent <card-agent> --mode accept-edits \
      --model "<Gemini 4 Carbon (High)>" --effort high --output-format stream-json \
      --print-timeout 60m --settings card.settings.json > card.ndjson 2> card.err
  python3 -I gauntlet/adapters/antigravity/agy_card_check.py card.ndjson [--out card.report.md]
  python3 -B gauntlet/tools/report_check.py --run --repo <worktree> card.report.md
  # external reviewer on a copy:
  python3 -I gauntlet/adapters/antigravity/agy_card_check.py --reviewer rev.ndjson [--out rev.report.md]
  python3 -B gauntlet/tools/report_check.py --reviewer --repo <worktree> rev.report.md

Step 1 (this script) checks facts of the agy stream-json run itself:
  - the stream parses cleanly (NDJSON lines, concatenated JSON objects or top-level JSON array from agy 1.5.19+);
  - a terminal `result` event is present, its status is not ERROR, `finished_reason` is normal (empty or STOP /
    END_TURN / NO_TOOL_CALL / COMPLETE / COMPLETED / SUCCESS), and `denied_actions` is empty (echoed `json_schema`
    objects in legacy streams are ignored);
  - the final Markdown report text from `result` is saved to `<name>.report.md` (or `--out <path>`);
  - every `- команда:` line of the report appears among the `run_command` tool calls recorded in this stream
    (catching fabricated runs without tool execution, antigravity-cli #1613).
Quotes, Section 3 report structure and read-only command replay are checked in Step 2 by `gauntlet/tools/report_check.py`.
Exit 0: stream check passed and `<name>.report.md` written. Exit 1: flags, listed. Exit 2: usage error.
"""
import json
import os
import re
import sys

NORMAL_FINISHED_REASONS = frozenset({"", "stop", "end_turn", "no_tool_call", "complete", "completed", "success"})
OUTPUT_KEY = re.compile(r"output|result|stdout|stderr|response|content", re.I)
FENCE = re.compile(r"^[ \t]{0,3}(`{3,}|~{3,})(.*)$")
CARD_HEADER = re.compile(r"^[ \t]{0,3}##\s*Карточка\b.*;\s*ревизия\b", re.I)
CARD_SECTIONS = (re.compile(r"(?m)^[ \t]{0,3}##\s*Итог\b"), re.compile(r"(?m)^[ \t]{0,3}##\s*Проверено\b"))
COMMAND_LINE = re.compile(r"^\s*[-*]\s+команда\s*:\s*(.*?)\s*$", re.I)
CODE_SPAN = re.compile(r"(`+)(.+?)(?<!`)\1(?!`)")
DECODER = json.JSONDecoder()


def squash(text):
    return re.sub(r"\s+", " ", text).strip()


def decode_concatenated(text, start_chars="{["):
    out = []
    i, n = 0, len(text)
    while i < n:
        while i < n and text[i].isspace():
            i += 1
        if i >= n or text[i] not in start_chars:
            break
        try:
            obj, i = DECODER.raw_decode(text, i)
        except ValueError:
            break
        out.append(obj)
    return out, i


def objects(path, flags):
    with open(path, encoding="utf-8", errors="replace") as f:
        text = f.read()
    if not text.strip():
        return []
    decoded, end = decode_concatenated(text)
    if decoded and not text[end:].strip():
        return decoded
    out = []
    for lineno, line in enumerate(text.splitlines(), 1):
        s = line.strip()
        if not s:
            continue
        items, l_end = decode_concatenated(s)
        if not items or s[l_end:].strip():
            flags.append(f"line {lineno}: truncated or invalid JSON event: {squash(s[l_end:] or s)[:120]!r}")
        out.extend(items)
    return out


def flatten_events(items):
    out = []
    for item in items:
        if isinstance(item, list):
            out.extend(flatten_events(item))
        else:
            out.append(item)
    return out


def collect_meta(node, found):
    if isinstance(node, dict):
        found.append(node)
        for key, value in node.items():
            if key == "json_schema":
                continue
            collect_meta(value, found)
    elif isinstance(node, list):
        for value in node:
            collect_meta(value, found)


def fenced_lines(lines):
    inside, fence = set(), None
    for n, line in enumerate(lines):
        m = FENCE.match(line[:-1] if line.endswith("\r") else line)
        if fence is None:
            if m and not (m.group(1)[0] == "`" and "`" in m.group(2)):
                fence = (m.group(1)[0], len(m.group(1)))
                inside.add(n)
            continue
        inside.add(n)
        if m and m.group(1)[0] == fence[0] and len(m.group(1)) >= fence[1] and not m.group(2).strip():
            fence = None
    return inside


def extract_markdown_report(raw_text):
    lines = raw_text.split("\n")
    fenced = fenced_lines(lines)
    blanked = "\n".join(" " * len(line) if i in fenced else line for i, line in enumerate(lines))
    header_re = re.compile(r"^[ \t]{0,3}##\s*Карточка\b", re.I)
    starts, offset = [], 0
    for line in blanked.split("\n"):
        bare = line[:-1] if line.endswith("\r") else line
        if header_re.match(bare):
            starts.append(offset + len(bare) - len(bare.lstrip(" \t")))
        offset += len(line) + 1
    if not starts:
        return raw_text.strip() + "\n", False
    chosen = starts[-1]
    return raw_text[chosen:].strip() + "\n", True


def default_report_path(run_path):
    for suffix in (".events.ndjson", ".events.jsonl", ".ndjson", ".jsonl", ".json"):
        if run_path.endswith(suffix) and len(run_path) > len(suffix):
            return run_path[:-len(suffix)] + ".report.md"
    base, _ = os.path.splitext(run_path)
    return (base or run_path) + ".report.md"


def parse_cli(argv):
    run_path, out_path, reviewer = None, None, False
    i = 0
    while i < len(argv):
        if argv[i] == "--reviewer":
            reviewer = True
            i += 1
        elif argv[i] == "--out":
            if i + 1 >= len(argv) or not argv[i + 1].strip():
                return None, None, False
            out_path = argv[i + 1]
            i += 2
        elif argv[i].startswith("-"):
            return None, None, False
        elif run_path is None:
            run_path = argv[i]
            i += 1
        else:
            i += 1      # optional legacy positional [<project>]
    if not run_path:
        return None, None, False
    return run_path, (out_path or default_report_path(run_path)), reviewer


def extract_run_commands(found):
    commands = []
    for d in found:
        state = d.get("state")
        if isinstance(state, str) and state.upper() != "DONE":
            continue
        if isinstance(d.get("status"), str) and d["status"].strip().upper() == "ERROR":
            continue
        candidates = []
        for key in ("tool_info", "toolCall", "tool_call"):
            if isinstance(d.get(key), dict):
                candidates.append(d[key])
        if isinstance(d.get("tool_calls"), list):
            candidates.extend(c for c in d["tool_calls"] if isinstance(c, dict))
        for call in candidates:
            if call.get("name") != "run_command" or call.get("error"):
                continue
            args = call.get("parameters") if "parameters" in call else call.get("args")
            if isinstance(args, str) and args.strip():
                try:
                    args = json.loads(args)
                except ValueError:
                    args = {}
            if not isinstance(args, dict):
                continue
            for arg_key in ("CommandLine", "command"):
                raw = args.get(arg_key)
                if isinstance(raw, str) and raw.strip():
                    val = raw.strip()
                    if len(val) >= 2 and val[0] == '"' and val[-1] == '"':
                        try:
                            unquoted = json.loads(val)
                            if isinstance(unquoted, str):
                                val = unquoted
                        except ValueError:
                            pass
                    commands.append(squash(val))
    return commands


def report_commands(report_text):
    lines = report_text.splitlines()
    fenced = fenced_lines(lines)
    extracted = []
    for lineno, line in enumerate(lines, 1):
        if (lineno - 1) in fenced:
            continue
        m = COMMAND_LINE.match(line)
        if not m:
            continue
        rest = m.group(1)
        span = CODE_SPAN.match(rest)
        if span:
            content = span.group(2)
            if len(span.group(1)) > 1 and content.startswith(" ") and content.endswith(" ") and content.strip():
                content = content[1:-1]
            cmd = squash(content)
        else:
            head = re.split(r"\(код\s+-?\d+\)|→|->", rest, maxsplit=1)[0]
            cmd = squash(head.strip("` "))
        extracted.append((lineno, cmd))
    return extracted


def command_was_run(cmd, ran_commands):
    if not cmd:
        return False
    seg = re.compile(r"(?:^|[;&|()\n]\s*)" + re.escape(cmd) + r"(?:$|\s*[;&|)#\n])")
    return any(cmd == ran or bool(seg.search(ran)) for ran in ran_commands)


def is_normal_finished_reason(value):
    if value is None or value is False:
        return True
    if not isinstance(value, str):
        return False
    return value.strip().lower() in NORMAL_FINISHED_REASONS


def result_payload(ev):
    if not isinstance(ev, dict):
        return None
    if ev.get("type") == "result":
        return ev
    if ev.get("event") == "result":
        inner = ev.get("result")
        return inner if isinstance(inner, dict) else ev
    return None


def main(argv):
    run_path, out_path, reviewer = parse_cli(argv)
    if not run_path:
        sys.stderr.write("usage: agy_card_check.py [--reviewer] <stream.ndjson> [--out <report.md>]\n")
        return 2
    found, flags = [], []
    events = flatten_events(objects(run_path, flags))
    for obj in events:
        collect_meta(obj, found)

    result_events = [r for r in (result_payload(ev) for ev in events) if r is not None]
    if not result_events:
        flags.append("no result event in the stream")

    statuses = [d["status"] for d in found if isinstance(d.get("status"), str) and d["status"].strip()]
    if statuses and statuses[-1].strip().upper() == "ERROR":
        flags.append(f"run status {statuses[-1]}")
    for ev in result_events:
        if isinstance(ev.get("status"), str) and ev["status"].strip().upper() == "ERROR":
            msg = f"result status {ev['status']}"
            if msg not in flags:
                flags.append(msg)
        if ev.get("error"):
            flags.append(f"result error: {squash(str(ev['error']))[:200]}")

    for d in found:
        for reason_key in ("finished_reason", "finish_reason", "terminationReason"):
            if reason_key in d and not is_normal_finished_reason(d[reason_key]):
                flags.append(f"{reason_key}: {d[reason_key]} (abnormal termination; the answer may be partial)")
        if d.get("denied_actions"):
            flags.append(f"denied_actions: {json.dumps(d['denied_actions'], ensure_ascii=False)[:300]}")

    if not result_events:
        return finish(flags)

    resp = result_events[-1].get("response")
    if not isinstance(resp, str) or not resp.strip():
        flags.append(f"result.response has no Markdown report text: {resp!r}")
        return finish(flags)

    if reviewer:
        report_text = resp.strip() + "\n"
        os.makedirs(os.path.dirname(out_path) or ".", exist_ok=True)
        with open(out_path, "w", encoding="utf-8", newline="\n") as out_f:
            out_f.write(report_text)
        print(f"saved report: {out_path}")
        print("stream check (--reviewer): result, finished_reason, denied_actions, non-empty response")
        return finish(flags)

    report_text, has_header = extract_markdown_report(resp)
    os.makedirs(os.path.dirname(out_path) or ".", exist_ok=True)
    with open(out_path, "w", encoding="utf-8", newline="\n") as out_f:
        out_f.write(report_text)
    print(f"saved report: {out_path}")

    if not has_header:
        flags.append("no Markdown card report header ('## Карточка ...') in result.response")
    else:
        rep_lines = report_text.splitlines()
        rep_fenced = fenced_lines(rep_lines)
        rep_blanked = "\n".join(" " * len(line) if i in rep_fenced else line for i, line in enumerate(rep_lines))
        first_line = rep_lines[0] if rep_lines else ""
        if not CARD_HEADER.match(first_line) or not all(p.search(rep_blanked) for p in CARD_SECTIONS):
            flags.append("incomplete or partial Markdown card report (missing '; ревизия' header or '## Итог' / '## Проверено')")

    claimed_cmds = report_commands(report_text)
    ran_cmds = extract_run_commands(found)
    if claimed_cmds and not ran_cmds:
        flags.append("report claims command evidence, but no run_command tool calls were found in the stream")
    for lineno, cmd in claimed_cmds:
        if not cmd:
            flags.append(f"line {lineno}: empty command in '- команда:' evidence")
        elif ran_cmds and not command_was_run(cmd, ran_cmds):
            flags.append(f"line {lineno}: command not among this run's run_command calls: {cmd!r}")

    print(f"stream check: {len(claimed_cmds)} command line(s) in report, {len(ran_cmds)} run_command call(s) in stream")
    return finish(flags)


def finish(flags):
    for flag in flags:
        print("FLAG " + flag)
    print("card check: " + ("nothing flagged" if not flags else f"{len(flags)} flag(s) - return the report or re-check"))
    return 1 if flags else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]) if len(sys.argv) >= 2 else 2)

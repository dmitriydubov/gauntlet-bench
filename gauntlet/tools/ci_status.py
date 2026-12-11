#!/usr/bin/env python3
"""Classifies CI checks on a pull request's head commit via `gh api`.

Usage:
    python3 gauntlet/tools/ci_status.py --pr <number> [--repo <owner/repo>]

Prints one line per check on the PR head commit and a final summary line:
    ci_status: passed | failed | not-started | pending

Exit codes distinguish all four outcomes (plus 2 for CLI/API errors):
    0  passed       all checks completed successfully (or skipped optional jobs)
    1  failed       at least one check failed for a real code/gate reason
    3  not-started  no check failed or pending, and at least one did not start
                    (Actions billing/spending limit/minutes or startup_failure)
    4  pending      no check failed, and checks are still running or not created yet
    2  error        invalid arguments, missing `gh`, or GitHub API failure
"""
import argparse
import json
import re
import shutil
import subprocess
import sys

EXIT_CODES = {"passed": 0, "failed": 1, "not-started": 3, "pending": 4}
PASS_CONCLUSIONS = frozenset({"success", "neutral", "skipped"})
FAIL_CONCLUSIONS = frozenset({"failure", "timed_out", "cancelled", "action_required", "stale"})
PENDING_STATUSES = frozenset({"queued", "in_progress", "waiting", "pending", "requested"})

# Matches GitHub Actions infrastructure messages that prevent a job from starting (zero steps executed),
# without matching test failures such as "AssertionError: expected approved, got spending limit exceeded".
NOT_STARTED_ANNOTATION_RE = re.compile(r"\bthe job was not started because\b", re.I)

KIT_STARTUP_HINT = (
    "startup_failure - GitHub restricts pull_request_target on public repositories by default; "
    "configure an Actions policy for .github/workflows/gauntlet-kit.yml (see gauntlet/INSTALL.md)"
)


class ApiError(RuntimeError):
    """Raised when `gh` cannot be invoked or returns a non-zero exit code / invalid JSON."""


def parse_json_stream(text):
    """Parses one or more concatenated JSON values (the format `gh api --paginate` emits)."""
    decoder = json.JSONDecoder()
    items = []
    idx = 0
    length = len(text)
    while idx < length:
        while idx < length and text[idx].isspace():
            idx += 1
        if idx >= length:
            break
        obj, end = decoder.raw_decode(text, idx)
        items.append(obj)
        idx = end
    return items


def run_gh(args):
    """Runs `gh` with the given arguments and returns UTF-8 stdout text, raising ApiError on failure."""
    if shutil.which("gh") is None:
        raise ApiError("gh CLI not found on PATH")
    proc = subprocess.run(["gh"] + list(args), stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    stdout = proc.stdout.decode("utf-8", "replace")
    stderr = proc.stderr.decode("utf-8", "replace")
    if proc.returncode != 0:
        detail = (stderr or stdout).strip()
        raise ApiError(f"gh {' '.join(args)} failed (exit {proc.returncode}): {detail}")
    return stdout


def gh_api_json(endpoint, paginate=False):
    """Calls `gh api` and returns a list of decoded JSON documents."""
    args = ["api"]
    if paginate:
        args.append("--paginate")
    args.append(endpoint)
    raw = run_gh(args)
    try:
        docs = parse_json_stream(raw)
    except ValueError as exc:
        raise ApiError(f"invalid JSON from gh api {endpoint}: {exc}")
    if not docs:
        raise ApiError(f"empty JSON response from gh api {endpoint}")
    return docs


def resolve_repo(explicit):
    """Returns `owner/repo` from --repo, `gh repo view`, or origin remote URL."""
    if explicit:
        if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", explicit):
            raise ApiError(f"invalid --repo '{explicit}' (expected owner/repo)")
        return explicit
    out = run_gh(["repo", "view", "--json", "nameWithOwner", "--jq", ".nameWithOwner"]).strip()
    if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", out):
        raise ApiError(f"could not determine owner/repo from gh repo view: {out!r}")
    return out


def collect_paged_list(docs, key):
    """Flattens a list field across paginated JSON objects (or bare JSON arrays)."""
    rows = []
    for doc in docs:
        if isinstance(doc, dict) and isinstance(doc.get(key), list):
            rows.extend(doc[key])
        elif isinstance(doc, list):
            rows.extend(doc)
    return rows


def latest_by_key(items, key_fn):
    """Keeps the item with the highest numeric id / run_attempt (or last occurrence) for each key."""
    best = {}
    for idx, item in enumerate(items):
        key = key_fn(item)
        item_id = item.get("id")
        attempt = item.get("run_attempt")
        rank = (
            int(item_id) if isinstance(item_id, int) else -1,
            int(attempt) if isinstance(attempt, int) else 0,
            idx,
        )
        if key not in best or rank > best[key][0]:
            best[key] = (rank, item)
    return [pair[1] for pair in best.values()]


def workflow_run_key(run):
    """Groups completed workflow runs by (workflow identity, event); runs across events are never collapsed."""
    wf = run.get("workflow_id") or run.get("path") or run.get("name") or str(run.get("id") or "")
    event = (run.get("event") or "").strip().lower()
    return (str(wf), event)


def select_workflow_runs(workflow_runs):
    """Keeps every active (non-completed) run and only the newest completed run per (workflow, event)."""
    active = []
    completed = []
    for run in workflow_runs:
        if (run.get("status") or "").lower() != "completed":
            active.append(run)
        else:
            completed.append(run)
    return active + latest_by_key(completed, workflow_run_key)


def workflow_runs_snapshot(workflow_runs):
    """Canonical comparable snapshot of workflow run states on a head commit."""
    return sorted(
        (
            str(run.get("id") if run.get("id") is not None else ""),
            str(run.get("run_attempt") if run.get("run_attempt") is not None else ""),
            str(run.get("check_suite_id") if run.get("check_suite_id") is not None else ""),
            (run.get("event") or "").strip().lower(),
            (run.get("status") or "").strip().lower(),
            (run.get("conclusion") or "").strip().lower(),
        )
        for run in workflow_runs
    )


def check_group_key(check):
    """Groups reruns of the same logical check by (app, check_suite, name)."""
    app = check.get("app") if isinstance(check.get("app"), dict) else {}
    app_key = app.get("slug") or app.get("id") or ""
    suite = check.get("check_suite") if isinstance(check.get("check_suite"), dict) else {}
    suite_id = suite.get("id")
    name = check.get("name") or str(check.get("id") or "")
    return (str(app_key), suite_id, name)


def is_kit_workflow(run):
    """True only when a workflow run's path is .github/workflows/gauntlet-kit.yml."""
    return (run.get("path") or "").strip() == ".github/workflows/gauntlet-kit.yml"


def is_actions_check(check):
    """True when check is from GitHub Actions (or app metadata is absent in minimal synthetic input)."""
    app = check.get("app")
    if not isinstance(app, dict):
        return True
    slug = (app.get("slug") or "").strip()
    return slug in ("", "github-actions")


def has_no_executed_steps(check, jobs_by_id):
    """True when Actions job metadata confirms 0 executed steps (or when job data was not passed to classify_entries)."""
    cid = check.get("id")
    if jobs_by_id is not None and cid in jobs_by_id:
        job = jobs_by_id[cid]
        if not isinstance(job, dict):
            return False
        steps = job.get("steps")
        return isinstance(steps, list) and len(steps) == 0
    if "steps" in check:
        steps = check.get("steps")
        return isinstance(steps, list) and len(steps) == 0
    return True


def infra_not_started_message(annotations, output):
    """Returns verbatim Actions infrastructure 'The job was not started because ...' message, else None."""
    for ann in annotations or ():
        path = (ann.get("path") or "").strip()
        msg = (ann.get("message") or "").strip()
        if path in ("", ".github") and msg and NOT_STARTED_ANNOTATION_RE.search(msg):
            return msg
    for field in ("summary", "title"):
        text = ((output or {}).get(field) or "").strip()
        if text and NOT_STARTED_ANNOTATION_RE.search(text):
            return text
    return None


def not_started_reason(check, annotations, output, jobs_by_id=None):
    """Returns verbatim Actions infrastructure not-started message only for zero-step GitHub Actions jobs."""
    if not is_actions_check(check) or not has_no_executed_steps(check, jobs_by_id):
        return None
    return infra_not_started_message(annotations, output)


def first_failure_detail(annotations, output):
    """Returns a concise failure annotation or output title for a failed check run."""
    for ann in annotations or ():
        msg = (ann.get("message") or "").strip()
        if msg:
            return msg
    for field in ("title", "summary"):
        text = ((output or {}).get(field) or "").strip()
        if text:
            return text.splitlines()[0].strip()
    return ""


def classify_entries(check_runs, workflow_runs, annotations_by_id, jobs_by_id=None, state_changed=False):
    """Classifies latest check runs and workflow runs into entries and aggregate verdict."""
    if state_changed:
        return [{"name": "workflow runs", "state": "pending", "detail": "состояние изменилось во время чтения"}], "pending"
    entries = []
    latest_checks = latest_by_key(check_runs, check_group_key)
    suite_ids_failed = set()
    suite_ids_not_started = set()
    for check in sorted(latest_checks, key=lambda c: (c.get("name") or "", c.get("id") or 0)):
        name = check.get("name") or "(unnamed check)"
        status = (check.get("status") or "").lower()
        conclusion = (check.get("conclusion") or "").lower()
        suite_id = (check.get("check_suite") or {}).get("id") if isinstance(check.get("check_suite"), dict) else None
        anns = annotations_by_id.get(check.get("id"), [])
        output = check.get("output") or {}
        if status != "completed":
            entries.append({"name": name, "state": "pending", "detail": status or "pending"})
        elif conclusion == "startup_failure":
            reason = not_started_reason(check, anns, output, jobs_by_id) or "startup_failure"
            entries.append({"name": name, "state": "not-started", "detail": reason})
            if suite_id is not None:
                suite_ids_not_started.add(suite_id)
        elif conclusion in PASS_CONCLUSIONS:
            entries.append({"name": name, "state": "passed", "detail": conclusion})
        else:
            reason = not_started_reason(check, anns, output, jobs_by_id)
            if reason is not None:
                entries.append({"name": name, "state": "not-started", "detail": reason})
                if suite_id is not None:
                    suite_ids_not_started.add(suite_id)
            else:
                detail = first_failure_detail(anns, output)
                entries.append({"name": name, "state": "failed", "detail": f"{conclusion}: {detail}" if detail else (conclusion or "failed")})
                if suite_id is not None:
                    suite_ids_failed.add(suite_id)

    selected_runs = select_workflow_runs(workflow_runs)
    for run in sorted(selected_runs, key=lambda r: (r.get("name") or "", r.get("event") or "", r.get("id") or 0)):
        name = run.get("name") or run.get("path") or "(unnamed workflow)"
        status = (run.get("status") or "").lower()
        conclusion = (run.get("conclusion") or "").lower()
        suite_id = run.get("check_suite_id")
        if status != "completed":
            entries.append({"name": name, "state": "pending", "detail": status or "pending"})
        elif conclusion == "startup_failure":
            covered = (suite_id in suite_ids_not_started) if suite_id is not None else any(
                e["name"] == name and e["state"] == "not-started" for e in entries
            )
            if not covered:
                detail = KIT_STARTUP_HINT if is_kit_workflow(run) else "startup_failure"
                entries.append({"name": name, "state": "not-started", "detail": detail})
        elif conclusion in FAIL_CONCLUSIONS and (
            suite_id is None or (suite_id not in suite_ids_failed and suite_id not in suite_ids_not_started)
        ):
            entries.append({"name": name, "state": "failed", "detail": conclusion})

    states = {e["state"] for e in entries}
    if not entries:
        verdict = "pending"
    elif "failed" in states:
        verdict = "failed"
    elif "pending" in states:
        verdict = "pending"
    elif "not-started" in states:
        verdict = "not-started"
    else:
        verdict = "passed"
    return entries, verdict


def fetch_pr_ci(repo, pr_number):
    """Fetches PR head SHA, workflow runs (before and after checks), check runs, annotations, and job step metadata."""
    pr_doc = gh_api_json(f"repos/{repo}/pulls/{pr_number}")[0]
    head_sha = ((pr_doc.get("head") or {}).get("sha") or "").strip()
    if not head_sha:
        raise ApiError(f"PR #{pr_number} in {repo} returned no head.sha")
    runs_before = collect_paged_list(gh_api_json(f"repos/{repo}/actions/runs?head_sha={head_sha}", paginate=True), "workflow_runs")
    check_docs = gh_api_json(f"repos/{repo}/commits/{head_sha}/check-runs", paginate=True)
    check_runs = collect_paged_list(check_docs, "check_runs")
    latest_checks = latest_by_key(check_runs, check_group_key)
    annotations_by_id = {}
    jobs_by_id = {}
    for check in latest_checks:
        cid = check.get("id")
        status = (check.get("status") or "").lower()
        conclusion = (check.get("conclusion") or "").lower()
        output = check.get("output") or {}
        count = output.get("annotations_count") or 0
        if cid is not None and status == "completed" and conclusion not in PASS_CONCLUSIONS:
            if count > 0:
                ann_docs = gh_api_json(f"repos/{repo}/check-runs/{cid}/annotations", paginate=True)
                annotations_by_id[cid] = collect_paged_list(ann_docs, "annotations")
            if is_actions_check(check) and infra_not_started_message(annotations_by_id.get(cid, []), output):
                jobs_by_id[cid] = gh_api_json(f"repos/{repo}/actions/jobs/{cid}")[0]
    runs_after = collect_paged_list(gh_api_json(f"repos/{repo}/actions/runs?head_sha={head_sha}", paginate=True), "workflow_runs")
    state_changed = workflow_runs_snapshot(runs_before) != workflow_runs_snapshot(runs_after)
    return head_sha, check_runs, runs_after, annotations_by_id, jobs_by_id, state_changed


def main(argv=None):
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(encoding="utf-8", errors="replace")
    ap = argparse.ArgumentParser(description="Classify CI checks on a PR head commit via gh api.")
    ap.add_argument("--pr", required=True, type=int, help="Pull request number.")
    ap.add_argument("--repo", help="GitHub repository in owner/repo form (default: current gh repo).")
    args = ap.parse_args(argv)
    if args.pr < 1:
        sys.stderr.write(f"ci_status: --pr must be a positive integer, got {args.pr}\n")
        return 2
    try:
        repo = resolve_repo(args.repo)
        head_sha, check_runs, workflow_runs, annotations_by_id, jobs_by_id, state_changed = fetch_pr_ci(repo, args.pr)
    except ApiError as exc:
        sys.stderr.write(f"ci_status: {exc}\n")
        return 2
    entries, verdict = classify_entries(check_runs, workflow_runs, annotations_by_id, jobs_by_id, state_changed=state_changed)
    print(f"PR #{args.pr} ({repo} @ {head_sha[:12]}):")
    if not entries:
        print("  (no checks or workflow runs reported yet)")
    for entry in entries:
        detail = f" ({entry['detail']})" if entry.get("detail") else ""
        print(f"  {entry['name']}: {entry['state']}{detail}")
    print(f"ci_status: {verdict}")
    return EXIT_CODES[verdict]


if __name__ == "__main__":
    sys.exit(main())

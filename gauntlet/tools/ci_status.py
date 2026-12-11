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
RUN_URL_RE = re.compile(r"/actions/runs/(\d+)(?:/|$)")
KIT_CHECK_BRANCH_RE = re.compile(r"^gauntlet kit unchanged \((.+)\)$")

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


def partition_workflow_runs(workflow_runs):
    """Splits runs into (selected_runs, superseded_run_ids).

    Keeps every active (non-completed) run and only the newest completed run per (workflow, event).
    Earlier completed runs replaced by a newer completed run on the same (workflow, event) are returned
    as superseded_run_ids so their stale job checks can be ignored before annotation fetches and aggregation.
    """
    active = []
    completed = []
    for run in workflow_runs:
        if (run.get("status") or "").lower() != "completed":
            active.append(run)
        else:
            completed.append(run)
    selected = active + latest_by_key(completed, workflow_run_key)
    selected_obj_ids = {id(r) for r in selected}
    selected_run_ids = {str(r.get("id")) for r in selected if r.get("id") is not None}
    superseded_ids = set()
    for run in completed:
        rid = run.get("id")
        if id(run) not in selected_obj_ids and rid is not None and str(rid) not in selected_run_ids:
            superseded_ids.add(str(rid))
    return selected, superseded_ids


def select_workflow_runs(workflow_runs):
    """Keeps every active (non-completed) run and only the newest completed run per (workflow, event)."""
    return partition_workflow_runs(workflow_runs)[0]


def check_workflow_run_id(check):
    """Extracts the Actions workflow run ID from a job check's details_url/html_url, or None for API checks."""
    for field in ("details_url", "html_url"):
        url = check.get(field)
        if isinstance(url, str) and url:
            match = RUN_URL_RE.search(url)
            if match:
                return match.group(1)
    return None


def filter_superseded_checks(check_runs, superseded_run_ids):
    """Drops job checks that belong to a superseded workflow run without dropping API-created checks."""
    if not superseded_run_ids:
        return list(check_runs)
    kept = []
    for check in check_runs:
        run_id = check_workflow_run_id(check)
        if run_id is not None and run_id in superseded_run_ids:
            continue
        kept.append(check)
    return kept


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


def is_gauntlet_workflow(run):
    """True when a workflow run belongs to .github/workflows/gauntlet.yml."""
    path = (run.get("path") or "").strip()
    if path:
        return path == ".github/workflows/gauntlet.yml"
    return (run.get("name") or "").strip() == "gauntlet"


def is_kit_workflow(run):
    """True only when a workflow run's path is .github/workflows/gauntlet-kit.yml."""
    return (run.get("path") or "").strip() == ".github/workflows/gauntlet-kit.yml"


def is_actions_check(check):
    """True when check is from GitHub Actions (or app metadata is absent in minimal synthetic input)."""
    app = check.get("app")
    if not isinstance(app, dict):
        return True
    return (app.get("slug") or "").strip() == "github-actions"


def kit_check_spec(base_ref=None, default_branch=None):
    """Returns (display_name, matcher_fn) for the required gauntlet-kit check on the PR's base branch."""
    if base_ref and default_branch:
        expected = "gauntlet kit unchanged" if base_ref == default_branch else f"gauntlet kit unchanged ({base_ref})"
        return expected, (lambda name, exp=expected: name == exp)
    if base_ref:
        if base_ref in ("main", "master"):
            return "gauntlet kit unchanged", (lambda name: name == "gauntlet kit unchanged")
        scoped = f"gauntlet kit unchanged ({base_ref})"
        return scoped, (lambda name, sc=scoped: name in (sc, "gauntlet kit unchanged"))
    return "gauntlet kit unchanged", (
        lambda name: name == "gauntlet kit unchanged" or bool(KIT_CHECK_BRANCH_RE.match(name))
    )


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


def classify_entries(
    check_runs,
    workflow_runs,
    annotations_by_id,
    jobs_by_id=None,
    state_changed=False,
    head_changed=False,
    mergeable=None,
    base_ref=None,
    default_branch=None,
):
    """Classifies latest check runs, workflow runs, and required kit checks into entries and verdict."""
    if head_changed:
        return [{"name": "pull request", "state": "pending", "detail": "голова PR изменилась во время чтения"}], "pending"
    if state_changed:
        return [{"name": "workflow runs", "state": "pending", "detail": "состояние изменилось во время чтения"}], "pending"

    selected_runs, superseded_run_ids = partition_workflow_runs(workflow_runs)
    active_checks = filter_superseded_checks(check_runs, superseded_run_ids)
    latest_checks = latest_by_key(active_checks, check_group_key)

    kit_display_name, kit_name_matches = kit_check_spec(base_ref=base_ref, default_branch=default_branch)
    required_specs = (
        ("gauntlet", lambda n: n == "gauntlet", is_gauntlet_workflow),
        (kit_display_name, kit_name_matches, is_kit_workflow),
    )

    entries = []
    suite_ids_failed = set()
    suite_ids_not_started = set()
    has_active_pending = False
    found_required = [False, False]

    if mergeable is False:
        entries.append(
            {
                "name": "merge conflict",
                "state": "failed",
                "detail": "конфликт с базовой веткой: проверки PR не запускаются",
            }
        )

    for check in sorted(latest_checks, key=lambda c: (c.get("name") or "", c.get("id") or 0)):
        name = check.get("name") or "(unnamed check)"
        status = (check.get("status") or "").lower()
        conclusion = (check.get("conclusion") or "").lower()
        suite_id = (check.get("check_suite") or {}).get("id") if isinstance(check.get("check_suite"), dict) else None
        anns = annotations_by_id.get(check.get("id"), [])
        output = check.get("output") or {}

        matched_req = False
        if is_actions_check(check):
            for idx, (_, name_matches, _) in enumerate(required_specs):
                if name_matches(name):
                    found_required[idx] = True
                    matched_req = True

        if status != "completed":
            entries.append({"name": name, "state": "pending", "detail": status or "pending"})
            has_active_pending = True
        elif conclusion == "startup_failure":
            reason = not_started_reason(check, anns, output, jobs_by_id) or "startup_failure"
            entries.append({"name": name, "state": "not-started", "detail": reason})
            if suite_id is not None:
                suite_ids_not_started.add(suite_id)
        elif conclusion in PASS_CONCLUSIONS:
            if matched_req and conclusion != "success":
                entries.append(
                    {
                        "name": name,
                        "state": "failed",
                        "detail": f"обязательная проверка {name} не выполнена ({conclusion})",
                    }
                )
                if suite_id is not None:
                    suite_ids_failed.add(suite_id)
            else:
                entries.append({"name": name, "state": "passed", "detail": conclusion})
        else:
            reason = not_started_reason(check, anns, output, jobs_by_id)
            if reason is not None:
                entries.append({"name": name, "state": "not-started", "detail": reason})
                if suite_id is not None:
                    suite_ids_not_started.add(suite_id)
            else:
                detail = first_failure_detail(anns, output)
                entries.append(
                    {
                        "name": name,
                        "state": "failed",
                        "detail": f"{conclusion}: {detail}" if detail else (conclusion or "failed"),
                    }
                )
                if suite_id is not None:
                    suite_ids_failed.add(suite_id)

    for run in sorted(selected_runs, key=lambda r: (r.get("name") or "", r.get("event") or "", r.get("id") or 0)):
        name = run.get("name") or run.get("path") or "(unnamed workflow)"
        status = (run.get("status") or "").lower()
        conclusion = (run.get("conclusion") or "").lower()
        suite_id = run.get("check_suite_id")
        if status != "completed":
            entries.append({"name": name, "state": "pending", "detail": status or "pending"})
            has_active_pending = True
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

    has_missing_pending = False
    for idx, (req_name, _, is_req_wf) in enumerate(required_specs):
        if found_required[idx]:
            continue
        req_runs = [r for r in selected_runs if is_req_wf(r)]
        if any((r.get("status") or "").lower() != "completed" for r in req_runs):
            if not any(e["name"] == req_name and e["state"] == "pending" for e in entries):
                entries.append({"name": req_name, "state": "pending", "detail": "обязательная проверка ещё не создана"})
            has_active_pending = True
        elif any(
            (r.get("conclusion") or "").lower() == "startup_failure"
            or (r.get("check_suite_id") is not None and r.get("check_suite_id") in suite_ids_not_started)
            for r in req_runs
        ):
            continue
        elif any(
            (r.get("conclusion") or "").lower() in FAIL_CONCLUSIONS
            or (r.get("check_suite_id") is not None and r.get("check_suite_id") in suite_ids_failed)
            for r in req_runs
        ):
            continue
        elif req_runs:
            entries.append(
                {
                    "name": req_name,
                    "state": "failed",
                    "detail": f"обязательная проверка {req_name} не создана",
                }
            )
        else:
            entries.append({"name": req_name, "state": "pending", "detail": "обязательная проверка ещё не создана"})
            has_missing_pending = True

    states = {e["state"] for e in entries}
    if not entries:
        verdict = "pending"
    elif "failed" in states:
        verdict = "failed"
    elif has_active_pending:
        verdict = "pending"
    elif "not-started" in states:
        verdict = "not-started"
    elif has_missing_pending:
        verdict = "pending"
    else:
        verdict = "passed"
    return entries, verdict


def fetch_pr_ci(repo, pr_number):
    """Fetches PR metadata (before and after checks), workflow runs, check runs, annotations, and job steps."""
    pr_before = gh_api_json(f"repos/{repo}/pulls/{pr_number}")[0]
    head_sha = ((pr_before.get("head") or {}).get("sha") or "").strip()
    if not head_sha:
        raise ApiError(f"PR #{pr_number} in {repo} returned no head.sha")
    runs_before = collect_paged_list(
        gh_api_json(f"repos/{repo}/actions/runs?head_sha={head_sha}", paginate=True), "workflow_runs"
    )
    _, superseded_before = partition_workflow_runs(runs_before)
    check_docs = gh_api_json(f"repos/{repo}/commits/{head_sha}/check-runs", paginate=True)
    check_runs = collect_paged_list(check_docs, "check_runs")
    active_checks = filter_superseded_checks(check_runs, superseded_before)
    latest_checks = latest_by_key(active_checks, check_group_key)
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
    runs_after = collect_paged_list(
        gh_api_json(f"repos/{repo}/actions/runs?head_sha={head_sha}", paginate=True), "workflow_runs"
    )
    pr_after = gh_api_json(f"repos/{repo}/pulls/{pr_number}")[0]
    head_sha_after = ((pr_after.get("head") or {}).get("sha") or "").strip()
    if not head_sha_after:
        raise ApiError(f"PR #{pr_number} in {repo} returned no head.sha on re-read")
    head_changed = head_sha_after != head_sha
    base_before = ((pr_before.get("base") or {}).get("ref") or "").strip() or None
    base_after_doc = pr_after.get("base") or pr_before.get("base") or {}
    base_ref = (base_after_doc.get("ref") or "").strip() or None
    base_changed = bool(base_before and base_ref and base_before != base_ref)
    state_changed = base_changed or workflow_runs_snapshot(runs_before) != workflow_runs_snapshot(runs_after)
    base_repo = base_after_doc.get("repo") if isinstance(base_after_doc.get("repo"), dict) else {}
    default_branch = (base_repo.get("default_branch") or "").strip() or None
    mergeable = pr_after.get("mergeable")
    if mergeable is None:
        mergeable = pr_before.get("mergeable")
    return {
        "head_sha": head_sha,
        "check_runs": check_runs,
        "workflow_runs": runs_after,
        "annotations_by_id": annotations_by_id,
        "jobs_by_id": jobs_by_id,
        "state_changed": state_changed,
        "head_changed": head_changed,
        "mergeable": mergeable,
        "base_ref": base_ref,
        "default_branch": default_branch,
    }


def main(argv=None):
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(encoding="utf-8", errors="surrogateescape")
    ap = argparse.ArgumentParser(description="Classify CI checks on a PR head commit via gh api.")
    ap.add_argument("--pr", required=True, type=int, help="Pull request number.")
    ap.add_argument("--repo", help="GitHub repository in owner/repo form (default: current gh repo).")
    args = ap.parse_args(argv)
    if args.pr < 1:
        sys.stderr.write(f"ci_status: --pr must be a positive integer, got {args.pr}\n")
        return 2
    try:
        repo = resolve_repo(args.repo)
        pr_ci = fetch_pr_ci(repo, args.pr)
    except ApiError as exc:
        sys.stderr.write(f"ci_status: {exc}\n")
        return 2
    entries, verdict = classify_entries(
        pr_ci["check_runs"],
        pr_ci["workflow_runs"],
        pr_ci["annotations_by_id"],
        pr_ci["jobs_by_id"],
        state_changed=pr_ci["state_changed"],
        head_changed=pr_ci["head_changed"],
        mergeable=pr_ci["mergeable"],
        base_ref=pr_ci["base_ref"],
        default_branch=pr_ci["default_branch"],
    )
    print(f"PR #{args.pr} ({repo} @ {pr_ci['head_sha'][:12]}):")
    if not entries:
        print("  (no checks or workflow runs reported yet)")
    for entry in entries:
        detail = f" ({entry['detail']})" if entry.get("detail") else ""
        print(f"  {entry['name']}: {entry['state']}{detail}")
    print(f"ci_status: {verdict}")
    return EXIT_CODES[verdict]


if __name__ == "__main__":
    sys.exit(main())

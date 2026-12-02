#!/usr/bin/env python3
"""Read-only environment resource probe and local parallelism advisor for Gauntlet gates.

Detects container cgroup v2/v1 CPU and memory limits, scheduler CPU affinity, OS memory (Linux /proc/meminfo, macOS
sysctl, Windows GlobalMemoryStatusEx), and Docker runtime limits (`docker info`), then computes conservative and safe
recommendations for `gherkin.shards` (`-Pgauntlet.gherkinShards`) and `pit.threads` (`-Pgauntlet.pitThreads`).

This script never writes to disk: the owner saves a profile explicitly by redirecting `--emit-properties` to
`${XDG_CONFIG_HOME:-~/.config}/gauntlet/host.properties` (machine-wide) or
`<git-common-dir>/gauntlet-hook/host.properties` (repository-wide across all `git worktree` checkouts).
"""
import argparse
import ctypes
import json
import math
import os
import re
import shlex
import stat
import subprocess
import sys
import urllib.parse

sys.dont_write_bytecode = True

GiB = float(1024 ** 3)
UNLIMITED_BYTES = 1 << 60
MAX_AUTO_SHARDS = 8
MAX_AUTO_PIT_THREADS = 12
PROPERTY_RE = re.compile(r"([^=:\s]+)\s*[=:]?\s*(.*)$")
HEAP_RE = re.compile(r"^\s*(\d+(?:\.\d+)?)\s*([kmgt]?)b?\s*$", re.I)

KEY_ALIASES = {
    "gauntlet.gherkinShards": "gherkin.shards",
    "gherkin.shards": "gherkin.shards",
    "gauntlet.pitThreads": "pit.threads",
    "pit.threads": "pit.threads",
    "gauntlet.gherkinMaxHeapSize": "gherkin.maxHeapSize",
    "gherkin.maxHeapSize": "gherkin.maxHeapSize",
}


def read_text(path):
    try:
        with open(path, encoding="utf-8", errors="replace") as f:
            return f.read()
    except OSError:
        return None


def parse_properties(text):
    props = {}
    if not text:
        return props
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line[0] in "#!":
            continue
        m = PROPERTY_RE.match(line)
        if m:
            props[m.group(1)] = m.group(2).strip()
    return props


def is_ci(env=None):
    e = os.environ if env is None else env
    return e.get("CI", "").lower() == "true" or e.get("GITHUB_ACTIONS", "").lower() == "true"


def find_git_common_dir(start_dir="."):
    """Resolve <git-common-dir> via filesystem layout (.git dir or worktree gitdir file + commondir) without spawning git."""
    cur = os.path.abspath(start_dir or ".")
    while True:
        dot_git = os.path.join(cur, ".git")
        if os.path.isdir(dot_git):
            common = _resolve_commondir(dot_git)
            return os.path.realpath(common)
        if os.path.isfile(dot_git):
            txt = read_text(dot_git) or ""
            for line in txt.splitlines():
                if line.startswith("gitdir:"):
                    raw_gitdir = line[len("gitdir:"):].strip()
                    gitdir = raw_gitdir if os.path.isabs(raw_gitdir) else os.path.normpath(os.path.join(cur, raw_gitdir))
                    if os.path.isdir(gitdir):
                        return os.path.realpath(_resolve_commondir(gitdir))
        parent = os.path.dirname(cur)
        if parent == cur:
            return None
        cur = parent


def _resolve_commondir(gitdir):
    cd_file = os.path.join(gitdir, "commondir")
    if os.path.isfile(cd_file):
        rel = (read_text(cd_file) or "").strip()
        if rel:
            target = rel if os.path.isabs(rel) else os.path.normpath(os.path.join(gitdir, rel))
            if os.path.isdir(target):
                return target
    return gitdir


def user_host_properties_path(env=None):
    e = os.environ if env is None else env
    xdg = (e.get("XDG_CONFIG_HOME") or "").strip()
    if xdg:
        base = os.path.expanduser(xdg)
    else:
        home = (e.get("HOME") or e.get("USERPROFILE") or "").strip()
        base = os.path.join(home or os.path.expanduser("~"), ".config")
    return os.path.join(base, "gauntlet", "host.properties")


def repo_host_properties_path(project_dir="."):
    common = find_git_common_dir(project_dir)
    return os.path.join(common, "gauntlet-hook", "host.properties") if common else None


def _normalize_host_keys_with_raw(raw_props, file_label=""):
    """Normalize aliases deterministically: aliases (`gauntlet.*`) first, canonical keys (`pit.threads`, etc.) second,
    matching gauntlet.gradle's sorted Properties loading regardless of file line order or JVM hash order."""
    out, raw_keys, conflicts = {}, {}, []
    seen = {}
    sorted_items = sorted(
        raw_props.items(),
        key=lambda kv: (0 if (kv[0] in KEY_ALIASES and KEY_ALIASES[kv[0]] != kv[0]) else 1, kv[0]),
    )
    for k, v in sorted_items:
        if v == "":
            continue
        canon = KEY_ALIASES.get(k, k)
        if canon in seen and seen[canon][1] != v:
            prev_k, prev_v = seen[canon]
            conflicts.append(
                f"Conflicting keys {prev_k}='{prev_v}' and {k}='{v}' in {file_label or 'host.properties'}; "
                f"using canonical {k}='{v}'."
            )
        seen[canon] = (k, v)
        out[canon] = v
        raw_keys[canon] = k
    return out, raw_keys, conflicts


def _read_target_profile_strict(path, reject_symlink=True):
    """Read an existing host.properties for --target-layer: only FileNotFoundError means 'create new'; symlinks (when
    reject_symlink=True) and any other OSError print a diagnostic to stderr and fail closed before replacing the file."""
    if not path:
        sys.stderr.write("gauntlet: host_sizing: cannot resolve <git-common-dir> for --target-layer repo\n")
        return False, None
    if reject_symlink and os.path.islink(path):
        real_p = os.path.realpath(path)
        sys.stderr.write(
            f"gauntlet: host_sizing: refusing to replace symlink '{path}' (points to '{real_p}'); "
            f"update the target file directly.\n"
        )
        return False, None
    try:
        with open(path, encoding="utf-8", errors="replace") as f:
            return True, f.read()
    except FileNotFoundError:
        return True, None
    except OSError as exc:
        sys.stderr.write(f"gauntlet: host_sizing: cannot read existing profile '{path}': {exc}\n")
        return False, None


def load_host_properties_details(project_dir=".", env=None, layers=("user", "repo"), ignore_ci=False):
    """Return (merged_dict, source_by_key, file_by_key, raw_key_by_key, conflicts) outside CI; empty in CI."""
    if not ignore_ci and is_ci(env):
        return {}, {}, {}, {}, []
    merged, sources, files, raw_keys, conflicts = {}, {}, {}, {}, []
    if "user" in layers:
        u_path = user_host_properties_path(env)
        try:
            with open(u_path, encoding="utf-8", errors="replace") as f:
                u_txt = f.read()
        except FileNotFoundError:
            u_txt = None
        except OSError as exc:
            u_txt = None
            conflicts.append(f"Cannot read {u_path}: {exc}")
        if u_txt:
            norm, rkeys, c_list = _normalize_host_keys_with_raw(parse_properties(u_txt), u_path)
            conflicts.extend(c_list)
            for k, v in norm.items():
                merged[k] = v
                sources[k] = "user host.properties"
                files[k] = u_path
                raw_keys[k] = rkeys[k]
    if "repo" in layers:
        r_path = repo_host_properties_path(project_dir)
        r_txt = None
        if r_path:
            try:
                with open(r_path, encoding="utf-8", errors="replace") as f:
                    r_txt = f.read()
            except FileNotFoundError:
                r_txt = None
            except OSError as exc:
                r_txt = None
                conflicts.append(f"Cannot read {r_path}: {exc}")
        if r_txt:
            norm, rkeys, c_list = _normalize_host_keys_with_raw(parse_properties(r_txt), r_path)
            conflicts.extend(c_list)
            for k, v in norm.items():
                merged[k] = v
                sources[k] = "repo host.properties"
                files[k] = r_path
                raw_keys[k] = rkeys[k]
    return merged, sources, files, raw_keys, conflicts


def load_host_properties_layers(project_dir=".", env=None):
    """Return (merged_dict, source_by_key) outside CI; ({}, {}) when CI=true or GITHUB_ACTIONS=true."""
    merged, sources, _, _, _ = load_host_properties_details(project_dir, env)
    return merged, sources


def load_host_properties(project_dir=".", env=None):
    return load_host_properties_details(project_dir, env)[0]


def load_project_properties_details(project_dir=".", module=""):
    root = project_dir
    cur = os.path.abspath(project_dir or ".")
    while True:
        if os.path.isfile(os.path.join(cur, "gauntlet", "config", "gauntlet.properties")):
            root = cur
            break
        parent = os.path.dirname(cur)
        if parent == cur:
            break
        cur = parent
    common_path = os.path.join(root, "gauntlet", "config", "gauntlet.properties")
    props, files = {}, {}
    for k, v in parse_properties(read_text(common_path) or "").items():
        props[k] = v
        files[k] = common_path
    mod = module.strip("/") if module else ""
    if not mod and os.path.abspath(project_dir) != os.path.abspath(root):
        try:
            rel = os.path.relpath(os.path.abspath(project_dir), os.path.abspath(root)).replace(os.sep, "/").strip("/")
        except ValueError:
            rel = ".."
        if not rel.startswith(".."):
            mod = rel
    if mod and mod != ".":
        overlay_path = os.path.join(root, "gauntlet", "config", mod, "gauntlet.properties")
        for k, v in parse_properties(read_text(overlay_path) or "").items():
            props[k] = v
            files[k] = overlay_path
    return props, files


def load_project_properties(project_dir=".", module=""):
    return load_project_properties_details(project_dir, module)[0]


def parse_heap_gib(raw, default_gib=2.0):
    if not raw:
        return default_gib
    m = HEAP_RE.match(str(raw))
    if not m:
        return default_gib
    val = float(m.group(1))
    unit = m.group(2).lower()
    factors = {"": 1.0 / GiB, "k": 1024.0 / GiB, "m": (1024.0 ** 2) / GiB, "g": 1.0, "t": 1024.0}
    gib = val * factors.get(unit, 1.0)
    return gib if gib > 0 else default_gib


def _ancestor_dirs(root, rel_subpath):
    rel = (rel_subpath or "").strip("/")
    dirs = []
    cur = os.path.normpath(os.path.join(root, rel)) if rel else os.path.normpath(root)
    root_norm = os.path.normpath(root)
    while True:
        dirs.append(cur)
        if cur == root_norm or not cur.startswith(root_norm):
            break
        parent = os.path.dirname(cur)
        if parent == cur:
            break
        cur = parent
    return dirs


def _probe_cgroups(self_cgroup_path="/proc/self/cgroup", cgroup_root="/sys/fs/cgroup"):
    cpu_quota = None
    mem_limit = None
    mem_current = None
    txt = read_text(self_cgroup_path)
    if txt is None or not os.path.isdir(cgroup_root):
        return None, None, None
    v2_rel = None
    v1_cpu_rel = None
    v1_mem_rel = None
    for line in txt.splitlines():
        parts = line.split(":", 2)
        if len(parts) != 3:
            continue
        _, controllers, rel = parts
        if controllers == "":
            v2_rel = rel
        else:
            cset = set(controllers.split(","))
            if "cpu" in cset:
                v1_cpu_rel = rel
            if "memory" in cset:
                v1_mem_rel = rel

    # 1. cgroup v2 hierarchy walk (leaf -> root so parent slice limits are honoured)
    if v2_rel is not None:
        for d in _ancestor_dirs(cgroup_root, v2_rel):
            raw_cpu = read_text(os.path.join(d, "cpu.max"))
            if raw_cpu:
                toks = raw_cpu.split()
                if len(toks) >= 2 and toks[0] != "max":
                    try:
                        q, p = int(toks[0]), int(toks[1])
                        if q > 0 and p > 0:
                            val = q / float(p)
                            cpu_quota = val if cpu_quota is None else min(cpu_quota, val)
                    except ValueError:
                        pass
            raw_mem = read_text(os.path.join(d, "memory.max"))
            if raw_mem:
                s = raw_mem.strip()
                if s != "max":
                    try:
                        lim = int(s)
                        if 0 < lim < UNLIMITED_BYTES and (mem_limit is None or lim < mem_limit):
                            mem_limit = lim
                            cur_s = (read_text(os.path.join(d, "memory.current")) or "").strip()
                            if cur_s.isdigit():
                                mem_current = int(cur_s)
                    except ValueError:
                        pass
            if mem_current is None:
                cur_s = (read_text(os.path.join(d, "memory.current")) or "").strip()
                if cur_s.isdigit():
                    mem_current = int(cur_s)

    # 2. cgroup v1 fallback when v2 yielded no bound
    if cpu_quota is None and v1_cpu_rel is not None:
        for base_name in ("cpu", "cpu,cpuacct"):
            base_dir = os.path.join(cgroup_root, base_name)
            if os.path.isdir(base_dir):
                for d in _ancestor_dirs(base_dir, v1_cpu_rel):
                    q_s = (read_text(os.path.join(d, "cpu.cfs_quota_us")) or "").strip()
                    p_s = (read_text(os.path.join(d, "cpu.cfs_period_us")) or "").strip()
                    try:
                        q, p = int(q_s), int(p_s)
                        if q > 0 and p > 0:
                            val = q / float(p)
                            cpu_quota = val if cpu_quota is None else min(cpu_quota, val)
                    except ValueError:
                        pass
                break

    if mem_limit is None and v1_mem_rel is not None:
        base_dir = os.path.join(cgroup_root, "memory")
        if os.path.isdir(base_dir):
            for d in _ancestor_dirs(base_dir, v1_mem_rel):
                lim_s = (read_text(os.path.join(d, "memory.limit_in_bytes")) or "").strip()
                try:
                    lim = int(lim_s)
                    if 0 < lim < UNLIMITED_BYTES and (mem_limit is None or lim < mem_limit):
                        mem_limit = lim
                        cur_s = (read_text(os.path.join(d, "memory.usage_in_bytes")) or "").strip()
                        if cur_s.isdigit():
                            mem_current = int(cur_s)
                except ValueError:
                    pass
    return cpu_quota, mem_limit, mem_current


def _parse_meminfo(path="/proc/meminfo"):
    txt = read_text(path)
    if not txt:
        return None, None
    total = avail = None
    for line in txt.splitlines():
        if line.startswith("MemTotal:"):
            parts = line.split()
            if len(parts) >= 2 and parts[1].isdigit():
                total = int(parts[1]) * 1024
        elif line.startswith("MemAvailable:"):
            parts = line.split()
            if len(parts) >= 2 and parts[1].isdigit():
                avail = int(parts[1]) * 1024
    return total, avail


def _sysctl_int(key):
    try:
        r = subprocess.run(["sysctl", "-n", key], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=3)
        s = r.stdout.strip()
        return int(s) if r.returncode == 0 and s.isdigit() else None
    except (OSError, subprocess.TimeoutExpired, ValueError):
        return None


def _windows_memory():
    if sys.platform != "win32":
        return None, None

    class MEMORYSTATUSEX(ctypes.Structure):
        _fields_ = [
            ("dwLength", ctypes.c_ulong),
            ("dwMemoryLoad", ctypes.c_ulong),
            ("ullTotalPhys", ctypes.c_ulonglong),
            ("ullAvailPhys", ctypes.c_ulonglong),
            ("ullTotalPageFile", ctypes.c_ulonglong),
            ("ullAvailPageFile", ctypes.c_ulonglong),
            ("ullTotalVirtual", ctypes.c_ulonglong),
            ("ullAvailVirtual", ctypes.c_ulonglong),
            ("ullAvailExtendedVirtual", ctypes.c_ulonglong),
        ]

    stat_ex = MEMORYSTATUSEX()
    stat_ex.dwLength = ctypes.sizeof(MEMORYSTATUSEX)
    try:
        if ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(stat_ex)):
            return int(stat_ex.ullTotalPhys), int(stat_ex.ullAvailPhys)
    except Exception:
        pass
    return None, None


def _is_remote_docker_endpoint(endpoint):
    ep = (endpoint or "").strip()
    if not ep:
        return False
    low = ep.lower()
    if low.startswith(("unix:", "npipe:", "fd:", "vsock:", "/", ".")):
        return False
    to_parse = ep if "://" in ep else f"tcp://{ep}"
    try:
        parsed = urllib.parse.urlparse(to_parse)
        host = (parsed.hostname or "").lower().strip("[]")
    except ValueError:
        return False
    if not host or host in ("localhost", "::1", "0:0:0:0:0:0:0:1") or host.startswith("127."):
        return False
    return True


def _active_docker_endpoint(env):
    explicit = (env.get("DOCKER_HOST") or "").strip()
    if explicit:
        return explicit
    try:
        r = subprocess.run(
            ["docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=2, env=env,
        )
        if r.returncode == 0:
            return r.stdout.strip()
    except (OSError, subprocess.TimeoutExpired):
        pass
    return ""


def probe_docker(env=None):
    """Read-only probe of an already running Docker daemon (`docker info` never starts dockerd, so GAUNTLET_DOCKER=off
    must not hide a running Docker VM whose memory constrains Testcontainers and host JVMs)."""
    e = dict(os.environ if env is None else env)
    shim_sock = e.get("GAUNTLET_DOCKER_SHIM_SOCK", "/tmp/docker-pause-shim.sock")
    if not e.get("DOCKER_HOST") and shim_sock:
        try:
            if stat.S_ISSOCK(os.stat(shim_sock).st_mode):
                e["DOCKER_HOST"] = f"unix://{shim_sock}"
        except OSError:
            pass
    try:
        r = subprocess.run(
            ["docker", "info", "--format", "{{.NCPU}}\t{{.MemTotal}}\t{{.CgroupDriver}}\t{{.OperatingSystem}}"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=5, env=e,
        )
        if r.returncode != 0:
            return {"available": False, "reason": f"docker info exited with {r.returncode}"}
        parts = r.stdout.strip().split("\t")
        if len(parts) >= 2 and parts[0].isdigit() and parts[1].isdigit():
            return {
                "available": True,
                "cpus": max(1, int(parts[0])),
                "mem_bytes": int(parts[1]),
                "cgroup_driver": parts[2].strip() if len(parts) > 2 else "",
                "os_name": parts[3].strip() if len(parts) > 3 else "",
                "endpoint": _active_docker_endpoint(e),
            }
        return {"available": False, "reason": "unrecognized docker info format"}
    except FileNotFoundError:
        return {"available": False, "reason": "docker binary not found"}
    except subprocess.TimeoutExpired:
        return {"available": False, "reason": "docker info timed out"}
    except OSError as exc:
        return {"available": False, "reason": str(exc)}


def probe_environment(platform_name=None, os_cpus=None, affinity_cpus="auto", proc_meminfo_path="/proc/meminfo",
                      proc_self_cgroup_path="/proc/self/cgroup", cgroup_root="/sys/fs/cgroup",
                      darwin_mem_bytes=None, win_mem_tuple=None, docker_probe="auto", env=None,
                      check_container_markers=False):
    e = os.environ if env is None else env
    plat = platform_name or sys.platform
    if os_cpus is None:
        os_cpus = (_sysctl_int("hw.logicalcpu") if plat == "darwin" else None) or os.cpu_count() or 1
    if affinity_cpus == "auto":
        try:
            affinity_cpus = len(os.sched_getaffinity(0)) if hasattr(os, "sched_getaffinity") else None
        except OSError:
            affinity_cpus = None

    cg_cpu = cg_mem = cg_mem_cur = None
    os_mem_total = os_mem_avail = None
    if plat.startswith("linux"):
        os_mem_total, os_mem_avail = _parse_meminfo(proc_meminfo_path)
        cg_cpu, cg_mem, cg_mem_cur = _probe_cgroups(proc_self_cgroup_path, cgroup_root)
        if os_mem_total and cg_mem and cg_mem >= os_mem_total:
            cg_mem = None
    elif plat == "darwin":
        os_mem_total = darwin_mem_bytes if darwin_mem_bytes is not None else _sysctl_int("hw.memsize")
    elif plat == "win32":
        os_mem_total, os_mem_avail = win_mem_tuple if win_mem_tuple is not None else _windows_memory()

    if not os_mem_total or os_mem_total <= 0:
        os_mem_total = int(4 * GiB)

    cpu_candidates = [("os_cpu", float(os_cpus))]
    if affinity_cpus is not None and affinity_cpus > 0:
        cpu_candidates.append(("cpu_affinity", float(affinity_cpus)))
    if cg_cpu is not None and cg_cpu > 0:
        cpu_candidates.append(("cgroup_cpu", float(cg_cpu)))
    cpu_source, min_cpu_float = min(cpu_candidates, key=lambda x: x[1])
    eff_cpus = max(1, int(math.floor(min_cpu_float + 1e-9)))

    eff_mem_bytes = min(os_mem_total, cg_mem) if cg_mem else os_mem_total
    mem_source = "cgroup_memory" if (cg_mem and cg_mem < os_mem_total * 0.98) else "host_memory"

    marker_container = bool(
        e.get("KUBERNETES_SERVICE_HOST")
        or (check_container_markers and (os.path.exists("/.dockerenv") or os.path.exists("/run/.containerenv")))
    )
    cgroup_constrained = (
        (cg_mem is not None and cg_mem < os_mem_total * 0.98)
        or (cg_cpu is not None and cg_cpu < float(os_cpus) - 0.05)
    )
    ci = is_ci(e)
    if cgroup_constrained or (marker_container and not ci):
        kind = "container"
    elif plat in ("darwin", "win32") or (not ci and bool(e.get("DISPLAY") or e.get("WAYLAND_DISPLAY")
                                                         or e.get("XDG_SESSION_TYPE", "").lower() in ("x11", "wayland"))):
        kind = "desktop"
    else:
        kind = "headless_vm"

    d_info = probe_docker(e) if docker_probe == "auto" else dict(docker_probe or {"available": False})
    endpoint = (d_info.get("endpoint") or e.get("DOCKER_HOST") or "").strip()
    if not d_info.get("available"):
        topology = "unavailable"
    elif _is_remote_docker_endpoint(endpoint):
        topology = "remote"
    elif plat in ("darwin", "win32") or (kind != "container" and d_info["mem_bytes"] < eff_mem_bytes * 0.90):
        topology = "separate_vm"
    else:
        topology = "unified"
    d_info["topology"] = topology
    d_info["endpoint"] = endpoint

    return {
        "platform": plat,
        "ci": ci,
        "host": {
            "kind": kind,
            "os_cpus": int(os_cpus),
            "affinity_cpus": int(affinity_cpus) if affinity_cpus is not None else None,
            "cgroup_cpu_quota": round(cg_cpu, 3) if cg_cpu is not None else None,
            "effective_cpus": eff_cpus,
            "cpu_source": cpu_source,
            "os_mem_gib": round(os_mem_total / GiB, 2),
            "os_mem_avail_gib": round(os_mem_avail / GiB, 2) if os_mem_avail is not None else None,
            "cgroup_mem_gib": round(cg_mem / GiB, 2) if cg_mem is not None else None,
            "cgroup_mem_current_gib": round(cg_mem_cur / GiB, 2) if cg_mem_cur is not None else None,
            "effective_mem_bytes": int(eff_mem_bytes),
            "effective_mem_gib": round(eff_mem_bytes / GiB, 2),
            "mem_source": mem_source,
        },
        "docker": {
            "available": bool(d_info.get("available")),
            "topology": topology,
            "endpoint": endpoint,
            "cpus": d_info.get("cpus"),
            "mem_bytes": d_info.get("mem_bytes"),
            "mem_gib": round(d_info["mem_bytes"] / GiB, 2) if d_info.get("mem_bytes") else None,
            "cgroup_driver": d_info.get("cgroup_driver", ""),
            "os_name": d_info.get("os_name", ""),
            "reason": d_info.get("reason", ""),
        },
    }


def _positive_int(raw):
    s = str(raw or "").strip()
    return int(s) if re.fullmatch(r"[1-9]\d*", s) else None


def recommend(probe, max_heap_str=None, project_props=None, host_props=None, host_sources=None, cli_overrides=None,
              project_files=None, host_files=None, host_raw_keys=None, host_conflicts=None):
    p_props = project_props or {}
    h_props = host_props or {}
    h_src = host_sources or {}
    cli = cli_overrides or {}
    p_files = project_files or {}
    h_files = host_files or {}
    h_keys = host_raw_keys or {}

    eff_heap_str = (
        cli.get("gherkin.maxHeapSize")
        or max_heap_str
        or h_props.get("gherkin.maxHeapSize")
        or p_props.get("gherkin.maxHeapSize")
        or "2g"
    )
    heap_gib = parse_heap_gib(eff_heap_str, 2.0)

    host = probe["host"]
    docker = probe["docker"]
    kind = host["kind"]
    c_host = host["effective_cpus"]
    m_eff_gib = host["effective_mem_bytes"] / GiB

    if kind == "container":
        os_reserve_gib = 0.75
    elif kind == "desktop":
        os_reserve_gib = max(4.0, 0.25 * (host["os_mem_gib"]))
    else:
        os_reserve_gib = max(1.5, 0.10 * m_eff_gib)

    warnings = list(host_conflicts or [])
    topology = docker["topology"]
    d_mem_gib = (docker["mem_bytes"] / GiB) if docker.get("mem_bytes") else None
    d_cpus = docker.get("cpus")
    docker_explicitly_off = docker.get("reason") == "skipped"
    docker_unmeasured = (not docker["available"]) and not docker_explicitly_off

    # 1. Gherkin shard limits (JVM + Testcontainers): physical memory ceiling may be 0, recommended safe count is >= 1
    shard_candidates = []
    if docker_unmeasured:
        # Hold Gherkin shards at conservative 1 until Docker is running and its VM/daemon budget can be measured.
        shard_candidates.append(("docker_unavailable", 1))
    c_host_label = "cgroup_cpu" if host["cpu_source"] == "cgroup_cpu" else "host_cpu"
    m_label = "cgroup_memory" if host["mem_source"] == "cgroup_memory" else "host_memory"
    shard_candidates.append((c_host_label, max(1, c_host // 2)))
    if docker["available"] and d_cpus:
        shard_candidates.append(("docker_cpu", max(1, int(d_cpus) // 2)))

    if topology == "separate_vm" and d_mem_gib is not None:
        host_jvm_budget = max(0.0, host["os_mem_gib"] - os_reserve_gib - d_mem_gib)
        raw_mem_host = max(0, int(math.floor((host_jvm_budget - 1.0) / (heap_gib + 0.5))))
        raw_mem_docker = max(0, int(math.floor((d_mem_gib - 1.5) / 2.0)))
        mem_cap_shards = min(raw_mem_host, raw_mem_docker)
        shard_candidates.append(("host_memory", max(1, raw_mem_host)))
        shard_candidates.append(("docker_memory", max(1, raw_mem_docker)))
        if raw_mem_docker < 1:
            warnings.append(
                f"Docker VM memory ({d_mem_gib:.1f} GiB) is tight even for 1 acceptance shard; consider >= 4 GiB."
            )
        if raw_mem_host < 1:
            warnings.append(
                f"Host memory after OS and Docker VM reserves ({host_jvm_budget:.1f} GiB) is tight even for 1 "
                f"acceptance shard with gherkin.maxHeapSize={eff_heap_str} (~{1.0 + heap_gib + 0.5:.1f} GiB peak)."
            )
    elif topology == "remote" and d_mem_gib is not None:
        # Remote Docker daemon (ssh://, tcp://): client RAM feeds local JVMs only; remote RAM feeds containers separately.
        host_jvm_budget = max(0.0, m_eff_gib - os_reserve_gib)
        raw_mem_host = max(0, int(math.floor((host_jvm_budget - 1.0) / (heap_gib + 0.5))))
        raw_mem_docker = max(0, int(math.floor((d_mem_gib - 1.5) / 2.0)))
        mem_cap_shards = min(raw_mem_host, raw_mem_docker)
        shard_candidates.append((m_label, max(1, raw_mem_host)))
        shard_candidates.append(("docker_memory", max(1, raw_mem_docker)))
        if raw_mem_docker < 1:
            warnings.append(
                f"Remote Docker memory ({d_mem_gib:.1f} GiB) is tight even for 1 acceptance shard; consider >= 4 GiB."
            )
        if raw_mem_host < 1:
            warnings.append(
                f"Client memory after OS reserve ({host_jvm_budget:.1f} GiB) is tight even for 1 "
                f"acceptance shard with gherkin.maxHeapSize={eff_heap_str} (~{1.0 + heap_gib + 0.5:.1f} GiB peak)."
            )
    else:
        pool_gib = min(m_eff_gib, d_mem_gib) if (topology == "unified" and d_mem_gib is not None) else m_eff_gib
        usable_gib = max(0.0, pool_gib - os_reserve_gib)
        host_jvm_budget = usable_gib
        per_shard_gib = heap_gib + (1.25 if docker["available"] else 0.5)
        raw_mem_shards = max(0, int(math.floor((usable_gib - 1.0) / per_shard_gib)))
        mem_cap_shards = raw_mem_shards
        shard_candidates.append((m_label, max(1, raw_mem_shards)))
        if raw_mem_shards < 1:
            warnings.append(
                f"Available memory ceiling ({pool_gib:.1f} GiB, usable {usable_gib:.1f} GiB) is tight for 1 shard "
                f"with gherkin.maxHeapSize={eff_heap_str} (~{1.0 + per_shard_gib:.1f} GiB peak)."
            )

    shard_candidates.append(("cap", MAX_AUTO_SHARDS))
    shard_bottleneck, s_safe = min(shard_candidates, key=lambda x: x[1])
    s_cons = max(1, s_safe // 2)

    # 2. PIT thread limits (host CPU + host JVM memory; physical ceiling may be 0, recommended safe count is >= 1)
    if kind == "desktop":
        t_cpu = max(1, min(MAX_AUTO_PIT_THREADS, int(math.floor(0.75 * c_host))))
    elif c_host <= 4:
        t_cpu = max(1, c_host)
    else:
        t_cpu = min(MAX_AUTO_PIT_THREADS, c_host - 2)
    raw_t_mem = max(0, int(math.floor((host_jvm_budget - 1.25) / 0.75)))
    mem_cap_pit = raw_t_mem
    m_pit_label = "cgroup_memory" if host["mem_source"] == "cgroup_memory" else "host_memory"
    pit_candidates = []
    if docker_unmeasured:
        # Hold PIT threads at conservative 1 until Docker VM/daemon memory reservation can be measured.
        pit_candidates.append(("docker_unavailable", 1))
    pit_candidates.extend([(c_host_label, t_cpu), (m_pit_label, max(1, raw_t_mem)), ("cap", MAX_AUTO_PIT_THREADS)])
    pit_bottleneck, t_safe = min(pit_candidates, key=lambda x: x[1])
    t_cons = max(1, t_safe // 2)

    if docker_unmeasured:
        warnings.append(
            f"Docker is unavailable ({docker.get('reason') or 'unknown'}); gherkin.shards and pit.threads "
            f"recommendations are held at 1 until Docker is running and measured (pass --no-docker for builds "
            f"without Testcontainers)."
        )

    # 3. Effective active values and sources: select winning layer before validation so invalid values are surfaced
    invalid = {}

    def resolve_effective(key, cli_key, default_val):
        if cli_key in cli or key in cli:
            used_key = cli_key if cli_key in cli else key
            raw = str(cli.get(used_key) or "").strip()
            src_label = "cli"
            src_file = f"-P{used_key}"
        elif str(h_props.get(key) or "").strip() != "":
            used_key = h_keys.get(key, key)
            raw = str(h_props.get(key)).strip()
            src_label = h_src.get(key, "host.properties")
            src_file = h_files.get(key, src_label)
        elif str(p_props.get(key) or "").strip() != "":
            used_key = key
            raw = str(p_props.get(key)).strip()
            src_label = "gauntlet.properties"
            src_file = p_files.get(key, "gauntlet/config/gauntlet.properties")
        else:
            return default_val, "default"

        parsed = _positive_int(raw)
        if parsed is not None:
            return parsed, src_label
        err = {
            "key": used_key,
            "value": raw,
            "source": src_label,
            "file": src_file,
        }
        invalid[key] = err
        warnings.append(
            f"Invalid {used_key}='{raw}' in {src_file} ({src_label}): must be a positive integer (>= 1); Gradle will fail."
        )
        return None, src_label

    eff_shards, shards_src = resolve_effective("gherkin.shards", "gauntlet.gherkinShards", 1)
    eff_pit, pit_src = resolve_effective("pit.threads", "gauntlet.pitThreads", 4)

    if eff_shards is not None and eff_shards > mem_cap_shards:
        warnings.append(
            f"Active gherkin.shards={eff_shards} ({shards_src}) exceeds safe memory ceiling ({mem_cap_shards} shard(s))."
        )
    pit_ceiling = min(t_safe, mem_cap_pit)
    if eff_pit is not None and eff_pit > pit_ceiling:
        warnings.append(
            f"Active pit.threads={eff_pit} ({pit_src}) exceeds environment ceiling ({pit_ceiling} thread(s) on {c_host} CPU / "
            f"{host['effective_mem_gib']:.1f} GiB)."
        )

    host_profile_set = bool(
        str(h_props.get("gherkin.shards") or "").strip()
        or str(h_props.get("pit.threads") or "").strip()
    )
    explicit_shards_set = shards_src in ("cli", "repo host.properties", "user host.properties", "gauntlet.properties")
    prompt_recommended = bool(
        not probe["ci"] and not docker_unmeasured and not host_profile_set and not explicit_shards_set and s_safe > 1
    )

    return {
        "ci": probe["ci"],
        "host": host,
        "docker": docker,
        "budgets": {
            "os_reserve_gib": round(os_reserve_gib, 2),
            "host_jvm_budget_gib": round(host_jvm_budget, 2),
            "gherkin_max_heap": eff_heap_str,
            "gherkin_max_heap_gib": round(heap_gib, 2),
            "memory_cap_gherkin_shards": mem_cap_shards,
            "memory_cap_pit_threads": mem_cap_pit,
        },
        "bottlenecks": {
            "gherkinShards": shard_bottleneck,
            "pitThreads": pit_bottleneck,
        },
        "recommendations": {
            "conservative": {"gherkinShards": s_cons, "pitThreads": t_cons},
            "safe": {"gherkinShards": s_safe, "pitThreads": t_safe},
        },
        "effective": {
            "gherkinShards": eff_shards,
            "gherkinShardsSource": shards_src,
            "pitThreads": eff_pit,
            "pitThreadsSource": pit_src,
            "hostProfileConfigured": host_profile_set,
            "invalid": invalid,
        },
        "prompt_recommended": prompt_recommended,
        "warnings": warnings,
    }


def ceiling_warnings(rec, requested_shards=None, requested_pit_threads=None):
    out = []
    budgets = rec["budgets"]
    mem_shards = budgets["memory_cap_gherkin_shards"]
    mem_pit = budgets["memory_cap_pit_threads"]
    heap_str = budgets["gherkin_max_heap"]
    host = rec["host"]
    docker = rec["docker"]
    if requested_shards is not None and requested_shards > mem_shards:
        if docker["topology"] == "separate_vm" and docker.get("mem_gib"):
            limit_desc = f"Docker VM {docker['mem_gib']:.1f} GiB / host {host['os_mem_gib']:.1f} GiB"
        elif docker["topology"] == "remote" and docker.get("mem_gib"):
            limit_desc = f"remote Docker {docker['mem_gib']:.1f} GiB / client {host['effective_mem_gib']:.1f} GiB"
        else:
            limit_desc = f"{host['mem_source']} {host['effective_mem_gib']:.1f} GiB"
        out.append(
            f"gauntlet: WARNING: gherkin.shards={requested_shards} (gherkin.maxHeapSize={heap_str}) exceeds safe "
            f"memory ceiling of {mem_shards} shard(s) on {limit_desc}; risk of OOMKilled."
        )
    if requested_pit_threads is not None and requested_pit_threads > mem_pit:
        pit_limit_desc = (
            f"host {host['os_mem_gib']:.1f} GiB minus Docker VM {docker['mem_gib']:.1f} GiB"
            if docker["topology"] == "separate_vm" and docker.get("mem_gib")
            else f"{host['effective_mem_gib']:.1f} GiB ({host['mem_source']})"
        )
        out.append(
            f"gauntlet: WARNING: pit.threads={requested_pit_threads} exceeds safe host memory ceiling of "
            f"{mem_pit} thread(s) on {pit_limit_desc}; risk of OOMKilled."
        )
    return out


def format_status_field(rec):
    h = rec["host"]
    d = rec["docker"]
    eff = rec["effective"]
    inv = eff.get("invalid") or {}
    safe = rec["recommendations"]["safe"]
    src = "host profile" if eff["hostProfileConfigured"] else eff["gherkinShardsSource"]
    if d["topology"] == "separate_vm" and d.get("mem_gib"):
        docker_part = f", dockerVM {d['mem_gib']:.1f}GiB"
    elif d["topology"] == "remote" and d.get("mem_gib"):
        docker_part = f", remoteDocker {d['mem_gib']:.1f}GiB"
    else:
        docker_part = ""
    if "gherkin.shards" in inv:
        e = inv["gherkin.shards"]
        shards_disp = f"INVALID({e['key']}={e['value']!r} in {e['file']})"
    else:
        shards_disp = str(eff["gherkinShards"])
    if "pit.threads" in inv:
        e = inv["pit.threads"]
        pit_disp = f"INVALID({e['key']}={e['value']!r} in {e['file']})"
    else:
        pit_disp = str(eff["pitThreads"])
    return (
        f"{h['effective_cpus']}c/{h['effective_mem_gib']:.1f}GiB{docker_part} "
        f"({src}: shards={shards_disp}, pitThreads={pit_disp}; "
        f"safe: {safe['gherkinShards']}/{safe['pitThreads']})"
    )


def _locate_script_for_shell(project_dir="."):
    if os.path.isfile("gauntlet/hooks/host_sizing.py") and (not project_dir or project_dir == "."):
        return "gauntlet/hooks/host_sizing.py"
    cur = os.path.abspath(project_dir or ".")
    while True:
        cand = os.path.join(cur, "gauntlet", "hooks", "host_sizing.py")
        if os.path.isfile(cand):
            try:
                rel = os.path.relpath(cand, os.getcwd())
            except ValueError:
                return cand
            return rel if not rel.startswith("../../..") else cand
        parent = os.path.dirname(cur)
        if parent == cur:
            break
        cur = parent
    return "gauntlet/hooks/host_sizing.py"


def _build_emit_command(project_dir=".", module="", max_heap="", no_docker=False, profile="safe"):
    parts = ["python3", shlex.quote(_locate_script_for_shell(project_dir))]
    if project_dir and project_dir != ".":
        parts.extend(["--project-dir", shlex.quote(project_dir)])
    if module:
        parts.extend(["--module", shlex.quote(module)])
    if max_heap:
        parts.extend(["--max-heap", shlex.quote(max_heap)])
    if no_docker:
        parts.append("--no-docker")
    if profile and profile != "safe":
        parts.extend(["--profile", shlex.quote(profile)])
    parts.append("--emit-properties")
    return " ".join(parts)


def _build_save_shell_cmd(emit_cmd, layer, target_path):
    d_q = shlex.quote(os.path.dirname(target_path))
    p_q = shlex.quote(target_path)
    return (
        f"(set -e; p={p_q}; mkdir -p {d_q}; tmp=$(mktemp \"${{p}}.XXXXXX\"); "
        f"trap 'rm -f \"$tmp\"' EXIT; [ ! -e \"$p\" ] || [ -L \"$p\" ] || cp -p \"$p\" \"$tmp\"; "
        f"{emit_cmd} --target-layer {layer} > \"$tmp\"; mv \"$tmp\" \"$p\")"
    )


def format_human(rec, project_dir=".", env=None, module="", max_heap="", no_docker=False, profile="safe", rec_user=None):
    h = rec["host"]
    d = rec["docker"]
    eff = rec["effective"]
    inv = eff.get("invalid") or {}
    cons = rec["recommendations"]["conservative"]
    safe = rec["recommendations"]["safe"]
    u_path = user_host_properties_path(env)
    r_path = repo_host_properties_path(project_dir) or "<git-common-dir>/gauntlet-hook/host.properties"
    emit_cmd = _build_emit_command(project_dir=project_dir, module=module, max_heap=max_heap,
                                   no_docker=no_docker, profile=profile)
    shards_active = (
        f"INVALID({inv['gherkin.shards']['key']}={inv['gherkin.shards']['value']!r} in {inv['gherkin.shards']['file']})"
        if "gherkin.shards" in inv
        else f"{eff['gherkinShards']} ({eff['gherkinShardsSource']})"
    )
    pit_active = (
        f"INVALID({inv['pit.threads']['key']}={inv['pit.threads']['value']!r} in {inv['pit.threads']['file']})"
        if "pit.threads" in inv
        else f"{eff['pitThreads']} ({eff['pitThreadsSource']})"
    )
    lines = [
        f"Host      : {h['kind']} ({h['effective_cpus']} effective CPU via {h['cpu_source']}, "
        f"OS CPUs={h['os_cpus']}; {h['effective_mem_gib']:.2f} GiB via {h['mem_source']}, OS RAM={h['os_mem_gib']:.2f} GiB)",
    ]
    if d["available"]:
        ep_part = f", endpoint={d['endpoint']}" if d.get("endpoint") and d["topology"] == "remote" else ""
        lines.append(
            f"Docker    : up ({d['topology']}, {d['cpus']} CPU, {d['mem_gib']:.2f} GiB, cgroupDriver={d['cgroup_driver']}{ep_part})"
        )
    else:
        lines.append(f"Docker    : unavailable ({d.get('reason') or 'not running'})")
    lines.extend([
        f"Active    : gherkin.shards={shards_active}, pit.threads={pit_active}, "
        f"gherkin.maxHeapSize={rec['budgets']['gherkin_max_heap']}",
        f"Recommend : conservative -> gherkin.shards={cons['gherkinShards']}, pit.threads={cons['pitThreads']}",
        f"            safe         -> gherkin.shards={safe['gherkinShards']}, pit.threads={safe['pitThreads']} "
        f"(bottlenecks: shards={rec['bottlenecks']['gherkinShards']}, pit={rec['bottlenecks']['pitThreads']})",
    ])
    if rec_user is not None and (
        rec_user["recommendations"] != rec["recommendations"]
        or rec_user["budgets"]["gherkin_max_heap"] != rec["budgets"]["gherkin_max_heap"]
    ):
        u_cons = rec_user["recommendations"]["conservative"]
        u_safe = rec_user["recommendations"]["safe"]
        lines.append(
            f"            user-wide    -> conservative: gherkin.shards={u_cons['gherkinShards']}, "
            f"pit.threads={u_cons['pitThreads']}; safe: gherkin.shards={u_safe['gherkinShards']}, "
            f"pit.threads={u_safe['pitThreads']} (gherkin.maxHeapSize={rec_user['budgets']['gherkin_max_heap']})"
        )
    lines.extend([
        f"Save (owner terminal, outside git):",
        f"  user-wide : {_build_save_shell_cmd(emit_cmd, 'user', u_path)}",
        f"  repo-wide : {_build_save_shell_cmd(emit_cmd, 'repo', r_path)}",
    ])
    for w in rec["warnings"]:
        lines.append(f"WARNING   : {w}")
    return "\n".join(lines)


def format_properties(rec, profile="safe", existing_text=None):
    chosen = rec["recommendations"][profile]
    h = rec["host"]
    header = f"# Gauntlet local host profile ({profile}; detected {h['effective_cpus']} CPU / {h['effective_mem_gib']:.1f} GiB)"
    if not existing_text or not existing_text.strip():
        return f"{header}\ngherkin.shards={chosen['gherkinShards']}\npit.threads={chosen['pitThreads']}\n"

    out_lines = []
    saw_header = False
    wrote_shards = False
    wrote_pit = False
    for raw_line in existing_text.splitlines():
        stripped = raw_line.strip()
        if stripped.startswith("# Gauntlet local host profile ("):
            if not saw_header:
                out_lines.append(header)
                saw_header = True
            continue
        if stripped and stripped[0] not in "#!":
            m = PROPERTY_RE.match(stripped)
            if m:
                canon = KEY_ALIASES.get(m.group(1), m.group(1))
                if canon == "gherkin.shards":
                    if not wrote_shards:
                        out_lines.append(f"gherkin.shards={chosen['gherkinShards']}")
                        wrote_shards = True
                    continue
                if canon == "pit.threads":
                    if not wrote_pit:
                        out_lines.append(f"pit.threads={chosen['pitThreads']}")
                        wrote_pit = True
                    continue
        out_lines.append(raw_line)
    if not saw_header:
        out_lines.insert(0, header)
    if not wrote_shards:
        out_lines.append(f"gherkin.shards={chosen['gherkinShards']}")
    if not wrote_pit:
        out_lines.append(f"pit.threads={chosen['pitThreads']}")
    return "\n".join(out_lines) + "\n"


def main(argv=None):
    ap = argparse.ArgumentParser(description="Read-only environment sizing and local parallelism advisor for Gauntlet.")
    ap.add_argument("--project-dir", default=".", help="project or module directory")
    ap.add_argument("--module", default="", help="optional module relative path")
    ap.add_argument("--max-heap", default="", help="override gherkin.maxHeapSize for calculation")
    ap.add_argument("--no-docker", action="store_true", help="skip querying docker info")
    ap.add_argument("--json", action="store_true", help="print full JSON report")
    ap.add_argument("--status-field", action="store_true", help="print compact one-line status field for SessionStart")
    ap.add_argument("--emit-properties", action="store_true", help="print host.properties content to stdout")
    ap.add_argument("--target-layer", choices=("user", "repo"), default=None,
                    help="preserve non-parallelism keys from existing user or repo host.properties in --emit-properties")
    ap.add_argument("--profile", choices=("safe", "conservative"), default="safe",
                    help="profile for --emit-properties (default: safe)")
    ap.add_argument("--check-ceiling", action="store_true",
                    help="print WARNING lines if --shards / --pit-threads exceed the safe memory ceiling")
    ap.add_argument("--shards", type=int, default=None, help="requested gherkin.shards for --check-ceiling")
    ap.add_argument("--pit-threads", type=int, default=None, help="requested pit.threads for --check-ceiling")
    opts = ap.parse_args(argv)

    p_props, p_files = load_project_properties_details(opts.project_dir, opts.module)
    cli_overrides = {"gherkin.maxHeapSize": opts.max_heap.strip()} if opts.max_heap.strip() else {}
    docker_arg = {"available": False, "reason": "skipped"} if opts.no_docker else "auto"
    probe = probe_environment(docker_probe=docker_arg, check_container_markers=True)

    if opts.emit_properties and opts.target_layer is not None:
        if opts.target_layer == "user":
            ok, existing_txt = _read_target_profile_strict(user_host_properties_path(), reject_symlink=True)
            if not ok:
                return 1
            l_props, l_src, l_files, l_keys, l_conflicts = load_host_properties_details(
                opts.project_dir, layers=("user",), ignore_ci=True
            )
        else:
            r_p = repo_host_properties_path(opts.project_dir)
            ok_r, existing_txt = _read_target_profile_strict(r_p, reject_symlink=True)
            ok_u, _ = _read_target_profile_strict(user_host_properties_path(), reject_symlink=False)
            if not ok_r or not ok_u:
                return 1
            l_props, l_src, l_files, l_keys, l_conflicts = load_host_properties_details(
                opts.project_dir, layers=("user", "repo"), ignore_ci=True
            )
        rec_layer = recommend(
            probe,
            project_props=p_props,
            host_props=l_props,
            host_sources=l_src,
            cli_overrides=cli_overrides,
            project_files=p_files,
            host_files=l_files,
            host_raw_keys=l_keys,
            host_conflicts=l_conflicts,
        )
        sys.stdout.write(format_properties(rec_layer, opts.profile, existing_text=existing_txt))
        return 0

    h_props, h_src, h_files, h_keys, h_conflicts = load_host_properties_details(opts.project_dir)
    rec = recommend(
        probe,
        project_props=p_props,
        host_props=h_props,
        host_sources=h_src,
        cli_overrides=cli_overrides,
        project_files=p_files,
        host_files=h_files,
        host_raw_keys=h_keys,
        host_conflicts=h_conflicts,
    )

    if opts.check_ceiling:
        for line in ceiling_warnings(rec, opts.shards, opts.pit_threads):
            print(line)
        return 0
    if opts.json:
        print(json.dumps(rec, indent=2, ensure_ascii=False))
        return 0
    if opts.status_field:
        print(format_status_field(rec))
        return 0
    if opts.emit_properties:
        sys.stdout.write(format_properties(rec, opts.profile))
        return 0

    u_props, u_src, u_files, u_keys, u_conflicts = load_host_properties_details(opts.project_dir, layers=("user",))
    rec_user = recommend(
        probe,
        project_props=p_props,
        host_props=u_props,
        host_sources=u_src,
        cli_overrides=cli_overrides,
        project_files=p_files,
        host_files=u_files,
        host_raw_keys=u_keys,
        host_conflicts=u_conflicts,
    )
    print(format_human(rec, opts.project_dir, module=opts.module, max_heap=opts.max_heap.strip(),
                       no_docker=opts.no_docker, profile=opts.profile, rec_user=rec_user))
    return 0


if __name__ == "__main__":
    sys.exit(main())

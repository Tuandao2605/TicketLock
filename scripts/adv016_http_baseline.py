#!/usr/bin/env python3
"""Reproducible HTTP baseline for ADV-016; targets an isolated test database."""

from __future__ import annotations

import argparse
import concurrent.futures
import csv
import datetime as dt
import http.client
import json
import os
import platform
import random
import re
import subprocess
import sys
import threading
import time
import uuid
from pathlib import Path
from urllib.parse import urlparse


ROOT = Path(__file__).resolve().parents[1]
ADMIN_SQL = ROOT / "scripts" / "create-local-user.sql"


class Api:
    def __init__(self, base_url: str, cookie: str = "", csrf: str = ""):
        parsed = urlparse(base_url)
        self.host = parsed.hostname or "127.0.0.1"
        self.port = parsed.port or (443 if parsed.scheme == "https" else 80)
        self.https = parsed.scheme == "https"
        self.prefix = parsed.path.rstrip("/")
        self.cookie = cookie
        self.csrf = csrf
        self.local = threading.local()

    def _connection(self) -> http.client.HTTPConnection:
        connection = getattr(self.local, "connection", None)
        if connection is None:
            cls = http.client.HTTPSConnection if self.https else http.client.HTTPConnection
            connection = cls(self.host, self.port, timeout=30)
            self.local.connection = connection
        return connection

    def request(self, method: str, path: str, body: object | None = None,
                auth: bool = False) -> tuple[int, dict[str, str], bytes]:
        data = None if body is None else json.dumps(body, separators=(",", ":")).encode()
        headers = {"Accept": "application/json", "Connection": "keep-alive"}
        if data is not None:
            headers["Content-Type"] = "application/json"
        if auth:
            headers["Cookie"] = self.cookie
        if auth and method not in ("GET", "HEAD"):
            headers["X-XSRF-TOKEN"] = self.csrf
        connection = self._connection()
        try:
            connection.request(method, self.prefix + path, body=data, headers=headers)
            response = connection.getresponse()
            payload = response.read()
            return response.status, {key.lower(): value for key, value in response.getheaders()}, payload
        except (OSError, http.client.HTTPException):
            connection.close()
            self.local.connection = None
            raise

    @staticmethod
    def decode(payload: bytes) -> object:
        if not payload:
            return {}
        return json.loads(payload)

    def expect(self, method: str, path: str, body: object | None = None,
               auth: bool = False, expected: tuple[int, ...] = (200,)) -> object:
        status, _, payload = self.request(method, path, body, auth)
        if status not in expected:
            raise RuntimeError(f"{method} {path}: HTTP {status}: {payload[:500].decode(errors='replace')}")
        return self.decode(payload)


def cookie_values(headers: list[tuple[str, str]]) -> dict[str, str]:
    values: dict[str, str] = {}
    for name, value in headers:
        if name.lower() != "set-cookie":
            continue
        first = value.split(";", 1)[0]
        key, separator, content = first.partition("=")
        if separator and content:
            values[key] = content
        elif separator:
            values.pop(key, None)
    return values


def create_session(base_url: str, email: str, password: str, register: bool) -> Api:
    api = Api(base_url)
    status, headers, payload = api.request("GET", "/api/auth/csrf")
    if status != 200:
        raise RuntimeError(f"CSRF bootstrap failed: HTTP {status}")
    cookies = cookie_values(list(headers.items()))
    csrf = api.decode(payload)["headerName"]
    token = cookies.get("XSRF-TOKEN")
    if not token:
        raise RuntimeError("CSRF endpoint did not set XSRF-TOKEN")

    api.cookie = "; ".join(f"{key}={value}" for key, value in cookies.items())
    api.csrf = token

    if register:
        status, _, payload = api.request("POST", "/api/auth/register",
                                         {"email": email, "password": password}, auth=True)
        if status not in (201, 409):
            raise RuntimeError(f"Customer registration failed: HTTP {status}: {payload[:300]!r}")

    status, headers, payload = api.request("POST", "/api/auth/login", {"email": email, "password": password}, auth=True)
    if status != 204:
        raise RuntimeError(f"Login failed: HTTP {status}: {payload[:300]!r}")
    cookies.update(cookie_values(list(headers.items())))

    # Login rotates the CSRF token, so fetch a fresh double-submit cookie.
    api.cookie = "; ".join(f"{key}={value}" for key, value in cookies.items())
    status, headers, payload = api.request("GET", "/api/auth/csrf", auth=True)
    if status != 200:
        raise RuntimeError(f"Post-login CSRF refresh failed: HTTP {status}")
    cookies.update(cookie_values(list(headers.items())))
    api.csrf = cookies.get("XSRF-TOKEN", "")
    if not api.csrf:
        raise RuntimeError("Post-login CSRF token is missing")
    api.cookie = "; ".join(f"{key}={value}" for key, value in cookies.items())
    return api


def ensure_admin_database_account(args: argparse.Namespace) -> None:
    command = ["docker", "exec", "-i", args.pg_container, "psql", "-X", "-v", "ON_ERROR_STOP=1",
               "-U", args.db_user, "-d", args.db_name]
    subprocess.run(command, input=ADMIN_SQL.read_text(), text=True, check=True,
                   stdout=subprocess.DEVNULL)


def make_event(admin: Api, run_id: str) -> str:
    result = admin.expect("POST", "/api/v1/events",
                          {"name": f"ADV016 {run_id}", "description": "Temporary HTTP baseline dataset"},
                          auth=True, expected=(201,))
    return result["id"]


def make_show(admin: Api, event_id: str, labels: list[str], name: str) -> tuple[str, list[str]]:
    starts_at = (dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=365)).replace(microsecond=0)
    show = admin.expect("POST", f"/api/v1/events/{event_id}/shows",
                        {"startsAt": starts_at.isoformat().replace("+00:00", "Z"), "venue": name},
                        auth=True, expected=(201,))
    show_id = show["id"]
    for offset in range(0, len(labels), 1000):
        admin.expect("POST", f"/api/v1/shows/{show_id}/seats/import",
                     {"labels": labels[offset:offset + 1000]}, auth=True, expected=(204,))
    admin.expect("PUT", f"/api/v1/shows/{show_id}/price",
                 {"amount": 1000, "currency": "VND"}, auth=True, expected=(204,))
    admin.expect("POST", f"/api/v1/shows/{show_id}/publish", auth=True, expected=(200,))
    snapshot = admin.expect("GET", f"/api/v1/shows/{show_id}/seats")
    seats = [seat["showSeatId"] for seat in snapshot["seats"]]
    if len(seats) != len(labels):
        raise RuntimeError(f"Expected {len(labels)} published seats, found {len(seats)}")
    return show_id, seats


def sql_scalar(args: argparse.Namespace, sql: str) -> int:
    command = ["docker", "exec", args.pg_container, "psql", "-X", "-A", "-t", "-v", "ON_ERROR_STOP=1",
               "-U", args.db_user, "-d", args.db_name, "-c", sql]
    output = subprocess.check_output(command, text=True).strip()
    return int(output)


class LockSampler:
    def __init__(self, args: argparse.Namespace):
        self.args = args
        self.samples: list[dict[str, object]] = []
        self._previous: set[str] = set()
        self._observed_ms: dict[str, float] = {}
        self._thread: threading.Thread | None = None
        self._process: subprocess.Popen[str] | None = None
        self._lock = threading.Lock()

    def start(self) -> None:
        query = """SELECT to_char(clock_timestamp(),'YYYY-MM-DD HH24:MI:SS.MS'),
COALESCE(string_agg(pid::text || ':' || COALESCE(wait_event,'?'), ','), '')
FROM pg_stat_activity
WHERE datname=current_database() AND wait_event_type='Lock' AND state='active'
  AND pid <> pg_backend_pid()"""
        command = ["docker", "exec", "-i", self.args.pg_container, "psql", "-X", "-q", "-A", "-t", "-F", "|",
                   "-U", self.args.db_user, "-d", self.args.db_name]
        self._process = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                         stderr=subprocess.DEVNULL, text=True, bufsize=1)
        assert self._process.stdin is not None and self._process.stdout is not None
        self._process.stdin.write(query + ";\n\\watch 0.05\n")
        self._process.stdin.flush()
        self._thread = threading.Thread(target=self._read, daemon=True)
        self._thread.start()

    def _read(self) -> None:
        assert self._process is not None and self._process.stdout is not None
        for line in self._process.stdout:
            match = re.match(r"^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.\d+)\|(.*)$", line.strip())
            if not match:
                continue
            now_text, waiters_text = match.groups()
            waiters = set()
            for item in waiters_text.split(",") if waiters_text else ():
                pid, _, event = item.partition(":")
                if pid:
                    waiters.add(pid)
            now = dt.datetime.strptime(now_text, "%Y-%m-%d %H:%M:%S.%f")
            with self._lock:
                for pid in waiters & self._previous:
                    self._observed_ms[pid] = self._observed_ms.get(pid, 0.0) + 50.0
                self._previous = waiters
                self.samples.append({"sample_time": now.isoformat(), "waiter_count": len(waiters),
                                     "waiter_pids": sorted(waiters)})

    def stop(self) -> dict[str, object]:
        if self._process is not None:
            self._process.terminate()
            try:
                self._process.wait(timeout=2)
            except subprocess.TimeoutExpired:
                self._process.kill()
            if self._thread is not None:
                self._thread.join(timeout=2)
        with self._lock:
            max_waiters = max((row["waiter_count"] for row in self.samples), default=0)
            return {"sample_interval_ms": 50, "sample_count": len(self.samples),
                    "samples_with_lock_waiters": sum(row["waiter_count"] > 0 for row in self.samples),
                    "peak_concurrent_waiters": max_waiters,
                    "sampled_lock_wait_lower_bound_ms": round(sum(self._observed_ms.values()), 1),
                    "note": "Sampled lower bound from repeated pg_stat_activity observations; brief waits between 50 ms samples are missed.",
                    "samples": list(self.samples)}


def run_load(api: Api, show_id: str, seats: list[str], scenario: str, iteration: int,
             workers: int, request_count: int, seed: int, hot_pool_seats: int,
             lock_args: argparse.Namespace) -> dict[str, object]:
    rng = random.Random(seed)
    if scenario == "hot-seat":
        selected = [seats[0]] * request_count
    elif scenario == "hot-100":
        pool = seats[:min(len(seats), hot_pool_seats)]
        selected = [rng.choice(pool) for _ in range(request_count)]
    else:
        selected = [rng.choice(seats) for _ in range(request_count)]
    run_key = f"adv016-{scenario}-{iteration}-{uuid.uuid4().hex[:8]}"
    outcomes: list[dict[str, object]] = []
    local = threading.local()

    def send(index_and_seat: tuple[int, str]) -> dict[str, object]:
        index, seat_id = index_and_seat
        if not hasattr(local, "api"):
            local.api = Api(args.base_url, api.cookie, api.csrf)
        body = json.dumps({"showId": show_id, "showSeatIds": [seat_id]}, separators=(",", ":")).encode()
        headers = {"Accept": "application/json", "Content-Type": "application/json",
                   "Cookie": local.api.cookie, "X-XSRF-TOKEN": local.api.csrf,
                   "Idempotency-Key": f"{run_key}-{index}", "Connection": "keep-alive"}
        connection = local.api._connection()
        start = time.perf_counter_ns()
        try:
            connection.request("POST", local.api.prefix + "/api/v1/reservations", body=body, headers=headers)
            response = connection.getresponse()
            payload = response.read()
            elapsed = (time.perf_counter_ns() - start) / 1_000_000
            code = ""
            if payload:
                try:
                    code = json.loads(payload).get("code", "")
                except (json.JSONDecodeError, AttributeError):
                    pass
            return {"index": index, "status": response.status, "elapsed_ms": round(elapsed, 3), "code": code}
        except Exception as exc:  # keep client/network errors visible in the raw output
            connection.close()
            local.api.local.connection = None
            elapsed = (time.perf_counter_ns() - start) / 1_000_000
            return {"index": index, "status": 0, "elapsed_ms": round(elapsed, 3), "code": type(exc).__name__}

    sampler = LockSampler(lock_args)
    sampler.start()
    start = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
        outcomes = list(pool.map(send, enumerate(selected)))
    duration = time.perf_counter() - start
    lock_wait = sampler.stop()

    status_counts: dict[str, int] = {}
    for result in outcomes:
        key = str(result["status"])
        status_counts[key] = status_counts.get(key, 0) + 1
    latencies = sorted(float(row["elapsed_ms"]) for row in outcomes)

    def percentile(p: float) -> float:
        if not latencies:
            return 0.0
        return round(latencies[max(0, min(len(latencies) - 1, int((len(latencies) - 1) * p)))], 3)

    held = sql_scalar(lock_args, f"SELECT count(*) FROM show_seats WHERE show_id='{show_id}' AND status='HELD'")
    reservations = sql_scalar(lock_args, f"SELECT count(*) FROM reservations WHERE show_id='{show_id}'")
    reserved_seats = sql_scalar(lock_args, f"SELECT count(*) FROM reservation_seats WHERE show_id='{show_id}'")
    distinct_holds = sql_scalar(lock_args, f"SELECT count(DISTINCT reservation_id) FROM show_seats WHERE show_id='{show_id}' AND status='HELD'")
    accepted = status_counts.get("201", 0)
    conflict = status_counts.get("409", 0)
    invariant_ok = (accepted == held == reservations == reserved_seats == distinct_holds
                    and accepted + conflict == request_count)
    return {"scenario": scenario, "iteration": iteration, "show_id": show_id, "requests": request_count,
            "workers": workers, "duration_seconds": round(duration, 6),
            "request_throughput_per_second": round(request_count / duration, 3),
            "hold_successes": accepted, "hold_success_throughput_per_second": round(accepted / duration, 3),
            "conflicts": conflict, "status_counts": status_counts,
            "success_percent": round(100 * accepted / request_count, 3),
            "conflict_percent": round(100 * conflict / request_count, 3),
            "latency_ms": {"p50": percentile(0.50), "p95": percentile(0.95), "p99": percentile(0.99),
                           "max": round(latencies[-1], 3) if latencies else 0},
            "database_invariant": {"ok": invariant_ok, "held_seats": held, "reservations": reservations,
                                   "reservation_seats": reserved_seats, "distinct_holds": distinct_holds},
            "lock_wait": lock_wait, "raw_requests": outcomes}


def summarize(results: list[dict[str, object]]) -> list[dict[str, object]]:
    summary = []
    for scenario in dict.fromkeys(str(row["scenario"]) for row in results):
        rows = [row for row in results if row["scenario"] == scenario]
        columns = ("request_throughput_per_second", "hold_success_throughput_per_second",
                   "success_percent", "conflict_percent")
        values = {column: round(sorted(float(row[column]) for row in rows)[len(rows) // 2], 3)
                  for column in columns}
        values.update({"scenario": scenario, "iterations": len(rows),
                       "median_p95_latency_ms": round(sorted(float(row["latency_ms"]["p95"]) for row in rows)[len(rows) // 2], 3),
                       "all_database_invariants_ok": all(row["database_invariant"]["ok"] for row in rows)})
        summary.append(values)
    return summary


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--workers", type=int, default=32)
    parser.add_argument("--requests", type=int, default=2000)
    parser.add_argument("--seats", type=int, default=5000)
    parser.add_argument("--iterations", type=int, default=3)
    parser.add_argument("--seed", type=int, default=16016)
    parser.add_argument("--hot-pool-seats", type=int, default=100)
    parser.add_argument("--scenarios", default="hot-seat,hot-100,uniform",
                        help="Comma-separated scenarios from: hot-seat, hot-100, uniform")
    parser.add_argument("--pg-container", default="ticketlock-ci-test-postgres-1")
    parser.add_argument("--db-name", default="ticketlock_test")
    parser.add_argument("--db-user", default="ticketlock_test")
    parser.add_argument("--admin-email", default="admin@ticketlock.test")
    parser.add_argument("--admin-password", default="AdminLocal123!")
    parser.add_argument("--customer-email", default="adv016-bench@ticketlock.test")
    parser.add_argument("--customer-password", default="Adv016Local123!")
    parser.add_argument("--output-dir", type=Path,
                        default=ROOT / "docs" / "advanced" / "sprint-04" / "adv016-results")
    global args
    args = parser.parse_args()
    scenarios = [item.strip() for item in args.scenarios.split(",") if item.strip()]
    supported_scenarios = {"hot-seat", "hot-100", "uniform"}
    if not scenarios or any(item not in supported_scenarios for item in scenarios):
        parser.error("scenarios must be a comma-separated subset of: hot-seat, hot-100, uniform")
    if args.workers < 1 or args.requests < 1 or args.seats < 1 or args.iterations < 1 or args.hot_pool_seats < 1:
        parser.error("workers, requests, seats, iterations and hot-pool-seats must be positive")
    if args.requests > 100_000 or args.seats > 100_000:
        parser.error("benchmark limit is 100000 requests/seats")

    run_id = dt.datetime.now(dt.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    args.output_dir.mkdir(parents=True, exist_ok=True)
    ensure_admin_database_account(args)
    admin = create_session(args.base_url, args.admin_email, args.admin_password, register=False)
    customer_email = f"adv016-{run_id.lower()}@ticketlock.test"
    customer = create_session(args.base_url, customer_email, args.customer_password, register=True)
    event_id = make_event(admin, run_id)
    labels = [f"B{i:05d}" for i in range(args.seats)]

    # Warm the JVM and DB pool on a separate show, keeping measured data untouched.
    warm_show, warm_seats = make_show(admin, event_id, labels[:min(args.seats, 500)], f"warmup-{run_id}")
    warm_requests = min(128, max(32, args.workers * 4))
    run_load(customer, warm_show, warm_seats, "uniform", 0, min(args.workers, 8), warm_requests,
             args.seed, args.hot_pool_seats, args)

    results: list[dict[str, object]] = []
    raw_path = args.output_dir / f"adv016-{run_id}-requests.csv"
    raw_fields = ["scenario", "iteration", "index", "status", "elapsed_ms", "code"]
    for iteration in range(1, args.iterations + 1):
        for scenario in scenarios:
            show_id, show_seats = make_show(admin, event_id, labels, f"{scenario}-{iteration}-{run_id}")
            result = run_load(customer, show_id, show_seats, scenario, iteration, args.workers,
                              args.requests, args.seed + iteration, args.hot_pool_seats, args)
            results.append(result)
            with raw_path.open("a", newline="") as raw_file:
                writer = csv.DictWriter(raw_file, fieldnames=raw_fields)
                if raw_file.tell() == 0:
                    writer.writeheader()
                for request in result.pop("raw_requests"):
                    writer.writerow({"scenario": scenario, "iteration": iteration, **request})
            print(json.dumps({key: value for key, value in result.items() if key != "lock_wait"}, ensure_ascii=False))

    metadata = {
        "run_id": run_id,
        "timestamp_utc": dt.datetime.now(dt.timezone.utc).isoformat(),
        "base_url": args.base_url,
        "platform": platform.platform(),
        "machine": platform.machine(),
        "processor": platform.processor() or "see lscpu in ADV-016 report",
        "logical_cpus": os.cpu_count(),
        "python": sys.version.split()[0],
        "benchmark_controller_java_version": subprocess.run(
            ["java", "-version"], capture_output=True, text=True).stderr.splitlines()[0:1],
        "application_java_version": os.environ.get("ADV016_APPLICATION_JAVA_VERSION", "see application startup log"),
        "docker_version": subprocess.run(["docker", "version", "--format", "{{.Server.Version}}"],
                                          capture_output=True, text=True).stdout.strip(),
        "postgres_image": "postgres:17",
        "redis_image": "redis:7.4",
        "workers": args.workers,
        "requests_per_workload": args.requests,
        "seats_per_show": args.seats,
        "iterations_per_workload": args.iterations,
        "seed": args.seed,
        "hot_pool_seats": args.hot_pool_seats,
        "workloads": {
            key: value for key, value in {
                "hot-seat": "Every request targets the same published ShowSeat.",
                "hot-100": f"Every request picks one ShowSeat uniformly with replacement from the first {args.hot_pool_seats} published seats of the show.",
                "uniform": "Every request picks one ShowSeat uniformly with replacement from the published show.",
            }.items() if key in scenarios
        },
        "summary": summarize(results),
        "iterations": results,
        "raw_request_csv": raw_path.name,
    }
    summary_path = args.output_dir / f"adv016-{run_id}-summary.json"
    summary_path.write_text(json.dumps(metadata, indent=2, ensure_ascii=False) + "\n")
    print(f"Summary: {summary_path}")
    print(f"Raw requests: {raw_path}")
    if not all(row["database_invariant"]["ok"] for row in results):
        print("Database invariant failed in at least one run", file=sys.stderr)
        return 2
    if any(any(status not in ("201", "409") for status in row["status_counts"]) for row in results):
        print("Unexpected HTTP status observed; inspect raw CSV and summary", file=sys.stderr)
        return 3
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

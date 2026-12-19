#!/usr/bin/env python3
"""Exercise the release JAR with synthetic machine observations and authenticated HTTP sessions."""

import argparse
from collections import Counter, defaultdict, deque
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
import gzip
import http.client
import json
import math
import os
from pathlib import Path
import queue
import re
import shutil
import sqlite3
import subprocess
import tempfile
import threading
import time
from urllib.parse import urlencode
from uuid import UUID


ROOT = Path(__file__).resolve().parents[2]
CLIENTS = 20
MACHINE_COUNT = 1000
MAX_MIB = 128
ENERGY_ROUTES = {
    # 小时数、夹具应命中的分类数、筛选条件
    "1h": (1, 8, {"groupBy": "voltage"}),
    "24h": (24, 25, {"groupBy": "type"}),
    "30d": (720, 25, {"groupBy": "type"}),
    "tier": (1, 20, {"groupBy": "type", "voltageTier": 4}),
    "machine": (1, 4, {"groupBy": "voltage", "machineTypeKey": "basicmachine.assembler"}),
}


class Collector:
    def __init__(self, begin):
        self.begin = begin
        self.lock = threading.Lock()
        self.latencies = defaultdict(list)
        self.errors = Counter()
        self.freshness = []
        self.polls = 0
        self.bytes = 0
        self.icons = 0
        self.transfer = Counter()
        self.headers = defaultdict(list)

    def record(self, route, elapsed, payload_size, error=None, observed_at=None, headers=None):
        if time.monotonic() < self.begin:
            return
        with self.lock:
            self.latencies[route].append(elapsed * 1000)
            if headers is not None:
                self.headers[route].append(headers * 1000)
            self.bytes += payload_size
            self.transfer[route] += payload_size
            if error is not None:
                self.errors[f"{route}: {error}"] += 1
            if observed_at is not None:
                self.freshness.append(max(0, time.time() * 1000 - observed_at))


class WebClient:
    def __init__(self, port, cookie, compressed=False):
        self.compressed = compressed
        self.cache = {}
        self.http = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
        self.cookie = cookie

    def call(self, route):
        headers = {"Accept": "application/json", "Cookie": self.cookie}
        if self.compressed:
            headers["Accept-Encoding"] = "gzip"
            if route in self.cache:
                headers["If-None-Match"] = self.cache[route][0]
        self.http.request("GET", "/api/v1" + route, headers=headers)
        response = self.http.getresponse()
        self.headers_at = time.monotonic()
        payload = response.read(4 * 1024 * 1024 + 1)
        if len(payload) > 4 * 1024 * 1024:
            raise ValueError("响应超过 4 MiB")
        self.wire_size = len(payload)
        if response.status == 304 and route in self.cache:
            return 200, self.cache[route][1]
        if response.getheader("Content-Encoding") == "gzip":
            payload = gzip.decompress(payload)
        etag = response.getheader("ETag")
        if self.compressed and etag and response.status == 200:
            self.cache[route] = (etag, payload)
            if len(self.cache) > 64:
                self.cache.pop(next(iter(self.cache)))
        return response.status, payload

    def get(self, route, collector, label=None):
        name = label or route.split("?", 1)[0]
        details = name.startswith("/machines/") and not name.endswith("/history")
        if name.startswith("/machines/"):
            name = "/machines/:id" if details else "/machines/:id/history"
        elif re.fullmatch(r"/faults/[0-9]+", name):
            name = "/faults/:id"
        elif name.startswith("/resources/"):
            name = "/resources/:id"
        started = time.monotonic()
        try:
            status, payload = self.call(route)
            elapsed = time.monotonic() - started
            if status != 200:
                collector.record(name, elapsed, self.wire_size, error=f"HTTP {status}")
                return None
            if name == "/resources/:id":
                if not payload.startswith(b"\x89PNG\r\n\x1a\n"):
                    collector.record(name, elapsed, self.wire_size, error="响应不是 PNG")
                    return None
                with collector.lock:
                    collector.icons += 1
                collector.record(name, elapsed, self.wire_size)
                return True
            model = json.loads(payload)
            collector.record(name, elapsed, self.wire_size, observed_at=model.get("observedAt") if details else None,
                             headers=self.headers_at - started)
            return model
        except (OSError, http.client.HTTPException, ValueError) as error:
            self.http.close()
            collector.record(name, time.monotonic() - started, 0, error=type(error).__name__)
            return None

    def close(self):
        self.http.close()


class Fixture:
    def __init__(self, command):
        self.process = subprocess.Popen(
            command, cwd=ROOT, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            text=True, encoding="utf-8", errors="replace",
        )
        self.responses = queue.Queue()
        self.logs = deque(maxlen=25)
        self.reader = threading.Thread(target=self.collect, daemon=True)
        self.reader.start()

    def collect(self):
        for line in self.process.stdout:
            if line.startswith("GTNH_PERF "):
                self.responses.put(line[len("GTNH_PERF "):].strip())
            else:
                self.logs.append(line.rstrip())
        self.responses.put(None)

    def expect(self, prefix, timeout=20):
        try:
            result = self.responses.get(timeout=timeout)
        except queue.Empty:
            result = None
        if result is None or not result.startswith(prefix):
            raise RuntimeError(f"压测实例未返回 {prefix}（收到 {result!r}）\n" + "\n".join(self.logs))
        return result[len(prefix):].strip()

    def send(self, command):
        self.process.stdin.write(command + "\n")
        self.process.stdin.flush()

    def ask(self, command, response, timeout=20):
        self.send(command)
        return self.expect(response, timeout)

    def close(self):
        if self.process.poll() is None:
            try:
                self.send("QUIT")
                self.process.wait(timeout=15)
            except (BrokenPipeError, subprocess.TimeoutExpired):
                self.process.terminate()
                try:
                    self.process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    self.process.kill()
                    self.process.wait(timeout=5)
        self.process.stdin.close()
        self.process.stdout.close()
        self.reader.join(timeout=5)


def register_session(fixture, port, index):
    username = f"LoadViewer_{index}"
    token = fixture.ask(f"REGISTER {username}", "SESSION ")
    cookie = f"gtmon_session={token}"
    with closing(WebClient(port, cookie)) as client:
        status, payload = client.call("/auth/me")
        if status != 200 or json.loads(payload).get("username") != username:
            raise RuntimeError(f"无法验证 {username} 的网站会话，HTTP {status}")
    return cookie


def energy_query(client, collector, preset, end):
    hours, categories, params = ENERGY_ROUTES[preset]
    query = urlencode({"from": end - hours * 3_600_000, "to": end, **params})
    name = "/statistics/energy/" + preset
    page = client.get("/statistics/energy?" + query, collector, name)
    if page is None:
        return
    total = int(page["totalEu"])
    buckets = [int(row.get("eu") or 0) for row in page["buckets"]]
    ticks = [row["ticks"] for row in page["buckets"]]
    stacked = [sum(int(value or 0) for value in column)
               for column in zip(*(row["eu"] for row in page["series"]))]
    if (total <= 0 or total != sum(buckets) or total != sum(int(row["totalEu"]) for row in page["ranking"])
            or buckets != stacked or len(page["series"]) > 9 or len(page["ranking"]) != categories):
        raise ValueError(f"{preset} 统计为空、分类数量错误或堆积合计不符")
    observed = page["observedTicks"]
    if (not observed or observed < sum(ticks) or not math.isclose(page["averageEut"], total / observed)
            or not math.isclose(page["peakEut"], max(eu / n for eu, n in zip(buckets, ticks) if n))):
        raise ValueError(f"{preset} 区间平均功率或分桶峰值功率不符")


def probe_energy(port, cookies):
    # 分别使用两个新会话连接读取同一范围，排除 304 响应缩短重复请求的传输时间。
    end = int(time.time() / 10) * 10_000
    probes = {}
    for label, cookie in zip(("first_ms", "repeat_ms"), cookies):
        collector = Collector(0)
        with closing(WebClient(port, cookie, compressed=True)) as client:
            for preset in ENERGY_ROUTES:
                energy_query(client, collector, preset, end)
        if collector.errors:
            raise RuntimeError(f"用电查询预检失败 {collector.errors}")
        probes[label] = {key: round(values[0], 2) for key, values in collector.latencies.items()}
    return probes


def simulate_browser(port, index, cookie, collector, end, profile):
    legacy = profile == "legacy"
    client = WebClient(port, cookie, not legacy)
    catalog = ""
    metadata_at = history_at = 0
    time.sleep(index / (CLIENTS / 2))  # 避免在每一轮人为制造完全同步的请求尖峰。
    machine_id = UUID(int=index + 1)
    icon_cache = set()
    energy_index = index
    try:
        while time.monotonic() < end:
            now = time.monotonic()
            if legacy or now >= metadata_at:
                client.get("/groups", collector)
                client.get("/auth/me", collector)
                if not legacy or index < 15:
                    client.get("/hidden", collector)
                metadata_at = now + 30
            if profile in ("fleet", "energy"):
                route = "/fleet" + ("?catalog=" + catalog if catalog else "")
                page = client.get(route, collector)
                if page:
                    if len(page["states"]) != MACHINE_COUNT or page["overview"]["discovered"] != MACHINE_COUNT:
                        collector.record("/fleet", 0, 0, error="状态数量不符")
                    if page["catalogVersion"] != catalog and len(page.get("catalog", [])) != MACHINE_COUNT:
                        collector.record("/fleet", 0, 0, error="目录不完整")
                    catalog = page["catalogVersion"]
            else:
                client.get("/overview", collector)
            if profile == "energy":
                preset = tuple(ENERGY_ROUTES)[energy_index % len(ENERGY_ROUTES)]
                energy_query(client, collector, preset, int(time.time() / 10) * 10_000)
                energy_index += 1
            if profile == "browser" or legacy and index < 15:
                after = ""
                fetched = 0
                for _ in range(10):
                    params = {"limit": 200 if legacy else 500, "sort": "id", "after": after}
                    page = client.get("/machines?" + urlencode(params), collector)
                    if page is None:
                        break
                    fetched += len(page["items"])
                    next_cursor = page.get("nextCursor")
                    if not next_cursor or next_cursor == after:
                        if fetched != MACHINE_COUNT:
                            collector.record("/machines", 0, 0, error=f"列表共有 {fetched} 项")
                        break
                    after = next_cursor
            if index < 15:
                detail = client.get(f"/machines/{machine_id}", collector)
                if detail:
                    recipe = detail.get("recipe") or {}
                    for item in [detail] + recipe.get("inputs", []) + recipe.get("outputs", []):
                        icon = item.get("iconUrl")
                        if not isinstance(icon, str) or not re.fullmatch(r"/api/v1/resources/[0-9a-f]{64}", icon):
                            continue
                        if icon not in icon_cache and client.get(icon[len("/api/v1"):], collector):
                            icon_cache.add(icon)
                if legacy or now >= history_at:
                    client.get(f"/machines/{machine_id}/history?limit=100", collector)
                    history_at = now + 10
            elif index < 18:
                page = client.get("/faults?state=current&limit=100", collector)
                if page and page["items"]:
                    client.get(f'/faults/{page["items"][0]["id"]}', collector)
            else:
                client.get("/faults?state=history&limit=100", collector)
                client.get("/statistics?limit=100", collector)
                mode = "segments" if index == 18 else "runs"
                page = client.get(f"/recipes?limit=40&q=gregtech&view={mode}", collector)
                if page and page.get("nextCursor"):
                    client.get(f"/recipes?limit=40&q=gregtech&view={mode}&cursor={page['nextCursor']}", collector)
            if time.monotonic() >= collector.begin:
                with collector.lock:
                    collector.polls += 1
            # 旧夹具固定两秒，网页前台每三秒轮询。
            time.sleep(max(0, min(2.0 if legacy else 3.0, end - time.monotonic())))
    finally:
        client.close()


def metrics(line):
    ticks, cpu, heap, published_at, published, machines, dropped, faults, ready, allocated, http_allocated, gc_ms, runs = line.split()
    return {
        "ns": int(ticks), "cpu_ns": int(cpu), "heap_bytes": int(heap), "published_at": int(published_at),
        "observations": int(published), "machines": int(machines), "dropped_machines": int(dropped),
        "dropped_faults": int(faults), "storage_ready": ready == "true", "allocated": int(allocated), "http_allocated": int(http_allocated),
        "gc_ms": int(gc_ms), "runs": int(runs),
    }


def percentile(samples, rate):
    if not samples:
        return None
    ordered = sorted(samples)
    return round(ordered[math.ceil(len(samples) * rate) - 1], 2)


def average_cores(first, last):
    return round((last["cpu_ns"] - first["cpu_ns"]) / (last["ns"] - first["ns"]), 3)


def mib(byte_count):
    return round(byte_count / (1024 * 1024), 2)


def sqlite_measurement(data_dir, start_epoch_ms, end_epoch_ms, energy):
    report = {
        "completed_backups": len(list((data_dir / "backups").glob("gtnhmonitor-*.db"))),
        "sqlite_main_and_wal_mib": mib(sum(
            path.stat().st_size for path in (data_dir / "monitor.db", data_dir / "monitor.db-wal") if path.is_file()
        )),
    }
    uri = (data_dir / "monitor.db").as_uri() + "?mode=ro"
    with closing(sqlite3.connect(uri, uri=True)) as db:
        rows = db.execute("SELECT count(*) FROM metric_buckets").fetchone()[0]
        report["metric_rows"] = rows
        report["recipe_runs"] = db.execute(
            "SELECT coalesce(sum(entries),0)+(SELECT count(*) FROM recipe_runs) FROM recipe_blocks"
        ).fetchone()[0]
        report["recipe_blocks"] = db.execute("SELECT count(*) FROM recipe_blocks").fetchone()[0]
        report["recipe_gaps"] = db.execute("SELECT count(*) FROM recipe_gaps").fetchone()[0]
        report["observation_queue_gaps"] = db.execute(
            "SELECT count(*) FROM data_gaps WHERE reason='observation_queue' AND from_at<? AND to_at>?",
            (end_epoch_ms, start_epoch_ms),
        ).fetchone()[0]
        if energy:
            report["energy_rows_by_step_ms"] = dict(db.execute(
                "SELECT bucket_ms, count(*) FROM energy_buckets GROUP BY bucket_ms"
            ))
            report["live_energy_rows"] = db.execute(
                "SELECT count(*) FROM energy_buckets WHERE bucket_ms=10000 AND started_at>=? AND eu_lo>0",
                (start_epoch_ms // 10_000 * 10_000,),
            ).fetchone()[0]
        if not db.execute("SELECT sqlite_compileoption_used('ENABLE_DBSTAT_VTAB')").fetchone()[0]:
            return report
        if energy:
            report["energy_tables_and_indexes_mib"] = mib(db.execute(
                "SELECT COALESCE(SUM(d.pgsize),0) FROM dbstat d JOIN sqlite_schema s ON s.name=d.name"
                " WHERE s.tbl_name IN ('energy_buckets','energy_coverage','energy_ticks')"
            ).fetchone()[0])
        bytes_used = db.execute(
            "SELECT COALESCE(SUM(d.pgsize),0) FROM dbstat d JOIN sqlite_schema s ON s.name=d.name"
            " WHERE s.tbl_name='metric_buckets'"
        ).fetchone()[0]
        report["metric_table_and_indexes_mib"] = mib(bytes_used)
        if rows:
            buckets = MACHINE_COUNT * (24 * 60 + 29 * 24 * 4)
            report["continuous_30_day_metric_only_mib_estimate"] = mib(bytes_used / rows * buckets)
    return report


def run(args):
    # 游戏内提醒的类型签名会在初始化时加载 IChatComponent。
    minecraft = ROOT / "build/rfg/recompiled_minecraft-1.7.10.jar"
    classpath = os.pathsep.join(str(path.resolve()) for path in (args.jar, args.log4j_api, args.log4j_core, minecraft))
    with tempfile.TemporaryDirectory(prefix="gtnhmonitor-backend-load-") as work:
        scratch = Path(work)
        classes = scratch / "classes"
        subprocess.run(
            [str(args.javac.resolve()), "--release", "8", "-Xlint:-options", "-encoding", "UTF-8", "-cp", classpath,
             "-d", str(classes), str(Path(__file__).with_name("BackendLoadFixture.java"))],
            cwd=ROOT, check=True,
        )
        recording = scratch / "backend.jfr"
        jvm_profile = f"-XX:StartFlightRecording=filename={recording},settings=profile,dumponexit=true"
        fixture = Fixture(
            [str(args.java.resolve()), "-Xms128m", "-Xmx384m", "-XX:ActiveProcessorCount=4",
             "--enable-native-access=ALL-UNNAMED"]
            + (["-Dsun.net.httpserver.nodelay=true"] if args.http_nodelay else [])
            + ([jvm_profile] if args.jfr else [])
            + ["-Dfile.encoding=UTF-8", "-cp", str(classes) + os.pathsep + classpath,
             "dev.ruikoto.gtnhmonitor.bootstrap.BackendLoadFixture", str(scratch)]
            + ([str(args.display_pack.resolve())] if args.display_pack else [])
        )
        try:
            port = int(fixture.expect("READY ", timeout=45))
            idle_first = metrics(fixture.ask("BASELINE", "METRICS "))
            time.sleep(2)
            idle_last = metrics(fixture.ask("SAMPLE", "METRICS "))
            energy = args.profile == "energy"
            fixture.ask("SEED ENERGY" if energy else "SEED", "SEEDED", timeout=180)
            sessions = 0 if args.profile == "offline" else CLIENTS
            cookies = [register_session(fixture, port, index) for index in range(sessions)]
            if energy:
                probes = probe_energy(port, cookies)
            fixture.ask("BURST" if args.burst else "START", "STARTED")
            first = None
            final = None
            samples = []
            begin = time.monotonic() + args.warmup
            end = begin + args.seconds
            collector = Collector(begin)
            with ThreadPoolExecutor(max_workers=CLIENTS) as pool:
                clients = [
                    pool.submit(simulate_browser, port, index, cookie, collector, end, args.profile)
                    for index, cookie in enumerate(cookies)
                ]
                time.sleep(max(0, begin - time.monotonic()))
                start_epoch_ms = int(time.time() * 1000)
                first = metrics(fixture.ask("SAMPLE", "METRICS "))
                samples.append(first)
                while time.monotonic() < end:
                    time.sleep(max(0, min(0.5, end - time.monotonic())))
                    samples.append(metrics(fixture.ask("SAMPLE", "METRICS ")))
                final = samples[-1]
                end_epoch_ms = int(time.time() * 1000)
                for client in clients:
                    client.result()
            fixture.send("STOP")
            retained = metrics(fixture.expect("METRICS "))
            persisted = int(fixture.expect("PERSISTED "))
            artifact = args.jar.resolve().relative_to(ROOT) if args.jar.resolve().is_relative_to(ROOT) else args.jar.name
            requests = {
                name: {"count": len(samples), "p95_ms": percentile(samples, 0.95), "p99_ms": percentile(samples, 0.99),
                       "headers_p95_ms": percentile(collector.headers[name], 0.95)}
                for name, samples in sorted(collector.latencies.items())
            }
            extra_heap = max(0, retained["heap_bytes"] - idle_first["heap_bytes"])
            report = {
                "artifact": str(artifact),
                "java": subprocess.check_output([str(args.java.resolve()), "--version"], text=True).splitlines()[0],
                "machines": MACHINE_COUNT, "authenticated_clients": sessions, "profile": args.profile, "burst": args.burst,
                "http_nodelay": args.http_nodelay,
                "heap_limit_mib": 384, "visible_cpus": 4,
                "warmup_seconds": args.warmup, "duration_seconds": args.seconds,
                "measurement_start_epoch_ms": start_epoch_ms, "measurement_end_epoch_ms": end_epoch_ms,
                "display_pack": bool(args.display_pack), "icon_responses_including_warmup": collector.icons,
                "http": requests, "errors": dict(collector.errors), "complete_polls": collector.polls,
                "payload_mib": mib(collector.bytes),
                "route_mib": {k: mib(v) for k, v in collector.transfer.items()},
                "allocated_mib_s": mib(final["allocated"] - first["allocated"]) / args.seconds,
                "http_allocated_mib_s": mib(final["http_allocated"] - first["http_allocated"]) / args.seconds,
                "gc_ms": final["gc_ms"] - first["gc_ms"],
                "freshness_p95_ms": percentile(collector.freshness, 0.95),
                "freshness_samples": len(collector.freshness),
                "process_cpu_cores_idle": average_cores(idle_first, idle_last),
                "process_cpu_cores_load": average_cores(first, final),
                "heap_idle_after_gc_mib": mib(idle_first["heap_bytes"]),
                "heap_retained_increase_mib": mib(extra_heap),
                "heap_peak_sampled_mib": mib(max(sample["heap_bytes"] for sample in samples)),
                "published_observations": retained["observations"], "persisted_latest_machines": persisted,
                "measured_observations": final["observations"] - first["observations"],
                "dropped_machines": retained["dropped_machines"], "dropped_faults": retained["dropped_faults"],
            }
            report.update(sqlite_measurement(scratch / "game-monitor-data", start_epoch_ms, end_epoch_ms, energy))
            expected = retained["observations"] * 7 // 8
            if args.burst:
                frames = min(12, retained["observations"] // MACHINE_COUNT)
                expected += frames * (3 * MACHINE_COUNT - MACHINE_COUNT * 7 // 8)
            report["passed"] = (
                not collector.errors and collector.polls >= sessions
                and (not sessions or collector.freshness and report["freshness_p95_ms"] <= 3000) and extra_heap <= MAX_MIB * 1024 * 1024
                and report["measured_observations"] >= MACHINE_COUNT * (args.seconds - 2)
                and persisted == MACHINE_COUNT and retained["machines"] == MACHINE_COUNT
                and retained["storage_ready"] and not retained["dropped_machines"] and not retained["dropped_faults"]
                and report["observation_queue_gaps"] == 0 and report["recipe_gaps"] == 0
                and report["recipe_runs"] == retained["runs"] == expected
                and (not sessions or not args.display_pack or collector.icons > 0)
            )
            if energy:
                report["energy_probes"] = probes
                report["passed"] = report["passed"] and report["live_energy_rows"] > 0 and all(
                    requests.get("/statistics/energy/" + preset, {}).get("p95_ms", math.inf)
                    <= (500 if preset == "30d" else 200)
                    for preset in ENERGY_ROUTES
                )
            return report
        finally:
            fixture.close()
            if args.jfr and recording.is_file():
                shutil.copyfile(recording, args.jfr)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True, help="重混淆后带依赖的服务端 JAR")
    parser.add_argument("--javac", type=Path, required=True, help="本地 JDK 25 javac")
    parser.add_argument("--java", type=Path, required=True, help="本地 Java 26 java")
    parser.add_argument("--log4j-api", type=Path, required=True)
    parser.add_argument("--log4j-core", type=Path, required=True)
    parser.add_argument("--profile", choices=("legacy", "browser", "fleet", "offline", "energy"), default="legacy")
    parser.add_argument("--http-nodelay", action="store_true", help="仅在压测 JVM 关闭 JDK HTTP 服务的 Nagle 算法，定位响应头后的传输耗时")
    parser.add_argument("--burst", action="store_true", help="前 12 秒每秒额外提交两轮配方")
    parser.add_argument("--seconds", type=int, default=45)
    parser.add_argument("--warmup", type=int, default=8)
    parser.add_argument("--output", type=Path, help="可选 JSON 结果路径")
    parser.add_argument("--jfr", type=Path, help="可选 JVM 分配诊断记录。建议另跑一轮，避免影响主要结果。")
    parser.add_argument("--display-pack", type=Path, help="可选显示资源包。压测只读使用索引和图标。")
    args = parser.parse_args()
    if not 6 <= args.seconds <= 600 or not 0 <= args.warmup <= 120:
        parser.error("压测须持续 6 到 600 秒，预热不超过 120 秒")
    if not all(path.is_file() for path in (args.jar, args.javac, args.java, args.log4j_api, args.log4j_core)):
        parser.error("请使用已存在的构建产物、Java 和 Log4J 依赖")
    if args.display_pack and not (args.display_pack / "resources.sqlite").is_file():
        parser.error("显示包目录缺少 resources.sqlite")
    report = run(args)
    result = json.dumps(report, ensure_ascii=False, indent=2)
    if args.output:
        args.output.write_text(result + "\n", encoding="utf-8")
    print(result)
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())

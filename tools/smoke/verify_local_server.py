#!/usr/bin/env python3
"""在已接受 EULA 的本机 GTNH 2.9.2 实例验证服务端 MOD。"""

from __future__ import annotations

import argparse
from collections import Counter
from contextlib import ExitStack, contextmanager
import errno
import fcntl
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import sqlite3
import subprocess
import time
import uuid
import zipfile
import zlib

from fml_client import HOST, USERNAME, joined_without_monitor, probe_without_monitor


ROOT = Path(__file__).resolve().parents[2]
LOCAL = ROOT / ".local"
FIXTURE = LOCAL / "gtnh-test-server"
RUNTIME = LOCAL / "tools/jdk-26.0.2.1+1-jre/bin/java"
BOOTSTRAP = "lwjgl3ify-forgePatches.jar"
MAX_PROCESS_ARGUMENT_BYTES = 128 * 1024
COORDINATES = (0, 64, 0)
RECIPE_COORDINATES = (1, 64, 0)
STEAM_COORDINATES = (2, 64, 0)
STEAM_OWNERLESS_COORDINATES = (3, 64, 0)
STEAM_BASELINE_COORDINATES = (4, 64, 0)
STEAM_SINGLE_COORDINATES = (5, 64, 0)
MACERATOR_LV = 301
END_STONE = 121
GT_NBT_VERSION = 509054277
STEAM_MACERATOR = 31041
BRONZE_MACERATOR = 106
FIXTURE_JAR = "gtmon-smoke-fixtures.jar"
MULTIBLOCK_COORDINATES = (8, 64, 0)
INDUSTRIAL_MACERATOR = 15539
WEB_USERNAME = "SmokeViewer"
TELEPORT_USERNAME = "GtMonTpSmoke"
TELEPORT_MACHINE = (40, 112, 8)


def check(condition: bool, message: str) -> None:
    if not condition:
        raise RuntimeError(message)


def read_properties(path: Path) -> dict[str, str]:
    rows = path.read_text(encoding="utf-8").splitlines()
    return {
        key: value
        for row in rows
        if row and not row.startswith("#")
        for key, equal, value in (row.partition("="),)
        if equal
    }


def available_ports() -> tuple[int, int]:
    with socket.socket() as game, socket.socket() as http:
        game.bind((HOST, 0))
        http.bind((HOST, 0))
        return game.getsockname()[1], http.getsockname()[1]


def other_server_running(fixture: Path, proc: Path = Path("/proc")) -> bool:
    bootstrap = (fixture / BOOTSTRAP).resolve()
    for folder in proc.iterdir():
        if not folder.name.isdecimal():
            continue
        try:
            if (folder / "cwd").resolve(strict=True) != fixture:
                continue
            with (folder / "cmdline").open("rb") as stream:
                raw = stream.read(MAX_PROCESS_ARGUMENT_BYTES + 1)
            # 参数未能完整读取时，当前目录的进程仍可能持有隔离实例。
            if len(raw) > MAX_PROCESS_ARGUMENT_BYTES:
                return True
            arguments = raw.split(b"\0")
            for option, operand in zip(arguments, arguments[1:]):
                if option == b"-jar":
                    launcher = fixture / os.fsdecode(operand)
                    if launcher.name == BOOTSTRAP or launcher.resolve() == bootstrap:
                        return True
                    break
        except OSError:
            continue
    return False


@contextmanager
def reserve_fixture(fixture: Path):
    lock_path = fixture / ".gtmon-smoke.lock"
    with lock_path.open("a", encoding="utf-8") as lock:
        try:
            fcntl.flock(lock.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as exc:
            if exc.errno in (errno.EACCES, errno.EAGAIN):
                raise RuntimeError("另一个冒烟进程已锁定这个实例") from exc
            raise
        check(not other_server_running(fixture), "隔离实例正在运行，无法并行启动")
        yield


@contextmanager
def stage_file(target: Path, original: Path):
    check(not target.is_symlink(), "拒绝覆盖符号链接：" + str(target))
    if target.exists():
        check(target.is_file(), "预期普通文件：" + str(target))
        shutil.copy2(target, original)
    try:
        yield target
    finally:
        if original.exists():
            shutil.copy2(original, target)
        elif target.exists():
            target.unlink()


class LocalServer:
    def __init__(self, java: Path, fixture: Path, log: Path, heap: str, *, scenarios: tuple[str, ...] = ()):
        self.java = java
        self.fixture = fixture
        self.log = log
        self.heap = heap
        self.scenarios = scenarios
        self.output = None
        self.process = None

    def __enter__(self) -> LocalServer:
        self.output = self.log.open("wb")
        try:
            self.process = subprocess.Popen(
                [
                    str(self.java),
                    "-Xms1G",
                    "-Xmx" + self.heap,
                    "-XX:ActiveProcessorCount=4",
                    "-Dfml.readTimeout=180",
                    *(["-Xlog:gc,safepoint:stdout:time,uptime"] if "tick_perf" in self.scenarios else []),
                    "-Duser.language=en",
                    *(f"-Dgtnhmonitor.smoke.{scenario}=true" for scenario in self.scenarios),
                    "@java9args.txt",
                    "-jar",
                    BOOTSTRAP,
                    "nogui",
                ],
                cwd=self.fixture,
                stdin=subprocess.PIPE,
                stdout=self.output,
                stderr=subprocess.STDOUT,
            )
        except BaseException:
            self.output.close()
            raise
        return self

    def __exit__(self, exc_type, *_details):
        try:
            assert self.process is not None
            if self.process.poll() is None:
                self.command("stop")
                try:
                    self.process.wait(timeout=60)
                except subprocess.TimeoutExpired:
                    self.process.terminate()
                    try:
                        self.process.wait(timeout=20)
                    except subprocess.TimeoutExpired:
                        self.process.kill()
                        self.process.wait(timeout=20)
                    raise RuntimeError("隔离服务端未在 60 秒内完成停服") from None
            if exc_type is None and self.process.returncode != 0:
                raise RuntimeError(f"隔离服务端退出码 {self.process.returncode}。日志：{self.log}")
        finally:
            if self.process is not None and self.process.stdin is not None:
                self.process.stdin.close()
            if self.output is not None:
                self.output.close()

    def command(self, command: str) -> None:
        assert self.process is not None and self.process.stdin is not None
        self.process.stdin.write((command + "\n").encode("utf-8"))
        self.process.stdin.flush()

    def tail(self) -> str:
        with self.log.open("rb") as stream:
            stream.seek(max(0, self.log.stat().st_size - 192 * 1024))
            return stream.read().decode("utf-8", errors="replace")

    def wait_for(self, description: str, predicate, *, seconds: int) -> object:
        assert self.process is not None
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            if self.process.poll() is not None:
                break
            result = predicate()
            if result:
                return result
            time.sleep(0.25)
        tail = "\n".join(self.tail().splitlines()[-16:])
        code = self.process.poll()
        status = f"服务端退出码 {code}" if code is not None else f"等待超过 {seconds} 秒"
        raise RuntimeError(f"{description}未通过（{status}）。日志：{self.log}\n{tail}")

    def ready(self, timeout: int) -> None:
        self.wait_for(
            "GTNH 2.9.2 启动及监控数据库就绪",
            lambda: "数据库就绪" in self.tail() and "Done (" in self.tail(),
            seconds=timeout,
        )


def response(port: int, method: str, path: str, headers: dict[str, str] | None = None, json_body: dict | None = None):
    client = http.client.HTTPConnection(HOST, port, timeout=5)
    try:
        request_headers = dict(headers or {})
        payload = None
        if json_body is not None:
            request_headers["Content-Type"] = "application/json"
            payload = json.dumps(json_body, ensure_ascii=False).encode("utf-8")
        client.request(method, path, body=payload, headers=request_headers)
        reply = client.getresponse()
        return reply.status, reply.getheaders(), reply.read(1024 * 1024)
    finally:
        client.close()


def verify_http(port: int) -> dict[str, str]:
    status, _, body = response(port, "GET", "/healthz")
    check(status == 200 and json.loads(body) == {"status": "ok"}, "HTTP 存活检查失败")
    status, _, body = response(port, "GET", "/")
    check(status == 200 and b"<html" in body.lower(), "JAR 未提供内嵌网页")
    for path in ("overview", "machines", "groups", "silences", "faults", "faults?state=history", "statistics"):
        status, _, _ = response(port, "GET", "/api/v1/" + path)
        check(status == 200, f"访客查询 {path} 失败，HTTP {status}")
    for path in ("auth/me", "me/favorites", "audit", "admin/audit"):
        status, _, _ = response(port, "GET", "/api/v1/" + path)
        check(status == 401, f"访客能够读取需登录的接口 {path}，HTTP {status}")

    credentials = {"username": WEB_USERNAME, "password": secrets.token_urlsafe(18)}
    status, _, _ = response(
        port, "POST", "/api/v1/auth/register", {"Origin": "https://invalid.local.test"}, credentials
    )
    check(status == 403, "网页注册未拒绝外部 Origin")
    origin = {"Origin": f"http://{HOST}:{port}"}
    registered = website_session(port, "register", origin, credentials)
    profile = viewer_profile(port, registered)
    status, _, _ = response(port, "GET", "/api/v1/admin/audit", registered)
    check(status == 403, "普通网站账号能够读取管理日志")
    status, _, _ = response(port, "POST", "/api/v1/auth/logout", {**origin, **registered})
    check(status == 403, "注销接口未校验 CSRF 凭据")
    status, _, _ = response(port, "POST", "/api/v1/auth/logout",
                            {**origin, **registered, "X-CSRF-Token": profile["csrfToken"]})
    check(status == 204, "注销网站会话失败")
    status, _, _ = response(port, "GET", "/api/v1/auth/me", registered)
    check(status == 401, "退出后原会话仍可使用")

    viewer = website_session(port, "login", origin, credentials)
    login_profile = viewer_profile(port, viewer)
    check(login_profile["accountId"] == profile["accountId"], "再次登录未识别原网站账号")
    status, _, body = response(port, "POST", "/api/v1/me/minecraft/challenges",
                               {**origin, **viewer, "X-CSRF-Token": login_profile["csrfToken"]})
    check(status == 201 and json.loads(body).get("code"), "创建游戏身份绑定码失败")
    status, _, body = response(port, "POST", "/api/v1/me/minecraft/challenges/complete",
                               {**origin, **viewer, "X-CSRF-Token": login_profile["csrfToken"]})
    check(status == 200 and json.loads(body).get("status") == "pending", "未获正版游戏确认的绑定未保持待定")
    print("内嵌网页、访客查询、网站注册与登录、会话授权和游戏绑定待确认：通过", flush=True)
    return viewer


def website_session(port: int, action: str, origin: dict[str, str], credentials: dict[str, str]) -> dict[str, str]:
    status, headers, _ = response(port, "POST", "/api/v1/auth/" + action, origin, credentials)
    cookie = next((value for key, value in headers
                   if key.lower() == "set-cookie" and value.startswith("gtmon_session=")), None)
    check(status == 204 and cookie is not None, f"网站 {action} 未建立会话，HTTP {status}")
    return {"Cookie": cookie.partition(";")[0]}


def viewer_profile(port: int, viewer: dict[str, str]) -> dict:
    status, _, body = response(port, "GET", "/api/v1/auth/me", viewer)
    check(status == 200, f"未读到网站会话，HTTP {status}")
    profile = json.loads(body)
    check(profile.get("accountId") and profile.get("username") == WEB_USERNAME and profile.get("role") == "viewer"
          and profile.get("csrfToken") and not profile.get("playerId"), "网站会话身份或角色异常")
    return profile


def verify_guest_fault(port: int, machine_id: str, incident_id: int, state: str,
                       machine_name: str | None = None) -> None:
    status, _, body = response(port, "GET", f"/api/v1/faults?state={state}&machineId={machine_id}")
    listed = next((row for row in json.loads(body).get("items", []) if row.get("id") == incident_id), None)
    check(status == 200 and listed is not None,
          f"访客看不到 {state} 列表中的真实电力故障，HTTP {status}")
    status, _, body = response(port, "GET", f"/api/v1/faults/{incident_id}")
    detail = json.loads(body)
    check(status == 200 and detail.get("id") == incident_id and detail.get("kind") == "ELECTRIC_POWER_LOSS"
          and "deliveries" not in detail, f"访客故障详情或投递隐私异常，HTTP {status}")
    if machine_name is not None:
        check(listed.get("machineName") == detail.get("machineName") == machine_name,
              f"{state} 故障列表或详情的机器名没有应用中文资源包：{listed.get('machineName')} / "
              f"{detail.get('machineName')}，预期 {machine_name}")


def verify_acknowledgement_requires_binding(port: int, viewer: dict[str, str], incident_id: int) -> None:
    origin = {"Origin": f"http://{HOST}:{port}"}
    path = f"/api/v1/faults/{incident_id}/ack"
    status, _, _ = response(port, "POST", path, origin)
    check(status == 401, "没有网站会话也能确认故障")
    profile = viewer_profile(port, viewer)
    status, _, body = response(port, "POST", path, {**origin, **viewer, "X-CSRF-Token": profile["csrfToken"]})
    check(status == 403 and json.loads(body).get("code") == "account_binding_required",
          f"未完成绑定的网站账号能够确认真实故障，HTTP {status}")
    status, _, body = response(port, "GET", f"/api/v1/faults/{incident_id}")
    check(status == 200 and json.loads(body).get("acknowledgedAt") is None, "被拒绝的确认请求改变了故障状态")


def verify_display_pack(port: int, machine_id: str) -> str:
    status, _, body = response(port, "GET", f"/api/v1/machines/{machine_id}")
    check(status == 200, f"资源包机器详情失败，HTTP {status}")
    detail = json.loads(body)
    display = detail.get("display", {})
    name = display.get("name", "")
    check(re.search(r"[\u3400-\u9fff]", name) is not None and name != detail.get("name"),
          f"真实 GT 机器没有显示中文名称：{display}")
    status, _, body = response(port, "GET", "/api/v1/machines")
    check(status == 200, f"资源包机器列表失败，HTTP {status}")
    rows = json.loads(body)["items"]
    check(any(row.get("machineId") == machine_id and row.get("display") == display for row in rows),
          "机器列表未展示详情对应的中文和双材质图标")
    status, _, body = response(port, "GET", "/api/v1/fleet")
    page = json.loads(body)
    check(status == 200 and len(page["catalog"]) == len(page["states"]), "机器目录与状态数量不符")
    position = next(i for i, entry in enumerate(page["catalog"]) if entry["machineId"] == machine_id)
    check(page["catalog"][position].get("display") == display, "机器目录和详情的材质不一致")
    status, _, body = response(port, "GET", "/api/v1/fleet?catalog=" + page["catalogVersion"])
    update = json.loads(body)
    check(status == 200 and "catalog" not in update and update["states"][position]["availability"] == "LOADED",
          "目录未变化时应仅返回对应的机器状态")
    variants = display.get("icons", {})
    check(variants.get("vanilla") != variants.get("modernity"), "此研磨机的原版与 Modernity 图标应不同")
    for variant in ("vanilla", "modernity"):
        url = display.get("icons", {}).get(variant, "")
        check(re.fullmatch(r"/api/v1/resources/[0-9a-f]{64}", url) is not None, f"{variant} 图标路径缺失：{url}")
        status, headers, body = response(port, "GET", url)
        cache = dict((key.lower(), value) for key, value in headers).get("cache-control", "")
        max_age = re.search(r"(?:^|,\s*)max-age=(\d+)", cache)
        check(status == 200 and body.startswith(b"\x89PNG\r\n\x1a\n")
              and "immutable" in cache and max_age and int(max_age[1]) >= 604800,
              f"{variant} 图标响应或缓存头不合预期：HTTP {status}，{cache}")
    print(f"真实 GT 机器「{name}」在列表和详情显示中文，两套按需 PNG 具备长效缓存", flush=True)
    return name


def sql_rows(database: Path, statement: str, parameters: tuple = ()) -> list[sqlite3.Row]:
    if not database.exists():
        return []
    connection = sqlite3.connect(database.as_uri() + "?mode=ro", uri=True, timeout=1)
    try:
        connection.row_factory = sqlite3.Row
        return connection.execute(statement, parameters).fetchall()
    finally:
        connection.close()


def simulate_missing_identity(world: Path, machine_id: str) -> None:
    """仅在本次生成的隔离世界中隐藏末地石研磨机的两个 UUID 标签，保留另一台作对照。"""
    check(world.parent == FIXTURE and re.fullmatch(r"gtmon-smoke-[0-9a-f]{12}-World", world.name),
          "只能更改本次隔离世界的身份测试数据")
    region = world / "region/r.0.0.mca"
    check(region.resolve() == region, "隔离世界区域路径不符")
    with region.open("r+b") as stream:
        entry = stream.read(4)  # 两台测试机器均位于区块 (0,0)
        offset = int.from_bytes(entry[:3], "big") * 4096
        capacity = entry[3] * 4096
        check(offset >= 8192 and capacity > 0, "测试区块未保存")
        stream.seek(offset)
        size = int.from_bytes(stream.read(4), "big")
        check(1 < size <= capacity - 4 and stream.read(1) == b"\x02", "测试区块压缩格式不符")
        data = zlib.decompress(stream.read(size - 1))
        raw = uuid.UUID(machine_id).bytes
        for suffix, value in ((b"Most", raw[:8]), (b"Least", raw[8:])):
            tag = b"gtnhmonitor:machineUuid" + suffix + value
            check(data.count(tag) == 1, "找不到唯一的测试机身份标签")
            data = data.replace(tag, b"_" + tag[1:])
        encoded = zlib.compress(data)
        check(len(encoded) + 5 <= capacity, "模拟身份丢失超出原区块空间")
        stream.seek(offset)
        stream.write((len(encoded) + 1).to_bytes(4, "big") + b"\x02" + encoded)


def live_machine(database: Path, *, different_from: str | None = None) -> sqlite3.Row | None:
    rows = sql_rows(
        database,
        "SELECT machine_id,world_id,run_id,activity,meta_id FROM machines"
        " WHERE dimension=0 AND x=? AND y=? AND z=? AND meta_id=? AND availability='LOADED'"
        " AND run_id=(SELECT max(id) FROM server_runs) AND (? IS NULL OR machine_id<>?)"
        " ORDER BY observed_at DESC LIMIT 1",
        (*COORDINATES, MACERATOR_LV, different_from, different_from),
    )
    return rows[0] if rows else None


def faults(database: Path, machine: str) -> list[sqlite3.Row]:
    return sql_rows(
        database,
        "SELECT id,kind,gt_reason,baseline,ended_at,end_change FROM fault_incidents"
        " WHERE machine_id=? ORDER BY id",
        (machine,),
    )


def recorded_recipe(database: Path) -> sqlite3.Row | None:
    rows = sql_rows(
        database,
        "SELECT m.machine_id,m.world_id,r.recipe_json FROM machines m JOIN machine_state_events e USING(machine_id)"
        " JOIN recipe_snapshots r ON r.id=e.recipe_id WHERE m.dimension=0 AND m.x=? AND m.y=? AND m.z=?"
        " AND m.meta_id=? AND e.activity='RUNNING' ORDER BY e.id DESC LIMIT 1",
        (*RECIPE_COORDINATES, MACERATOR_LV),
    )
    return rows[0] if rows else None


def build_fixture(fixture: Path, javac: Path, output: Path, scenarios: tuple[str, ...]) -> Path:
    filenames = {"steam": "SteamFixtureMod.java", "multiblock": "ParallelRecipeFixtureMod.java",
                 "teleport": "TeleportFixtureMod.java", "tick_perf": "TickPerformanceFixtureMod.java"}
    sources = [Path(__file__).resolve().with_name(filenames[scenario]) for scenario in scenarios]
    classes = output / "fixture-classes"
    classes.mkdir()
    libraries = [
        ROOT / "build/rfg/srg_merged_minecraft.jar",
        ROOT / "build/rfg/recompiled_minecraft-1.7.10.jar",
        fixture / "mods/gregtech-5.09.54.277.jar",
        fixture / "mods/appliedenergistics2-rv3-beta-1104-GTNH.jar",
        fixture / "mods/structurelib-1.4.47.jar",
        fixture / "mods/gtnhlib-0.11.58.jar",
        fixture / "mods/modularui-1.3.4.jar",
        fixture / "mods/modularui2-2.3.97-1.7.10.jar",
    ]
    check(javac.is_file() and all(path.is_file() for path in libraries),
          "测试探针需要本机 JDK javac 和 Gradle 生成的 RFG 依赖")
    subprocess.run(
        [str(javac), "--release", "8", "-Xlint:-options", "-encoding", "UTF-8",
         "-cp", ":".join(map(str, libraries)), "-d", str(classes), *map(str, sources)],
        check=True,
    )
    jar = output / FIXTURE_JAR
    with zipfile.ZipFile(jar, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        for entry in classes.rglob("*.class"):
            archive.write(entry, entry.relative_to(classes).as_posix())
    return jar


def measure_ticks(server: LocalServer, database: Path) -> None:
    print("布置 1,000 台 LV 研磨机，预热 200 tick，测量后续 2,400 tick", flush=True)
    for index in range(1000):
        server.command(
            f"setblock {index % 40 - 20} 160 {index // 40 - 12} gregtech:gt.blockmachines 0 replace "
            f"{{mID:{MACERATOR_LV}s,nbtVersion:{GT_NBT_VERSION},mStoredEnergy:8000L,mWorks:0b,"
            f"Inventory:[{{IntSlot:5,id:{END_STONE}s,Count:64b,Damage:0s}}]}}"
        )
        if index % 50 == 49:
            time.sleep(0.1)
    server.wait_for(
        "发现全部性能测试机器",
        lambda: sql_rows(database, "SELECT count(*) AS n FROM machines WHERE dimension=0 AND y=160 "
                         "AND availability='LOADED' AND meta_id=301 AND run_id=(SELECT max(id) FROM server_runs)")[0]["n"]
        == 1000,
        seconds=90,
    )
    server.command("setblock 0 161 0 minecraft:wool 1")
    match = server.wait_for(
        "实机采集开销测量",
        lambda: re.search(r"GTMon Tick Fixture: results (\{[^\n]+\})", server.tail()),
        seconds=360,
    )
    report = json.loads(match[1])
    # 持续供电且配方不变。首轮提交和首次扣能之间即使恰好被采样，也不应拆出单独的加工段。
    recipe_counts = sql_rows(database, """
        SELECT count(*) AS machines, sum(commits) AS commits, min(commits) AS minimum, sum(segments) AS segments
        FROM (
            SELECT b.machine_key, sum(b.entries) AS commits, count(DISTINCT b.segment_id) AS segments
            FROM recipe_blocks b
            JOIN recipe_machines r ON r.id=b.machine_key
            JOIN machines m ON m.machine_id=r.machine_id
            WHERE m.dimension=0 AND m.y=160 AND m.meta_id=301 AND b.run_id=(SELECT max(id) FROM server_runs)
            GROUP BY b.machine_key
        )
    """)[0]
    report["recipes"] = dict(recipe_counts)
    (server.log.parent / "tick-performance.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    print(f"实机采集统计 {report}", flush=True)
    check(report["ticks"] == 2400 and report["min_active"] >= 900, "性能测试样本不足或存在加工未推进的采样窗口")
    check(recipe_counts["machines"] == 1000 and recipe_counts["minimum"] >= 6, "测试机器的配方提交数不足")
    check(recipe_counts["segments"] == 1000, "连续加工同一配方的机器出现了多余的加工段")


def verify_steam(server: LocalServer, database: Path) -> None:
    position = " ".join(map(str, STEAM_COORDINATES))
    # 通过控制台放置的机器也需要有效属主，让 GT 自带的停机通知能查找玩家队伍。
    offline_uuid = uuid.UUID(
        bytes=hashlib.md5(f"OfflinePlayer:{USERNAME}".encode("utf-8"), usedforsecurity=False).digest(), version=3,
    )
    server.command(
        f"setblock {position} gregtech:gt.blockmachines 0 replace "
        f'{{mID:{STEAM_MACERATOR}s,mWorks:0b,mOwnerName:"{USERNAME}",mOwnerUuid:"{offline_uuid}"}}'
    )
    server.wait_for(
        "空蒸汽供应触发 GT 自身 POWER_LOSS",
        lambda: "GTMon Steam Fixture: GT running tick recorded POWER_LOSS" in server.tail(),
        seconds=45,
    )
    verify_steam_incident(server, database, STEAM_COORDINATES, baseline=False)

    position = " ".join(map(str, STEAM_OWNERLESS_COORDINATES))
    server.command(f"setblock {position} gregtech:gt.blockmachines 0 replace {{mID:{STEAM_MACERATOR}s,mWorks:0b}}")
    server.wait_for(
        "无属主的机器在 GT 原生通知异常前已记下 POWER_LOSS",
        lambda: "GTMon Steam Fixture: GT set POWER_LOSS before its ownerless notification failed" in server.tail(),
        seconds=45,
    )
    verify_steam_incident(server, database, STEAM_OWNERLESS_COORDINATES, baseline=False)

    position = " ".join(map(str, STEAM_BASELINE_COORDINATES))
    server.command(
        f"setblock {position} gregtech:gt.blockmachines 0 replace "
        f'{{mID:{STEAM_MACERATOR}s,mWorks:0b,mWasShutdown:1b,shutDownReasonID:"simple_result",'
        'shutDownReason:{key:"power_loss",wasCritical:1b}}'
    )
    verify_steam_incident(server, database, STEAM_BASELINE_COORDINATES, baseline=True)
    print("真实 GT 缺汽、原生通知异常和已有停机 NBT 均正确记录蒸汽不足", flush=True)

    position = " ".join(map(str, STEAM_SINGLE_COORDINATES))
    server.command(
        f"setblock {position} gregtech:gt.blockmachines 0 replace "
        f"{{mID:{BRONZE_MACERATOR}s,mProgresstime:6,mMaxProgresstime:200,mEUt:8,"
        "mWorks:0b,mActive:1b,mStoredSteam:1800L}"
    )
    server.wait_for("青铜研磨机按每内部蒸汽单位 2 mB 记录运行功率", lambda: sql_rows(database,
        "SELECT 1 FROM machines WHERE dimension=0 AND x=? AND y=? AND z=? AND meta_id=?"
        " AND activity='RUNNING' AND energy_kind='STEAM' AND energy_per_tick=16",
        (*STEAM_SINGLE_COORDINATES, BRONZE_MACERATOR)), seconds=25)


def verify_steam_incident(server: LocalServer, database: Path, coordinates: tuple[int, int, int], *,
                          baseline: bool) -> None:
    records = server.wait_for(
        f"Monitor 记录 {coordinates} 蒸汽供能故障",
        lambda: sql_rows(
            database,
            "SELECT m.energy_kind,f.kind,f.gt_reason,f.baseline FROM machines m JOIN fault_incidents f USING(machine_id)"
            " WHERE m.dimension=0 AND m.x=? AND m.y=? AND m.z=? AND m.meta_id=? ORDER BY f.id",
            (*coordinates, STEAM_MACERATOR),
        ),
        seconds=35,
    )
    check(
        [tuple(record) for record in records] == [("STEAM", "STEAM_SUPPLY_LOSS", "power_loss", int(baseline))],
        f"{coordinates} 的蒸汽故障分类、原始原因、基线或数量错误：{[dict(record) for record in records]}",
    )


def verify_multiblock(server: LocalServer, database: Path, web_port: int) -> str:
    x, y, z = MULTIBLOCK_COORDINATES
    owner = uuid.UUID(
        bytes=hashlib.md5(f"OfflinePlayer:{USERNAME}".encode("utf-8"), usedforsecurity=False).digest(), version=3,
    )
    pieces = ((x, y, INDUSTRIAL_MACERATOR), (x - 1, y, 71), (x + 1, y, 81),
              (x - 1, y + 1, 42), (x + 1, y + 1, 90), (x - 1, y + 5, 91))
    for px, py, meta in pieces:
        # 直接从 NBT 放置时，GT 会把未指定等级的控制器按旧版 T2 兼容。
        tier = ",mTier:1b" if meta == INDUSTRIAL_MACERATOR else ""
        server.command(
            f"setblock {px} {py} {z} gregtech:gt.blockmachines 0 replace "
            f'{{mID:{meta}s,nbtVersion:{GT_NBT_VERSION},mWorks:0b,mOwnerName:"{USERNAME}",mOwnerUuid:"{owner}"{tier}}}'
        )

    def current_run():
        rows = sql_rows(database,
            "SELECT m.machine_id,m.snapshot_json,r.recipe_json FROM machines m"
            " JOIN recipe_snapshots r ON r.id=m.recipe_id"
            " WHERE m.x=? AND m.y=? AND m.z=? AND m.dimension=0 AND m.meta_id=? AND m.activity='RUNNING'",
            (*MULTIBLOCK_COORDINATES, INDUSTRIAL_MACERATOR),
        )
        if not rows:
            return None
        snapshot = json.loads(rows[0]["snapshot_json"])
        status, _, body = response(web_port, "GET", f"/api/v1/machines/{rows[0]['machine_id']}")
        check(status == 200, f"访客查询工业研磨机详情失败，HTTP {status}")
        detail = json.loads(body)
        if not detail.get("pendingOutputs") or snapshot["progress"] <= 0:
            return None
        return snapshot, json.loads(rows[0]["recipe_json"]), detail

    snapshot, recipe, detail = server.wait_for("已成型工业研磨机实际并行加工", current_run, seconds=60)
    check(snapshot["formed"] and snapshot["parallel"] == 2 and snapshot["runSequence"] > 0
          and 0 < snapshot["progress"] < snapshot["maxProgress"] and snapshot["energyPerTick"] < 0,
          f"SQLite 中的多方块结构、并行、推进或耗能不正确：{snapshot}")
    check(detail.get("consumptionPerTick") == str(-int(detail["energyPerTick"])),
          "工业研磨机的多方块耗电未正确转为正数")
    check(snapshot.get("voltageTier") == detail.get("voltageTier") == 2,
          "安装 MV 能源仓的工业研磨机在运行时应归入 MV")
    # 维护仓的内部等级是 1，但它没有额定电压。旁边的能源仓必须仍显示 MV。
    for meta, expected in ((90, None), (42, 2)):
        rows = server.wait_for(f"发现工业研磨机部件 {meta}", lambda: sql_rows(database,
            "SELECT machine_id,snapshot_json FROM machines WHERE dimension=0 AND x=? AND y=? AND z=?"
            " AND meta_id=? AND availability='LOADED'", (x + 1 if meta == 90 else x - 1, y + 1, z, meta)), seconds=15)
        status, _, body = response(web_port, "GET", f"/api/v1/machines/{rows[0]['machine_id']}")
        check(status == 200 and json.loads(rows[0]["snapshot_json"]).get("voltageTier") == expected
              and json.loads(body).get("voltageTier") == expected, f"工业研磨机部件 {meta} 的电压等级错误")
    check(detail["parallel"] == detail["recipe"]["parallel"] == 2 and detail["runSequence"] == snapshot["runSequence"],
          "网页与 SQLite 的并行数或加工周期不同")
    check(any(entry["registryId"] == "minecraft:end_stone" and entry["amount"] == "1" for entry in recipe["inputs"]),
          f"SQLite 中的原始配方不是一份末地石：{recipe}")
    dust = next((entry for entry in recipe["outputs"] if "endstone" in entry["name"].lower()), None)
    check(dust is not None and dust["amount"] == "1", f"原始配方的末地石粉产物异常：{recipe}")
    matching = sum(int(entry["amount"]) for entry in detail["pendingOutputs"]
                   if (entry["registryId"], entry["metadata"]) == (dust["registryId"], dust["metadata"]))
    check(matching == 2, f"网页待输出末地石粉数量应为 2：{detail['pendingOutputs']}")
    server.wait_for("并行配方实际耗电并向 GT 输出总线排料",
                    lambda: "GTMon Parallel Fixture: output bus received two dusts and drew" in server.tail(),
                    seconds=45)
    server.wait_for("加工完成后待机的工业研磨机不再显示上一轮耗能", lambda: sql_rows(database,
        "SELECT 1 FROM machines WHERE machine_id=? AND activity='IDLE' AND energy_per_tick IS NULL",
        (snapshot["machineId"],)), seconds=15)
    status, _, body = response(web_port, "GET", f"/api/v1/machines/{snapshot['machineId']}")
    check(status == 200 and "energyPerTick" not in json.loads(body), "待机机器详情仍显示上一轮耗能")
    check(json.loads(body).get("voltageTier") == 2, "待机时应保留 MV 供电等级")

    print(f"工业研磨机结构成型；SQLite 并行 2，进度 {snapshot['progress']}/{snapshot['maxProgress']}，"
          f"耗电 {-snapshot['energyPerTick']} EU/t，"
          "配方模板与网页实际待输出正确；GT 已耗电并完成排料", flush=True)
    return snapshot["machineId"]


def verify_maintenance(server: LocalServer, database: Path, web_port: int, machine_id: str) -> None:
    x, y, z = MULTIBLOCK_COORDINATES
    control = f"{x} {y} {z - 4}"

    def observed():
        return sql_rows(database, "SELECT id,gt_reason,ended_at FROM fault_incidents"
                        " WHERE machine_id=? AND kind='MAINTENANCE_FAILURE'", (machine_id,))

    def reason(expected: str):
        rows = observed()
        return rows[0] if len(rows) == 1 and rows[0]["gt_reason"] == expected else None

    server.command(f"setblock {control} minecraft:wool 1")
    initial = server.wait_for("待机的工业研磨机记录维护缺失", lambda: reason("缺 1 项：扳手"), seconds=15)
    status, _, body = response(web_port, "GET", f"/api/v1/machines/{machine_id}")
    state = json.loads(body)
    check(status == 200 and state.get("activity") == "IDLE" and state.get("faultKind") == "MAINTENANCE_FAILURE",
          "待机工业研磨机的活动状态和维护告警未分开记录")
    check(initial["ended_at"] is None, "未维修的维护故障已关闭")
    server.command(f"setblock {control} minecraft:wool 2")
    updated = server.wait_for("已开启的维护故障更新工具清单", lambda: reason("缺 2 项：扳手、螺丝刀"), seconds=15)
    check(updated["id"] == initial["id"] and updated["ended_at"] is None, "更新工具清单时更换或关闭了故障")
    server.command(f"setblock {control} minecraft:air")
    server.wait_for("工具恢复后关闭同一维护故障",
                    lambda: any(row["id"] == initial["id"] and row["ended_at"] is not None for row in observed()),
                    seconds=15)
    print("真实多方块待机仍报告维护缺陷，工具明细更新和修复沿用同一条故障", flush=True)


def verify_hatch_upgrade(server: LocalServer, database: Path, machine_id: str) -> None:
    x, y, z = MULTIBLOCK_COORDINATES
    # 拆下 MV 能源仓，再在同一位置安装 HV 仓，检查同一控制器的下一次有效观测。
    hatch = f"{x - 1} {y + 1} {z}"
    server.command(f"setblock {hatch} minecraft:air")
    server.wait_for("缺少能源仓的结构失去电压等级", lambda: sql_rows(database,
        "SELECT 1 FROM machines WHERE machine_id=? AND formed=0"
        " AND json_extract(snapshot_json,'$.voltageTier') IS NULL", (machine_id,)), seconds=45)
    server.command(f"setblock {hatch} gregtech:gt.blockmachines 0 replace "
                   f"{{mID:43s,nbtVersion:{GT_NBT_VERSION},mFacing:2s}}")
    server.wait_for("升级能源仓的工业研磨机归入 HV", lambda: sql_rows(database,
        "SELECT 1 FROM machines WHERE machine_id=? AND formed=1"
        " AND json_extract(snapshot_json,'$.voltageTier')=3", (machine_id,)), seconds=45)
    print("工业研磨机拆下 MV 能源仓后等级清空，安装 HV 能源仓后归入 HV", flush=True)


def verify_teleport(server: LocalServer, database: Path, game_port: int, web_port: int,
                    coverage_path: Path | None) -> None:
    x, y, z = TELEPORT_MACHINE
    origin = {"Origin": f"http://{HOST}:{web_port}"}
    stage = (0.5, 64.0, 5.5)
    slab_landing = (x + 2.5, y - 0.5, z + 0.5)
    solid_landing = (x - 1.5, float(y), z + 0.5)

    def block(px: int, py: int, pz: int, name: str) -> None:
        server.command(f"setblock {px} {py} {pz} minecraft:{name}")

    server.command("gamerule doFireTick false")
    server.command(f"setblock {x} {y} {z} gregtech:gt.blockmachines 0 replace {{mID:{MACERATOR_LV}s,mWorks:0b}}")
    block(0, 63, 5, "stone")
    # 近处两个支撑一个着火，另一个没有完整的站立净空。柱顶高于搜索范围。
    block(x - 1, y - 1, z, "netherrack")
    block(x - 1, y, z, "fire")
    block(x + 1, y - 1, z, "stone")
    for roof in range(y + 1, y + 6):
        block(x + 1, roof, z, "stone")
    block(x + 2, y - 1, z, "stone_slab")

    machine_rows = server.wait_for("发现传送用 GT 机器", lambda: sql_rows(database,
        "SELECT machine_id FROM machines WHERE dimension=0 AND x=? AND y=? AND z=? AND availability='LOADED'",
        TELEPORT_MACHINE), seconds=90)
    machine_id = machine_rows[0]["machine_id"]
    path = f"/api/v1/machines/{machine_id}/teleport"
    cookie = website_session(web_port, "register", origin,
                             {"username": "SmokeTraveler", "password": secrets.token_urlsafe(18)})

    def profile() -> dict:
        status, _, body = response(web_port, "GET", "/api/v1/auth/me", cookie)
        account = json.loads(body)
        check(status == 200 and account.get("role") == "viewer" and account.get("csrfToken"),
              f"读取传送用普通账号失败，HTTP {status}")
        return account

    csrf = profile()["csrfToken"]
    authenticated = {**origin, **cookie, "X-CSRF-Token": csrf}

    def reject(expected_status: int, error: str, headers: dict[str, str]) -> None:
        status, _, body = response(web_port, "POST", path, headers)
        check(status == expected_status and json.loads(body).get("code") == error,
              f"传送应拒绝 {error}，实际 HTTP {status} {body.decode('utf-8', 'replace')}")

    reject(401, "login_required", origin)
    reject(403, "account_binding_required", authenticated)
    with joined_without_monitor(game_port, TELEPORT_USERNAME) as player:
        server.wait_for("隔离玩家通过 FML 进入游戏及开启真实指令校验",
                        lambda: "enabled online command check after isolated player login" in server.tail(), seconds=30)

        def reset_player() -> None:
            server.command(f"tp {TELEPORT_USERNAME} {' '.join(map(str, stage))}")
            player.wait_for_landing(stage)

        server.command(f"gamemode 0 {TELEPORT_USERNAME}")
        reset_player()
        status, _, body = response(web_port, "POST", "/api/v1/me/minecraft/challenges", authenticated)
        challenge = json.loads(body).get("code")
        check(status == 201 and challenge, f"申请传送测试账号绑定码失败，HTTP {status}")
        player.command(f"/gtmon account bind {challenge}")
        player.wait_for_chat("身份已确认")
        status, _, body = response(web_port, "POST", "/api/v1/me/minecraft/challenges/complete", authenticated)
        check(status == 200 and json.loads(body).get("status") == "bound", "游戏内确认后未绑定网站账号")
        bound = profile()
        player_id = uuid.UUID(bytes=hashlib.md5(
            f"OfflinePlayer:{TELEPORT_USERNAME}".encode("utf-8"), usedforsecurity=False).digest(), version=3)
        check(bound.get("playerId") == str(player_id), "网站账号没有绑定到真实 FML 测试玩家 UUID")
        authenticated["X-CSRF-Token"] = bound["csrfToken"]

        reject(403, "csrf_failed", {**origin, **cookie})
        reject(403, "account_binding_required", authenticated)
        player.command(f"/gtmon tp {machine_id}")
        player.wait_for_landing(slab_landing)

        block(x + 2, y - 1, z, "air")
        block(x - 2, y - 1, z, "stone")
        reset_player()
        player.command(f"/gtmon tp {machine_id}")
        player.wait_for_landing(solid_landing)

        block(x - 2, y - 1, z, "air")
        reset_player()
        player.command(f"/gtmon tp {machine_id}")
        player.wait_for_chat("机器附近没有可安全站立的落点")
        end_machine = server.wait_for("发现末地传送用 GT 机器", lambda: sql_rows(database,
            "SELECT machine_id FROM machines WHERE dimension=1 AND x=8 AND y=220 AND z=8 AND availability='LOADED'"),
            seconds=45)
        end_id = end_machine[0]["machine_id"]
        end_landing = (10.5, 220.0, 8.5)
        player.command(f"/gtmon tp {end_id}")
        player.wait_for_landing(end_landing, dimension=1)
        # 再经实际聊天指令从末地离开，验证不会走原版的末地通关流程。
        blocks_before = server.tail().count("Block placed")
        block(x - 2, y - 1, z, "stone")
        server.wait_for("返程落点设置", lambda: server.tail().count("Block placed") > blocks_before, seconds=15)
        player.command(f"/gtmon tp {machine_id}")
        player.wait_for_landing(solid_landing, dimension=0)

        if coverage_path is not None:
            server.command(f"gtmon admin grant {player_id}")

            def coverage_response():
                client = http.client.HTTPConnection(HOST, web_port, timeout=5)
                try:
                    client.request("GET", "/api/v1/admin/coverage", headers=cookie)
                    reply = client.getresponse()
                    if reply.status == 403:
                        return None
                    check(reply.status == 200, f"真实 GT 机器注册名单失败，HTTP {reply.status}")
                    return json.loads(reply.read(4 * 1024 * 1024))
                finally:
                    client.close()

            coverage = server.wait_for("读取真实 GT 注册名单", coverage_response, seconds=15)
            coverage_path.write_text(json.dumps(coverage, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
            print(f"已记录 {len(coverage)} 项真实 GT 机器注册数据：{coverage_path}", flush=True)
    server.wait_for("传送测试玩家退出且悬空沙柱在测试期间保持原位",
                    lambda: "unsupported two-block sand column stayed in place" in server.tail()
                    and f"{TELEPORT_USERNAME} left the game" in server.tail(), seconds=30)
    server.wait_for("同一玩家的传送结果写入操作日志", lambda: Counter(row["target"] for row in sql_rows(
        database, "SELECT target FROM audit_events WHERE scope='personal' AND action='teleport_machine'"
        " AND result='done' AND actor=?", (str(player_id),))) == {machine_id: 3, end_id: 1}, seconds=15)
    print("网页传送拒绝未双重绑定的账号；真实 FML 玩家经聊天指令选取半砖和实心落点、"
          "拒绝危险区域并完成主世界与末地往返", flush=True)


def verify_tst_coverage(coverage: list[dict]) -> None:
    baseline = Path(__file__).with_name("tst-0.8.6-coverage.json")
    expected = json.loads(baseline.read_text(encoding="utf-8"))
    actual = {}
    for row in coverage:
        if row["machineClass"].startswith("com.Nxer.TwistSpaceTechnology."):
            key = str(row["metaId"])
            check(key not in actual, f"TST 重复注册型号 {key}")
            actual[key] = [row["machineClass"], row["adapter"], row["recipe"]]
    missing = sorted(expected.keys() - actual.keys())
    added = sorted(actual.keys() - expected.keys())
    changed = sorted(key for key in expected.keys() & actual.keys() if expected[key] != actual[key])
    check(not (missing or added or changed),
          f"TST 0.8.6 注册清单不匹配，缺失 {missing}，新增 {added}，类或分类变化 {changed}")
    print(f"TST 0.8.6 的 {len(actual)} 个型号、机器类、适配器及配方分类与基线一致", flush=True)


def verify_structure_fault(server: LocalServer, database: Path, web_port: int, machine_id: str) -> None:
    # 重启后首次采样可能仍为 BLOCKED，等 GT 完成结构检查再核对故障。
    def fault_visible():
        status, _, body = response(web_port, "GET", f"/api/v1/machines/{machine_id}")
        check(status == 200, f"读取 BloodyHell 详情失败，HTTP {status}")
        detail = json.loads(body)
        return (detail.get("machineId") == machine_id and detail.get("formed") is False
                and detail.get("activity") == "FAULTED" and detail.get("faultKind") == "STRUCTURE_INCOMPLETE"
                and faults(database, machine_id))

    records = server.wait_for("BloodyHell 网页和数据库记录结构不完整", fault_visible, seconds=45)
    check(len(records) == 1 and records[0]["kind"] == "STRUCTURE_INCOMPLETE"
          and records[0]["gt_reason"] == "structure_incomplete" and records[0]["ended_at"] is None,
          f"BloodyHell 结构故障重复、原因错误或提前恢复，记录数 {len(records)}")
    print("BloodyHell 未成型，网页和数据库均已记录结构不完整", flush=True)


def verify_bloody_hell(server: LocalServer, database: Path, web_port: int) -> str:
    rows = server.wait_for("发现 TST BloodyHell 控制器", lambda: sql_rows(database,
        "SELECT machine_id FROM machines WHERE dimension=0 AND x=12 AND y=64 AND z=0 AND meta_id=19061"
        " AND availability='LOADED' AND run_id=(SELECT max(id) FROM server_runs)"), seconds=60)
    machine_id = rows[0]["machine_id"]
    status, _, body = response(web_port, "GET", f"/api/v1/machines/{machine_id}")
    detail = json.loads(body)
    check(status == 200 and detail.get("metaId") == 19061 and detail.get("availability") == "LOADED"
          and detail.get("machineClass", "").endswith(".TST_BloodyHell")
          and [detail.get(key) for key in ("dimension", "x", "y", "z")] == [0, 12, 64, 0]
          and detail.get("activity") not in (None, "UNKNOWN"), "BloodyHell 的网页身份、位置或状态错误")
    print(f"BloodyHell {machine_id} 已采样，状态 {detail['activity']}", flush=True)
    return machine_id


def run(fixture: Path, java: Path, jar: Path, heap: str, timeout: int, only_runtime: bool,
        javac: Path, scenarios: tuple[str, ...], display_pack: Path | None = None, tst: bool = False) -> None:
    check(fixture == FIXTURE and fixture == FIXTURE.resolve(), "只允许操作已明确授权的 .local/gtnh-test-server")
    check(all((fixture / name).resolve() == fixture / name for name in ("mods", "config")),
          "隔离实例的 MOD 和配置目录必须在实例内")
    check(jar.is_relative_to(ROOT / "build" / "libs"), "JAR 必须来自当前仓库 build/libs")
    check(re.fullmatch(r"gtnhmonitor-.+\.jar", jar.name) is not None and not jar.name.endswith(
        ("-dev-dev.jar", "-preshadow.jar", "-sources.jar")
    ), "请选择重混淆的 GTNH Monitor 服务端 JAR")
    check(read_properties(fixture / "eula.txt").get("eula", "").lower() == "true", "隔离实例尚未接受 EULA")
    check((fixture / BOOTSTRAP).is_file() and (fixture / "java9args.txt").is_file(), "缺少官方 GTNH 启动文件")
    check((fixture / "mods" / "gregtech-5.09.54.277.jar").is_file(), "测试需要 GregTech 5.09.54.277")
    check(java.is_file() and jar.is_file(), "Java 或 MOD JAR 不存在")
    check(re.fullmatch(r"[2-4]G", heap) is not None, "本机测试堆内存限制为 2G 到 4G")
    check(30 <= timeout <= 420, "服务端启动超时必须在 30 至 420 秒之间")

    name = "gtmon-smoke-" + uuid.uuid4().hex[:12]
    output = LOCAL / name
    output.mkdir(mode=0o700)
    database = output / "data" / "monitor.db"
    level_name = name + "-World"
    game_port, web_port = available_ports()
    properties = fixture / "server.properties"
    config = fixture / "config" / "gtnhmonitor.json"
    with reserve_fixture(fixture), ExitStack() as cleanup:
        existing = list((fixture / "mods").glob("gtnhmonitor-*.jar"))
        check(len(existing) <= 1, "隔离实例有多份 GTNH Monitor JAR，先确认版本")
        # 日期版本每次构建都会变化。沿用隔离实例的唯一安装路径，退出时由 stage_file 恢复。
        jar_destination = existing[0] if existing else fixture / "mods" / jar.name
        cleanup.enter_context(stage_file(properties, output / "original-server.properties"))
        cleanup.enter_context(stage_file(config, output / "original-gtnhmonitor.json"))
        cleanup.enter_context(stage_file(jar_destination, output / "original-monitor.jar"))
        fixture_destination = fixture / "mods" / FIXTURE_JAR
        check(not fixture_destination.exists(), "隔离实例已有测试探针 JAR，需先确认归属")
        if scenarios:
            fixture_jar = build_fixture(fixture, javac, output, scenarios)
            cleanup.enter_context(stage_file(fixture_destination, output / "original-smoke-fixtures.jar"))
            shutil.copyfile(fixture_jar, fixture_destination)
        original = read_properties(properties)
        original.update({
            "server-ip": HOST,
            "server-port": str(game_port),
            "enable-query": "false",
            "enable-rcon": "false",
            "snooper-enabled": "false",
            "white-list": "false",
            "online-mode": "false",
            "level-name": level_name,
            "level-type": "FLAT",
            "generator-settings": "2;7,2x3,2;1;",
            "level-seed": "5938",
            "generate-structures": "false",
            "allow-nether": "false",
            "spawn-npcs": "false",
            "spawn-animals": "false",
            "spawn-monsters": "false",
            "gamemode": "1",
            "view-distance": "4",
            "spawn-protection": "0",
        })
        properties.write_text("".join(f"{key}={value}\n" for key, value in original.items()), encoding="utf-8")
        settings = {
            "web": {"enabled": True, "bindAddress": HOST, "port": web_port},
            "storage": {"dataDirectory": str(database.parent)},
            "qq": {"enabled": False},
        }
        if display_pack is not None:
            settings["assets"] = {"path": str(display_pack)}
        config.write_text(json.dumps(settings, indent=2) + "\n", encoding="utf-8")
        multiblock_id = None
        shutil.copyfile(jar, jar_destination)
        print(f"隔离实例和日志：{output}", flush=True)
        tick_scenario = ("tick_perf",) if "tick_perf" in scenarios else ()
        initial_scenarios = scenarios if only_runtime else tuple(s for s in scenarios if s != "tick_perf")
        with LocalServer(java, fixture, output / "start.log", heap, scenarios=initial_scenarios) as first:
            first.ready(timeout)
            viewer = verify_http(web_port)
            # 先把生成式状态设置到已加载的主世界出生点，再在该出生点完成 FML 握手。
            first.command("setworldspawn 0 64 0")
            count = probe_without_monitor(game_port)
            first.wait_for(
                "真实 FML 服务端接纳模拟玩家",
                lambda: any(
                    USERNAME in line and "logged in with entity id" in line for line in first.tail().splitlines()
                ),
                seconds=30,
            )
            print(f"FML 探针公布 {count} 个其他模组，未公布 Monitor，已进入 Join Game", flush=True)
            if only_runtime:
                if tick_scenario:
                    measure_ticks(first, database)
                return
            fixture_position = " ".join(map(str, COORDINATES))
            first.command(
                f"setblock {fixture_position} gregtech:gt.blockmachines 0 replace "
                "{mID:301s,mProgresstime:6,mMaxProgresstime:300,mEUt:16,mWorks:0b,mActive:1b,mStoredEnergy:0L}"
            )
            machine = first.wait_for("发现 LV 研磨机", lambda: live_machine(database), seconds=90)
            machine_id = machine["machine_id"]
            world_id = machine["world_id"]
            machine_name = verify_display_pack(web_port, machine_id) if display_pack is not None else None
            original_faults = first.wait_for("检测到 GT 单方块能量请求失败", lambda: faults(database, machine_id), seconds=45)
            check(
                len(original_faults) == 1 and original_faults[0]["kind"] == "ELECTRIC_POWER_LOSS"
                and original_faults[0]["baseline"] == 0 and original_faults[0]["ended_at"] is None,
                "电力故障没有成为唯一的实时未恢复事件",
            )
            incident_id = original_faults[0]["id"]

            def faulted_machine_detail():
                status, _, body = response(web_port, "GET", f"/api/v1/machines/{machine_id}")
                if status != 200:
                    return None
                detail = json.loads(body)
                return detail if detail.get("activity") == "FAULTED" else None

            detail = first.wait_for("访客详情显示真实电力故障", faulted_machine_detail, seconds=15)
            check(detail.get("machineId") == machine_id and "energyPerTick" not in detail,
                  "供能失败的机器仍显示当前耗能")
            check(detail.get("voltageTier") == 1, "缺电的 LV 研磨机应保留 LV 等级")
            check(detail.get("machineTypeKey") == "basicmachine.macerator" and detail.get("machineTypeName") == "研磨机",
                  "研磨机未按跨电压种类分类")
            verify_guest_fault(web_port, machine_id, incident_id, "current", machine_name)
            verify_acknowledgement_requires_binding(web_port, viewer, incident_id)
            print("访客可读真实电力故障，未完成绑定的账号无法确认", flush=True)
            recipe_position = " ".join(map(str, RECIPE_COORDINATES))
            first.command(
                f"setblock {recipe_position} gregtech:gt.blockmachines 0 replace "
                f"{{mID:{MACERATOR_LV}s,nbtVersion:{GT_NBT_VERSION},mStoredEnergy:8000L,mWorks:0b,"
                f"Inventory:[{{IntSlot:5,id:{END_STONE}s,Count:1b,Damage:0s}}]}}"
            )
            committed = first.wait_for("已供电研磨机提交末地石配方", lambda: recorded_recipe(database), seconds=45)
            recipe = json.loads(committed["recipe_json"])
            check(
                committed["machine_id"] != machine_id and committed["world_id"] == world_id
                and any(entry["registryId"] == "minecraft:end_stone" for entry in recipe["inputs"])
                and any("endstone" in re.sub(r"\s+", "", entry["name"].lower())
                        and "dust" in entry["name"].lower() for entry in recipe["outputs"])
                and recipe["durationTicks"] > 0,
                f"GT 提交的末地石配方不完整或材料不匹配：{recipe}",
            )
            status, _, body = response(web_port, "GET", f"/api/v1/machines/{committed['machine_id']}/history")
            check(status == 200 and any(event.get("activity") == "RUNNING" and event.get("recipe")
                                       for event in json.loads(body)["events"]),
                  f"访客查询真实配方历史失败，HTTP {status}")
            def committed_history():
                status, _, body = response(web_port, "GET",
                    f"/api/v1/recipes?machineId={committed['machine_id']}&q=end_stone")
                check(status == 200, f"访客查询逐次配方失败，HTTP {status}")
                return [row for row in json.loads(body)["items"] if row["source"] == "commit"]

            runs = first.wait_for("逐次配方提交持久化", committed_history, seconds=15)
            check(len(runs) == 1 and runs[0]["recipe"]["parallel"] == 1, "研磨机提交重复或并行数错误")
            status, _, body = response(web_port, "GET",
                f"/api/v1/recipes?view=segments&machineId={committed['machine_id']}&q=end_stone")
            segments = [row for row in json.loads(body)["items"] if row["source"] == "commit"]
            check(status == 200 and len(segments) == 1 and segments[0]["count"] == 1
                  and segments[0]["segmentId"] == runs[0]["segmentId"], "合并加工段与逐次提交不一致")
            status, _, body = response(web_port, "GET",
                f"/api/v1/recipes?view=runs&segmentId={segments[0]['segmentId']}&recipeId={segments[0]['recipeId']}")
            check(status == 200 and [row["id"] for row in json.loads(body)["items"]] == [runs[0]["id"]],
                  "展开加工段未能还原原始提交")
            print("已供电 LV 研磨机实际启动末地石加工，访客可查看合并和逐次配方历史", flush=True)

            def metered_recipe():
                status, _, body = response(web_port, "GET",
                    "/api/v1/statistics/energy?groupBy=type&voltageTier=1&machineTypeKey=basicmachine.macerator")
                check(status == 200, f"访客用电统计请求失败，HTTP {status}")
                report = json.loads(body)
                return report if int(report["totalEu"]) > 0 else None

            energy = first.wait_for("LV 研磨机在已结束的 10 秒桶中产生耗电", metered_recipe, seconds=35)
            check(energy["bucketMs"] == 10_000 and energy["averageEut"] > 0
                  and energy["ranking"][0]["key"] == "basicmachine.macerator"
                  and sum(int(value or 0) for value in energy["series"][0]["eu"]) == int(energy["totalEu"]),
                  "真实研磨机用电统计分类或积分不符")
            print(f"LV 研磨机分时耗电与合计一致，已观测 {energy['totalEu']} EU", flush=True)
            if "steam" in scenarios:
                verify_steam(first, database)
            if "multiblock" in scenarios:
                multiblock_id = verify_multiblock(first, database, web_port)
                verify_maintenance(first, database, web_port, multiblock_id)
                verify_hatch_upgrade(first, database, multiblock_id)
            coverage_path = output / "machine-coverage.json"
            if "teleport" in scenarios:
                verify_teleport(first, database, game_port, web_port,
                                coverage_path if display_pack is not None or tst else None)
            if tst:
                coverage = json.loads(coverage_path.read_text(encoding="utf-8"))
                verify_tst_coverage(coverage)
                first.command("setblock 12 64 0 gregtech:gt.blockmachines 0 replace "
                              f"{{mID:19061s,nbtVersion:{GT_NBT_VERSION},mWorks:0b}}")
                bloody_hell_id = verify_bloody_hell(first, database, web_port)

        simulate_missing_identity(fixture / level_name, committed["machine_id"])
        with LocalServer(java, fixture, output / "restart.log", heap, scenarios=tick_scenario) as second:
            second.ready(timeout)
            viewer_profile(web_port, viewer)
            if tst:
                check(verify_bloody_hell(second, database, web_port) == bloody_hell_id, "重启后 BloodyHell 身份改变")
                verify_structure_fault(second, database, web_port, bloody_hell_id)
            loaded = second.wait_for("重启后重新发现测试机器", lambda: live_machine(database), seconds=90)
            check(
                loaded["machine_id"] == machine_id and loaded["world_id"] == world_id
                and loaded["run_id"] != machine["run_id"],
                "服务器重启后机器 UUID 或世界 UUID 未保留",
            )
            second.wait_for("缺失 UUID 的研磨机恢复原身份", lambda: sql_rows(database,
                "SELECT 1 FROM machines WHERE machine_id=? AND run_id=? AND availability='LOADED'",
                (committed["machine_id"], loaded["run_id"])), seconds=45)
            check(len(sql_rows(database, "SELECT machine_id FROM machines WHERE dimension=0 AND x=? AND y=? AND z=?",
                               RECIPE_COORDINATES)) == 1, "身份恢复生成了重复机器")
            print("NBT 缺失的研磨机恢复原 UUID，数据库无重复机器", flush=True)
            restarted_runs = committed_history()
            check(len(restarted_runs) == 1 and restarted_runs[0]["id"] == runs[0]["id"]
                  and not restarted_runs[0]["running"], "重启后逐次配方丢失、重复或沿用运行状态")
            original_faults = faults(database, machine_id)
            check(
                len(original_faults) == 1 and original_faults[0]["id"] == incident_id
                and original_faults[0]["ended_at"] is None,
                "重启造成电力故障丢失、重复或提前恢复",
            )
            second.command(f"setblock {fixture_position} minecraft:air")
            second.wait_for(
                "移除机器后标记已移除",
                lambda: sql_rows(database, "SELECT 1 FROM machines WHERE machine_id=? AND availability='REMOVED'",
                                 (machine_id,)),
                seconds=35,
            )
            second.wait_for(
                "移除机器后关闭未结束故障",
                lambda: sql_rows(database, "SELECT 1 FROM fault_incidents WHERE id=? AND end_change='REMOVED'",
                                 (incident_id,)),
                seconds=35,
            )
            verify_guest_fault(web_port, machine_id, incident_id, "history", machine_name)
            if machine_name is not None:
                status, _, body = response(web_port, "GET", "/api/v1/statistics")
                ranks = json.loads(body).get("machineRanks", [])
                check(status == 200 and any(row.get("machineId") == machine_id and row.get("name") == machine_name
                                            for row in ranks), "统计排行中的已拆除机器没有使用中文名")
                print("机器拆除后，故障历史与统计排行仍显示中文名称", flush=True)
            second.command(
                f"setblock {fixture_position} gregtech:gt.blockmachines 0 replace {{mID:{MACERATOR_LV}s,mWorks:0b}}"
            )
            replanted = second.wait_for(
                "同坐标重新放置得到新机器 UUID",
                lambda: live_machine(database, different_from=machine_id),
                seconds=45,
            )
            check(replanted["world_id"] == world_id, "同一世界内的设备监控身份错位")
            print("重启保留机器/世界 UUID 与故障；拆除结束故障，同坐标重放生成新 UUID", flush=True)
            if multiblock_id is not None:
                second.wait_for(
                    "重启后工业研磨机成型且保留身份与已加工配方",
                    lambda: sql_rows(database,
                        "SELECT 1 FROM machines m WHERE m.machine_id=? AND m.availability='LOADED' AND m.formed=1"
                        " AND json_extract(m.snapshot_json,'$.voltageTier')=3"
                        " AND m.run_id=(SELECT max(id) FROM server_runs) AND EXISTS ("
                        " SELECT 1 FROM machine_state_events e WHERE e.machine_id=m.machine_id"
                        " AND e.run_id=? AND e.formed=1 AND e.recipe_id IS NOT NULL)",
                        (multiblock_id, machine["run_id"])),
                    seconds=45,
                )
                print("重启保留工业研磨机身份、成型结构与上轮配方历史", flush=True)
            if tick_scenario:
                measure_ticks(second, database)
        if tst:
            check(len(faults(database, bloody_hell_id)) == 1, "停服前 BloodyHell 出现重复故障")
        runs = sql_rows(database, "SELECT id,stopped_at FROM server_runs ORDER BY id")
        check(len(runs) == 2 and all(row["stopped_at"] for row in runs), "数据库未写入两次正常停服时间")
        print("两次本地停服均通过游戏控制台完成", flush=True)


def default_mod_jar(libs: Path) -> Path:
    # 固定宽度的北京时间可直接排序，不让旧版、开发包或中间产物参与选择。
    releases = (p for p in libs.glob("gtnhmonitor-*.jar")
                if re.fullmatch(r"gtnhmonitor-\d{4}\.\d{2}\.\d{2}\.\d{6}\.jar", p.name) and p.is_file())
    latest = max(releases, default=None)
    if latest is None:
        raise ValueError("未找到日期版本的正式 JAR，请先构建或指定 --jar")
    return latest


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", type=Path, default=RUNTIME, help="测试用 Temurin 26 java")
    parser.add_argument("--jar", type=Path, help="默认选择 build/libs 中日期版本最新的正式包")
    parser.add_argument("--heap", default="4G", help="Java 测试实例堆，默认 4G")
    parser.add_argument("--startup-timeout", type=int, default=240)
    parser.add_argument("--runtime-only", action="store_true", help="仅验证启动、HTTP 和 FML 握手")
    parser.add_argument("--tick-perf", action="store_true", help="增加 1,000 台实机，预热后测量 2,400 tick 的监控开销")
    parser.add_argument("--steam", action="store_true", help="另验证 GT 蒸汽控制器真实缺汽分支")
    parser.add_argument("--multiblock", action="store_true", help="另验证成型工业研磨机的真实并行加工")
    parser.add_argument("--teleport", action="store_true", help="另以真实 FML 玩家验证两种安全传送及拒绝场景")
    parser.add_argument("--tst", action="store_true", help="验证已安装的 TST 0.8.6，复用传送探针读取管理清单")
    parser.add_argument("--display-pack", type=Path, help="验证指定双材质外置资源包的真实机器中文与缓存")
    parser.add_argument("--javac", type=Path, default=Path(shutil.which("javac") or Path.home() / "tools/jdk25/bin/javac"),
                        help="测试探针使用的 JDK javac")
    args = parser.parse_args()
    if args.tst:
        args.teleport = True
    scenarios = tuple(name for name in ("steam", "multiblock", "teleport") if getattr(args, name))
    if args.runtime_only and (scenarios or args.display_pack):
        parser.error("--runtime-only 不能与额外实机验证同时使用")
    if args.tick_perf:
        scenarios += ("tick_perf",)
    display_pack = args.display_pack.resolve() if args.display_pack else None
    if display_pack is not None and not display_pack.is_dir():
        parser.error("--display-pack 必须是资源包目录")
    jar = args.jar or default_mod_jar(ROOT / "build" / "libs")
    run(FIXTURE.resolve(), args.java.resolve(), jar.resolve(), args.heap, args.startup_timeout, args.runtime_only,
        args.javac.resolve(), scenarios, display_pack, args.tst)
    print("隔离实例原配置与 MOD JAR 已恢复。正版身份握手需由真实玩家验收。", flush=True)


if __name__ == "__main__":
    main()

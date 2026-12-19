"""从一致的旧版备份中提取拆除证据。只读源库，输出仅供 v10 首次迁移使用。"""
import argparse
import json
import os
from pathlib import Path
import sqlite3
from contextlib import closing
from tempfile import NamedTemporaryFile


def removal_evidence(current, previous):
    """按运行批次校验归属，跳过仍保留在当前库中的拆机记录。"""
    def identity(cx):
        if cx.execute("PRAGMA user_version").fetchone()[0] not in (7, 8, 9):
            raise ValueError("仅支持 v7 至 v9 的备份")
        row = cx.execute("SELECT server_id FROM monitor_identity WHERE id=1").fetchone()
        if not row:
            raise ValueError("缺少监控服务器标识")
        return row[0]

    server = identity(current)
    if server != identity(previous):
        raise ValueError("备份来自其他服务器")
    runs = dict(current.execute("SELECT id,started_at FROM server_runs"))
    query = """SELECT machine_id,world_id,dimension,x,y,z,meta_id,run_id,sequence,
                      COALESCE(removed_at,observed_at),r.started_at
               FROM machines m LEFT JOIN server_runs r ON r.id=m.run_id
               WHERE availability='REMOVED' ORDER BY machine_id LIMIT 100001"""
    missing = []
    for count, row in enumerate(previous.execute(query), 1):
        if count > 100000 or row[10] is None or runs.get(row[7]) != row[10]:
            raise ValueError("历史拆除数量超限或运行批次不一致")
        live = current.execute("SELECT world_id,dimension,x,y,z,meta_id,availability FROM machines WHERE machine_id=?",
                               (row[0],)).fetchone()
        if live is None:
            missing.append(list(row))
        elif tuple(live) != tuple(row[1:7]) + ("REMOVED",):
            raise ValueError("原拆除 UUID 在当前库中出现冲突")
    return [server, len(missing), *missing]


def export_removals(current_file, previous_file, write=False):
    for file in (current_file, previous_file):
        if not file.is_absolute() or file.resolve(strict=True) != file or not file.is_file():
            raise ValueError("数据库路径无效或含符号链接")
    wal = previous_file.with_name(previous_file.name + "-wal")
    if os.path.lexists(wal) and (wal.is_symlink() or wal.stat().st_size):
        raise ValueError("旧备份仍有 WAL，请使用一致的完整备份")
    dest = current_file.with_name(current_file.name + ".removals-v10.json")
    if os.path.lexists(dest):
        raise FileExistsError(dest)
    with closing(sqlite3.connect(current_file.as_uri() + "?mode=ro", uri=True, timeout=1)) as current, \
            closing(sqlite3.connect(previous_file.as_uri() + "?mode=ro&immutable=1", uri=True)) as previous:
        current.execute("BEGIN")
        data = removal_evidence(current, previous)
    if data[1] and write:
        raw = json.dumps(data, separators=(",", ":")).encode("utf-8")
        if len(raw) > 16 * 1024 ** 2:
            raise ValueError("证据文件超出容量限制")
        # 先完整落盘，再用同目录硬链接独占发布。中断不能让半个文件阻塞下次升级。
        out = NamedTemporaryFile(dir=dest.parent, prefix=dest.name + ".", delete=False)
        try:
            with out:
                out.write(raw)
                out.flush()
                os.fsync(out.fileno())
            os.link(out.name, dest)
        finally:
            os.unlink(out.name)
    return data[1]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("current", type=Path, help="当前 v7 至 v9 的 monitor.db 绝对路径")
    parser.add_argument("backup", type=Path, help="已完成一致性备份的旧版 monitor.db 绝对路径")
    parser.add_argument("--write", action="store_true", help="仅停服后使用，在当前库旁独占新建拆除证据文件")
    args = parser.parse_args()
    count = export_removals(args.current, args.backup, args.write)
    print("已导出" if args.write else "待导出", count, "条拆除证据")

import json
from pathlib import Path
import sqlite3
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from uuid import uuid4

from removal_evidence import export_removals


class RemovalEvidenceTest(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.db = Path(tmp.name) / "monitor.db"
        self.source = self.db.with_name("backup.db")
        self.dest = self.db.with_name("monitor.db.removals-v10.json")
        self.server = str(uuid4())
        self.world = str(uuid4())
        self.machine = str(uuid4())
        for path, version in ((self.db, 9), (self.source, 7)):
            with sqlite3.connect(path) as cx:
                cx.executescript(f"""
                    PRAGMA user_version={version};
                    CREATE TABLE monitor_identity(id,server_id);
                    CREATE TABLE server_runs(id,started_at);
                    CREATE TABLE machines(machine_id,world_id,dimension,x,y,z,meta_id,run_id,sequence,
                                          removed_at,observed_at,availability);
                    INSERT INTO server_runs VALUES(12,100);
                """)
                cx.execute("INSERT INTO monitor_identity VALUES(1,?)", (self.server,))
                if version == 7:
                    cx.execute("INSERT INTO machines VALUES(?,?,0,-1,64,2,30,12,501,250,260,'REMOVED')",
                               (self.machine, self.world))
            cx.close()

    def test_preview_and_exclusive_export(self):
        self.assertEqual(export_removals(self.db, self.source), 1)
        self.assertFalse(self.dest.exists())
        self.assertEqual(export_removals(self.db, self.source, True), 1)
        self.assertEqual(json.loads(self.dest.read_text(encoding="utf-8")),
                         [self.server, 1, [self.machine, self.world, 0, -1, 64, 2, 30, 12, 501, 250, 100]])
        self.assertEqual(self.dest.stat().st_mode & 0o777, 0o600)
        with self.assertRaises(FileExistsError):
            export_removals(self.db, self.source, True)

    def test_failed_sync_leaves_no_partial_evidence_and_can_retry(self):
        with patch("removal_evidence.os.fsync", side_effect=OSError("磁盘已满")):
            with self.assertRaisesRegex(OSError, "磁盘已满"):
                export_removals(self.db, self.source, True)
        self.assertEqual(list(self.db.parent.glob(self.dest.name + "*")), [])
        self.assertEqual(export_removals(self.db, self.source, True), 1)

    def test_concurrent_export_wins_without_being_replaced(self):
        def publish_other_file(_):
            self.dest.write_text("已发布", encoding="utf-8")

        with patch("removal_evidence.os.fsync", side_effect=publish_other_file):
            with self.assertRaises(FileExistsError):
                export_removals(self.db, self.source, True)
        self.assertEqual(self.dest.read_text(encoding="utf-8"), "已发布")
        self.assertEqual(list(self.db.parent.glob(self.dest.name + ".*")), [])

    def test_same_id_never_overwrites_current_machine(self):
        with sqlite3.connect(self.db) as cx:
            cx.execute("INSERT INTO machines VALUES(?,?,0,-1,64,2,30,12,501,250,260,'REMOVED')",
                       (self.machine, self.world))
        cx.close()
        self.assertEqual(export_removals(self.db, self.source, True), 0)
        self.assertFalse(self.dest.exists())
        with sqlite3.connect(self.db) as cx:
            cx.execute("UPDATE machines SET availability='LOADED'")
        cx.close()
        with self.assertRaises(ValueError):
            export_removals(self.db, self.source, True)
        self.assertFalse(self.dest.exists())

    def test_foreign_or_divergent_backup_is_rejected(self):
        with sqlite3.connect(self.db) as cx:
            cx.execute("UPDATE server_runs SET started_at=101")
        cx.close()
        with self.assertRaisesRegex(ValueError, "运行批次"):
            export_removals(self.db, self.source, True)
        with sqlite3.connect(self.db) as cx:
            cx.execute("UPDATE monitor_identity SET server_id=?", (str(uuid4()),))
        cx.close()
        with self.assertRaisesRegex(ValueError, "其他服务器"):
            export_removals(self.db, self.source, True)
        self.assertFalse(self.dest.exists())

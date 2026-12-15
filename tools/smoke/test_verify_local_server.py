import os
from pathlib import Path
import tempfile
import unittest

from verify_local_server import BOOTSTRAP, MAX_PROCESS_ARGUMENT_BYTES, default_mod_jar, other_server_running


class FixtureProcessTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="gtmon-smoke-proc-")
        self.addCleanup(temporary.cleanup)
        root = Path(temporary.name)
        self.proc = root / "proc"
        self.proc.mkdir()
        self.fixture = root / "服务器隔离实例"
        self.fixture.mkdir()
        (self.fixture / BOOTSTRAP).touch()

    def test_latest_release_ignores_legacy_and_development_jars(self):
        for suffix in ("0.1.0", "2027.01.01.000000-dev", "2027.01.01.000000-dev-preshadow"):
            (self.fixture / f"gtnhmonitor-{suffix}.jar").touch()
        with self.assertRaises(ValueError):
            default_mod_jar(self.fixture)
        latest = self.fixture / "gtnhmonitor-2026.12.15.000001.jar"
        latest.touch()
        (self.fixture / "gtnhmonitor-2026.12.14.235959.jar").touch()
        self.assertEqual(default_mod_jar(self.fixture), latest)

    def process(self, cwd, *args):
        folder = self.proc / "1234"
        folder.mkdir(exist_ok=True)
        working_directory = folder / "cwd"
        if working_directory.is_symlink():
            working_directory.unlink()
        working_directory.symlink_to(cwd, target_is_directory=True)
        (folder / "cmdline").write_bytes(b"\0".join(map(os.fsencode, args)) + b"\0")

    def test_detects_relative_absolute_and_symlink_launcher(self):
        alias = self.fixture / "启动器.jar"
        alias.symlink_to(BOOTSTRAP)
        for launcher in (BOOTSTRAP, "./" + BOOTSTRAP, self.fixture / BOOTSTRAP, alias.name):
            with self.subTest(launcher=launcher):
                self.process(self.fixture, "java", "-Xmx2G", "-jar", launcher, "nogui")
                self.assertTrue(other_server_running(self.fixture, self.proc))

    def test_ignores_unrelated_processes(self):
        for cwd, args in (
            (self.fixture, ("java", "-jar", "other.jar", BOOTSTRAP)),
            (self.fixture, ("sh", "-c", "查看 " + BOOTSTRAP)),
            (self.proc, ("java", "-jar", self.fixture / BOOTSTRAP)),
        ):
            with self.subTest(cwd=cwd, args=args):
                self.process(cwd, *args)
                self.assertFalse(other_server_running(self.fixture, self.proc))

    def test_reserves_fixture_when_its_arguments_exceed_read_limit(self):
        self.process(self.fixture, "java", b"a" * MAX_PROCESS_ARGUMENT_BYTES, "-jar", BOOTSTRAP)
        self.assertTrue(other_server_running(self.fixture, self.proc))


if __name__ == "__main__":
    unittest.main()

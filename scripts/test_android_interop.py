"""Host-side checks for the USB test runner. No device required."""
import argparse
from contextlib import ExitStack
import importlib.util
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("runner", Path(__file__).with_name("android-interop.py"))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


class RunnerTest(unittest.TestCase):
    def host(self, code):
        stack = ExitStack()
        self.addCleanup(stack.close)
        host = stack.enter_context(subprocess.Popen(
            [sys.executable, "-u", "-c", code], stdin=subprocess.PIPE,
            stdout=subprocess.PIPE, bufsize=0))
        stack.callback(runner.stop, host)
        return host

    def test_control_and_revoke(self):
        host = self.host("""
import time
for request in ['healthy', 'attention', 'devices', 'revoke android']:
    assert input() == request
    if request == 'devices':
        print('CLI-1 android')
    else:
        print('o', end='')
        time.sleep(.01)
        print('k')
""")
        for action in ("healthy", "attention", "revoke"):
            runner.control(host, action)
        self.assertEqual(host.wait(timeout=2), 0)

    def test_no_complete_line(self):
        for code, action in [("", "healthy"), ("print('o', end='')", "attention"),
                             ("", "revoke"), ("print('android'); input()", "revoke")]:
            with self.subTest(code=code, action=action):
                host = self.host(f"import time; input()\n{code}\ntime.sleep(10)")
                with self.assertRaises(TimeoutError):
                    runner.control(host, action, timeout=.3)

    def test_eof_and_failed_response(self):
        for code in ["input()", "input(); print('bad')", "input(); print('o', end='')"]:
            with self.assertRaises(RuntimeError):
                runner.control(self.host(code), "healthy")

    def test_explicit_local_executable(self):
        with tempfile.TemporaryDirectory(dir=".") as directory:
            path = Path(directory) / "test host"
            path.write_text("#!/bin/sh\necho local\n")
            for invalid in [directory, path, path.with_suffix(".missing")]:
                with self.assertRaises(argparse.ArgumentTypeError):
                    runner.executable(invalid)
            path.chmod(0o700)
            previous = os.getcwd()
            try:
                os.chdir(directory)
                with patch.dict(os.environ, PATH="/usr/bin"):
                    resolved = runner.executable("./test host")
                    self.assertEqual(resolved, Path.cwd() / "test host")
                    self.assertEqual(runner.executable(resolved), resolved)
                    self.assertEqual(subprocess.check_output([resolved]), b"local\n")
            finally:
                os.chdir(previous)

    def test_startup_timeout_cleans_up_host_and_directory(self):
        with tempfile.TemporaryDirectory() as directory:
            host = Path(directory) / "host"
            host.write_text("#!" + sys.executable + "\n" +
                            "import pathlib, sys, time\n" +
                            "pathlib.Path(sys.argv[1], 'port').write_text('47321')\ntime.sleep(10)\n")
            host.chmod(0o700)
            control = runner.control
            with patch.object(runner, "control", side_effect=lambda h, a: control(h, a, .2)) as calls:
                with self.assertRaises(TimeoutError):
                    runner.fixture("live", host, False)
                process = calls.call_args[0][0]
                self.assertIsNotNone(process.poll())
                self.assertFalse(process.args[1].exists())


if __name__ == "__main__":
    unittest.main()

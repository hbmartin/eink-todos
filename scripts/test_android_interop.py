"""Host-side checks for the USB test runner. No device required."""
import argparse
from contextlib import ExitStack
import importlib.util
import json
import os
from pathlib import Path
import shlex
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import venv

spec = importlib.util.spec_from_file_location("runner", Path(__file__).with_name("android-interop.py"))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)
SOURCES = runner.ROOT / "app/src/androidTest/java/me/haroldmartin/einktodos"


def report(outcomes, final="INSTRUMENTATION_CODE: -1", total=None):
    """The raw output of `am instrument -r`. An outcome of None is a test that started but never ended."""
    lines = []
    for number, (test, outcome) in enumerate(outcomes, 1):
        name, _, method = test.partition("#")
        for code in [1] if outcome is None else [1, outcome]:
            lines += [f"INSTRUMENTATION_STATUS: class={runner.SOURCE}{name}",
                      f"INSTRUMENTATION_STATUS: current={number}",
                      "INSTRUMENTATION_STATUS: id=AndroidJUnitRunner",
                      f"INSTRUMENTATION_STATUS: numtests={total or len(outcomes)}"]
            if code < 0:
                lines += ["INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: a=b", "\tat Test.run(Test.kt:1)"]
            lines += ["INSTRUMENTATION_STATUS: stream=", f"{name}:", f"INSTRUMENTATION_STATUS: test={method}",
                      f"INSTRUMENTATION_STATUS_CODE: {code}"]
    return "\n".join([*lines, "INSTRUMENTATION_RESULT: stream=", "", "Time: 3.1", "", final, ""])


def write_launcher(path, python, code):
    """Write an executable for the runner. A #! line cannot hold an interpreter path that has spaces."""
    script = path.with_suffix(".py")
    script.write_text(code)
    path.write_text(f'#!/bin/sh\nexec {shlex.quote(str(python))} {shlex.quote(str(script))} "$@"\n')
    path.chmod(0o700)
    return path


class ResultsTest(unittest.TestCase):
    required = [f"LaunchTest#test{number}" for number in range(6)]

    def reject(self, output, message):
        with self.assertRaises(RuntimeError) as caught:
            runner.check_results(output, self.required)
        # The problem comes first, then all of the output.
        summary, _, rest = str(caught.exception).partition("\n\n")
        self.assertIn(message, summary)
        self.assertEqual(rest, output)

    def passes(self, *names):
        return [(name, 0) for name in names]

    def test_required_and_extra_passes(self):
        runner.check_results(report(self.passes(*self.required)), self.required)
        extra = self.passes("AddedTest#first", *self.required)
        runner.check_results(report(extra), self.required)
        runner.check_results(report(extra).replace("\n", "\r\n"), self.required)

    def test_extra_pass_does_not_hide_a_missing_case(self):
        self.reject(report(self.passes("AddedTest#first", *self.required[1:])), "LaunchTest#test0 did not run")

    def test_skips_and_failures(self):
        for code, word in [(-1, "error"), (-2, "failed"), (-3, "ignored"), (-4, "skipped"), (7, "7")]:
            with self.subTest(code=code):
                self.reject(report([(self.required[0], code), *self.passes(*self.required[1:])]),
                            f"LaunchTest#test0 {word}")
                self.reject(report([*self.passes(*self.required), ("AddedTest#first", code)]),
                            f"AddedTest#first {word}")
                # A repeated run of the same test must not cover its failure.
                self.reject(report([(self.required[0], code), *self.passes(*self.required)]),
                            f"LaunchTest#test0 {word}")

    def test_crash(self):
        crash = "INSTRUMENTATION_RESULT: shortMsg=Process crashed.\nINSTRUMENTATION_CODE: 0"
        self.reject(report([*self.passes(*self.required[:5]), (self.required[5], None)], crash),
                    "LaunchTest#test5 did not finish")
        self.reject(report(self.passes(*self.required), crash), "Process crashed")
        for final in ["INSTRUMENTATION_ABORTED: System has crashed.", "INSTRUMENTATION_FAILED: a/b"]:
            self.reject(report(self.passes(*self.required), final), final)

    def test_truncated_output(self):
        whole = report(self.passes(*self.required))
        runner.check_results(whole, self.required)
        lines = whole.splitlines(keepends=True)
        for count in range(len(lines)):
            with self.assertRaises(RuntimeError):
                runner.check_results("".join(lines[:count]), self.required)
        self.reject(whole.replace("INSTRUMENTATION_CODE: -1", "INSTRUMENTATION_CODE: -"), "did not finish cleanly")
        self.reject(report(self.passes(*self.required), total=7), "6 of 7 tests")

    def test_required_names_exist(self):
        names = [*runner.BASELINE_TESTS, *runner.RESTART_TESTS.values(), *runner.FIXTURE_TESTS.values()]
        for name in names:
            source, _, method = name.partition("#")
            text = (SOURCES / f"{source}.kt").read_text()
            self.assertRegex(text, rf"@Test\s+fun {method}\(")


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

    def test_loopback_host_without_pin_stops_before_touching_device(self):
        with tempfile.TemporaryDirectory() as directory:
            host = write_launcher(Path(directory) / "loopback", sys.executable, """
import pathlib, sys
pathlib.Path(sys.argv[1], 'port').write_text('47321')
sys.stdin.read()
""")
            with patch.object(runner, "adb") as device:
                with self.assertRaisesRegex(RuntimeError, "did not publish a PIN"):
                    runner.fixture("strict", host, False)
                device.assert_not_called()

    def test_startup_timeout_cleans_up_host_and_directory(self):
        with tempfile.TemporaryDirectory() as directory:
            # Exercise a directory alias even on systems without macOS's /var alias.
            environment = Path(directory).resolve() / "python with spaces"
            venv.create(environment, symlinks=True)
            alias = Path(directory) / "alias with spaces"
            alias.symlink_to(environment, target_is_directory=True)
            python = alias / "bin/python"
            used = Path(directory) / "used"
            host = write_launcher(Path(directory) / "test host", python, f"""
import json, pathlib, sys, time
pathlib.Path({str(used)!r}).write_text(json.dumps([sys.executable, sys.prefix, *sys.argv[2:]]))
pathlib.Path(sys.argv[1], 'pin').write_text('123456')
pathlib.Path(sys.argv[1], 'port').write_text('47321')
time.sleep(10)
""")
            control = runner.control
            with patch.object(runner, "control", side_effect=lambda h, a: control(h, a, .2)) as calls:
                with self.assertRaises(TimeoutError):
                    runner.fixture("live", runner.executable(host), False)
                process = calls.call_args[0][0]
            # The launcher ran this interpreter and passed on every argument.
            executable, prefix, *arguments = json.loads(used.read_text())
            # Resolving the executable itself would follow the venv's binary symlink.
            self.assertEqual(Path(executable).parent.resolve(), environment / "bin")
            self.assertEqual(Path(executable).name, python.name)
            self.assertEqual(Path(prefix).resolve(), environment)
            self.assertEqual(arguments, ["--control"])
            self.assertIsNotNone(process.poll())
            self.assertFalse(process.args[1].exists())


FAKE_ADB = """
import json, os, pathlib, sys
args = sys.argv[1:]
with open(os.environ['FAKE_LOG'], 'a') as log:
    log.write(json.dumps(['adb', *args]) + '\\n')
if args[0] == 'install' or args[1:3] == ['pm', 'clear']:
    print('Success')
elif args[1:2] == ['getprop']:
    print({'ro.build.version.sdk': '37'}.get(args[2], 'fake'))
elif args[1:2] == ['-T']:
    sys.stdin.read()
elif args[1:3] == ['am', 'instrument']:
    print(pathlib.Path(os.environ['FAKE_RESULTS'], args[args.index('class') + 1]).read_text())
"""
FAKE_HOST = """
import json, os, pathlib, sys
with open(os.environ['FAKE_LOG'], 'a') as log:
    log.write(json.dumps(['host', pathlib.Path(sys.argv[0]).stem]) + '\\n')
directory = pathlib.Path(sys.argv[1])
(directory / 'pin').write_text('123456')
(directory / 'ready').write_text('47321')
(directory / 'ready').rename(directory / 'port')
for request in sys.stdin:
    print('ok', flush=True)
"""
FAKE_GRADLE = """
import json, pathlib
for package, path in [('', 'debug'), ('.test', 'androidTest/debug')]:
    directory = pathlib.Path('app/build/outputs/apk', path)
    directory.mkdir(parents=True)
    directory.joinpath('output-metadata.json').write_text(json.dumps({'applicationId': %r + package}))
""" % runner.PACKAGE


class DefaultRunTest(unittest.TestCase):
    """Run main() with a fake device, build and Swift fixtures."""

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.log = self.root / "log"
        self.results = self.root / "results"
        self.results.mkdir()
        tests = [*runner.RESTART_TESTS.values(), *runner.FIXTURE_TESTS.values()]
        for test in tests:
            self.result([test], [(test, 0)])
        self.classes = sorted({test.partition("#")[0] for test in runner.BASELINE_TESTS})
        self.result(self.classes, [(test, 0) for test in [*sorted(runner.BASELINE_TESTS), "AddedTest#extra"]])
        (self.root / "bin").mkdir()
        write_launcher(self.root / "bin/adb", sys.executable, FAKE_ADB)
        write_launcher(self.root / "gradlew", sys.executable, FAKE_GRADLE)
        self.hosts = [write_launcher(self.root / name, sys.executable, FAKE_HOST) for name in ("legacy", "current")]

    def result(self, selection, outcomes):
        name = ",".join(runner.SOURCE + test for test in selection)
        (self.results / name).write_text(report(outcomes))

    def run_main(self, *args):
        environment = {"PATH": f"{self.root / 'bin'}:{os.environ['PATH']}", "FAKE_LOG": str(self.log),
                       "FAKE_RESULTS": str(self.results)}
        with patch.dict(os.environ, environment), patch.object(runner, "ROOT", self.root), \
                patch.object(sys, "argv", ["android-interop.py", *map(str, args)]), patch("builtins.print"):
            runner.main()

    def steps(self):
        """The fixtures that started and the mode or phase of each test run, in order."""
        for line in self.log.read_text().splitlines():
            kind, *args = json.loads(line)
            if kind == "host":
                yield args[0]
            elif args[1:3] == ["am", "instrument"]:
                self.assertIn("-r", args)
                option = next((args.index(name) for name in ("fixture", "phase") if name in args), None)
                yield "baseline" if option is None else args[option + 1]

    def test_default_run_reaches_every_mode(self):
        legacy, current = self.hosts
        self.run_main("--legacy", legacy, "--current", current)
        self.assertEqual(list(self.steps()), [
            "legacy", "legacy", "baseline", *runner.RESTART_TESTS,
            "current", "strict", "current", "live", "restart", "current", "offline", "restart",
        ])
        calls = [json.loads(line)[1:] for line in self.log.read_text().splitlines()]
        for package in (runner.PACKAGE, runner.TEST):
            self.assertIn(["uninstall", package], calls)
        self.assertEqual(calls.count(["reverse", "--remove", "tcp:47321"]), 4)
        self.assertNotIn("123456", self.log.read_text())

    def test_baseline_needs_no_fixture(self):
        self.run_main("--case", "baseline")
        self.assertEqual(list(self.steps()), ["baseline", *runner.RESTART_TESTS])
        for args in [("--case", "live"), ("--current", self.hosts[1]), ("--case", "legacy", "--current", self.hosts[1])]:
            with self.assertRaises(SystemExit), patch("sys.stderr"):
                self.run_main(*args)

    def test_skipped_fixture_case_stops_the_run(self):
        legacy, current = self.hosts
        # An assumption failure still ends with the runner's "OK (1 test)".
        self.result([runner.FIXTURE_TESTS["strict"]], [(runner.FIXTURE_TESTS["strict"], -4)])
        with self.assertRaisesRegex(RuntimeError, "skipped by an assumption"):
            self.run_main("--legacy", legacy, "--current", current)
        self.assertEqual(list(self.steps())[-1], "strict")
        self.assertIn(json.dumps(["adb", "uninstall", runner.PACKAGE]), self.log.read_text())


if __name__ == "__main__":
    unittest.main()

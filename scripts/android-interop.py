#!/usr/bin/env python3
"""Run the Android client against two real Swift fixtures over USB."""
import argparse
import json
from contextlib import ExitStack
from pathlib import Path
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parent.parent
PACKAGE = "me.haroldmartin.einktodos.sandbox"
TEST = PACKAGE + ".test"
CLASS = "me.haroldmartin.einktodos.SwiftHostTest"
CASES = {
    "legacy": "pairsAndRequiresMacUpgrade",
    "strict": "pairsWithBothFeaturesAndExchangesEdits",
    "live": "bridgeAndLiveRevocation",
    "offline": "offlineRevocation",
    "restart": "reopensRevokedWithDraft",
}


def adb(*args, check=True, **kwargs):
    result = subprocess.run(["adb", *args], check=check, capture_output=True, text=True,
                            timeout=90, **kwargs)
    return result.stdout.strip()


def stop(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=4)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


def control(host, action):
    def send(command):
        host.stdin.write(command + "\n")
        host.stdin.flush()
        result = host.stdout.readline().strip()
        if not result:
            raise RuntimeError("Swift fixture stopped")
        return result

    if action == "revoke":
        devices = send("devices").split()
        phone, = [device for device in devices if not device.startswith("CLI-")]
        action = "revoke " + phone
    elif action not in ("attention", "healthy"):
        raise RuntimeError("Unexpected fixture action")
    if send(action) != "ok":
        raise RuntimeError("Swift fixture command failed")


def enable_tests():
    # BOOX can freeze freshly installed packages, including instrumentation.
    for package in (PACKAGE, TEST):
        adb("shell", "pm", "enable", package)


def baseline():
    if adb("shell", "pm", "clear", PACKAGE) != "Success":
        raise RuntimeError("Sandbox reset failed")
    if int(adb("shell", "getprop", "ro.build.version.sdk")) >= 33:
        adb("shell", "pm", "grant", PACKAGE, "android.permission.POST_NOTIFICATIONS")
    enable_tests()
    names = ",".join("me.haroldmartin.einktodos." + case for case in ("LaunchTest", "GroupedAlertsTest"))
    output = adb("shell", "am", "instrument", "-w", "-e", "class", names,
                 TEST + "/androidx.test.runner.AndroidJUnitRunner")
    if "OK (3 tests)" not in output or "ignored" in output.lower():
        raise RuntimeError(output)
    print("Passed launch, persistence and grouped alerts", flush=True)


def instrument(mode, port, host, late_pin=False):
    enable_tests()
    print(f"Running {mode} on port {port}", flush=True)
    with ExitStack() as stack:
        test = subprocess.Popen([
            "adb", "shell", "am", "instrument", "-w", "-e", "fixture", mode,
            "-e", "latePin", str(late_pin).lower(), "-e", "testPort", port,
            "-e", "class", CLASS + "#" + CASES[mode],
            TEST + "/androidx.test.runner.AndroidJUnitRunner",
        ], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        stack.callback(stop, test)
        deadline = time.monotonic() + (220 if late_pin else 120)
        while test.poll() is None:
            if time.monotonic() > deadline:
                raise TimeoutError(mode)
            if mode in ("live", "offline"):
                action = adb("shell", "run-as", PACKAGE, "cat", "cache/host-action", check=False)
                if action:
                    control(host, action)
                    adb("shell", "run-as", PACKAGE, "rm", "cache/host-action")
            time.sleep(.2)
        output = test.stdout.read()
        if test.returncode or "OK (1 test)" not in output:
            raise RuntimeError(output)
        print(f"Passed {mode}", flush=True)


def fixture(mode, path, late_pin):
    with ExitStack() as stack:
        directory = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        args = [path, directory]
        if mode in ("live", "offline"):
            args.append("--control")
        host = subprocess.Popen(args, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        stack.callback(stop, host)
        deadline = time.monotonic() + 25
        while not (directory / "port").exists():
            if host.poll() is not None or time.monotonic() > deadline:
                raise RuntimeError("Swift fixture did not start")
            time.sleep(.1)
        port = str(int((directory / "port").read_text()))
        if "--control" in args:
            control(host, "healthy")
        tcp = "tcp:" + port
        adb("reverse", "--no-rebind", tcp, tcp)
        stack.callback(adb, "reverse", "--remove", tcp, check=False)
        # Only our fresh test package is cleared. Never pass a PIN on the command line.
        if adb("shell", "pm", "clear", PACKAGE) != "Success":
            raise RuntimeError("Sandbox reset failed")
        if int(adb("shell", "getprop", "ro.build.version.sdk")) >= 37:
            adb("shell", "pm", "grant", PACKAGE, "android.permission.ACCESS_LOCAL_NETWORK")
        adb("shell", "-T", f"run-as {PACKAGE} sh -c 'mkdir -p cache && cat > cache/test-pin'",
            input=(directory / "pin").read_text())
        instrument(mode, port, host, late_pin and mode == "strict")
        if mode in ("live", "offline"):
            adb("shell", "am", "force-stop", PACKAGE)
            instrument("restart", port, host)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--legacy", type=Path, required=True, help="07875fc todos-sync-host")
    parser.add_argument("--current", type=Path, required=True, help="main todos-sync-host")
    parser.add_argument("--case", choices=list(CASES)[:-1], action="append")
    parser.add_argument("--late-pin", action="store_true", help="Wait 95s in the Android pairing form")
    args = parser.parse_args()
    model = adb("shell", "getprop", "ro.product.model")
    print("Android device", model, flush=True)
    for package in (PACKAGE, TEST):
        if adb("shell", "pm", "path", package, check=False):
            raise RuntimeError("An existing sandbox is installed. Use a clean test device.")
    subprocess.run(["./gradlew", "-PisolatedDeviceTest", ":app:assembleDebug",
                    ":app:assembleDebugAndroidTest"], cwd=ROOT, check=True)
    with ExitStack() as stack:
        for package, path in [(PACKAGE, "debug/app-debug.apk"),
                              (TEST, "androidTest/debug/app-debug-androidTest.apk")]:
            apk = ROOT / "app/build/outputs/apk" / path
            if json.loads(apk.with_name("output-metadata.json").read_text())["applicationId"] != package:
                raise RuntimeError("APK is not the isolated test build")
            if "Success" not in adb("install", str(apk)):
                raise RuntimeError("Installation failed")
            stack.callback(adb, "uninstall", package, check=False)
        # Wait for the BOOX post-install freezer before enabling either
        # package. Changing package state mid-run kills instrumentation.
        if adb("shell", "getprop", "ro.product.manufacturer").lower() in ("onyx", "boox"):
            limit = time.monotonic() + 8
            while time.monotonic() < limit:
                if len(adb("shell", "pm", "list", "packages", "-d", PACKAGE).splitlines()) == 2:
                    break
                time.sleep(.25)
        for mode in args.case or list(CASES)[:-1]:
            fixture(mode, args.legacy if mode == "legacy" else args.current, args.late_pin)
            if mode == "legacy" and not args.case:
                baseline()


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Run the Android tests on a USB device, including the client against two real Swift fixtures."""
import argparse
import json
import os
import re
import selectors
from contextlib import ExitStack
from pathlib import Path
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parent.parent
PACKAGE = "me.haroldmartin.einktodos.sandbox"
TEST = PACKAGE + ".test"
SOURCE = "me.haroldmartin.einktodos."
MODES = ("legacy", "baseline", "strict", "live", "offline")
FIXTURE_TESTS = {
    "legacy": "SwiftHostTest#pairsAndRequiresMacUpgrade",
    "strict": "SwiftHostTest#pairsWithBothFeaturesAndExchangesEdits",
    "live": "SwiftHostTest#bridgeAndLiveRevocation",
    "offline": "SwiftHostTest#offlineRevocation",
    "restart": "SwiftHostTest#reopensRevokedWithDraft",
}
# These have to pass without a Mac. Other tests in the same classes may be added at any time.
BASELINE_TESTS = {
    "GroupedAlertsTest#groupTracksOnlyItsOutstandingDeadlines",
    "GroupedAlertsTest#upgradeKeepsLegacyGroupUntilReplaced",
    "LaunchTest#launchesToPairing",
    "LaunchTest#lostNetworkRemovesItsPublishedAddress",
    "LaunchTest#recentsDoesNotReplayTheLastTap",
    "LaunchTest#restoresNativeDocumentAndDoesNotToggleRepeatedCompletion",
    "LaunchTest#retainedPageConsumesLaunchExtrasOnce",
    "NavigationTest#backFromConfirmationKeepsEditingWithoutATimer",
    "NavigationTest#brokenSelectorRequiresConsentAndResumesWithoutChoosingAnOlderFile",
    "NavigationTest#canCancelOrConfirmUnpairWhileRecoveryIsBlocked",
    "NavigationTest#conflictingDraftAsksForAVersionBeforeItCanBeSaved",
    "NavigationTest#damagedJournalOffersOnlyExplicitChanges",
    "NavigationTest#deleteInConfirmationDiscardsDraftOnce",
    "NavigationTest#directoryPauseOffersRetryAndConfirmedUnpair",
    "NavigationTest#failedCleanupBlocksPairingUntilRetry",
    "NavigationTest#keyLossOffersPairAgainWithoutDiscardingTheJournal",
    "NavigationTest#lateCorruptionOffersRestoreBeforeReconnectingAndKeepsPendingActions",
    "NavigationTest#pendingWidgetTargetShowsMacStatusDuringRestoreAndOpensAfterSync",
    "NavigationTest#persistentReadFailureCanUseASeparateCopyWithoutUnpairing",
    "NavigationTest#quickAddReturnsToTheFilteredList",
    "NavigationTest#repeatedWidgetTapsKeepEditsAndTheList",
    "NavigationTest#rotationAndRecentsKeepTheOpenReminderAndTheList",
    "NavigationTest#saveDuringUndoKeepsTheDraftPastExpiryAndRotation",
    "NavigationTest#singleAndGroupedRemindersReturnToTheFilteredList",
    "NavigationTest#unreadableDocumentAllowsConfirmedUnpairEvenAfterRestoreFails",
    "NavigationTest#unreadableDocumentCanBeRestoredWithoutDiscardingActions",
    "NavigationTest#unreadablePairingCanBeDiscardedOnlyAfterConfirmation",
    "NavigationTest#widgetKeepsRecoveryInstructionsAfterAnError",
    "NavigationTest#widgetRecoveryNoticeOpensTheAppWithoutAnAdd",
    "SavedActionsTest#actionsNeverReachAnotherDocument",
    "SavedActionsTest#blockedCredentialReplacementReportsStorageBeforeSpendingThePin",
    "SavedActionsTest#changeIsNotAcceptedUntilItIsRecorded",
    "SavedActionsTest#clockChangeDoesNotEndAnotherUndoEarly",
    "SavedActionsTest#completionDuringUndoSurvivesRetryAndExpiry",
    "SavedActionsTest#damagedJournalStaysPrivateAndCannotFollowAPairing",
    "SavedActionsTest#failedCleanupIsRetriedOnlyWhenCredentialsAreAbsent",
    "SavedActionsTest#failedRecoveryKeepsQueuedActionsForTheNextRetry",
    "SavedActionsTest#failedRecoveryRevocationKeepsTheDownloadThatIdentifiesTheOriginal",
    "SavedActionsTest#failedReopenCancelsOnlyItsSwipeWhenTheJournalReturns",
    "SavedActionsTest#failedUndoStopsOfferingRetryWhenTheSwipeExpires",
    "SavedActionsTest#failedUnlinkCannotReuseConsentAfterRestartEvenBeforeTheNextEdit",
    "SavedActionsTest#failedUnpairKeepsScheduledSyncUntilCredentialRemovalSucceeds",
    "SavedActionsTest#firstSnapshotSchedulesRemindersEvenWhenReplayIsBlocked",
    "SavedActionsTest#fullDiskDuringProofUpgradeKeepsTheVerifiedDocumentUsable",
    "SavedActionsTest#keyDeletionFailureDoesNotBlockCleanupOrReuseOfTheDocument",
    "SavedActionsTest#lateCorruptionFollowedByKeyLossAllowsDiscoveryWithoutSyncing",
    "SavedActionsTest#lateCorruptionSurvivesRestartAndRetryCanRecoverTheUnsentEdit",
    "SavedActionsTest#listedUnusableKeyAfterRestartRequiresTheSameDocumentBeforeReplacement",
    "SavedActionsTest#listedUnusableKeyCanBeRenewedWithoutUnpairingOrLosingUndo",
    "SavedActionsTest#macCompletionRetiresOnlyApplicableWarnings",
    "SavedActionsTest#missingJournalCannotTurnAFailedCompletionIntoADeletion",
    "SavedActionsTest#missingJournalDuringCheckpointRetryPreservesTheQueue",
    "SavedActionsTest#missingKeyAfterRestartCannotSendPendingActionsToAnotherDocument",
    "SavedActionsTest#missingKeyAndUnverifiedOwnerNeverReplaceTheCredentialOrJournal",
    "SavedActionsTest#missingKeyCanBeReplacedDuringPairAgainWithoutLosingPendingActions",
    "SavedActionsTest#oversizedOriginalAtFirstSyncCanFinishDownloadingAndReplayActions",
    "SavedActionsTest#pairAgainKeepsLiveEditsWhenTheCheckpointIsUnreadable",
    "SavedActionsTest#pairAgainWaitsForLocalDurabilityBeforeSendingPin",
    "SavedActionsTest#partialReplayRebuildsTimersEvenAfterAnotherFailure",
    "SavedActionsTest#pendingDownloadRetriesOriginalOnRestartAndBeforeTheFirstMerge",
    "SavedActionsTest#persistentMemoryFailureAllowsConfirmedDownloadWithoutMovingTheOriginal",
    "SavedActionsTest#previouslyConfirmedQueueAcceptsTapsDuringDirectoryFailure",
    "SavedActionsTest#readOnlyDirectoryDoesNotHideRecoveredTodosAndCleanupRetriesOnRestart",
    "SavedActionsTest#resourceFailureDuringRestoreNeverMovesAHealthyCheckpoint",
    "SavedActionsTest#restartConfirmsCheckpointEvenBeforeAnyActionIsDue",
    "SavedActionsTest#restoreKeepsTheOriginalWhenItBecomesReadableAgain",
    "SavedActionsTest#restoreWaitsForMacBeforeReviewingADamagedJournal",
    "SavedActionsTest#restoringAnOlderCopyKeepsUnreadableRecoveryAcrossRestart",
    "SavedActionsTest#retryRestoresDirectoryCompletionsWithoutAnotherTap",
    "SavedActionsTest#reviewApprovalReplacesAnActiveSwipeTimer",
    "SavedActionsTest#saveWaitsForDurableCancellationAndBackKeepsLastVersion",
    "SavedActionsTest#separateDownloadKeepsOriginalWhenOpeningRecoversOrBothPathsFail",
    "SavedActionsTest#staleDownloadCannotReplaceAnEditSavedAfterCleanupFailed",
    "SavedActionsTest#staleUndoCannotCancelANewerSwipeOnTheSameTodo",
    "SavedActionsTest#successfulRetryClearsOnlyTheMatchingFailure",
    "SavedActionsTest#swipeIsNotAcceptedUntilItsPairingIdIsSaved",
    "SavedActionsTest#swipesKeepTheirUndoTimeWhenTheProcessStops",
    "SavedActionsTest#transientConfirmationFailureKeepsUnsentEditsOnTheOriginal",
    "SavedActionsTest#transientMemoryFailureAtFirstSyncKeepsTheRecoveredEdits",
    "SavedActionsTest#trustedReloadRestoresUndoBeforeCheckpointRecovery",
    "SavedActionsTest#uncertainUndoKeepsItsIdentityThroughFailedRetriesAndDamage",
    "SavedActionsTest#uncertainUndoSurvivesRetryAndRestart",
    "SavedActionsTest#unpairForgetsAcceptedActionsAndKeepsSavedEdits",
    "SavedActionsTest#unreadableCredentialCanRenewOnlyForTheVerifiedDocument",
    "SavedActionsTest#unreadableCurrentSelectorCanBeReplacedWithoutChoosingTheOldCheckpoint",
    "SavedActionsTest#unreadableFinishedRecoveryCanRejoinTheFirstMergeAfterRestart",
    "SavedActionsTest#unreadableRepairsFolderAllowsConfirmedRecoveryOfSelectedEdits",
    "SavedActionsTest#unusableKeyStopsPairingBeforeThePinIsSent",
    "SavedActionsTest#unverifiedDirectoryCannotAcceptTapsOrCreateAnotherJournal",
}
# The app stops after each phase, including during the editor confirmation.
RESTART_TESTS = {
    "prepare": "ProcessRestartTest#prepare",
    "interrupt": "ProcessRestartTest#interruptWithQueuedTaps",
    "retry": "ProcessRestartTest#retryAfterRestart",
    "finished": "ProcessRestartTest#nothingRepeatsAfterAnotherRestart",
    "choose": "ProcessRestartTest#saveWinsBeforeProcessStops",
    "kept": "ProcessRestartTest#restartBeforeAnswerKeepsSavedVersion",
    "undo": "ProcessRestartTest#stopDuringUnverifiedUndo",
    "undoKept": "ProcessRestartTest#keepOnlyIdentifiableUndoAfterExpiry",
    "undoAgain": "ProcessRestartTest#undoStillKeptAfterSecondRestart",
    "directory": "ProcessRestartTest#directoryFailureQueuesWidgetAndReminder",
    "applied": "ProcessRestartTest#directoryRecoveredAfterRestart",
    "appliedAgain": "ProcessRestartTest#directoryCompletionsDoNotRepeat",
}
# Status codes from androidx.test and the final Activity.RESULT_OK.
STARTED, PASSED, FINISHED = 1, 0, -1
OUTCOMES = {-1: "error", -2: "failed", -3: "ignored", -4: "skipped by an assumption"}


def adb(*args, check=True, timeout=90, **kwargs):
    result = subprocess.run(["adb", *args], check=check, capture_output=True, text=True,
                            timeout=timeout, **kwargs)
    return result.stdout.strip()


def stop(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=4)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


def executable(value):
    # Path("./host") alone loses the slash that prevents PATH lookup.
    try:
        path = Path(value).expanduser().resolve(strict=True)
    except (OSError, RuntimeError) as error:
        raise argparse.ArgumentTypeError(str(error)) from error
    if not path.is_file() or not os.access(path, os.X_OK):
        raise argparse.ArgumentTypeError(f"Expected an executable file: {path}")
    return path


def control(host, action, timeout=5):
    # A revoke needs two requests within the same ten-second Android marker.
    deadline = time.monotonic() + timeout

    def send(command):
        def wait():
            remaining = deadline - time.monotonic()
            if remaining <= 0 or not selector.select(remaining):
                raise TimeoutError(f"No complete Swift reply for {command.split()[0]}")

        # A readable pipe may contain only the first byte of a reply.
        with selectors.DefaultSelector() as selector:
            os.set_blocking(host.stdin.fileno(), False)
            os.set_blocking(host.stdout.fileno(), False)
            selector.register(host.stdin, selectors.EVENT_WRITE)
            outgoing = (command + "\n").encode()
            while outgoing:
                wait()
                outgoing = outgoing[os.write(host.stdin.fileno(), outgoing):]
            selector.unregister(host.stdin)
            selector.register(host.stdout, selectors.EVENT_READ)
            reply = bytearray()
            while b"\n" not in reply:
                wait()
                chunk = os.read(host.stdout.fileno(), 4096)
                if not chunk:
                    raise RuntimeError("Swift fixture stopped during command")
                reply.extend(chunk)
                if len(reply) > 65536:
                    raise RuntimeError("Swift fixture reply too long")
            line, _, extra = reply.partition(b"\n")
            if extra or not line.strip():
                raise RuntimeError("Unexpected Swift fixture reply")
            return line.decode().strip()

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


def check_results(output, required):
    """Every required test has to pass. Extra tests may pass, but nothing may fail, be skipped or stop early."""
    fields, started, outcomes = {}, [], {}
    expected = final = None
    problems = []
    for line in output.splitlines():
        if match := re.fullmatch(r"INSTRUMENTATION_STATUS: (\w+)=(.*)", line):
            fields[match[1]] = match[2]
        elif match := re.fullmatch(r"INSTRUMENTATION_STATUS_CODE: (-?\d+)", line):
            test = fields.get("class", "").removeprefix(SOURCE) + "#" + fields.get("test", "")
            expected = fields.get("numtests", expected)
            if int(match[1]) == STARTED:
                started.append(test)
            else:
                outcomes.setdefault(test, []).append(int(match[1]))
            fields = {}
        elif match := re.fullmatch(r"INSTRUMENTATION_CODE: (-?\d+)", line):
            final = int(match[1])
        elif line.startswith(("INSTRUMENTATION_RESULT: shortMsg=", "INSTRUMENTATION_FAILED", "INSTRUMENTATION_ABORTED")):
            problems.append(line)
    for test, codes in outcomes.items():
        problems += [f"{test} {OUTCOMES.get(code, code)}" for code in codes if code != PASSED]
    problems += [f"{test} did not finish" for test in started if test not in outcomes]
    problems += [f"{test} did not run" for test in sorted(set(required) - set(outcomes) - set(started))]
    if str(len(outcomes)) != expected:
        problems.append(f"{len(outcomes)} of {expected} tests reported a result")
    if final != FINISHED:
        problems.append("Instrumentation did not finish cleanly")
    if problems:
        raise RuntimeError("\n".join([*problems, "", output]))


def run_tests(selection, required, *arguments, timeout=120, poll=lambda: None):
    enable_tests()
    with ExitStack() as stack:
        # A full pipe would block the tests, so keep the output in a file.
        output = stack.enter_context(tempfile.TemporaryFile("w+"))
        test = subprocess.Popen([
            "adb", "shell", "am", "instrument", "-w", "-r", *arguments,
            "-e", "class", ",".join(SOURCE + name for name in selection),
            TEST + "/androidx.test.runner.AndroidJUnitRunner",
        ], stdout=output, stderr=subprocess.STDOUT)
        stack.callback(stop, test)
        deadline = time.monotonic() + timeout

        def text():
            output.seek(0)
            return output.read()

        while test.poll() is None:
            if time.monotonic() > deadline:
                raise TimeoutError(text())
            poll()
            time.sleep(.2)
        if test.returncode:
            raise RuntimeError(text())
        check_results(text(), required)


def reset(*permissions):
    # Only our fresh test package is cleared.
    if adb("shell", "pm", "clear", PACKAGE) != "Success":
        raise RuntimeError("Sandbox reset failed")
    api = int(adb("shell", "getprop", "ro.build.version.sdk"))
    for permission, first in [("POST_NOTIFICATIONS", 33), ("ACCESS_LOCAL_NETWORK", 37)]:
        if permission in permissions and api >= first:
            adb("shell", "pm", "grant", PACKAGE, "android.permission." + permission)


def baseline():
    reset("POST_NOTIFICATIONS", "ACCESS_LOCAL_NETWORK")
    classes = sorted({test.partition("#")[0] for test in BASELINE_TESTS})
    run_tests(classes, BASELINE_TESTS, timeout=600)
    print("Passed launch, navigation, saved actions and grouped alerts", flush=True)
    reset("POST_NOTIFICATIONS")
    for phase, test in RESTART_TESTS.items():
        if phase in ("undo", "directory"):
            reset("POST_NOTIFICATIONS")
        run_tests([test], [test], "-e", "phase", phase)
        adb("shell", "am", "force-stop", PACKAGE)
    print("Passed interrupted save across restarts", flush=True)


def instrument(mode, port, host, late_pin=False):
    print(f"Running {mode} on port {port}", flush=True)

    def poll():
        if mode not in ("live", "offline"):
            return
        action = adb("shell", "run-as", PACKAGE, "cat", "cache/host-action", check=False)
        if action:
            control(host, action)
            adb("shell", "run-as", PACKAGE, "rm", "cache/host-action")

    test = FIXTURE_TESTS[mode]
    run_tests([test], [test], "-e", "fixture", mode, "-e", "latePin", str(late_pin).lower(),
              "-e", "testPort", port, timeout=220 if late_pin else 120, poll=poll)
    print(f"Passed {mode}", flush=True)


def fixture(mode, path, late_pin):
    with ExitStack() as stack:
        directory = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        args = [path, directory]
        if mode in ("live", "offline"):
            args.append("--control")
        host = stack.enter_context(subprocess.Popen(
            args, stdin=subprocess.PIPE, stdout=subprocess.PIPE, bufsize=0))
        stack.callback(stop, host)
        deadline = time.monotonic() + 25
        while not (directory / "port").exists():
            if host.poll() is not None or time.monotonic() > deadline:
                raise RuntimeError("Swift fixture did not start")
            time.sleep(.1)
        port = str(int((directory / "port").read_text()))
        if not (directory / "pin").is_file():
            raise RuntimeError("Swift host did not publish a PIN. See Mac interoperability in README.md "
                               "to build the Android test host.")
        if "--control" in args:
            control(host, "healthy")
        tcp = "tcp:" + port
        adb("reverse", "--no-rebind", tcp, tcp)
        stack.callback(adb, "reverse", "--remove", tcp, check=False)
        reset("ACCESS_LOCAL_NETWORK", *(["POST_NOTIFICATIONS"] if mode == "live" else []))
        # Never pass a PIN on the command line.
        adb("shell", "-T", f"run-as {PACKAGE} sh -c 'mkdir -p cache && cat > cache/test-pin'",
            input=(directory / "pin").read_text())
        instrument(mode, port, host, late_pin and mode == "strict")
        if mode in ("live", "offline"):
            adb("shell", "am", "force-stop", PACKAGE)
            instrument("restart", port, host)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--legacy", type=executable, help="07875fc todos-sync-host")
    parser.add_argument("--current", type=executable, help="main todos-sync-host")
    parser.add_argument("--case", choices=MODES, action="append",
                        help="Run only this case. The baseline case needs no Swift fixture.")
    parser.add_argument("--late-pin", action="store_true", help="Wait 95s in the Android pairing form")
    args = parser.parse_args()
    modes = args.case or MODES
    hosts = {mode: args.legacy if mode == "legacy" else args.current for mode in modes if mode != "baseline"}
    if None in hosts.values():
        parser.error("Give both fixtures with --legacy and --current, or select cases that need only one")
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
            if "Success" not in adb("install", str(apk), timeout=600):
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
        for mode in modes:
            if mode == "baseline":
                baseline()
            else:
                fixture(mode, hosts[mode], args.late_pin)


if __name__ == "__main__":
    main()

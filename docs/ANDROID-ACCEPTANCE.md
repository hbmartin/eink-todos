# Android integration results

## Undo, Retry and pairing cleanup, 26 December 2026

All six regression tests first failed against [8bf78b3](https://github.com/hbmartin/eink-todos/commit/8bf78b3153b80b61f900d93f8db1ae1639b372c2) on API 37. The baseline deleted Milk after an uncertain Undo, hid Undo after a failed Retry, lost the widget instructions, kept an obsolete completion warning, offered pairing with recovery files left behind and refused a completion in a previously confirmed journal.

[PR #10](https://github.com/hbmartin/eink-todos/pull/10) merged with the six fixes after both devices passed 43 Android tests and 12 restart phases. GitHub Test and Lint passed on the PR head. The results below include two subsequent fixes on the branch. The isolated 0.1.0 debug build at [a20a007](https://github.com/hbmartin/eink-todos/commit/a20a0075b96e2b2db56738540f2d23b3b88f205e) passed the complete device and Swift suites. Both devices passed the expanded Android tests and restart phases again on [be43c27](https://github.com/hbmartin/eink-todos/commit/be43c27832c831a0edd1c4221c241f99822ada0c).

| Device | Android tests | Legacy port | Strict port | Live revocation port | Offline revocation port | 95-second PIN port |
| --- | --- | --- | --- | --- | --- | --- |
| BOOX Note Air4 C, Android 13, API 33, firmware 4.3.1 | 44 passed and 12 restart phases passed | 57580 | 57582 | 57583 | 57584 | 57576 |
| Android 17 arm64 emulator, API 37, CE2A.260420.051.A3 | 44 passed and 12 restart phases passed | 57575 | 57577 | 57578 | 57579 | 57581 |

Both devices preserved an identifiable Undo through process death while a separate swipe expired. A failed Retry restored the remaining Undo window. The widget opened recovery and preserved an unsaved draft. Repeated bound-widget and notification completions survived a directory failure and two restarts with two pending changes. A failed credential read preserved the journal. Cleanup failures blocked the pairing UI and a direct pairing attempt. The original PIN worked after Retry.

**Follow-up checks.** Removing the journal during checkpoint recovery left Retry stuck on the merged build. On the follow-up build, explicit Retry restored both queued completions and the pending count stayed stable across restarts. A failed repeat of Complete or Reopen now keeps its warning while it can still cancel a swipe. The cleanup test waits for the first failed Retry to finish before allowing the next attempt to succeed.

**Swift test setup.** The [legacy host](https://github.com/hbmartin/Todos-Mac/commit/07875fce20b56ea31da1b6fcd4acdb1759161dc0) produced **Update Todos-Mac**. The stock test executable on [Mac main 0e54e19](https://github.com/hbmartin/Todos-Mac/commit/0e54e196287d31f4e3a52d79db8892384dec28b3) no longer publishes a PIN. For the remaining cases, we compiled those current libraries in a temporary checkout with only the [test entry point from 0780faf](https://github.com/hbmartin/Todos-Mac/blob/0780fafd222d3ab21322be716b0d3da0d9d9b987/Sources/todos-sync-host/main.swift) restored. See the [build instructions](../README.md#mac-interoperability).

Strict pairing required both `reminders-v1` and `revocation-v1`. Both devices exchanged edits, showed synthetic Reminders attention at zero pending changes, marked the report stale on disconnect and cleared it on healthy. Live and offline revocation retained the unsent edit and stopped retries across restart. On the small emulator the priority button initially fell outside the viewport. [898627e](https://github.com/hbmartin/eink-todos/commit/898627e4b61faaa08558a57c2f3bf03f75a648b5) scrolls to it and verifies the choice before and after recreation. The emulator passed the rerun. A separate test brought another app to the foreground during the first 95-second PIN wait on the BOOX. Both devices passed strict pairing after the full delay on the completed runs.

The Swift tests used ADB reverse forwarding and a simulated Reminders bridge. The sandbox packages and test mappings were removed. The [signed Mac and real network checks](#open-release-checks) remain separate.

JDK 21 checks passed with 60 shared tests, 44 Android unit tests and five JVM peer tests. All 15 Python tests passed. Debug, instrumentation and release builds, the four-ABI release check, Android lint, Detekt, three Semgrep rule tests, the source scan, the strict JVM interoperability script and the whitespace check passed.

## Save during Undo and interrupted recovery, 26 December 2026

Tested Android [7e7602c](https://github.com/hbmartin/eink-todos/commit/7e7602cc7163b8bd4df2b3180479482ef490a045) in an isolated debug package on a BOOX Note Air4 C running Android 13 (API 33) and an Android 17 arm64 emulator (API 37). On the merged [PR #8](https://github.com/hbmartin/eink-todos/pull/8) baseline `f6ab45d`, four JVM reproductions and four Android reproductions failed. The original Python launcher test also failed on the default macOS temporary path.

| Case | Result on both devices |
| --- | --- |
| Android baseline | All 31 required tests passed. The suite exercised Save after a widget draft was swiped in a missed group, both choices, Back, rotation, a stale Undo tap, individual recovery, canceled and confirmed unpairing during recovery, widget failure feedback, and loss of a discovered address on a simulated network change. |
| Six restart phases | Passed. After an interrupted checkpoint, widget and reminder completions superseded their swipes and a separate deletion expired. Retry and another restart preserved the results. Stopping the app before answering the Save prompt preserved the last saved version. |
| Legacy Swift host [07875fc](https://github.com/hbmartin/Todos-Mac/commit/07875fce20b56ea31da1b6fcd4acdb1759161dc0) | Passed. The app showed **Update Todos-Mac**. |
| Current Swift host [0780faf](https://github.com/hbmartin/Todos-Mac/commit/0780fafd222d3ab21322be716b0d3da0d9d9b987) | Passed. Strict pairing required both `reminders-v1` and `revocation-v1`. The Mac received the edit kept during Undo and Android received the completion. Synthetic attention, stale and healthy status, live and offline revocation, and both restart checks passed. |
| Delayed PIN | Strict pairing and the two-way edit passed again after 95 seconds in the PIN form. |

The first BOOX run lost the Compose hierarchy during a forced recreation. The prompt test now rotates the device through Android, waits for the new activity and verifies the saved edit after expiry. Both devices passed the full rerun.

The Swift hosts ran on macOS through ADB forwarding. Strict pairing used port 47321 on the BOOX and fallback port 57547 on the emulator. The delayed PIN case used 57550 on the BOOX and 47321 on the emulator. The tests used a bound widget, notification intents and a synthetic Reminders bridge. The [open release checks](#open-release-checks) still require real network transitions, the launcher and a signed Mac app.

After the full run, [6ad1d96](https://github.com/hbmartin/eink-todos/commit/6ad1d969a08c39de6e5236cd1edcdd0e1d645d33) added coverage for an Undo warning after expiry, approving a deletion while its original timer is active and overlapping text additions. Both devices passed the expanded 33-test baseline and all six restart phases.

Local checks for `6ad1d96` passed on JDK 21 with 53 shared tests, 40 Android unit tests and five JVM peer tests. All 14 Python runner tests passed, including the virtual environment alias case. The debug and release builds, release APK checks across four ABIs, Detekt, Android lint, three Semgrep rule tests and source scan passed.

## Recovery, navigation and test runner, 26 December 2026

These changes cover drafts that lose their list, swipes and completions during an interrupted save, navigation under widgets and notifications, rediscovered Macs and the test runner itself. Each problem was first reproduced on Android `432c5ab`.

| Device | Case | Result |
| --- | --- | --- |
| Android 17 emulator (API 37, software emulation) | `--case baseline` | Passed on `7a18fa5`: 19 tests and four restart phases. Time limits were five times longer because the emulator had no hardware acceleration. |
| Android 17 emulator | Legacy, strict, live and offline with Swift fixtures | **Not run.** The build machine was not a Mac. |
| BOOX Note Air4 C | All cases | **Not run.** The device was not available. |

The baseline case uses no Mac. It opened real notification intents and widget row intents over **Work · Completed**, rotated the screen, returned from the background and pressed Back. It interrupted a save by making the directory sync fail, queued a tap from a bound widget, a notification action and a swipe, then stopped the app before and after **Retry local save**. The pending count stayed the same after repeated taps and another restart.

Host checks: 36 Android unit tests, 38 shared library tests, five JVM peer tests and 14 Python runner tests passed. The debug and release builds, Detekt, three Semgrep rule tests, the source scan and the release check passed. Android lint reported four dependency updates and zero errors.

Before release, run the full command on both devices and record each result here with both host revisions. The legacy host must still show **Update Todos-Mac**. The strict host must negotiate both features and complete the sync, bridge, revocation and restart cases. The [live checks](#open-release-checks) with the signed Mac app are separate.

```sh
scripts/android-interop.py --legacy /path/to/07875fc/todos-sync-host --current /path/to/main/todos-sync-host
```

## Review follow-up, 26 December 2026

Android `221be96` ran against Swift hosts [07875fc](https://github.com/hbmartin/Todos-Mac/commit/07875fce20b56ea31da1b6fcd4acdb1759161dc0) and [d00c98f](https://github.com/hbmartin/Todos-Mac/commit/d00c98f57df06e7667f0bcd0cc977011d117b2b6). Tests used the isolated sandbox package on a physical BOOX Note Air4 C (Android 13, API 33) and an Android 17 emulator (API 37), with ADB reverse forwarding to temporary Swift hosts.

| Check | Result |
| --- | --- |
| Pairing and sync | Both devices passed the legacy upgrade case, strict capability negotiation, two-way edits and fallback-port pairing. The BOOX used port 57504 in the strict run. A separate BOOX run on port 47321 delayed PIN entry by 95 seconds before the final discovery queue refactor. |
| Navigation | Recreating Settings preserved a typed VPN address without saving it. Repeated widget row intents opened the requested todo. Back restored the unsaved quick-add draft each time. |
| Notifications | An existing group without membership metadata survived refresh and a fresh single alert. Sending notification content intents opened successive groups and then the remaining todo after a group shrank to one. |
| Bridge and revocation | Both devices passed synthetic attention, stale status, healthy recovery, connected and offline revocation, retained edits after process restart and background work cancellation. |

Local checks passed for 20 sync-core tests, five JVM peer tests, eight Android unit tests and five Python runner tests. Fault injection covered checkpoint recovery, stale metadata and the next edit. Queue tests covered a missing callback, a late reply, service loss and a busy resolver. Network policy tests covered discovery while revoked. Both CLI interop runs, debug and release builds, Detekt, three Semgrep rule tests and the source scan passed. Android lint reported four dependency updates and zero errors.

The fixtures exercise the protocol and Android UI. Real Bonjour, VPN routing, launcher interaction and EventKit still need [live acceptance](#open-release-checks).

## Original integration run

**25 December 2026** · BOOX Note Air4 C · Android 13 (API 33) · macOS 15.8.5

The Android app at `a7dc364` and test runner at `9cf3b07` use a separate debug package. The legacy Swift host is [07875fc](https://github.com/hbmartin/Todos-Mac/commit/07875fce20b56ea31da1b6fcd4acdb1759161dc0). The current host is [d00c98f](https://github.com/hbmartin/Todos-Mac/commit/d00c98f57df06e7667f0bcd0cc977011d117b2b6), which includes [Mac PR #6](https://github.com/hbmartin/Todos-Mac/pull/6). Both hosts ran in temporary directories. ADB forwarded the actual bound TCP port over USB.

### Physical device and Swift fixtures

| Check | Observed result |
| --- | --- |
| Legacy upgrade | The six-digit PIN and Keystore restore succeeded. Android required **Update Todos-Mac**. |
| Current upgrade | The Android form accepted the PIN. The strict client received the Swift seed, edited it and observed Swift complete it. Both negotiated capabilities were required. |
| Late PIN and port fallback | With 47321 occupied, the Mac selected 57487. The BOOX paired after waiting 95 seconds in the form and completed the same exchange. |
| Bridge report | Swift's local fixture controls triggered **Check Reminders on your Mac** alongside **Synced with Mac** at zero pending edits. Disconnect made the report stale. Reconnect refreshed it and a healthy report cleared it. |
| Connected revocation | The exact close signal stopped sync. Edits could still be saved, the UI offered **Pair again**, and the revoked state and retained edit survived Android process restart. |
| Offline revocation | Revocation while disconnected produced the marked rejection on reconnect. The offline edit survived Android process restart. Both restart cases verified that periodic and on-change sync work had stopped. |
| Android recovery | Verified activity recreation, Settings navigation, widget quick-add intent, pairing backup recovery, native persistence and idempotent completion. |
| Android lifecycle and alerts | Verified cancellation of background sync, independent undo deadlines and a grouped notification shrinking from three overdue items to zero. |

The Swift command-line host uses an ephemeral TLS identity and synthetic Reminders health. Restart tests above restart the Android process while keeping the same Swift host. The late PIN run used the same app code before the final work-scheduling assertions were added to the restart tests.

### Local automation

- 12 shared Kotlin tests, five JVM peer tests and two Android unit tests passed. Coverage includes checkpoint failures, exact incoming head sets, repair with zero pending edits, competing addresses, both missing-feature cases, ordinary rejection, certificate mismatch and near-miss close reasons.
- CLI interop passed against the legacy host and in strict mode against the updated host. Both runs included incorrect and consumed PIN checks and a two-way edit.
- Debug and release builds, Detekt, both Semgrep rule tests and the source scan passed. Android lint reported zero errors and four available dependency updates. Release checks found all four supported Android ABIs and no disallowed dependencies.

## Open release checks

Use the supplied signed Mac app and disposable Reminders lists for [live acceptance](LAN-PROTOCOL.md#acceptance-checks). Record the build, transport and results separately.

- Pair using Bonjour and a typed Tailscale address. Exercise Wi-Fi transitions, sleep and the displayed fallback port.
- Verify the real EventKit round trip, recurring completion, a genuine bridge problem and recovery. Obtain approval before changing Reminders permissions.
- Revoke online and offline, restart the Mac with its persistent identity, re-pair to the same document and verify each retained edit is delivered once.
- Verify launcher widget interaction, offline list removal, screen-off and reboot alerts, clock and time-zone changes and notification actions.

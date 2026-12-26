# Android integration results

**25 December 2026** · BOOX Note Air4 C · Android 13 (API 33) · macOS 15.8.5

The Android app at `a7dc364` and test runner at `9cf3b07` use a separate debug package. The legacy Swift host is [07875fc](https://github.com/hbmartin/Todos-Mac/commit/07875fce20b56ea31da1b6fcd4acdb1759161dc0). The current host is [d00c98f](https://github.com/hbmartin/Todos-Mac/commit/d00c98f57df06e7667f0bcd0cc977011d117b2b6), which includes [Mac PR #6](https://github.com/hbmartin/Todos-Mac/pull/6). Both hosts ran in temporary directories. ADB forwarded the actual bound TCP port over USB.

## Physical device and Swift fixtures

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

## Local automation

- 12 shared Kotlin tests, five JVM peer tests and two Android unit tests passed. Coverage includes checkpoint failures, exact incoming head sets, repair with zero pending edits, competing addresses, both missing-feature cases, ordinary rejection, certificate mismatch and near-miss close reasons.
- CLI interop passed against the legacy host and in strict mode against the updated host. Both runs included incorrect and consumed PIN checks and a two-way edit.
- Debug and release builds, Detekt, both Semgrep rule tests and the source scan passed. Android lint reported zero errors and four available dependency updates. Release checks found all four supported Android ABIs and no disallowed dependencies.

## Open release checks

Use the supplied signed Mac app and disposable Reminders lists for [live acceptance](LAN-PROTOCOL.md#acceptance-checks). Record the build, transport and results separately.

- Pair using Bonjour and a typed Tailscale address. Exercise Wi-Fi transitions, sleep and the displayed fallback port.
- Verify the real EventKit round trip, recurring completion, a genuine bridge problem and recovery. Obtain approval before changing Reminders permissions.
- Revoke online and offline, restart the Mac with its persistent identity, re-pair to the same document and verify each retained edit is delivered once.
- Verify launcher widget interaction, offline list removal, screen-off and reboot alerts, clock and time-zone changes and notification actions.

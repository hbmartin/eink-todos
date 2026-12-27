# E-ink Todos

Use Apple Reminders on an Android 10+ device through [Todos-Mac](https://github.com/hbmartin/Todos-Mac). The app keeps one local copy for the Riso interface, home screen widgets and timed alerts. Sync runs directly over Wi-Fi or a VPN. Google services are unnecessary.

**Mac compatibility** — Use a build containing [Todos-Mac #6](https://github.com/hbmartin/Todos-Mac/pull/6). Android checks for both `reminders-v1` and `revocation-v1` on the authenticated WebSocket response. The legacy host at `07875fc` still pairs, then shows **Update Todos-Mac** and keeps your local edits.

## Pair and sync

1. On the Mac, allow access to Reminders and the local network. Choose which lists to share. Choose **Pair device** in the gear menu and keep the Mac awake.
2. On Android, allow local network access when requested. Select the Mac or type its hostname or IP address. Enter all six PIN digits including leading zeros. The PIN expires after two minutes, three incorrect attempts, cancellation or one success.
3. For Tailscale or another VPN, enter the Mac’s reachable name in **Settings**. Include the port shown in the Mac menu if it differs from TCP 47321. **Save and reconnect** tries the new address without changing the pairing.

If discovery fails, check local network permission and try a typed address. If a pairing was revoked, choose **Pair again** for the same document. **Unpair** forgets the credential and cancels background tasks and alerts. The private document and unsent edits remain available when you pair with the same document again. Clearing Android app data erases them.

Android checks the pairing key before sending a PIN. **Pair again** also saves the open document, including unsent edits. If either check fails, the app tells you the PIN was not sent. You can reenter it after resolving the problem if the Mac still shows it as valid.

If you see **Finish unpairing**, check storage and tap **Retry**. Android removes the remaining action files before you can enter a new PIN.

If you see **Could not open local data**, try **Retry** first. If Android can't read the saved pairing or use its key, **Pair again** can renew it using a new PIN for the same Mac document. After a restart, this option is available when the saved action journal identifies the document. Pairing again keeps pending actions. Confirming **Unpair** discards those actions and their recovery copies.

If you see **Could not open saved todos**, check memory and storage and tap **Retry**. If opening the file keeps failing, there are two recovery paths.

- **Restore from Mac** archives a file that Android recognizes as damaged.
- **Download another copy** leaves the original file untouched. Android checks it again while confirming the download, after a restart while waiting for the Mac, and when the first lists arrive. If Android can read the original by then, it keeps your unsent edits. If the original still takes too much memory to open, Android can finish the download without it.

Both choices require confirmation, keep the pairing and wait for the Mac to send the lists before applying or reviewing pending actions. If Android can’t tell which saved copy is current, **Download another copy** preserves the earlier files. Edits saved only in an unreadable file may be unavailable in the new copy. Android keeps using the selected copy after a restart or pairing again with the same document.

If Android discovers damage when the first lists arrive, sync pauses and **Restore from Mac** appears immediately. You can still retry the original before you confirm the restore.

If you opened a reminder or widget while waiting for the lists, you can check connection status and use **Settings**. The app opens the todo when it becomes available.

| Status | What to do |
| --- | --- |
| Waiting for Mac | Keep editing offline. Bring the Mac online and open the app for immediate sync. |
| Synced with Mac | The paired Mac has confirmed the document version. Apple Reminders may still be processing changes. |
| Check Reminders on your Mac | Check the bridge in the Mac menu. The last report can be stale while disconnected. |
| Pairing rejected | Check the host and credential and retry. Only an explicit revocation stops reuse of that credential across launches. |
| Update Todos-Mac | Install a compatible Mac build and tap **Save and reconnect**. Local data stays on the phone. |

## Work offline

- Choose a list, then **All**, **Active** or **Completed**. Use **＋ Add** and **Add details** for notes, priority and due dates. Tap a title to edit or move it. The checkbox completes or reopens the item.
- Swipe left to delete. Each swipe has its own six-second **Undo** window. If Android stops the app during that time, the next start offers only the time that is left. After that the deletion is saved, even offline. Syncing a deletion can also delete the reminder in iCloud.
- If an error asks you to tap **Undo** again, do so before the original six seconds run out. If Android can identify your Undo but cannot confirm the save, it keeps that todo automatically. Other swipes keep their own deadlines.
- If you tap **Save** during **Undo**, Android cancels the timed deletion and asks whether to **Keep and save** or **Delete**. Back returns to your draft. If the app closes before you choose, the last saved version survives. Completing a todo during **Undo** keeps it in **Completed**, including when you use a widget or a reminder.
- If a list stops being shared before the Mac confirms an addition, open **Needs a list** and choose another destination. An open editor keeps your text and combines it with separate changes from the Mac. If both devices changed the same words, the editor shows both versions. Choose one for each field and edit it if needed before you save. Previously delivered items removed with the list stay removed. Manage lists and recurring schedules on the Mac.
- Add a widget and choose a list for that instance. Tap the list name to change it, the checkbox to complete an item, or **＋ Add** to save into that list.
- Enable notifications in **Settings**. Only timed incomplete todos alert. One late reminder offers **Open** and **Complete**. A group of missed reminders opens a filtered list. The initial overdue backlog stays silent. Android can delay alerts without exact alarm access.
- Sync stays live in the foreground. WorkManager requests a retry after a change and periodic sync at 15-minute intervals. Android can defer background work. Scheduled alerts for locally available reminders work while the Mac sleeps.
- If Android shows **Local save interrupted**, check available storage and tap **Retry local save**. You can retry offline or after revocation. If a retry fails, you can still undo a verified swipe for the time left. The widget tells you when to retry or review changes in the app.
- A widget or reminder can still record a completion during a pause if Android can verify the file and save your tap. Accepted changes survive a restart and apply once storage recovers. If Android reports that it could not complete the todo, open the app, recover the save and tap the todo again.
- If you see **Check pending changes**, tap **Retry local save**. If the file is damaged, review each listed todo. Choose a change or **Skip** for each one, then tap **Finish recovery**. Android applies only your choices. Changes it could not identify cannot be recovered this way. The app keeps a private copy on this device until you unpair.
- You can also choose **Unpair** from **Check pending changes** or while Android is waiting to verify the directory for pending changes. Confirming discards outstanding actions, including swipes still waiting for **Undo**, and removes their recovery copies. Saved edits and any unreadable document copies stay on the device. If Android cannot remove the pairing, it keeps the existing sync schedule.
- Opening a notification or widget row keeps the list, filter and scroll position beneath it. Press Back to return. A new notification or row replaces the last one if you changed nothing in it. An unfinished draft stays open beneath. Press Back or open that todo again to return to it. An unsaved VPN address also survives rotation in Settings.

## Build and test

Use JDK 21. The Android application `me.haroldmartin.einktodos` uses compile SDK 37.1, target 37 and minimum 29. The standalone Kotlin modules target Java 17 and use the root wrapper without an Android SDK. Both consumers include the adjacent `sync-core` build. No Mac checkout or local Maven publication is needed.

```sh
./gradlew -p sync-core test
./gradlew -p jvm-peer test installDist
./gradlew test :app:assembleDebug :app:detektMain :app:lintDebug
scripts/check-release.sh
./gradlew -PisolatedDeviceTest :app:connectedDebugAndroidTest
```

The root `test` task runs the Android, shared library and CLI suites together. The device command uses a separate `.sandbox` package on a connected test device. The release check builds the minified unsigned APK, checks four Android Automerge ABIs and rejects desktop binaries and Google service dependencies. The existing tag workflow signs the APK with repository secrets.

## Mac interoperability

The Kotlin code in `sync-core/` and `jvm-peer/` originated in [Todos-Mac at 07875fc](https://github.com/hbmartin/Todos-Mac/tree/07875fce20b56ea31da1b6fcd4acdb1759161dc0). Maintain it here. The CLI accepts legacy hosts by default. Set `TODOS_REQUIRE_FEATURES=1` to exercise Android’s strict upgrade requirements.

Both interoperability scripts need a host that publishes a PIN. [Todos-Mac 203e95c](https://github.com/hbmartin/Todos-Mac/commit/203e95c604553d1b12361743b032a913dff59edf) removed that part of the Swift test executable. Build in a disposable checkout. Use the last PIN-capable test entry point with the current Swift libraries, and build the legacy host separately.

```sh
fixtures=$(mktemp -d)
git clone https://github.com/hbmartin/Todos-Mac.git "$fixtures/current"
git -C "$fixtures/current" worktree add --detach "$fixtures/legacy" 07875fc
entry=Sources/todos-sync-host/main.swift
git -C "$fixtures/current" show "0780faf:$entry" > "$fixtures/current/$entry"
swift build --package-path "$fixtures/current" --product todos-sync-host
swift build --package-path "$fixtures/legacy" --product todos-sync-host
current="$fixtures/current/.build/debug/todos-sync-host"
legacy="$fixtures/legacy/.build/debug/todos-sync-host"
```

```sh
TODOS_REQUIRE_FEATURES=1 TODOS_MAC_DIR="$fixtures/current" TODOS_TEST_HOST="$current" scripts/interop-test.sh
peer=jvm-peer/build/install/todos-peer/bin/todos-peer
"$peer" pin mac-hostname:47321
"$peer" list
"$peer" sync
```

The script builds `todos-sync-host` in temporary storage. To reuse an existing build, set `TODOS_TEST_HOST` to the executable path as well. The CLI reads the PIN interactively. The optional `pair` command reads a link from a hidden prompt or standard input and rejects positional links. The CLI saves the credential in a user-only file, by default `$HOME/.todos-sync`. Set `TODOS_PAIR_FILE` to use another file. CLI tests write CBOR fixtures only to `jvm-peer/build/fixtures/`.

Run the complete Android USB suite with the screen unlocked and one device selected by ADB.

```sh
scripts/android-interop.py --legacy "$legacy" --current "$current"
scripts/android-interop.py --case baseline
python3 -B -m unittest discover -s scripts
semgrep --test config/semgrep
semgrep scan --error --config config/semgrep/todos.yaml sync-core/src/main/kotlin jvm-peer/src/main/kotlin
```

The runner uses a temporary directory per host and a separate Android sandbox. It stops if that package is already installed. It grants permissions to the test app, forwards the bound port over USB and removes its packages and forwarding on exit. Without `--case` it runs the legacy, baseline, strict, live and offline cases, with a restart after the last two. The baseline case needs no Mac or Swift fixture. It covers navigation, draft recovery, network changes, the Save and Undo choices, damaged files and interrupted saves across process restarts. Each case fails if a required test is missing, skipped or stops early. Add `--case strict --late-pin` to wait 95 seconds in the PIN form.

See the [device test results and open release checks](docs/ANDROID-ACCEPTANCE.md), [wire contract](docs/LAN-PROTOCOL.md) and [offline recovery rules](docs/SCHEMA.md).

## License

Copyright Harold Martin. Licensed under the [GNU General Public License v3.0](LICENSE.txt).

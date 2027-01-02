# Document and local recovery

The Mac initializes one Automerge document. Android and the CLI use the [existing schema v1](https://github.com/hbmartin/Todos-Mac/blob/07875fce20b56ea31da1b6fcd4acdb1759161dc0/docs/SCHEMA.md). Root keys are signed integer `schemaVersion` equal to 1 and two maps `lists` and `todos`. Each map uses lowercase UUID keys. Only the Mac manages lists and recurrence.

| Record | Required fields |
| --- | --- |
| List | String `name`, timestamp `createdAt`, map `ext` |
| Todo | Text objects `title` and `notes`, boolean `completed`, timestamp or null `completedAt`, string or null `due`, signed integer `priority` from 0 to 3, UUID string `listId`, timestamps `createdAt` and `updatedAt`, map `ext` |

Preserve unknown keys including `ext.apple.reminders`. Validate writes, skip malformed rows when reading, and reject unsupported document versions. Capture the original heads and text object IDs when opening the editor. Splice changed text at those heads in Unicode code points to retain concurrent edits. Update individual scalars, move by `listId` and delete by removing the todo key. Completion and reopening set explicit states. The Mac creates the next occurrence for recurring reminders.

## Due dates

Store `2027-02-01`, `2027-02-01T13:45` or `2027-02-01T13:45[America/Phoenix]`. Date-only entries stay silent. Use a known IANA region with a slash, excluding `SystemV/`. Interpret legacy UTC, GMT and UT aliases as UTC. Encode new UTC deadlines with `Etc/UTC`. Missing or unsupported zones, including offsets such as `+02:00`, `GMT+0200` and `UTC+02:00`, preserve local wall time throughout display, scheduling and date edits. Leave the original scalar untouched when editing unrelated fields.

Android schedules the next timed incomplete item and checks all deadlines on wake. Local alert history uses the item ID and deadline. An initial import records existing overdue items silently. A legacy floating-time delivery key can suppress a UTC or GMT alert only once its actual deadline has arrived. An existing grouped notification without membership metadata stays visible until dismissed or replaced by a new group.

## Local writes and list removal

One serialized repository serves the activity, widget, workers and notification actions. Android saves a private atomic checkpoint containing the Automerge document, pending user-action count and draft journal before reporting a save. The checkpoint writer flushes the file, replaces it atomically and syncs the directory before reporting success. A separate file-backed Repo exchanges changes with the Mac. Neither the checkpoint nor the alert history adds fields to the shared schema.

If directory sync fails after replacement, retry the directory sync once and reopen the visible checkpoint. Verify its heads, pending count and journal against the submitted change. If recovery still fails, suspend edits and merges until **Retry local save** succeeds. Never replay an addition or overwrite the new file from the previous in-memory document.

If the pairing opens but the checkpoint does not, offer **Retry** and confirmed **Unpair**. Only a checkpoint decoding failure enables **Restore from Mac**. After confirmation, check the document ID and try opening the checkpoint again. An I/O error, memory failure or unexpected exception leaves the file in place. If decoding still fails, atomically move only that checkpoint to a unique private `local.unreadable-*` sibling and sync the directory. Keep the pairing, action journal and Repo. The archived checkpoint stays with the document through unpairing. Edits confined to that file may be unrecoverable.

Other open failures offer **Download another copy**. Recheck the document ID after confirmation. If the original checkpoint repeatedly fails to open because of I/O, memory pressure or another exception, a confirmed download can proceed at a separate path. This fallback applies only when reading the original. Propagate cancellation, interruption, errors opening the new copy and failures saving the request. If the failure changes to a decoding error, require separate consent for **Restore from Mac**.

The document's private `local.current` file holds the UUID of the selected `local.copy-<uuid>` checkpoint. Without a selection, use `local`. Open the empty candidate and retry the active checkpoint. Write the candidate UUID to `local.staged`, sync the file and directory, then rename it to `local.download`. A failed directory sync leaves only an ignored staging file. While the candidate has no checkpoint, retry the original on every start and cancel the download if it opens.

If a selector is unreadable or malformed, Android cannot assume that `local` or an older copy is current. After confirmation, stage a separate request in `local.recovery`. Retry the selectors while waiting for the Mac. A readable `local.download` pointing to an empty candidate establishes that the earlier download never replaced the original. If there is no `local.current`, retry `local` in that case. Once the recovery checkpoint exists, it takes precedence across restarts. Keep the recovery request in place while archiving the old selectors and syncing the directory, then promote the request to `local.current`. All earlier checkpoints stay in place.

An unreadable `local.recovery` may identify a finished copy with unsent edits. Preserve it and the earlier selectors. Record a confirmed download separately in `local.repairs/local.repair-<uuid>`. Before the first merge, keep the open repair's marker in place, recreate it if missing and sync its directory. Recheck the earlier selectors independently. Prefer a completed recovery if the pointer becomes readable. Otherwise, use an earlier copy only when the other selectors identify it. If **Restore from Mac** confirms damage to that earlier copy, archive only that checkpoint. Keep the repair request and retry the unreadable pointer when the Mac replies, even across a restart.

Either the filename or an intact UUID in a repair marker can identify a saved copy. A single finished repair takes precedence over empty requests. Archive the old selectors, persist the new selection, then archive the repair directory as a unit. A finished repair stays readable if publication fails, and the next start retries publication. A damaged or temporarily unreadable marker for an empty target grants no consent. Retire that marker durably before saving newer edits. **Download another copy** can archive ambiguous empty requests under a private `local.repairs.unreadable-*` name. If Android cannot identify the repair targets, the current and archived selectors can account for the selected and superseded copies. An unexplained saved copy or conflicting finished repairs keeps the markers available for retry.

When the first Mac snapshot arrives, try the original again and retry once on a resource or read failure. If readable, merge its changes, pending count and drafts into the new copy. If the original fails decoding inside the document future, disconnect and show **Restore from Mac** for that same document. Block reconnects until recovery succeeds. Only explicit confirmation can archive the damaged file.

Retire superseded requests before archiving a damaged checkpoint. Stop if cleanup fails. When the original opens successfully, keep its todos readable even if cleanup fails. Remove the pending repair first, then `local.recovery`, then `local.download`. Sync each removal before dropping evidence needed by the preceding request. Require durable cleanup before saving newer changes, including journal replay and merges.

Revoke writable requests before unlinking them so consent stays revoked if a name reappears after an interrupted directory sync. If cleanup fails, try to revoke the remaining requests in the same order. Append the ASCII suffix `cancelled` after the 16-byte UUID and sync the file. The suffix or a nonempty prefix of it counts as cancellation only when the request's target is known to be absent. Power loss can leave zero bytes in the appended suffix. Accept that form only when the remaining selectors account for the saved copies. A cancelled download still identifies the original while recovery is pending and grants no download consent. Sync the document directory before dropping that evidence, even when `local.recovery` already appears absent. Always require exactly 16 bytes for `local.current`.

Saving the first checkpoint also syncs the download request in the same directory. On the next open, promote that request to `local.current` before loading the saved copy. Subsequent restarts and pairing with the same document use that copy. Keep the original untouched.

Check journal ownership on open and keep matching actions across restarts while waiting for the first Mac snapshot. Until it arrives, keep reminder and widget targets queued and show connection status. Once the snapshot is saved, verify the journal again and replay eligible actions before publishing sync status. If replay changes the heads, wait for the Mac to confirm them. A damaged journal needs review against the restored lists. Schedule timed reminders from the saved snapshot even when replay pauses.

### Accepted actions

Android keeps a second private file, `actions`, in `noBackupFilesDir`. It holds swipes during **Undo** and completions or reopenings that must be recorded before the checkpoint can change. Action IDs identify individual requests. Each action names the document, pairing, todo and intended change. Each deletion also stores its original deadline. Undo identifies the swipe, document, pairing and todo. A retirement refers to the ID of a change already saved in the checkpoint.

- Flush ordinary appends in place so they can succeed while the checkpoint directory cannot be synced. Persist the pairing ID before accepting actions. Hide a row only after its swipe is durable. Show it again only after its cancellation is durable.
- Opening an editor leaves the timer running. The repository serializes Save, completion and expiry. If Save arrives first, record Undo for the matching swipe before offering **Keep and save** or **Delete**. Back leaves the draft open. Process death before a choice preserves the last saved version. If expiry already deleted the row, the editor keeps the text available to copy.
- A completion or reopening supersedes an earlier swipe on the same todo in one record. Preserve a later independent swipe. Skip missing rows and repeated state changes so neither the pending count nor `completedAt` changes twice.
- On startup and **Retry local save**, verify the visible checkpoint and sync its directory even when the queue is empty or nothing is due. A fresh installation can wait for its first document. Apply eligible actions in order before editing and sync resume. Retire each only after its change is durable.
- After restart, offer only the remaining time in each six-second **Undo** window. Apply expired swipes automatically after recovery, even offline. During one process, independent timers keep a clock change from ending another swipe early. A stale Undo tap cannot cancel a later swipe. Rebuild rows and timers as soon as the journal is trusted, even when the document check or part of replay fails. Retain timers for matching swipe IDs and discard timers for untrusted or retired actions.

### Completions during a directory failure

After confirming the journal file, its directory and the saved pairing ID, append a checked confirmation record for the document and pairing. If the proof write fails and rollback succeeds, keep using the verified journal. Try writing proof again on the next confirmed open. Without saved proof, a later directory failure still blocks new actions. A failed file or directory check or an uncertain rollback still pauses recovery. A replacement created during review starts without proof, even if it contains the same actions. Never copy a confirmation from an archive.

If only the journal directory check fails, require a readable, undamaged file with matching proof. Check that file again before accepting a completion or Undo, including a duplicate tap. Flush new actions in place without creating a file. Keep replay, editing and sync paused until Retry confirms the directory. A failed file check, missing proof or unresolved cancellation blocks new completions.

If an existing journal vanishes before an append or retirement, stop using that handle. During a directory pause, check for disappearance on Retry even if there was no further tap. Only an explicit Retry can rebuild the missing file from the accepted actions still in memory. Exclude the exact swipe targeted by a known Undo or an uncertain completion or reopening. A failed tap does not itself authorize a new completion or reopening. Keep unrelated swipe deadlines. Never overwrite a file that has reappeared. Confirm the replacement independently. A process restart cannot restore records that are absent from disk.

When the queue empties, retain a leading confirmation record. In a migrated file, proof may follow older actions. Keep all later cancellations until the empty queue can be confirmed, truncated and marked again. A queue with only proof has no pending changes.

### Journal integrity and review

Read legacy records with a positive length, CRC32 and payload. Version 2 uses a tag of `-2`, a length, its bitwise complement, a payload CRC32 and the payload. Flush the payload before writing and flushing the commit marker. Ordinary actions, retirement and confirmation all require this marker.

User cancellations use the same framing with the tag `-3`. After a write failure, check the original boundary on a fresh handle. Preserve the Undo evidence if that handle cannot flush. A confirmed rollback rejects the tap and leaves the remaining Undo time available. If rollback is uncertain, pause and retain the exact swipe in memory across retries. Resolve it before computing expiry or replaying changes.

After a restart, a complete Undo payload with a valid checksum and matching identity still cancels that swipe if the commit was interrupted. Seal a missing marker before appending more records. An incomplete identity requires review. If no evidence of a tap survived, the saved swipe still applies.

Inspect the full history before replay or compaction. Ignore a torn final ordinary frame only when its protected length establishes that the write stopped early. A bad checksum, invalid record or ambiguous boundary blocks automatic replay. Follow known boundaries to find later cancellations and exclude identifiable Undo requests from the choices. Stop at an unknown boundary.

After **Retry local save**, offer review if damage persists. Show only matching actions that can change a saved todo in this document and pairing. Omit verified cancellations. Require a single explicit change or **Skip** per todo, including when several requests conflict. No deletion is preselected. Allow recovery with no eligible actions.

Review can replace a damaged journal. Verify the original is unchanged, preserve a byte-for-byte private copy and sync its directory. Verify the copy by digest before atomically installing a clean queue with the checkpoint writer. The queue contains only approved actions, possibly none. Explicitly approved deletions are due immediately. Reopen and verify the queue before replay. An interruption before replacement leaves the old file requiring review. After replacement, only the approved queue can run.

Journal archives stay local and are never read for replay. Revocation keeps them and the saved edits. A failed credential read preserves the files and offers another read or an explicit, confirmed Unpair. The same confirmation is available during a journal directory pause. Keep the live session and scheduled sync work until credential removal succeeds.

After verifying the credential is absent, remove the queue, journal recovery files and pairing ID. Block pairing and offer **Retry** if these steps fail. Try deleting the unused Keystore key independently. A refused key deletion allows file cleanup to proceed. Retry cleanup on a confirmed unpaired start and check again before sending a PIN. A fresh pairing saves a new ID even for the same document.

Before sending a PIN, verify that the pairing key can encrypt and decrypt a probe. **Pair again** also checkpoints the live document without changing its heads, drafts or pending count. Stop before contacting the Mac if either check fails. On renewal for the same document, keep the live replica, pairing ID, journal and Undo timers. While recovery blocks sync, a verified renewal target permits nearby Mac discovery in the foreground when network access is available.

Reading a saved credential never creates a key. Use the live pairing's document ID when available. After a failed credential read, inspect the journal without changing it. Offer renewal only if the journal is undamaged and the confirmation or action records for the saved pairing ID identify exactly one document. Check that association again before sending the PIN.

Preflight reads only the credential header to identify the active key. If the header cannot be read during verified renewal, either alias could still protect the saved pairing. Use a verified existing key or create one at an absent alias. Keep both existing keys intact. If the pairing path prevents replacement, report a storage problem before sending the PIN.

If the active key is missing or unusable, explicit renewal generates and verifies a key under the other alias before sending the PIN. Keep the active alias and credential intact. Require the authenticated PIN response to identify the expected document before writing the credential with the verified key. The original `todos-sync` alias uses the existing IV and ciphertext format. Credentials for `todos-sync-renewal` prefix those bytes with `todos-sync-renewal-v1`. This keeps the alias choice and ciphertext together in one atomic write. Check the saved bytes and attempt cleanup of both aliases after unpairing.

### Additions awaiting delivery

Track every new Android todo by document, todo ID and destination until the pinned Mac reports matching heads with the todo in a valid list. An Apple identifier is unnecessary. Each local action counts once even if several Automerge transactions implement it. An outage leaves all changes in the existing list.

If a valid merged snapshot loses the destination, keep the unconfirmed addition under **Needs a list**. Use the surviving row's latest list and fields before removing that row. Fall back to the journal when the row is gone. A confirmed deletion from a surviving list retires the journal entry. Preserve title, notes, completion, priority and deadline. Wait for a user-selected shared destination and issue one new todo. A repeated save of the same recovered draft must fail safely. A swipe that ends after the list is gone discards the recovered draft too. Never recreate the old list or a previously delivered todo. An incomplete snapshot cannot establish removal.

### Open editors

An editor keeps its original heads and text object IDs while its row can still take the edit. If the row loses its list, continue from the recovered draft. Compare the text when the editor opened, the unsaved Android text and the latest recovered text, separately for title and notes.

- Combine changes to different words. Keep an identical change once, including a shared prefix or suffix that one device included in a larger replacement.
- If both devices changed the same words, or two additions have no certain order, show both versions of that field. Block **Save** until the person chooses one. They can edit the choice before saving.
- Take the recovered value of a list, deadline or priority that the editor did not change.

Back, a repeated tap, a widget row and **Needs a list** all return to the same editor and run this check. Saving creates one new todo in the chosen list. A todo that was deleted on the Mac without losing its list cannot be saved again. The editor keeps the text so that it can be copied.

To verify, use a shared list containing a previously delivered item. Go offline, add one item from the app and one from the widget, then restart the app. Stop sharing that list on the Mac and reconnect. Both additions should survive another restart under **Needs a list**. The old item should remain gone. Reassign both to another list and reconnect repeatedly. Only two new items should appear on the Mac.

## Reminders list colors

The Mac writes an optional Automerge scalar string at `lists[id].ext["apple.reminders.color"]`. The dots belong to one literal key. The stable names are `red`, `orange`, `yellow`, `green`, `light-blue`, `blue`, `indigo`, `purple`, `pink`, `rose`, `brown` and `gray`. Each device chooses the display shade locally.

The Mac writes only recognized presets. EventKit cannot distinguish a custom color from a preset with different RGB values on another OS version. Both cases preserve the last known name, as does an unavailable color. If there is no previous name the key stays absent. Readers use their default presentation for absent, unknown or malformed values and preserve the extension on edits. This remains schema v1 and uses the existing Automerge sync and checkpoint paths.

JVM clients decode exact tokens into a nullable `TodoList.color` in sync-core. Include color in snapshot equality so a color-only sync refreshes Android list controls and editor destinations. Keep the original Automerge extension through edits and reloads, including unrecognized values. The CLI keeps its existing output format.

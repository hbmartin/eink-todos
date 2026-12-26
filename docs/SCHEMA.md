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

### Accepted actions

A second private file holds swipes that wait for **Undo** and completions that arrive while edits are suspended. It must accept writes while the checkpoint cannot, so append to it and flush it in place. Never replace it. Each record has a checksum and contains an action ID, the document, a pairing ID, the todo ID, the intended change and the **Undo** deadline. A failed or incomplete record counts as never accepted.

- Record a swipe before hiding its row, a cancellation before showing the row again, and a completion before the receiver returns. If the write fails, or the pairing ID is not yet on disk, leave the todo unchanged and report it.
- Keep the original deadline across restarts. Offer **Undo** only for the time left. While the app runs, each swipe has its own timer, so a clock change cannot end another swipe early.
- On startup and **Retry local save**, verify the visible checkpoint and sync its directory. Then apply each action whose time is over in the order received, before reconnecting or accepting an edit. A failure keeps the remaining actions and suspends edits.
- Completion sets an explicit state. Skip a missing todo or one that already has that state, so a repeated action changes neither the pending count nor `completedAt`. Retire an action only after its change is durable.
- Unpairing discards every action and the pairing ID. Actions never apply to another document or to a later pairing with the same document. Saved edits stay in the checkpoint.

Track every new Android todo by document, todo ID and destination until the pinned Mac reports matching heads with the todo in a valid list. An Apple identifier is unnecessary. Each local action counts once even if several Automerge transactions implement it. An outage leaves all changes in the existing list.

If a valid merged snapshot loses the destination, keep the unconfirmed addition under **Needs a list**. Use the surviving row's latest list and fields before removing that row. Fall back to the journal when the row is gone. A confirmed deletion from a surviving list retires the journal entry. Preserve title, notes, completion, priority and deadline. Wait for a user-selected shared destination and issue one new todo. A repeated save of the same recovered draft must fail safely. A swipe that ends after the list is gone discards the recovered draft too. Never recreate the old list or a previously delivered todo. An incomplete snapshot cannot establish removal.

### Open editors

An editor keeps its original heads and text object IDs while its row can still take the edit. If the row loses its list, continue from the recovered draft. Compare the text when the editor opened, the unsaved Android text and the latest recovered text, separately for title and notes.

- Combine changes to different words. Keep an identical change once.
- If both devices changed the same words, or two additions have no certain order, show both versions of that field. Block **Save** until the person chooses one. They can edit the choice before saving.
- Take the recovered value of a list, deadline or priority that the editor did not change.

Back, a repeated tap, a widget row and **Needs a list** all return to the same editor and run this check. Saving creates one new todo in the chosen list. A todo that was deleted on the Mac without losing its list cannot be saved again. The editor keeps the text so that it can be copied.

To verify, use a shared list containing a previously delivered item. Go offline, add one item from the app and one from the widget, then restart the app. Stop sharing that list on the Mac and reconnect. Both additions should survive another restart under **Needs a list**. The old item should remain gone. Reassign both to another list and reconnect repeatedly. Only two new items should appear on the Mac.

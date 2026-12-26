# Document and local recovery

The Mac initializes one Automerge document. Android and the CLI use the [existing schema v1](https://github.com/hbmartin/Todos-Mac/blob/07875fce20b56ea31da1b6fcd4acdb1759161dc0/docs/SCHEMA.md). Root keys are signed integer `schemaVersion` equal to 1 and two maps `lists` and `todos`. Each map uses lowercase UUID keys. Only the Mac manages lists and recurrence.

| Record | Required fields |
| --- | --- |
| List | String `name`, timestamp `createdAt`, map `ext` |
| Todo | Text objects `title` and `notes`, boolean `completed`, timestamp or null `completedAt`, string or null `due`, signed integer `priority` from 0 to 3, UUID string `listId`, timestamps `createdAt` and `updatedAt`, map `ext` |

Preserve unknown keys including `ext.apple.reminders`. Validate writes, skip malformed rows when reading, and reject unsupported document versions. Capture the original heads and text object IDs when opening the editor. Splice changed text at those heads in Unicode code points to retain concurrent edits. Update individual scalars, move by `listId` and delete by removing the todo key. Completion and reopening set explicit states. The Mac creates the next occurrence for recurring reminders.

## Due dates

Store `2027-02-01`, `2027-02-01T13:45` or `2027-02-01T13:45[America/Phoenix]`. Date-only entries stay silent. Preserve local wall time if the zone is missing or unrecognized. Use the named region otherwise. Interpret legacy UTC and GMT aliases as UTC. Encode new UTC deadlines with `Etc/UTC` and leave the original scalar untouched when editing unrelated fields. Android schedules the next timed incomplete item and checks all deadlines on wake. Local alert history uses the item ID and deadline. An initial import records existing overdue items silently.

## Local writes and list removal

One serialized repository serves the activity, widget, workers and notification actions. Android saves a private atomic checkpoint containing the Automerge document, pending user-action count and draft journal before reporting a save. The checkpoint writer flushes the file, replaces it atomically and syncs the directory before reporting success. A separate file-backed Repo exchanges changes with the Mac. Neither the checkpoint nor the alert history adds fields to the shared schema.

Track every new Android todo by document, todo ID and destination until the pinned Mac reports matching heads with the todo in a valid list. An Apple identifier is unnecessary. Each local action counts once even if several Automerge transactions implement it. An outage leaves all changes in the existing list.

If a valid merged snapshot loses the destination, keep the unconfirmed addition under **Needs a list**. Preserve title, notes, completion, priority and deadline. Wait for a user-selected shared destination and issue one new todo. A repeated save of the same recovered draft must fail safely. Never recreate the old list or a previously delivered todo. An incomplete snapshot cannot establish removal.

To verify, use a shared list containing a previously delivered item. Go offline, add one item from the app and one from the widget, then restart the app. Stop sharing that list on the Mac and reconnect. Both additions should survive another restart under **Needs a list**. The old item should remain gone. Reassign both to another list and reconnect repeatedly. Only two new items should appear on the Mac.

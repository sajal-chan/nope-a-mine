# Local history storage

Room stores native history in the app database directory. The exported version 1 schema lives under `android/app/schemas`. Keep event type names and IDs stable across schema versions. Ship and test a data-preserving migration with the next schema change. An unsupported database version fails to open and leaves the existing file intact. [Room migration guide](https://developer.android.com/training/data-storage/room/migrating-db-versions)

## Events

| Event | Identity and metadata | Occurrence |
| --- | --- | --- |
| Session started | Persisted native session identity and event type | Effective session start. If initial setup begins inside a window, use the actual activation time when that is known. |
| Session completed | Persisted native session identity and event type | Frozen session's scheduled end. A completion discovered after recovery keeps its scheduled end and records the later observation separately. |
| Selected app entry attempt | New observation ID, session identity, selected package | First observed entry or re-entry during the applicable session. |
| Emergency requested, completed, or cancelled | New observation ID and session identity | Native transition as observed. Completion means the user confirmed and the native grant committed. |
| Permission interrupted | New observation ID and session identity if known | The observed interruption transition. |

Both time fields are wall-clock epoch milliseconds. Observation time is when native code learned of the event. A clock rollback can produce earlier wall times for newly observed events. Identity and deduplication are independent of those timestamps. Session IDs come from the persisted native session identity. Observation IDs are generated once per event and retained for retries.

Feed the entry tracker confirmed foreground packages serially, including confirmed departures to other apps. Repeated observations of the same package within the same session count once. A confirmed departure followed by a return counts as another attempt. An ambiguous window update, transient window created by the blocker, or periodic poll alone provides no evidence of a departure. A new service instance can observe its initial foreground app, with no claim about what happened during the gap. Earlier app history and unobserved attempts are unavailable.

## Delivery from native producers

When capture is connected, a transition whose authoritative commit must be recoverable should enqueue the full event alongside the state change in the same DataStore update. The journal belongs to the DataStore that commits that transition. Keep the unchanged event ID and timestamps in the journal across retries. Generate any observation ID once per accepted command, or reuse the event already journaled for that transition.

After the DataStore transaction completes, a native worker can drain pending items in bounded batches. Append to Room, then acknowledge by removing only the delivered ID in a second transaction on the originating DataStore. Treat both a successful insert and an existing ID as delivery. Room keeps the first stored payload. On an insert or acknowledgment error, leave the intent pending and retry after recovery with backoff. Resume draining at native startup and when new intents are available. Transitions from different stores can arrive out of order. Capture and the journal will be connected by the producer tasks.

A crash before the authoritative commit leaves neither the authoritative transition nor its journal entry. A crash after that commit leaves work for the worker. A crash after the Room insert and before acknowledgment is safe to retry. DataStore and Room have independent transactions. Capture limited to in-memory observations can lose events on process exit. Missing permissions or execution gaps can leave observations unavailable. Report storage errors through the history path and continue to derive enforcement and emergency access from native policy and state.

## Reads

Request 1 to 50 events per page through the suspending native store. Room executes database work off the caller's looper. Pages sort by occurrence time descending, then event ID descending to break ties. Pass the returned cursor to continue. Paging can see new older rows appended between requests. Refresh the first page to pick up newer rows. Database failures propagate to the caller as errors, with an empty result reserved for a successful empty query.

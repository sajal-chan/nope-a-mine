# Local history storage

Room stores native history in the app database directory. The exported version 1 schema lives under `android/app/schemas`. Keep event type names and IDs stable across schema versions. Ship and test a data-preserving migration with the next schema change. An unsupported database version fails to open and leaves the existing file intact. [Room migration guide](https://developer.android.com/training/data-storage/room/migrating-db-versions)

## Events

| Event | Identity and metadata | Occurrence |
| --- | --- | --- |
| Session started | Persisted native session identity and event type | First in-window observation, including setup during the window. |
| Session completed | Persisted native session identity and event type | Frozen session's scheduled end. A completion discovered after recovery keeps its scheduled end and records the later observation separately. |
| Selected app entry attempt | New observation ID, session identity, selected package | First observed entry or re-entry during the applicable session. |
| Emergency requested, completed, or cancelled | New observation ID and session identity | Native transition as observed. Completion means the user confirmed and the native grant committed. |
| Accessibility service disconnected | New observation ID | Android reports the service enabled but disconnected, or the native service observes its disconnect when settings cannot be read. |
| Accessibility service disabled | New observation ID | Native settings first show the service disabled, or show it disabled after a different observed state. |
| Accessibility connection restored | New observation ID | A connection observed after an unavailable observation. |

Both time fields are wall-clock epoch milliseconds. Observation time is when native code learned of the event. A clock rollback can produce earlier wall times for newly observed events. Identity and deduplication are independent of those timestamps. Session IDs come from the persisted native session identity. Observation IDs are generated once per event and retained for retries.

The accessibility service feeds the entry tracker confirmed application-window packages serially, including confirmed departures to other apps. It counts a distinct entry when native policy resolves to blocking. Repeated observations of the same package within the same session count once. A confirmed departure followed by a return counts as another attempt. Ambiguous and system windows leave the previous history observation in place. Expiry of temporary access while the same app stays foreground does not create another entry. A new service instance can observe its initial foreground app, with no claim about what happened during the gap. The service records package identity without node text or launch-route details. [Android accessibility window types](https://developer.android.com/reference/android/view/accessibility/AccessibilityWindowInfo#TYPE_APPLICATION)

## Delivery from native producers

The policy DataStore commits session transitions and their pending history records together. The journal keeps each event's original ID and both timestamps. Completion is journaled only if that session had an in-window start observation. A later policy read can discover completion and recover the scheduled end even when the original session is about to be replaced.

An application-lifetime worker drains up to 16 transition records per batch. A successful insert or an existing Room ID permits the worker to acknowledge the event by removing only that ID from DataStore. Room keeps the first stored payload. Insert and acknowledgment errors leave the intent pending for retry with backoff. Draining resumes when the native process starts and when the journal changes. The emergency DataStore uses its own journal with the same delivery rules. A request, explicit cancellation, or confirmation writes an intent together with the corresponding native phase change. Duplicate taps and status recovery create no intents. A completion records that confirmation committed and consumed the allowance. Revalidation can still end that grant if the local session closes or the boot changes. Room write failures leave the native state and its usage ledger authoritative.

A crash before the authoritative commit leaves neither the transition nor its journal entry. A crash after that commit leaves work for the worker. A crash after the Room insert and before acknowledgment is safe to retry. DataStore and Room have independent transactions.

Blocked-app attempts use a bounded in-memory queue and go directly to Room so they do not add writes to policy storage. Retries reuse the same event ID while the process lives. A process exit before insertion or a full queue can leave attempts unrecorded. Missing permissions or execution gaps can leave observations unavailable. History errors are logged separately from enforcement, which derives its decisions from native policy and state.

## Accessibility observations

The native service reports connection and disconnection through its lifecycle. Native availability reads also report the current Android setting and service state while the app is running. The policy journal remembers the last reported state across process restarts and suppresses repeated reads. The first connected observation establishes a baseline. The first unavailable observation reports the current state, which may include initial setup. A later connected state after an unavailable observation records recovery.

Both timestamps identify the observation time. The app cannot tell when a change took effect while the process was absent, how long it lasted, or which additional changes occurred in that gap. A runtime policy or presentation failure is reported through the existing enforcement status. Permission history describes accessibility availability.

Permission observations enter a small native queue before being journaled. A process exit or full queue can leave some observations unrecorded. Once written to DataStore, the intents survive restart and reuse the same event IDs across Room retries. History failures are logged separately from enforcement and emergency usage.

## Reads

Request 1 to 50 events per page through the suspending native store. Room executes database work off the caller's looper. Pages sort by occurrence time descending, then event ID descending to break ties. Pass the returned cursor to continue. Paging can see new older rows appended between requests. Refresh the first page to pick up newer rows. Database failures propagate to the caller as errors, with an empty result reserved for a successful empty query.


Open **History** from the dashboard to view the on-device log. The screen reads 20 events per page and uses the native cursor to load earlier entries. Refresh starts from the newest available records. A failed page can be retried without discarding the entries already displayed. App entries identify the app and blocking session. Delayed session completions show the scheduled end and the separate recorded time. Accessibility events show when the app observed the state because the exact change time may be unknown.

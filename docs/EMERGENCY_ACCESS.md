# Emergency-access state machine

## Current scope

EmergencyAccess is a pure Kotlin state machine. EmergencyRepository persists its transitions using Preferences DataStore, and the native restriction engine uses the recovered state to enforce confirmed grants. The Android blocking screen provides request, cancel and confirmation controls through the native coordinator. The Android service reevaluates access while selected apps stay foreground and React Native is closed. The standalone `1.1-scheduling` APK predates this integration.

The dashboard reads the remaining duration from native state while the grant is active. It refreshes on return to the app and stops polling when the dashboard leaves focus. An existing grant keeps its saved deadline when the app updates.

## Inputs and state

- EmergencyContext supplies a stable native session ID, elapsed realtime and boot count, and remaining milliseconds in the current morning window. Zero remaining means outside that window.
- EmergencyState records phase, completed-override usage, boot identity, last observed elapsed time, and waiting/access deadlines.
- advance must run before relying on a saved phase. A stale OVERRIDE_ACTIVE value alone must never authorize access.
- The session ID must come from the persisted native session identity, not JavaScript, editable settings, or a newly generated value on each reopen. Only a genuine new session may reset the allowance.

Morning hours continue to follow local wall time. Emergency countdowns use monotonic elapsed time. The native caller must recalculate the morning-window bound for each evaluation; a longer bound cannot extend a previously granted access deadline.

## Behavior

| Action/event | Result |
| --- | --- |
| Request during blocking with unused allowance | WAITING with a fixed 60-second deadline. |
| Waiting deadline reached | READY_TO_UNLOCK; apps remain restricted. |
| Explicit confirmation when ready | OVERRIDE_ACTIVE for at most ten minutes, capped at remaining morning time; mark allowance used. |
| Cancel waiting/ready request | Return to BLOCKING without consuming allowance. A new request starts a full wait. |
| Repeat request/confirmation | Do not reset the wait or extend active access. |
| Access deadline reached | Return to BLOCKING; used flag remains true. |
| Morning window ends | INACTIVE; clear timers and retain any used allowance. Re-entry does not revive a wait/override. |
| Same-boot restored state | Preserve the original deadlines. |
| Different boot during wait/ready | Cancel request; do not consume allowance; require a fresh wait. |
| Different boot during active access | End access and retain used allowance. |
| Genuine new session ID | Fresh allowance and no inherited timers. |

Early/unsolicited confirmations, requests outside a session, and a second completed override are rejected with IllegalStateException. Negative clock values, same-boot elapsed regression, inconsistent saved fields, out-of-range deadlines, and deadline overflow are rejected with IllegalArgumentException. Canceling active access cannot restore its used allowance.

## Persistence and native clock

EmergencyRepository exposes suspend status/request/confirm/cancel commands. It accepts a trusted native suspend context provider, sampled inside the DataStore edit rather than before waiting for another command. Do not capture a one-time clock reading in that provider; sample AndroidOverrideClock and compute the current morning bound on each invocation. The context must be tied to the persisted frozen session, not supplied by JavaScript.

The application factory `emergencyRepository(context, provider)` shares one `emergency_access` DataStore. Schema 1 persists phase, session identity, boot count, elapsed sample, optional deadlines, usage flag, and a small append-only set of consumed session IDs. Returning to an older ID cannot regain a consumed allowance, even after visiting another session and reopening storage. No analytics/history UI is added.

PolicyRepository now stores identity metadata version 1 with each captured frozen session. Its current representation is the captured session's ISO local date; callers must treat it as opaque. The captured date is retained on same-day and cross-date or zone rollback, even when the returned session's local presentation date differs. Only capture on a genuinely later eligible date changes it. Legacy schema-1 snapshots derive that same identity from their captured date and write both identity fields atomically on the next configuration transaction. Missing one field, malformed values, mismatched dates and unknown versions fail rather than reset the snapshot.

The emergency schema already accepts nonblank string identities and preserves its consumed-ID ledger; this change does not modify that store or any existing ledger entries. There was no live policy-to-emergency context provider or established production mapping before this task. Integration must use the captured identity, never the returned presentation date, and must not rewrite arbitrary existing ledger entries. An older application can read the additive policy fields but may capture a later session without updating them, causing a mismatch on re-upgrade. Reverting code therefore does not guarantee safe persistence downgrade: use a tested data-preserving forward correction if this occurs; do not clear policy or emergency data.

Recovery and commands are atomic. Required boot/window recovery is committed even when a command is rejected with IllegalStateException; that rejection is thrown after the recovery commit. IO, context/clock failures, corrupt state, future schemas, or elapsed regression do not silently reset usage. A failed confirmation commit returns an error and cannot return an access grant. Deadline fields and the usage set are validated together.

AndroidOverrideClock reads [SystemClock.elapsedRealtime](https://developer.android.com/reference/android/os/SystemClock), which includes deep sleep, and [Settings.Global.BOOT_COUNT](https://developer.android.com/reference/android/provider/Settings.Global#BOOT_COUNT). Boot identity is reread each sample. Missing, unreadable, or negative boot identity reports IOException. Morning policy uses wall time and the current zone. The service reports unavailable enforcement when the combined native evaluation cannot read the emergency clock.

## Verification and remaining integration

The new tests cover 25 file/transaction cases, five Android clock-reader cases, and one shared-store factory case. They verify real close/reopen, concurrent requests/confirmations, cancellation, simulated boot changes, corruption, IO failures, usage retention, and session-end caps. Clock tests run under Robolectric API 34. These are not actual device process-kill, deep-sleep, or reboot results.

A returned phase is a time-specific snapshot. The restriction engine uses the same verified policy and clock sample as the recovered state. Waiting and ready states keep selected apps blocked. A confirmed grant must match the frozen session and boot and remain within both the elapsed deadline and the current local morning window.

The service checks foreground, window bounds, command and frozen-session revisions, and grant boot and elapsed bounds before applying asynchronous results. While a confirmed grant is in use it retains the frozen selection and schedules a callback by the grant deadline. It can restore the block for a selected foreground app while another storage read is suspended. If the wall clock is unavailable, the service reports the failure and resumes its bounded retry cadence. Settings stays reachable.

The native trusted coordinator serializes schedule configuration, restriction policy reads, and emergency commands through one process-wide mutex. The order is coordinator mutex, emergency DataStore edit, then policy DataStore edit when sampling an emergency context. Policy edits never call emergency operations. Ordinary policy repository calls used by tests operate directly on their injected stores and do not acquire this mutex. Production bridge and restriction engine accesses acquire it before policy reads or writes.

The provider samples the monotonic boot clock after policy persistence and before the final wall-clock reading. It evaluates the committed frozen snapshot against the fresh wall time and retries a required session capture up to four times. Inactive operation recovers an existing emergency record using its original session identity and a zero remaining bound. A fresh empty store returns no state and exposes INACTIVE through the coordinator phase. Confirmed active state is rechecked after emergency persistence and may only be recovered through status, never by replaying confirmation. Instability beyond four recovery attempts fails with an IO error.

The two DataStores remain independent transactions. The shared mutex coordinates callers using these native entry points within the process. The coordinator resamples after emergency persistence and carries an observed local-window exit into the matching saved session. The exit can be observed in memory before persistence, so process termination in that interval remains a device-recovery case. Cancellation and IO errors propagate, and committed emergency usage remains consumed if a later validation fails. [Native callback and recovery limits](CLOCK_RECOVERY.md)

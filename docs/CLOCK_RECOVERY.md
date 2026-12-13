# Morning clock behavior

## Confirmed product decision

Morning restrictions follow the phone's **current local hours and time zone**. They do not preserve a remaining duration. First-time setup inside an active window starts immediately.

| Situation | Behavior |
| --- | --- |
| Clock moves outside the configured hours | Unblock. |
| Clock moves back inside the hours | Block again using the same frozen policy. |
| Time zone changes | Evaluate the new local date, weekday, and time. |
| Process/device restarts | Re-read the saved policy and current local time on the next native evaluation. |
| DST jumps forward | Block if the new displayed local time is within the hours; a window wholly skipped by the jump never activates. |
| DST repeats an hour | Evaluate each occurrence directly; e.g. 01:50 is outside a 01:15–01:45 window, while a later return to 01:20 is inside. |

Start is inclusive and end is exclusive. A session's captured apps/times remain frozen against policy edits; re-entering the window must not activate pending edits. New policy dates are still deferred after a session has begun.

## Implementation and migration

ClockReading contains an Instant and ZoneId. AndroidSessionClock reads current wall time and re-reads the zone for each sample. Morning scheduling needs neither uptime nor a boot identifier. PolicyRepository evaluates local schedule rules and persists configuration, effective dates, and frozen policy snapshots.

The previous duration-preserving policy was superseded by the user's decision. Its `clock_*` checkpoints are ignored, including incomplete/invalid duration fields, and removed on the next native evaluation/save. Saved configuration and session records remain validated and preserved. Unknown policy schemas or corrupt policy/session fields still report errors.

Historical TDD entries describe the old behavior at those commits. The latest entry records the local-hours replacement and retirement of obsolete duration tests.

## Scope and limits

Manual clock changes can bypass morning restrictions; this is accepted for the MVP. No remaining-duration preservation, sticky expiry marker, or trusted-time workaround is used for morning hours.

The emergency wait and access periods use persisted elapsed-time deadlines and the sampled Android boot count. A same-boot restore retains those deadlines. A new boot cancels a pending wait or ready request and ends an active grant. The completed-allowance ledger retains the captured session identity. [Android elapsed time](https://developer.android.com/reference/android/os/SystemClock#elapsedRealtime()) · [Android boot count](https://developer.android.com/reference/android/provider/Settings.Global#BOOT_COUNT)

The accessibility service now consumes RestrictionEngine decisions from the persisted frozen session on an IO dispatcher. Foreground/presentation and known-session expiry checks stay on the main looper. Native callbacks run nominally every 250 ms while blocking and every second otherwise, with bounded fast recovery retries; fresh wall time and zone are read for each evaluation. Start/end and clock/zone changes are therefore reevaluated even without a new foreground event. A known displayed session can expire while an asynchronous policy read is still suspended, and a delayed response is checked against current foreground/time before showing an overlay. Timing depends on Android callback delivery and IO; these intervals are not guarantees.

When the service observes a displayed restriction or remembered grant leave its local window, it records the captured session identity for native reconciliation. The coordinator clears timers for the matching saved session and retains completed usage even if the clock re-enters the window before storage finishes. It also resamples after emergency storage I/O before returning an enforcement result. The main-looper path, system reconnect, and bridge status or commands are the recovery entry points. The implementation relies on those entry points for lifecycle recovery.

The service uses Android's system-managed connection callback, foreground window events, and main-looper refresh callbacks. Reconnect reevaluates saved policy and the current foreground. Unbind and destroy cancel pending work and remove the overlay. Scheduled callback delays use uptime, so deep sleep can delay reevaluation until the next delivery. A device with accessibility disabled or the app force-stopped requires Android or user action before monitoring can resume. Broadcast delivery timing is also system-managed. [Accessibility service lifecycle](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService#onServiceConnected()) · [Handler delays](https://developer.android.com/reference/android/os/Handler#postDelayed(java.lang.Runnable,%20long)) · [Android broadcast delivery](https://developer.android.com/develop/background-work/background-tasks/broadcasts)

Initial continuous-prototype phone checks were accepted by the user for development. Physical scheduled boundaries, deep sleep, process death, reboot, and broader Samsung reliability cases remain unvalidated. Repository reopen tests and Robolectric service tests are not claims of actual device reboot or enforcement reliability.

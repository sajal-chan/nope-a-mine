# Emergency access phone verification

## Identified test build

- Source commit `1a59780f1c2fc0a58961424af00e0d71e1e809f7`.
- Package `com.morningblocker`, version `1.2-emergency`, version code 3, ARM64, minimum SDK 24 and target SDK 36.
- Local file `android/app/build/outputs/apk/release/morning-blocker-1.2-emergency-arm64.apk` in the primary checkout. It contains `assets/index.android.bundle` and can be installed without Metro.
- Size 18,286,046 bytes. SHA-256 `6f66b5f7318d8e160519450206a99977144f44d668942c9ac9c150b96d3370f2`.
- APK Signature Scheme v2 verified. Local-test certificate SHA-256 `fac61745dc0903786fb9ede62a962b399f7348f0bb6f899b8332667591033b9c` matches the prior scheduling APK. [APK signature verification](https://developer.android.com/tools/apksigner)

ADB listed no connected device while the build was prepared. On December 14, 2026, the user reported that emergency access worked. The report did not specify the installed build, timing, device details, or individual checklist results. The remaining physical cases are pending.

## Install and record the starting state

1. Record the APK version and SHA-256, phone model, Android version, manufacturer software version, and versions of each installed target. Mark any unavailable target as unrun.
2. Install the standalone APK as an update and keep the current app data. With USB debugging, confirm one intended phone appears as `device` in `adb devices -l`, then use `adb install -r <apk>`. Direct APK transfer and installation also works. The local-test certificate must match the installed build. [Android Debug Bridge](https://developer.android.com/tools/adb)
3. Open Morning Blocker, review the accessibility disclosure and confirm **Service connected**. Set a same-day schedule with at least eight minutes after the planned confirmation. Select all installed targets you can check. If today's captured policy differs, use its existing window or the next eligible session for the edited policy.
4. Open a selected app. Check the blocker identifies the app and the scheduled unlock time. Check Go Home, Android Accessibility settings and an unrelated app. Leave the settings and uninstallation routes available throughout testing.

## Run inside an active window

| Case | Expected observation | Result |
| --- | --- | --- |
| Request, leave and reopen | Start a stopwatch when the request starts. Leave via Go Home and return to a blocked app. The wait continues from its original deadline. Keep the Morning Blocker activity dismissed from Recents during the test. | Pending |
| Cancel and request again | Cancel the pending request and open another targeted app. The request control returns. A new request starts its own 60-second wait. | Pending |
| Wait and explicit confirmation | The target remains covered before 60 seconds and when the confirm control first appears. Note elapsed time. Confirm explicitly to grant access. | Pending |
| Shared access and foreground expiry | Open each installed selected app during the same grant. Keep one targeted app in the foreground as the grant time runs out. Record elapsed confirmation-to-reblock time, interactive exposure and any extra actions needed. The native deadline is at most 300 seconds. Report any observed exposure after the deadline. | Pending |
| Consumed allowance | After reblocking, leave and reopen a selected app. The overlay reports the completed allowance is used. | Pending |
| Session-end cap | In another eligible session, confirm with under five minutes left in its window. At the scheduled end the restriction becomes inactive. Compare observed access and schedule times to the short remaining bound. | Pending |
| Pending request across reboot | In an eligible session before confirmed use, start a wait and reboot while waiting. After the service reconnects, the original request is gone and a new request is available. | Pending |
| Confirmed access across reboot | In an active window, confirm access and reboot. After reconnect, the selected app is blocked and the completed allowance is still used for that captured session. Use a separate eligible session if needed. | Pending |
| Same-boot process recreation | If a genuine process exit/recreation can be observed, record the old and new PID and distinguish it from swiping the activity from Recents. Check pending/active deadlines and consumed usage. Mark this unrun if no suitable recreation can be observed. | Pending |
| Offline and permissions | Repeat request/cancel and open a selected app in airplane mode. Check that revocation and re-enable remain accessible. Record the service connection state, any recovery gap, and foreground exposure. | Pending |

Use natural eligible sessions or record any deliberate clock or zone changes as part of the test, including the before/after values. Keep real elapsed wait and grant measurements. If a failure occurs, record the conditions and preserve the saved policy and emergency records for diagnosis.

## Observation record

Record the observer, date and time zone, APK source and SHA-256, phone and app versions, selected packages, frozen schedule, request/ready/confirm/reblock timestamps, UI dismissal and connectivity status, restart method, foreground exposure, and any on-screen errors. Mark each result as directly observed, user-reported, unsuccessful, or unrun. Optionally record `adb shell dumpsys accessibility` and `adb logcat -s MorningBlocker AndroidRuntime` without including private screen contents.

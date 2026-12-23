# Pixel Dev Box S1 — Supervisor

S1 proves the Android-side supervision plumbing for turning the Pixel into a
Pi-like developer environment inside Operit2. It does **not** run PRoot,
musegadget, Shizuku commands, or an APK toolchain yet.

## What S1 adds

- `DevBoxSupervisor` (Kotlin): persists `enabled`/`desiredRunning`,
  restart count, last exit code/error, and start time; supervises one fixed
  dummy heartbeat child (`/system/bin/sh` loop); drains output to a bounded
  log file in app-private storage; restarts with capped exponential backoff
  (1s doubling to 60s) only while desired-running; stop clears
  desired-running and terminates the child (destroy, then force-destroy
  after a grace period). No caller can supply a command.
- `OperitCoreService`: `DEVBOX_START` / `DEVBOX_STOP` actions and
  `startDevBox` / `stopDevBox` companions, piggybacking on the existing
  specialUse foreground service and keep-alive wake lock. Dev Box stop does
  not stop the core service. If desired-running persisted, service start
  re-ensures the supervisor.
- `DevBoxBootReceiver`: on `BOOT_COMPLETED`, `USER_UNLOCKED`, and
  `MY_PACKAGE_REPLACED`, restarts Dev Box if desired-running. Not
  directBootAware: state/rootfs are credential-encrypted, so restart waits
  for first unlock. Foreground-service start refusals are logged, not fatal.
- Platform channel: `devBoxStart`, `devBoxStop`, `devBoxStatus`,
  `devBoxLogs` on `operit/runtime`, handled by `DevBoxChannel` and routed by
  `RuntimeMethodChannelRouter` (kept out of the large
  `AndroidPlatformChannel` to keep the S1 diff compile-safe).
- Dart: `DevBoxChannel` wrapper and `DevBoxSettingsPanel` (toggle, status,
  restart count, log tail, refresh), wired into `WorkspaceSettingsPanel`
  immediately after `TerminalProfilesSettings`.

## Acceptance test (Pixel)

1. Install the CI-built debug APK (see below). It is `app.operit.debug`
   with default debug signing, so it installs alongside the existing
   Operit instead of updating it in place; no uninstall or signing-key
   match is needed.
2. Open Workspace settings, turn on **Keep Dev Box running**. Status shows
   child running; log tail gains `devbox-heartbeat` lines.
3. Swipe Operit away from Recents; wait a minute; reopen. Child still
   running, heartbeat timestamps continuous, restart count unchanged.
4. Lock the phone for several minutes; unlock; check the same.
5. Reboot, unlock once, wait ~30s, open Operit. Child running again without
   toggling (boot receiver + persisted desired-running).
6. Turn the toggle off. Child stops, core runtime keeps working, and a
   reboot does not restart Dev Box.

## Known limits

- Dummy heartbeat child only; no PRoot/musegadget/Shizuku/toolchain in S1.
- Persistence is best-effort Android daemon behavior, not systemd-grade:
  battery optimization must be unrestricted for Operit, and Doze may delay
  work on battery. Commands during a future channel drop are not retried.
- Restart after reboot requires first unlock (credential-encrypted storage).

## CI

Builds run on GitHub Actions only. The S1 build route is the **Android
Debug Build** workflow (`.github/workflows/android-debug-build.yml`): it
triggers on pull requests to `main` (and manual dispatch), builds the
debug APK (`app.operit.debug`, default debug signing, no release secrets)
via `build_flutter_android.py --debug --skip-signing`, and uploads it as
the `operit2-android-debug-<sha>` artifact. The debug APK installs
alongside the existing Operit, so acceptance testing never touches the
installed app or its data.

The release workflow (`android-flutter-build.yml`) is disabled on this
fork and requires release signing secrets; it is not the S1 route. Do not
merge from CI; merge remains the owner's per-PR decision.

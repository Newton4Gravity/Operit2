# Pixel Dev Box S2 — musegadget daemon in PRoot Ubuntu

S2 replaces S1's dummy heartbeat with the real Muse gadget daemon
(`musegadget run`) supervised inside the downloaded Ubuntu 24.04 PRoot
rootfs. When paired, Muse gets `system.run` / `file.read` / `file.write`
into that Ubuntu environment, surviving swipe-away, screen lock, and
reboot-after-unlock via the S1 supervisor/foreground-service/boot-receiver
plumbing.

## Design

- **Kotlin-only PRoot launch, no Rust/JNI.** The launch spec is plain data:
  `DevBoxSupervisor` mirrors the Rust builder
  (`hosts/android/src/runtime_common.rs::buildAndroidProotCommandWithRootfs`)
  argv/env exactly (`-0 --link2symlink -r <rootfs>`, same binds, same env,
  guest cwd `/root`) and spawns it with `ProcessBuilder` and piped stdio.
  A daemon needs pipes, not the PTY path, so no new JNI surface is needed.
  Pre-spawn placeholder dirs inside the target rootfs and the
  `storage`/`sdcard` mode-000 repair are replicated.
- **Rootfs discovery.** Directory names under
  `filesDir/android-runtime/distributions/rootfs_<32hex>` carry no distro
  identity, so the supervisor scans them and identifies Ubuntu via
  `etc/os-release` (`ID=ubuntu`) plus `bin/bash`, then persists the chosen
  canonical path in the `pixel_devbox` preferences. If no Ubuntu rootfs is
  installed, start fails with a clear status/log error and does not retry
  until the next explicit start.
- **Runtime paths without env clobbering.** `proot`/`loader`/`tmp` paths are
  derived arithmetically when the runtime links already exist (normal after
  first app launch); `AndroidRuntimeAssets.prepare()` is only called, with
  default roots, when they do not. Spawn work runs on the supervisor
  executor, never the main thread.
- **Fixed guest bootstrap.** The guest command is a fixed script written by
  the supervisor (never caller-supplied). On first run it installs
  musegadget: `apt-get install ca-certificates git python3 python3-venv
  python3-cryptography`, clones `meta/muse-gadget-sdk` pinned to the commit
  S2 was written against, creates `/opt/musegadget-venv`
  (`--system-site-packages`), `pip install --no-deps ./linux` plus
  `websockets>=15`. Then it `exec`s `musegadget run --run-as root`
  (fake-root PRoot; commands run as the app UID regardless — there is no
  privilege separation to preserve inside PRoot). First start needs
  network and takes minutes; later starts go straight to the daemon.
- **State in app-private storage.** `identity.json`, `pairing.json`, and
  `sdk_token` live in `filesDir/devbox-state` (0700, files 0600), visible
  in the guest at the same absolute path via the internal-root bind;
  `MUSEGADGET_STATE_DIR` and `MUSEGADGET_SOCKET` point there. Contents are
  never logged.
- **Unpaired is not a crash loop.** The daemon itself polls every 30 s
  (`not paired; run \`musegadget pair\` to set up`) and picks up a
  `pairing.json` dropped in later. The panel shows paired/unpaired, node
  id, and identity/token presence. Exit code 78 (config/trust store) is
  not restarted, matching the upstream systemd unit's
  `RestartPreventExitStatus=78`; other exits restart with S1 backoff.

## Pairing: pair elsewhere, import state

PRoot has no BlueZ/system D-Bus/HCI, so the BLE pairing handshake cannot
happen on the Pixel. Pair on another Linux machine with Bluetooth, then
import the three state files. Full upstream reference:
`linux/docs/raspberry-pi-2-headless.md` in `meta/muse-gadget-sdk`.

Rules that matter:

- **Never use a machine that is already a gadget** (e.g. raspi4-1) with its
  live state: pairing there would clobber its identity. Use a throwaway
  state directory / separate machine, and stop its daemon before the phone
  starts using the pairing — only one host may hold a pairing at a time
  (token rotation invalidates the other copy).
- The SDK token comes from gadgets.muse.ai → Account → SDK tokens. It is
  entered/imported locally on the phone only, never in chat or logs.

Steps:

1. On the pairing machine (Bluetooth, not already a gadget), install the
   SDK and pair with a fresh identity:
   `git clone https://github.com/meta/muse-gadget-sdk`, then follow the
   headless doc's install + pairing window; in the Muse app:
   Settings → Devices → Developer mode → Allow community devices, then
   Add Device and pick `MuseGadgetXXXXXX`.
2. Confirm `musegadget info` shows `paired: yes`, then stop/disable the
   daemon on the pairing machine.
3. Export `identity.json`, `pairing.json`, and `sdk_token` from its state
   dir (default `/var/lib/musegadget`) to the Pixel (any file transfer;
   treat them as credentials).
4. On the Pixel: Workspace settings → Pixel Dev Box → **Import state
   files**, pick the three files (or use **Paste SDK token** first, then
   import the two JSON files — the pasted token is retained). Panel
   should show `Paired as gadget-xxxxxx`.
5. Toggle **Keep Dev Box running** on (or it restarts itself if already
   running). Log tail should show bootstrap/daemon lines, then the Noise
   session / `link.register` lines from musegadget.
6. Delete the pairing machine's token copy (`musegadget unpair` there is
   local-only) once the phone is confirmed working. Keep its install if
   re-pairing might be needed.

**Clear state** in the panel deletes all three files after confirmation;
the daemon restarts unpaired.

## Required phone setup

- **Disable child process restrictions** (Developer options → Apps):
  Android's phantom-process killer caps app child processes (32
  system-wide); the PRoot tree plus `system.run` children — and later
  Gradle — will exceed it and get SIGKILLed, possibly mid token-rotation.
  The toggle persists across reboot while Developer options stay enabled.
- **Battery Unrestricted** for Operit2 Debug, notifications allowed.
  The supervisor also holds a Wi-Fi lock while running. Even so, Doze may
  suspend the daemon's connection on battery/screen-off; it reconnects
  with backoff, and queued commands from a dropped session are cancelled,
  never retried. Plugged-in is the reliable mode.
- Stop grace is 10 s so a token rotation in flight can save its pair
  before force-kill (upstream `ROTATION_STOP_WAIT_S`).

## Acceptance test (Pixel)

1. Install the CI debug APK (`app.operit.debug`, alongside existing
   Operit). Ubuntu 24.04 rootfs must be downloaded in Workspace settings.
2. Toggle Dev Box on with no state imported: bootstrap installs
   musegadget (network, minutes), daemon logs `not paired` polling,
   panel shows Not paired, restarts stay 0.
3. Import state per above: panel shows Paired as `gadget-xxxxxx`; the
   Pixel appears as a Muse gadget device.
4. From Muse: `device.health`, then `system.run` `id; uname -a` —
   output is the Ubuntu PRoot environment (fake root, Android kernel).
5. Swipe away, lock several minutes, reboot + unlock: daemon returns
   without toggling, device reconnects, restarts unchanged.
6. Toggle off: daemon stops, device goes offline, core runtime unaffected.

## Known limits

- Commands run as fake-root inside PRoot at the app UID; no access to
  other apps' private data or Android system beyond the binds
  (`/sdcard`, `/storage`, workspace/internal roots). Shizuku phone-hands
  are S3; the APK toolchain is S4.
- Guest grandchildren are PRoot tracees and generally die with PRoot, but
  there is no process-group tree kill; verify no orphans on device.
- Doze/battery: keep battery optimization unrestricted for Operit2 Debug;
  on battery the outbound connection may drop and reconnect (commands
  during a drop are not retried).
- Workspace bind uses default `filesDir/workspaces`, not the
  identity-scoped workspace the core runtime may be configured with.

## CI

Same route as S1: **Android Debug Build** workflow on pull requests to
`main`, debug APK artifact `operit2-android-debug-<sha>`, installs
alongside existing Operit. Merge remains the owner's per-PR decision.

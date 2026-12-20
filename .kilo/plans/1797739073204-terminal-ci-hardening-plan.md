# Plan: Terminal lifecycle/isolation, rootfs tooling, and CI/build reproducibility

## Context

- Repository: Operit2 (`Newton4Gravity/Operit2`) at `5ef8a4e19`, clean tree.
- Issues identified:
  1. CI has effectively no test gate; Android builds are manual; the terminal regression test is not wired in.
  2. The default Android proot/Alpine rootfs lacks `git`, `curl`, and `ripgrep` (and other common tools).
  3. The 60s idle sweeper closes `terminal_open` sessions after 10 minutes, contradicting "persistent until explicit close."
  4. `input`/`get_screen`/`close` accept arbitrary `sessionId` values with no per-chat ownership check.
  5. Android CI does not install/pin the SDK, CMake 3.22.1, or a consistent NDK; the runtime uses r29 beta4 while the app build uses Gradle's NDK, and the V8 bundle pins r28.2.13676358.
  6. `terminal()` throws from `finally` if cleanup close fails, potentially masking a successful result or the original error.
  7. The Alpine rootfs build hardcodes `host_arch="x86_64"` and fails cryptically on ARM hosts.
  8. `selectProfile` silently falls back to the default for unknown/typo'd profile IDs.

## Decisions

1. **Pin interactive sessions.** `terminal_open` acquires a pin/lease for `(chatId, sessionId)`. Register a chat lifecycle hook to release pins for that chat on end/destroy events (the SDK exposes chat lifecycle hooks; confirm event names during implementation). Keep a safety reaper with a generous, activity-refreshed TTL for orphaned leases from crashes. One-shot `terminal` keeps its current close-on-completion behavior. Update the tool description to say the session stays open while the chat/session is active and is reclaimed on close/chat end or the safety reaper. Chosen over retaining the 10-minute reclaim because it matches the documented behavior and avoids a silent user-facing regression.

2. **CI gate.** Add a PR/push workflow with a fast, targeted blocking job (terminal/super_admin JS tests, terminal-host Rust tests, relevant Flutter tests) and a non-blocking nightly/weekly full job (all JS, Rust, Dart, Python tests). Add the terminal regression test to the blocking job. Run the Android build on PRs with caching, required for Android-facing paths after stabilization; start non-blocking if it proves flaky/slow.

3. **Rootfs packages.** Add `git`, `curl`, and `ripgrep` to the Alpine package list; document the package set and mark any optional tools (`ffmpeg`, build tools) explicitly. Add a build/CI smoke assertion that the tools exist in the produced rootfs.

4. **Session ownership.** Store `ownerChatId` when tracking a session. `input`/`get_screen`/`close` reject sessions owned by another chat and unknown IDs with clear errors instead of silently passing through to the host. Audit existing callers (including any UI or automation paths) for legitimate cross-chat use; add an explicit override only if such a caller exists. No host Rust changes are required for the plugin-enforced check.

5. **Android toolchain.** In the Android CI job, install/pin the Android SDK packages, `cmake;3.22.1`, and one documented NDK; set `OPERIT_ANDROID_V8_NDK` explicitly. Spike whether r29 beta4 (used by the runtime artifact) works with the V8 bundle/config pinned to r28.2.13676358. If not, use r28.2.13676358 for the app build and document the r29-runtime/r28-app split (ABI-compatible) or rebuild the runtime with r28. Include toolchain/NDK versions in cache keys. Add a preflight (or run `check_build_environment.py`) that fails fast with missing-tool messages. Trigger the Android workflow on PR/push (or a label) with caching.

6. **Cleanup semantics.** Make post-completion close best-effort: preserve the successful result or the original error, log a cleanup failure, and do not throw from `finally`. Add tests for close failure after success and after an error. If close fails, the idle/reap path can clean up later; log clearly.

7. **x86_64 only, explicit.** Add a host-architecture preflight to the rootfs/Android tool scripts: support the current x86_64 path, and fail fast with a clear "x86_64 host required; ARM support is separate" message on ARM. Document the requirement. ARM host support is out of scope for this plan.

8. **Profile fallback.** Change `selectProfile` to return a clear error for an unknown profile by default; keep fallback only behind an explicit new option/flag or when the host can distinguish a known-deleted profile. Update prompts/tests. This is lower priority; if product prefers retaining silent fallback, document it and keep the behavior, but the current silent typo fallback is the issue.

## Tasks (ordered)

1. **Terminal lifecycle, ownership, cleanup (plugin)**
   - `sessions.ts`: add pins/leases keyed by `(chatId, sessionId)`, `ownerChatId`, acquire/release/forget, idempotent close, and a safety reaper.
   - `main.ts`: register the chat lifecycle hook to release pins on chat end/destroy; retain the interval sweeper for non-pinned/idle cleanup.
   - `tools.ts`: `terminal_open` acquires a pin; `terminal`/`input`/`get_screen`/`close` validate ownership; make `terminal()` cleanup best-effort; update descriptions.
   - Tests: pin survives >10 min idle; chat-end releases; cross-chat access denied; unknown ID denied; close failure does not mask success/error; concurrent/idempotent close; existing terminal tests still pass.
   - Audit callers before enforcing ownership; adjust only if a legitimate cross-chat caller exists.

2. **Rootfs packages and smoke**
   - Add `git`, `curl`, `ripgrep` to `build_alpine_rootfs_wsl.sh`; document the set.
   - Add a smoke step/script to build the rootfs and assert the tools exist (and Node 24 still verifies).
   - Run the rootfs build/node24 workflow or equivalent; verify asset hash/size and packaged tools.

3. **CI**
   - Add the targeted PR test workflow and the nightly/weekly full workflow.
   - Wire the terminal regression test into the blocking job.
   - Update the Android workflow: triggers/trigger policy, caching, SDK/CMake/NDK installation, `OPERIT_ANDROID_V8_NDK`, preflight, V8 NDK spike/fallback, and cache keys including toolchain versions.
   - Update `tools/build_scripts/README.md`/`BUILDING.md` prerequisites and the x86_64 requirement.

4. **x86_64 fail-fast** in the rootfs/tool scripts, with a clear error and docs; no behavior change for CI.

5. **selectProfile** error-by-default + opt-in fallback, with schema/prompt/test updates (low priority; can be a follow-up if product prefers current behavior).

## Boundaries

- Plugin: `plugins/packages/buildin/super_admin/src/{tools.ts,sessions.ts,main.ts}` and its tests.
- Rootfs: `tools/runtime/android/build_alpine_rootfs_wsl.sh`, node24 workflow, runtime README.
- CI/build: `.github/workflows/*`, `tools/build_scripts/prepare_android_v8.py`/`v8_prebuilts.json` if the NDK changes, `apps/flutter/app/android/app/build.gradle.kts`/README prerequisites.
- No host Rust changes unless the caller audit shows ownership must be enforced below the plugin; plugin enforcement first.
- No UI changes unless the caller audit requires one.

## Failure modes and mitigations

- **Pin/lease leak after crash:** chat lifecycle hook plus activity-refreshed safety reaper; logs; bounded TTL.
- **Ownership breaks a legitimate caller:** audit callers first; clear errors; explicit override only if needed; same-chat flows unaffected.
- **Chat lifecycle event names/coverage differ:** verify in implementation; reaper fallback; do not rely solely on the hook.
- **Cleanup still leaks if close fails:** sweeper/reaper cleans up later; log the failure; do not mask the primary result/error.
- **Full CI time/flakiness:** targeted blocking job fast and reliable; full suites non-blocking/nightly; caching; retry only transient network steps.
- **Android V8/NDK mismatch:** spike first; fall back to r28 for the app build with a documented split or rebuild runtime; re-run APK asset/signature checks.
- **Rootfs package availability/version drift:** pin/verify in CI; Node 24 constraint remains.
- **x86_64 fail-fast:** CI unaffected; ARM users get a clear error instead of a cryptic exec-format failure.
- **Profile behavior change:** update prompts/tests; opt-in fallback if product requires it.

## Rollout

- PR 1: CI test workflows (targeted blocking + full/nightly) and terminal test wiring; low risk.
- PR 2: terminal pins/ownership/cleanup + tests; behavioral, update descriptions/prompts if needed.
- PR 3: rootfs packages + smoke; CI build verification.
- PR 4: Android toolchain pinning/preflight/workflow triggers + V8 NDK spike/fallback.
- PR 5: x86_64 fail-fast/docs; selectProfile follow-up (optional).
- Make targeted checks required after green; full/nightly non-blocking initially; Android required for Android-facing paths after stabilization.

## Validation

- New/updated unit/integration tests locally and in CI.
- Rootfs build smoke: `git --version`, `ripgrep --version`, `curl --version`, Node 24 verification; asset hash/size.
- Android build on a clean/cached runner with pinned toolchain; V8 build/link; APK asset/signature checks.
- Manual scenarios: `terminal_open` idle >10 min remains open; chat end releases pins; cross-chat access denied; unknown session ID denied; simulated close failure after success/error; one-shot success/error paths unaffected.
- Relevant `node --test`, `cargo test` (terminal host), `flutter test`, and `check_build_environment.py` pass.

## Out of scope / open

- ARM host support and aarch64 local builds (separate work; fail-fast now).
- Changing one-shot `terminal` session semantics.
- Final product choice on `selectProfile` fallback (plan defaults to error-by-default with opt-in).
- Chat lifecycle hook event names to be confirmed during implementation; the reaper is the fallback.

# Functional Audit — Moonlight Rust

Baseline audited: **PR #14** (`fix/antigravity-pairing-and-db-migration` at `e84a3fb01a541638894342174f9397a131abc840`), verified with `gh pr view 14`. Recovery work is on `fix/functional-recovery` / `fix/antigravity-ui-wiring`.

Status legend: `VERIFIED`, `PARTIALLY_WORKING`, `IMPLEMENTED_UNVERIFIED`, `BROKEN`, `PLACEHOLDER`, `NOT_IMPLEMENTED`, `BLOCKED`.
Nothing is marked `VERIFIED` without real-device evidence. **No Android device was attached via ADB during this session**, so all on-device runtime items are at most `IMPLEMENTED_UNVERIFIED`.

## Executive summary

The **live streaming session** uses `StreamingActivity.kt` → `MoonBridge.kt` → `libmoonlight-core.so` (`moonlight-common-c` + `callbacks.c` + `simplejni.c`). The Rust `crates/streaming` and `crates/session` crates are **not** in that runtime path; only `libmoonlight_android_bridge.so` is called at runtime (via `RustBridge.kt` for virtual-controller event evaluation and host discovery/pairing helpers).

Root causes found:

1. **Software keyboard ("KB") delivered no input.** `StreamingActivity` used a bare `SurfaceView`, which returns `false` from `onCheckIsTextEditor()` and provides no `InputConnection`. Android showed the IME but dropped every key/text commit.
2. **Audio output silently discarded decoded PCM frames.** `AudioTrackSink.writePcm()` called `AudioTrack.write(..., WRITE_NON_BLOCKING)` and ignored the return value, with no partial-write loop, no audio focus request, no `STATE_INITIALIZED` check, and no undersized-buffer headroom. On `playAudioOnHost = false` there were also no counters at any stage to prove whether Opus was even decoding.
3. **Stick deflection used wrong coordinate space in Rust.** `compute_stick_axes()` in `crates/virtual-controller/src/lib.rs` normalized X and Y separately against `comp.width`/`comp.height` in `[0..1]`, while `VirtualControllerCanvas.kt` draws a *circle* of diameter `min(width_px, height_px)`. In landscape (~16:9) the Rust engine received an oval stick that clamped per axis (diagonals up to √2).
4. **Virtual controller dispatch guessed bindings from component id/label.** `LiveInputDispatcher.serializeProfileForRust()` ignored any edited binding and fell back to `when (c.id)` / `when (c.label)` tables. Saving a profile in `ControllerStudioScreen` did **not** persist it where `LiveStreamControllerOverlay` reads it (different state, no shared store), and Controller Studio edits could not survive a restart or launch.
5. **Silent input drops and hidden fallbacks.** `LiveInputDispatcher.dispatchPackets()` and `LiveRemoteDesktopOverlay` did `conn?.send...()` with zero logging or counting when `connProvider()` returned `null`. `RustBridge` swallowed `UnsatisfiedLinkError`, and `LiveInputDispatcher` fell back to a partial Kotlin dispatcher without recording it.
6. **Hardware/IME key map was incomplete.** `StreamingActivity.mapAndroidKeyToWindowsVk()` only handled A–Z, 0–9, Enter, Del, Space, Esc, Tab, left Shift/Ctrl/Alt, and D-pad — missing F1–F12, right modifiers, punctuation, Home/End/PgUp/PgDn, numpad, and printable character commit.
7. **Native `libmoonlight_android_bridge.so` is ABI-locked and git-ignored.** Only `arm64-v8a` is built (in `nightly-release.yml`). Any non-arm64 device/emulator silently falls back to Kotlin.
8. **Controller-Only Mode is not end-to-end.** `MoonlightComposeActivity.launchModeOnPairedHost()` previously routed `OperatingMode.ControllerOnly` into a normal Sunshine video+audio stream (`StreamingActivity`) with `MODE_CONTROLLER_ONLY`. Meanwhile `host/moonlight-controller-host` has Win32 keyboard/mouse/scroll injection over encrypted UDP, **no** ViGEm gamepad injection, and no Android client wiring.
9. **Dead/preview Compose routes.** `MoonlightRootApp.kt` routes `streaming`, `controller_only`, and `remote_desktop` pass empty `{}` lambdas for touch, mouse, scroll, and keyboard. They are never launched for real streams (real streams use `StreamingActivity`).

## Feature audit matrix

| Feature | Entry point → Runtime path | Previous state | Root cause / gap | Fix in this recovery | Current state |
| --- | --- | --- | --- | --- | --- |
| Live video stream | `MoonlightComposeActivity` → `StreamingActivity` → `MoonBridge.startConnection` → `libmoonlight-core.so` → `MediaCodecVideoSink` | Working (owner-reported on `e84a3fb0`) | Preserved untouched | None (preserved) | `IMPLEMENTED_UNVERIFIED` |
| Audio stream negotiation | `NvHttpClient.launchOrResumeApp` + `callbacks.c:LiStartConnection` (`ENCFLG_AUDIO`, stereo `AUDIO_CONFIGURATION_STEREO`) | Unverified | No counters or routing log | Logged `playAudioOnHost`/`clientAudioMuted` & setup params | `IMPLEMENTED_UNVERIFIED` |
| Audio Opus decode | `AudioStream.c` → `callbacks.c:BridgeArDecodeAndPlaySample` → `opus_multistream_decode` → `MoonBridge.bridgeArPlaySample` | Unverified | No counters; could not tell if packets arrived or decoded | Added atomic native counters (`gDiagAudioDecoded`, `gDiagAudioDecodeFailures`, `gDiagAudioPcmCallbacks`, `gDiagAudioLastFrameBytes`) | `IMPLEMENTED_UNVERIFIED` |
| AudioTrack output | `StreamingActivity.createAudioRenderer` → `AudioTrackSink.writePcm` | `BROKEN` (owner-reported no sound) | Non-blocking write ignoring return value, no partial-write retry, no focus request, no init check, minimal buffer | Blocking write with partial-write loop, `2×minBuf`/`8×frame` buffer, `PERFORMANCE_MODE_LOW_LATENCY`, `AudioFocusRequest`, `STATE_INITIALIZED` check, full counters | `IMPLEMENTED_UNVERIFIED` (needs device + rebuild of `libmoonlight-core.so`) |
| Virtual Xbox / Switch buttons | `VirtualControllerCanvas` → `LiveInputDispatcher` → `RustBridge` (`libmoonlight_android_bridge.so`) → `NativeMoonBridgeInputSink` → `MoonBridge` → `simplejni.c:LiSendMultiControllerEvent` | `BROKEN` | Bindings inferred from id/label; silent drops if sink null; no native counters | Explicit `ComponentBinding` + shared `ControllerProfileJson`; drop counters & rate-limited logs; native `LiSend*` counters; 15 Rust contract tests | `IMPLEMENTED_UNVERIFIED` |
| Virtual analog sticks | Same path as above (`compute_stick_axes`) | `BROKEN` | Normalized oval axes vs circular canvas; per-axis clamp | Pixel-space circular axes in Rust and Kotlin fallback; real viewport synced via `nativeSetViewport` | `IMPLEMENTED_UNVERIFIED` (unit-tested in Rust) |
| Virtual triggers (LT/RT) | Same path (`gamepad_trigger`) | `BROKEN` | Treated as id-matched; now explicit `PadTrigger` | Explicit binding, full press/release verified in contract test | `IMPLEMENTED_UNVERIFIED` |
| Virtual WASD joystick | `KeyboardJoystick` → `keyboard_directional` | `BROKEN` | Same oval/dispatch issues | Explicit `Directional` binding; contract test verifies `0x8057` down/up | `IMPLEMENTED_UNVERIFIED` |
| Combos & toggles | `CombinationButton` / `ToggleButton` | `BROKEN` | Only `combo_ctrl1` hardcoded | Explicit `Combo`/`Key` + `toggle` behavior; contract tests pass | `IMPLEMENTED_UNVERIFIED` |
| Software keyboard ("KB") | `LiveStreamControllerOverlay` / `LiveRemoteDesktopOverlay` → `StreamingActivity.toggleSoftwareKeyboard` | `BROKEN` | Bare `SurfaceView` has no `InputConnection`; `toggleSoftInput` dropped text | `StreamSurfaceView` (`TYPE_NULL` `BaseInputConnection` forwarding `KeyEvent` + `commitText` + delete) + full `KeyEventTranslator` | `IMPLEMENTED_UNVERIFIED` |
| Remote desktop overlay | `LiveRemoteDesktopOverlay` → `NativeMoonBridgeInputSink` | `PARTIALLY_WORKING` | Silent drops when sink null | Drop counter + rate-limited warning | `IMPLEMENTED_UNVERIFIED` |
| Controller Studio persistence | `ControllerStudioScreen` → `MoonlightRootApp.onApplyProfile` | `BROKEN` | Only updated in-memory Compose state; runtime overlay loaded a different store | Shared `moonlight_rust_controller_layouts` schema-v2 JSON (`layout_v2_<id>` + `active_profile_id`) | `IMPLEMENTED_UNVERIFIED` |
| Controller Studio editing | `ControllerStudioScreen` (create/delete/bind/import/export/portrait drag) | `PARTIALLY_WORKING` | Landscape drag/resize/undo/redo/preset/material/opacity work; **portrait canvas has no drag handler**; no create/delete/binding editor or import/export UI | Documented; to be completed in follow-up branch | `PARTIALLY_WORKING` |
| Controller-Only Mode | `MoonlightComposeActivity.launchModeOnPairedHost` | `NOT_IMPLEMENTED` | Previously opened normal video+audio `StreamingActivity`; host service has no ViGEm gamepad injection and no client wiring | Shows honest message refusing to fake Controller-Only via a video stream | `NOT_IMPLEMENTED` |
| Runtime diagnostics UI | `LiveStreamControllerOverlay` Menu → Diagnostics + Logcat tag `MoonlightDiag` | `NOT_IMPLEMENTED` | Did not exist | `StreamDiagnostics` (Kotlin + native counters + state transitions) exposed in Logcat and in-stream menu | `IMPLEMENTED_UNVERIFIED` |
| `MoonlightRootApp` preview routes | `streaming`, `controller_only`, `remote_desktop` composables | `PLACEHOLDER` | Empty `{}` lambdas | Logged warnings; never launched for live sessions | `PLACEHOLDER` |
| `StreamingActivity` rumble / HDR / LED / motion / status callbacks | `NvConnectionListener` overrides | `NOT_IMPLEMENTED` | Empty overrides (`{}`) | Unchanged (P1 parity) | `NOT_IMPLEMENTED` |

## Build & test evidence (this session)

- `cargo test -p moonlight-android-bridge -p moonlight-virtual-controller`: **passed** (15/15 new Kotlin-profile contract tests + existing unit tests).
- `cargo test --workspace` (baseline on `e84a3fb0`): passed across workspace crates.
- `:app:compileRootDebugKotlin` (baseline): **BUILD SUCCESSFUL**.
- **Native `.so` rebuild required before device test:**
  - `libmoonlight-core.so` (rebuilt by Gradle `ndkBuild` on APK assemble) picks up the new `simplejni.c` / `callbacks.c` counters.
  - `libmoonlight_android_bridge.so` must be rebuilt with `cargo build -p moonlight-android-bridge --target aarch64-linux-android --release` and copied into `app/src/main/jniLibs/arm64-v8a/` so the device gets `nativeSetViewport` and the circular stick fix.
- **Real device verification:** `adb devices -l` returned empty — **no device connected**, so all runtime behaviors remain `IMPLEMENTED_UNVERIFIED`.
- **Sunshine host check:** `sunshine` and `sunshinesvc` processes are running on this machine, ready for device testing once a phone is attached.

## Parity summary vs original Moonlight Android

| Area | Original Moonlight Android | Moonlight Rust (current) |
| --- | --- | --- |
| Streaming engine | `moonlight-common-c` via `MoonBridge.java` | Same `moonlight-common-c` via Kotlin `MoonBridge.kt` |
| Audio renderer | `AndroidAudioRenderer` (blocking `AudioTrack`, focus, error handling) | Restored in `AudioTrackSink.kt` (blocking + retry + focus + diagnostics) |
| Keyboard translation | `KeyboardTranslator` (full VK + Unicode) | Restored in `KeyEventTranslator.kt` + `StreamSurfaceView.kt` |
| On-screen controls | `VirtualController` (Java Views, fixed layouts) | Compose `VirtualControllerCanvas` + Rust `moonlight-input-engine` |
| Controller rumble / LED / motion / HDR | Implemented | `NOT_IMPLEMENTED` (empty listener overrides) |
| Physical gamepads (`ControllerHandler`) | Implemented | `NOT_IMPLEMENTED` (only `dispatchKeyEvent` keyboard) |
| Stream stats overlay | Performance overlay | Diagnostics counters panel (`StreamDiagnostics`) |
| Controller-Only Mode | Not in upstream | Companion host UDP skeleton exists; Android client + ViGEm incomplete |

# Progress Log — Moonlight Rust

Last updated: 2026-12-19

## Status Legend
- **Implemented**: Code written, compiled, and unit-tested (or verified on-device).
- **Partially Implemented**: Core types/logic present; integration or edge cases pending.
- **Experimental**: Prototype or protocol design not yet verified end-to-end against a host.
- **Planned**: Designed in roadmap; not yet written.

## Current Status

| Component | Status | Notes |
|---|---|---|
| Upstream Android Baseline | Implemented (Hard Fork) | Hard-forked from `moonlight-stream/moonlight-android` (`c1836b55`, v12.2); `upstream` remote removed; GPL-3.0-or-later preserved. |
| Multi-Agent Docs (`AGENTS.md`, `docs/`) | Implemented | Architecture, Roadmap, Progress, and ADRs 0001, 0002 & 0003 (Zero-Java migration). |
| `crates/core` | Implemented | Operating modes, `KeyCode` VK mapping, `ModifierFlags`, `MouseButton`, `GamepadButtons`, unit-tested. |
| `crates/input-engine` | Implemented | Ref-counted shared bindings, toggles, 8-way `KeyboardDirectional`, radial deadzone, momentary layers, deterministic `release_all()`, unit-tested. |
| `crates/controller-profile` | Implemented | Schema v1 JSON serialization, strict validation, presets (`xbox_standard`, `nintendo_switch_layout`, `mmorpg_sample`, `remote_desktop_default`), unit-tested. |
| `crates/virtual-controller` | Implemented | Multi-touch pointer routing, `pointer_down_component` sync, hit-testing, radial menus, profile switching cleanup, unit-tested. |
| `crates/controller-editor-core` | Implemented | Undo/redo, grid snap, safe-area clamping, duplicate/delete/align, JSON import/export, unit-tested. |
| `crates/protocol` | Implemented | GameStream binary input wire (`wire.rs`), NvHTTP XML (`nvhttp.rs`), RTSP handshake (`rtsp.rs`), and Controller-Only envelope; unit-tested. |
| `crates/transport` | Partially Implemented | ChaCha20-Poly1305 AEAD + `ReplayGuard` (`crypto.rs`), UDP Controller-Only client (`controller_client.rs`), Wake-on-LAN (`wol.rs`), HTTP `/serverinfo` + `probe_host` (`nvhttp_client.rs`), pure-Rust mDNS discovery (`mdns.rs`), and pairing primitives (`pairing.rs`) implemented & unit-tested; full TLS pairing handshake planned. |
| `crates/streaming` | Partially Implemented | RFC 3550 RTP `VideoDepacketizer` (H.264/HEVC/AV1) & `AudioDepacketizer` (Opus/PCM) implemented & unit-tested; live MediaCodec/AudioTrack wiring planned. |
| `crates/session` | Partially Implemented | Mode & `MediaPipelineConfig` state machine (`ControllerOnly` disables video/audio) + lifecycle input cleanup implemented & unit-tested; live RTSP/ENet orchestration planned. |
| `crates/android-bridge` | Implemented | C-ABI FFI + `jni 0.21` exports (`nativeSendWol`, `nativeParseAppListXml`, `nativeFetchServerInfoHttp`, `nativePointerDownComponent`, etc.), cross-compiled for `aarch64-linux-android` (`arm64-v8a`) and bundled as `libmoonlight_android_bridge.so`. |
| `host/moonlight-controller-host` | Implemented | Standalone authenticated Rust Companion Host (ChaCha20-Poly1305, Win32 `SendInput` keyboard/mouse injection) for genuine zero-video Controller-Only mode; release binary builds cleanly. |
| Compose UI, AGSL & Custom Canvas | Implemented | Lunar Design System (Dark/OLED/Light), AGSL glass shaders (API 33+ with fallback), `VirtualControllerCanvas`, top-left orb HUD, persistent drag/resize editor, live Remote Desktop, synced Controller-Only, Server/Client audio toggle, verified Streaming Settings, and legacy host actions. |
| Zero-Java Migration (ADR-0003) | Implemented | **0 `.java` files remaining** (all 111 legacy `.java` files deleted). 100% Rust core (`crates/*`, `host/*`) + thin Kotlin Android shell (`MoonlightComposeActivity.kt`, `StreamingActivity.kt`, `MoonBridge.kt`, `MediaCodecVideoSink.kt`, `AudioTrackSink.kt`, `SettingsRepository.kt`, `HostManager.kt`, `HostRepository.kt`). |
| Android APK & On-Device Verification | Implemented | Local Gradle build (`assembleNonRootDebug`, AGP 9.5.3, NDK 29.0.14206865) verified on physical `arm64-v8a` device (`2207117BPG`) with live Sunshine host (`ELERA`) and active Rust JNI engine. |
| Low-bandwidth playback | Partially Implemented | Rust computes a frame-rate-based decoder backlog limit (~150 ms, minimum 3 frames); JNI adapter requests common-c's decoder refresh for excessive dependent-frame backlog. Android independently drains MediaCodec output and avoids copying JNI frame bytes. Settings offer 360p/0.75, 480p/1.5 and 720p/3 Mbps presets at 30 FPS. The Rust congestion observer samples three-second windows, learns a lower next-session bitrate after sustained loss/RTT inflation and cautiously increases it following stable windows. Recommendations are scoped to host/configuration, expire after 24 hours and never exceed the selected bitrate. Common-c still negotiates a fixed active bitrate; no automatic disconnect or in-session bitrate change. All 63 Rust workspace tests, formatting, Clippy and ARM64 library build pass. Debug APK built from an isolated Gradle copy using the unchanged cached C libraries and freshly built Rust ARM64 library; APK signature and both new JNI symbols verified. Full native NDK rebuild blocked by local sandbox path/access constraints. Wireless ADB to `100.65.97.86:5555` failed (Windows socket error 10013); install, weak-network and end-to-end measurements pending. |
| Rust RTP resilience | Experimental | Generic RTP parser validates extensions and padding, rejects duplicate/late sequence numbers through wraparound, bounds frame assembly to 32 MiB and drops incomplete frames on loss. Regression tests pass; the existing live Sunshine/Apollo transport remains common-c until GameStream-specific FEC, encryption, RTP headers and control-channel interoperability are verified. |
| Decoder/teardown stability hotfix | Partially Implemented | After reports of freeze/crash during streaming and disconnect, Rust now requires sustained queue overload and a 2-second refresh cooldown. Android submits input without waiting under the MediaCodec lock, releases output for immediate presentation on the Surface clock, retries a stalled decoder once with the basic format, and terminates the session visibly if recovery fails. Audio uses bounded nonblocking writes on API 23+. Stream startup/teardown is serialized across activities and unverified reference-frame invalidation/intra-refresh capabilities are not advertised. Rust workspace tests (64), formatting, Clippy and ARM64 library build pass. Isolated debug APK `moonlight-rust-stability-debug.apk` builds successfully with unchanged cached C libraries, rebuilt Rust library, and verified APK signature and new JNI recovery symbol. Device crash logs and live verification unavailable because wireless ADB socket access is denied. |

## Milestone Log

- **PR #1 (`feat/antigravity-rust-foundation` → `develop/rust-rewrite`):** Docs, Cargo workspace, 8 core crates, Rust CI.
- **PR #2 (`feat/antigravity-compose-ui` → `develop/rust-rewrite`):** Compose UI, AGSL shaders, Custom Canvas, live Sunshine discovery/pairing/streaming.
- **PR #3 (`feat/antigravity-controller-studio` → `master`):** Top-left orb HUD, persistent drag/resize, Remote Desktop, Controller-Only sync, audio routing toggle, Streaming Settings, legacy host features, Rust `arm64-v8a` JNI `.so`.
- **PR #4 (`feat/antigravity-rust-core-network` → `master`):** `crates/protocol`, `crates/transport`, `crates/streaming`, `host/moonlight-controller-host`, deep-debug gamepad/trigger fixes, `README.md`, and Zero-Java Phase 1 (WOL + NvHTTP XML + HTTP `/serverinfo` in Rust).

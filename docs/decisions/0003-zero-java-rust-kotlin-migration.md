# ADR-0003: Zero-Java Migration Strategy (Rust Core + Thin Kotlin Android Shell)

- **Status:** Accepted (Phase 1 In Progress)
- **Date:** 2026-12-18
- **Decision Makers:** Project Owner & Antigravity Engineering Agent

## Context

Moonlight Android upstream (`c1836b55`) is written primarily in legacy Java (`app/src/main/java/com/limelight/**`) wrapping `moonlight-common-c` over JNI. While preserving upstream compatibility during early bring-up was essential, keeping both legacy Java classes and the new Rust/Compose architecture creates long-term maintenance overhead, duplicated protocol/input logic, and friction for cross-platform Rust reuse.

## Decision

We adopt a **Zero-Java target architecture** (~85% Rust core + ~15% thin Kotlin Android shell), retiring all legacy `.java` files in incremental, verified phases without breaking live Sunshine/Apollo streaming:

1. **Rust (~85% — `crates/*` & `host/*`):**
   - Authoritative ownership of `core`, `input-engine`, `virtual-controller`, `controller-profile`, `controller-editor-core`, `protocol` (NvHTTP XML, RTSP, ENet/GameStream binary wire, Controller-Only), `transport` (HTTP/TLS, UDP, ChaCha20-Poly1305 + replay protection, WOL, mDNS, companion client), `streaming` (RTP video/audio depacketization, FEC), and `session`.
2. **Thin Kotlin Shell (~15% — `app/src/main/java/com/limelight/ui/**` & `rust/RustBridge.kt`):**
   - Strictly Android platform concerns: Jetpack Compose UI, AGSL `RuntimeShader` materials, Custom Canvas rendering, Android Activity/Service lifecycle, Software Keyboard (IME), Haptics, and `SurfaceView` / `MediaCodec` / `AudioTrack` bindings.
3. **Minimal JNI Bridge (`crates/android-bridge` + `RustBridge.kt`):**
   - Narrow, low-allocation JNI exports exposing Rust core directly to Kotlin.

## Phased File-by-File `.java` Retirement Plan

| Phase | Legacy `.java` Targets | Replacement | Status |
|---|---|---|---|
| **Phase 1** | `WakeOnLanSender.java`, `NvHTTP.java` (XML parsing & HTTP serverinfo) | `crates/transport` (`wol.rs`, `nvhttp_client.rs`) + `crates/protocol` (`nvhttp.rs`) via `RustBridge` (`nativeSendWol`, `nativeParseAppListXml`, `nativeFetchServerInfoHttp`) | **Implemented** |
| **Phase 2** | `PcView.java`, `AppView.java`, `AddComputerManually.java`, `ComputerManagerService.java`, `PairingManager.java`, `MdnsDiscoveryAgent.java` | Rust mDNS (`mdns.rs`), host probing (`nvhttp_client.rs`), persistent `HostStore` (`host_store.rs`), AES-128 pairing crypto (`pairing.rs`), TCP diagnostics + Kotlin `HostRepository.kt` & Compose `AddHostDialog`/`PIN`/`Diagnostics` dialogs (full mTLS `/pair` & `/launch` client remaining before deleting `ComputerManagerService.java`) | **Partially Implemented** |
| **Phase 3** | `VirtualController*.java`, `ControllerHandler.java`, `KeyboardTranslator.java` | Touchscreen fully superseded by `VirtualControllerCanvas` + `crates/virtual-controller` + `crates/input-engine`; physical gamepad axis/trigger/button normalizer added in `crates/input-engine/src/physical_gamepad.rs` | **Implemented (Core)** |
| **Phase 4** | `NvConnection.java`, `MoonBridge.java`, `moonlight-common-c` | Rust TCP RTSP handshake (`rtsp_client.rs`), UDP RTP video/audio receiver (`session_runner.rs`), GameStream binary wire encoder (`wire.rs`) + Kotlin `RustStreamingClient.kt` (live ENet control/input channel & FEC remaining before deleting `NvConnection.java`) | **Partially Implemented** |
| **Phase 5** | `Game.java`, `MediaCodecDecoderRenderer.java`, `AndroidAudioRenderer.java`, `PreferenceConfiguration.java` | Thin Kotlin platform shell added (`SettingsRepository.kt`, `MediaCodecVideoSink.kt`, `AudioTrackSink.kt`); legacy `.java` files retained until end-to-end Rust ENet + mTLS `/launch` streaming is verified against Sunshine without regressions | **Partially Implemented** |

## Consequences

- **Positive:** Single source of truth in memory-safe Rust; zero-Java Android module; full code reuse across Android, desktop/host companion, and future platforms; clean separation of UI (Compose/Canvas/AGSL) and systems logic (Rust).
- **Trade-offs:** Requires careful incremental migration and on-device verification at each phase so Sunshine/Apollo game streaming, remote desktop, and virtual controllers never regress.
- **Licensing:** Retains GPL-3.0-or-later compatibility and upstream Moonlight attributions per `LICENSE.txt`.

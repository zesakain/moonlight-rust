# Moonlight Rust

[![Rust Workspace CI](https://github.com/zesakain/moonlight-rust/actions/workflows/rust.yml/badge.svg)](https://github.com/zesakain/moonlight-rust/actions/workflows/rust.yml)
[![Android CI](https://github.com/zesakain/moonlight-rust/actions/workflows/ci.yml/badge.svg)](https://github.com/zesakain/moonlight-rust/actions/workflows/ci.yml)

**Moonlight Rust** is an independent, Rust-powered evolution of Moonlight Android into a next-generation low-latency game streaming client, remote desktop client, and universal programmable virtual controller platform for Android.

It preserves interoperability with [Sunshine](https://github.com/LizardByte/Sunshine), Apollo, and GameStream-compatible hosts while progressively migrating core input, profile, editor, protocol, transport, and streaming systems into a modular Rust workspace paired with a Jetpack Compose + AGSL + Custom Canvas Android UI.

---

## Core Operating Modes

- **Game Streaming Mode** — Low-latency hardware-decoded video/audio streaming (`MediaCodec` / `AudioTrack`) with a live in-stream virtual controller overlay, collapsible top-left floating HUD orb, software keyboard (`KB`), and Client (HP) / Server (PC) audio routing.
- **Remote Desktop Mode** — Ergonomic desktop interaction with a fullscreen precision relative touchpad, Left/Middle/Right mouse buttons (with click-and-drag), vertical scroll buttons, modifier keys (`Ctrl`, `Shift`, `Alt`, `Win`), quick shortcuts (`Esc`, `Alt+Tab`, `Copy`, `Paste`), adjustable pointer sensitivity, and software keyboard invocation.
- **Controller-Only Mode** — Fullscreen landscape virtual controller mode:
  - **Sunshine Compatibility Session:** Connects live over Sunshine with video hidden and audio muted on the phone, sharing 100% of in-stream controller layouts and custom keys.
  - **Genuine Input-Only Companion Host (`host/moonlight-controller-host`):** Standalone Rust UDP host service using authenticated **ChaCha20-Poly1305** encryption, monotonic replay protection (`ReplayGuard`), automatic timeout input-release, and Win32 `SendInput` injection with zero video or audio transmission.

---

## Universal Virtual Controller & Controller Studio

- **Built-in Presets:**
  - **Xbox Standard** (dual analog sticks, ABXY, D-pad, triggers, bumpers, View/Menu)
  - **Nintendo Switch Layout** (Nintendo A/B/X/Y placement, ZL/ZR/L/R/+/- over standard gamepad events)
  - **MMORPG Custom** (WASD keyboard joystick, Sprint toggle `Shift`, Attack `F`, Skill `1`, `Ctrl+1`, Bag `I`, Map `M`, relative Camera touchpad, RMB)
- **Live Customization (In-Stream & Studio):**
  - Add arbitrary custom keyboard/mouse buttons (`+Space`, `+E`, `+Q`, `+R`, `+F`, `+Tab`, `+Esc`, `+Shift`, `+LMB`, `+RMB`).
  - Drag-to-move any control, resize individually (`Size − / +`) or globally (`All − / +`), delete custom buttons, reset, and persist layouts per preset.
  - Material presets: **Frosted Glass**, **Graphite**, **OLED**, **Minimal**, **Transparent**, adjustable opacity, and **Left-Handed Mirror**.
- **Lunar Design System & AGSL:**
  - Graphite Dark, OLED Black, and Lunar Silver themes.
  - Procedural AGSL `RuntimeShader` glass surfaces on Android 13+ (API 33+) with graceful gradient fallbacks on older devices and accessibility options (Reduced Motion, Reduced Transparency, Adaptive Shaders, Haptic Strength).
- **Legacy Moonlight Features Preserved:**
  - Live LAN discovery & pairing (`ComputerManagerService`), manual IP add, Wake-on-LAN (`WOL`), Network Connection Test, Host Details, Unpair/Delete PC, Quit Running App, HDR/Running badges, Resolution/FPS/Bitrate/Codec/HDR/Perf Overlay controls, and full access to classic `StreamSettings`.

---

## Architecture & Cargo Workspace

```text
moonlight-rust/
├── crates/
│   ├── core/                     # OperatingMode, KeyCode (VK), ModifierFlags, MouseButton, GamepadButtons
│   ├── input-engine/             # Ref-counted shared bindings, toggles, 8-way WASD, radial deadzones, release_all()
│   ├── controller-profile/       # Versioned JSON schema (v1), validation, Xbox/Switch/MMORPG/Desktop presets
│   ├── virtual-controller/       # Multi-touch runtime, component-targeted pointer dispatch, radial menus
│   ├── controller-editor-core/   # Undo/redo, grid snap, safe-area clamping, alignment, JSON import/export
│   ├── protocol/                 # NvHTTP XML parser, RTSP/1.0 codec, GameStream binary wire encoder, ReplayGuard
│   ├── transport/                # ChaCha20-Poly1305 encrypted UDP channel, ControllerOnlyClient, Rust WOL
│   ├── streaming/                # RFC 3550 RTP header parser, VideoDepacketizer (IDR/loss), AudioDepacketizer
│   ├── session/                  # Operating mode & MediaPipelineConfig lifecycle state machine
│   └── android-bridge/           # JNI (`jni` 0.21) & C-ABI cdylib (`libmoonlight_android_bridge.so`)
├── host/
│   └── moonlight-controller-host/# Standalone authenticated Rust Controller-Only companion host (no video/audio)
├── app/                          # Android app (Jetpack Compose + AGSL + Custom Canvas + NDK/JNI)
└── docs/                         # ARCHITECTURE.md, ROADMAP.md, PROGRESS.md, and ADRs
```

---

## Building & Testing

### 1. Rust Workspace & Companion Host
```powershell
cargo fmt --all --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
cargo build -p moonlight-controller-host --release
```

Run the standalone Controller-Only companion host on Windows (requires an explicit pairing secret):
```powershell
.\target\release\moonlight-controller-host.exe --secret your-min-8-char-secret --bind 0.0.0.0:48099
```

### 2. Cross-Compile Rust JNI for Android (`arm64-v8a`)
```powershell
rustup target add aarch64-linux-android
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = "$env:ANDROID_HOME\ndk\29.0.14206865\toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android21-clang.cmd"
cargo build -p moonlight-android-bridge --target aarch64-linux-android --release
Copy-Item target\aarch64-linux-android\release\libmoonlight_android_bridge.so app\src\main\jniLibs\arm64-v8a\
```

### 3. Build Android APK
Requires Android SDK (Platform 37.0, Build-Tools 36.0.0), NDK `29.0.14206865`, and JDK 17/21+:
```powershell
git submodule update --init --recursive
.\gradlew.bat assembleNonRootDebug
```

---

## Documentation & Multi-Agent Standards

- [AGENTS.md](AGENTS.md) — Multi-agent engineering rules and verification commands
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — System boundaries and migration architecture
- [docs/ROADMAP.md](docs/ROADMAP.md) — Phased implementation plan
- [docs/PROGRESS.md](docs/PROGRESS.md) — Verified implementation status
- [docs/decisions/](docs/decisions/) — Architectural Decision Records (ADRs)
- [CHANGELOG.md](CHANGELOG.md) — Version history

---

## License & Upstream Attribution

Moonlight Rust is a hard fork of [Moonlight Android](https://github.com/moonlight-stream/moonlight-android) (originally authored by Cameron Gutman, Diego Waxemberg, Aaron Neyer, and Andrew Hennessy) and includes `moonlight-common-c`.

This repository and all Rust crates are licensed under the **GNU General Public License v3.0 (GPL-3.0-or-later)** — see [LICENSE.txt](LICENSE.txt) for full terms.

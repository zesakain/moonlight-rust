# Moonlight Rust

[![Rust Workspace CI](https://github.com/zesakain/moonlight-rust/actions/workflows/rust.yml/badge.svg)](https://github.com/zesakain/moonlight-rust/actions/workflows/rust.yml)
[![Android CI](https://github.com/zesakain/moonlight-rust/actions/workflows/ci.yml/badge.svg)](https://github.com/zesakain/moonlight-rust/actions/workflows/ci.yml)
[![Nightly APK Release](https://github.com/zesakain/moonlight-rust/actions/workflows/nightly-release.yml/badge.svg)](https://github.com/zesakain/moonlight-rust/actions/workflows/nightly-release.yml)
[![Dynamic Release](https://github.com/zesakain/moonlight-rust/actions/workflows/release.yml/badge.svg)](https://github.com/zesakain/moonlight-rust/actions/workflows/release.yml)

**Moonlight Rust** is an independent, **Zero-Java** (pure Kotlin + Rust + Jetpack Compose) evolution of Moonlight Android into a low-latency game streaming client, remote desktop client, and universal programmable virtual controller platform for Android.

It preserves full interoperability with [Sunshine](https://github.com/LizardByte/Sunshine), Apollo, and GameStream-compatible hosts while running core input, profile, editor, protocol, transport, and discovery logic inside a modular Rust workspace (`libmoonlight_android_bridge.so`) paired with a Jetpack Compose + AGSL + Custom Canvas Android UI.

---

## Core Operating Modes

- **Game Streaming Mode** — Hardware-decoded video (`MediaCodec` with low-latency hints, `KEY_OPERATING_RATE = Short.MAX_VALUE` on high-bitrate LAN, burst frame-drop catchup, `flushForKeyframe()`, and cooldown-guarded `DR_NEED_IDR` recovery) and low-latency PCM audio (`AudioTrack` with audio focus, blocking partial-write handling, and degraded-only stale audio catchup).
  - **Official FPS Profiles:** `24` (cinema), `30`, `60`, `90`, and `120 FPS` passed unclamped through Settings, RTSP/mTLS launch, and HUD profiler.
  - **Strictly Isolated Network & Bitrate Profiles (Rust `latency.rs` + `recovery.rs`):**
    - **High-Bandwidth LAN (`>30 Mbps`):** `1392`-byte LAN UDP packets, max decoder clock, fast 1-pass output drain, `1.0s` IDR cooldown, zero throttling on stable LAN.
    - **`1080p <10 Mbps` & `1080p / 720p <5 Mbps` (Unstable WAN):** Exact-resolution isolated optimizations (`3–4` frame tight queue budget, `3.0–3.5s` IDR storm cooldown, `768B` WAN packets at `<5 Mbps`, latest-frame-wins deep output drain, HW **AV1 > HEVC > H.264** priority, session-scoped burst-cut bitrate) — never modifying `360p`, `480p`, `1440p`, `4K`, or `Native` presets.
    - **Ultra-Low-Bandwidth Survival Mode (`<200 Kbps` at `720p`):** Optional emergency toggle (or in-session collapse below 500 kbps on 720p) unlocking an `80–150 kbps` floor, `5–15 FPS` client render pacing, `512B` packets, `6.0s` IDR cooldown, paused client audio, and HW AV1/HEVC priority — strictly session-scoped so fresh sessions always honor user settings.
    - **Self-Healing Auto-Recovery:** `StreamRecoveryPolicy` state machine (`Healthy` → `RECOVERING` 12s grace window → clean video flush + IDR + audio resync, plus bounded 3-attempt exponential-backoff auto-reconnect `1.5s / 3.0s / 5.0s` on transient drops without hard-closing `StreamingActivity`).
    - **BBR-Inspired Congestion Estimation (`latency.rs` `BbrEstimator`):** Client-side model inspired by Google's BBR algorithm (*Cardwell et al.* — no wire-protocol changes). Tracks a 10s windowed `RTprop` (min-RTT) baseline, `BtlBw` (max delivered kbps without backlog), and `rtt_ratio = current_rtt / RTprop`. Requires sustained `rtt_ratio > 1.6` **corroborated by** real packet loss or video queue backlog for 2 consecutive windows before confirming `RECOVERING`, preventing false positives from dense input RTT spikes.
  - **Standalone `<300 Kbps` Virtual Input Channel (`controller_client.rs`):** Dedicated thread and UDP socket isolated from video decode/render, latest-state-wins coalescing, analog micro-deadzone (`256` clean / `512` paced), `24_000 B/s` token-bucket hard cap (`ReleaseAll` always bypasses so buttons never stick), and BBR-style adaptive tick pacing (`120 Hz` clean when `rtt_ratio <= 1.3`, `60 Hz` when `1.3 < rtt_ratio <= 1.8`, `~45 Hz` when `> 1.8`). Verified via `input_bandwidth_soak` under extreme button/analog/mouse spam (`~219 Kbps` avg, `246 Kbps` peak, zero deadlock/blocking).
  - Live **Performance Overlay HUD** (`Resolution · Live/Target FPS · Codec/HDR/SURVIVAL · Vid Bitrate & Cap · In Kbps (pps) · RTT ± jitter (min RTprop ×ratio) · Submit ms · Queue · IDR · RECOVERING`).
  - **Enable HDR** (HEVC/AV1 10-bit Main10 + Rec.2020 + Full Range).
  - **Pause Touch Cursor** quick toggle so empty-space touches never interfere while gaming with the virtual controller.
  - **Touchscreen Trackpad & Physical Mouse** (1-finger drag move, 1-finger tap left-click, 2-finger tap right-click, 2-finger drag vertical/horizontal scroll, plus USB/Bluetooth mouse support).
  - **Software Keyboard (`KB`)** via IME-capable `StreamSurfaceView` and full `KeyEventTranslator`.
- **Remote Desktop Mode** — Fullscreen precision relative touchpad, dedicated Left/Middle/Right click buttons, vertical scroll controls, modifier keys (`Ctrl`, `Shift`, `Alt`, `Win`), quick shortcuts (`Esc`, `Alt+Tab`, `Copy`, `Paste`), adjustable pointer sensitivity, and software keyboard invocation.
- **Controller-Only Mode** — Landscape wireless virtual controller built for long sessions with `ControllerPowerGuard` (`PARTIAL_WAKE_LOCK` + `WIFI_MODE_FULL_LOW_LATENCY`), non-blocking latest-state input coalescing (`CoalescingInputSink` / Rust `ControllerOnlySession`), bounded discrete queues, and automatic UDP socket rebind:
  - **Direct Sunshine No-Decode Mode (Default — zero extra server):** Connects directly to your paired Sunshine host with client-side no-op video/audio renderers (0 `MediaCodec`, 0 `AudioTrack`, minimal `640×360 @ 30fps / 500 kbps` keepalive, audio stays on PC speakers) and full Sunshine built-in ViGEm Xbox 360 virtual controller support.
  - **Standalone Companion Host (`host/moonlight-controller-host`):** Optional Rust UDP host service using authenticated **ChaCha20-Poly1305** encryption, monotonic replay protection (`ReplayGuard`), automatic 1s heartbeats, and timeout input-release with zero video or audio packets. Supports **Linux** (`/dev/uinput` virtual **Xbox 360 Controller** `"Microsoft X-Box 360 pad"`, `045e:028e`, distributed as a static `musl` binary for all distros) and **Windows** (`SendInput` keyboard/mouse injection).

---

## Universal Virtual Controller & Controller Studio

- **Built-in Presets (with Default Layout Selector in Settings):**
  - **Xbox Standard** (dual pixel-space circular analog sticks, ABXY, D-pad, triggers, bumpers, View/Menu)
  - **Nintendo Switch Layout** (Nintendo A/B/X/Y placement, ZL/ZR/L/R/+/- over standard XInput gamepad events)
  - **MMORPG Custom** (WASD keyboard joystick, Sprint toggle `Shift`, Attack `F`, Skill `1`, `Ctrl+1`, Bag `I`, Map `M`, relative Camera touchpad, RMB)
- **Live Customization & Persistence:**
  - Choose your **Default Controller Layout** in **Settings** (or switch in-stream) — automatically applied to every future Game Streaming, Controller-Only, and Controller Studio session.
  - Add custom keyboard/mouse buttons (`+Space`, `+E`, `+Q`, `+R`, `+F`, `+Tab`, `+Esc`, `+Shift`, `+LMB`, `+RMB`), drag-to-move, resize (`Size − / +`, `All − / +`), delete, reset, and persist via shared schema-v2 JSON (`ControllerProfileJson`).
  - Material presets: **Frosted Glass**, **Graphite**, **OLED**, **Minimal**, **Transparent**, adjustable opacity, and **Left-Handed Mirror**.
- **Runtime Diagnostics:**
  - In-stream **Menu → Diagnostics** panel and Logcat tag `MoonlightDiag` exposing Kotlin + native counters (touch events, Rust dispatch packets, sink drops, JNI calls, native `LiSend*` accept/reject, Opus frames decoded, `AudioTrack` writes/errors, and session state transitions).

---

## Architecture & Cargo Workspace

```text
moonlight-rust/
├── crates/
│   ├── core/                     # OperatingMode, KeyCode (VK), ModifierFlags, MouseButton, GamepadButtons
│   ├── input-engine/             # Ref-counted shared bindings, toggles, 8-way WASD, radial deadzones, release_all()
│   ├── controller-profile/       # Versioned JSON schema (v1), validation, Xbox/Switch/MMORPG/Desktop presets
│   ├── virtual-controller/       # Multi-touch runtime, pixel-space circular sticks, component-targeted dispatch
│   ├── controller-editor-core/   # Undo/redo, grid snap, safe-area clamping, alignment, JSON import/export
│   ├── protocol/                 # NvHTTP XML parser, RTSP/1.0 codec, GameStream binary wire encoder, ReplayGuard
│   ├── transport/                # ChaCha20-Poly1305 UDP channel, <300 Kbps coalescing & BBR-paced ControllerOnlySession, mDNS/mTLS/WOL
│   ├── streaming/                # RFC 3550 RTP depacketizers, latency/BbrEstimator/congestion/survival policies, StreamRecoveryPolicy
│   ├── session/                  # Operating mode & MediaPipelineConfig lifecycle state machine
│   └── android-bridge/           # JNI (`jni` 0.21) & C-ABI cdylib (`libmoonlight_android_bridge.so`)
├── host/
│   └── moonlight-controller-host/# Optional standalone encrypted UDP Controller-Only companion host
├── app/                          # Pure-Kotlin Android app (Jetpack Compose + AGSL + Custom Canvas + NDK/JNI)
└── docs/                         # ARCHITECTURE.md, FUNCTIONAL_AUDIT.md, ROADMAP.md, PROGRESS.md, ADRs
```

---

## CI/CD & Releases

| Workflow | Trigger | What it builds |
| --- | --- | --- |
| [rust.yml](.github/workflows/rust.yml) | Push / PR | `cargo fmt --check`, `cargo clippy -D warnings`, `cargo test --workspace` |
| [ci.yml](.github/workflows/ci.yml) | Push / PR | Full Gradle Android build & lint |
| [nightly-release.yml](.github/workflows/nightly-release.yml) | Push to `master`, daily 18:00 UTC, manual | Rust workspace tests + cross-compiled Rust JNI (`arm64-v8a` & `armeabi-v7a`) + Nightly APK + SHA-256 |
| [release.yml](.github/workflows/release.yml) | Git tag `v*` or manual `workflow_dispatch` | Full Rust checks + Android Rust JNI (`arm64-v8a` & `armeabi-v7a`) + Android APK + Windows `moonlight-controller-host.exe` + static Linux `musl` companion host (`.tar.gz`) + dynamic changelog & SHA-256 GitHub Release |

---

## Running the Companion Host (Controller-Only Mode)

The optional standalone companion host receives encrypted, replay-protected input packets over UDP port `48099` with **zero video or audio traffic**. Download the prebuilt binary for your OS from the [Releases](https://github.com/zesakain/moonlight-rust/releases) page (or build it locally below).

### CLI Flags

| Flag | Required | Default | Description |
| --- | --- | --- | --- |
| `--secret <secret>` | Yes | — | Shared pairing secret (minimum 8 characters; refuses to start unauthenticated). |
| `--bind <ip:port>` | No | `0.0.0.0:48099` | UDP bind address and port. |
| `--dry-run` | No | off | Verify decryption and log incoming events to stdout without creating a virtual device or injecting input. |

### Linux (All Distros — Static `musl` Binary + Virtual Xbox 360 Controller)

The Linux release binary is statically linked with `musl` (zero glibc dependencies, runs on Ubuntu, Debian, Fedora, Arch, Alpine, NixOS, SteamOS, etc.) and creates a virtual **Microsoft X-Box 360 pad** (`045e:028e`) via `/dev/uinput`.

1. **Extract the archive:**
   ```bash
   tar -xzf moonlight-controller-host-*-linux-x64-static.tar.gz
   chmod +x moonlight-controller-host-*-linux-x64-static
   ```
2. **Enable `/dev/uinput` and grant access** (one-time setup):
   ```bash
   sudo modprobe uinput
   # Option A: add your user to the `input` group (re-login required)
   sudo usermod -aG input "$USER"
   # Optional udev rule so `/dev/uinput` stays writable by group `input` after reboot:
   echo 'KERNEL=="uinput", MODE="0660", GROUP="input"' | sudo tee /etc/udev/rules.d/99-moonlight-uinput.rules
   sudo udevadm control --reload-rules && sudo udevadm trigger
   ```
   *(Or simply launch the binary with `sudo` for quick testing.)*
3. **Allow UDP port `48099` in your firewall** (if enabled), e.g.:
   ```bash
   sudo ufw allow 48099/udp
   ```
4. **Start the host:**
   ```bash
   ./moonlight-controller-host-*-linux-x64-static --secret "my-strong-secret"
   ```
   You should see:
   ```text
   [uinput] Created virtual Xbox 360 Controller ("Microsoft X-Box 360 pad", 045e:028e)
   Moonlight Rust Controller-Only Host listening on 0.0.0.0:48099 (ChaCha20-Poly1305 authenticated, no video/audio)
   ```
5. **Verify detection:** The virtual controller should immediately appear as `Microsoft X-Box 360 pad` in Steam, Proton/Wine, `evtest`, `jstest`, or `/proc/bus/input/devices`.

### Windows (x64)

1. Allow inbound **UDP port `48099`** in Windows Defender Firewall.
2. Run the executable from PowerShell / Command Prompt:
   ```powershell
   .\moonlight-controller-host-*-windows-x64.exe --secret "my-strong-secret"
   ```
   - Keyboard, mouse movement, mouse buttons, and scroll events are injected via Win32 `SendInput`.
   - For full virtual **Xbox 360 gamepad** emulation on Windows without extra setup, use the default **Direct Sunshine No-Decode Mode** in the Android app (Sunshine uses ViGEmBus directly).

### Connecting from Moonlight Rust Android

- Open **Controller-Only Mode** with the same host IP/Tailscale address, port (`48099`), and pairing secret.
- All held keys, mouse buttons, and analog/gamepad states are automatically released after **3 seconds** of client inactivity or on `ReleaseAll`.

---

## Building & Testing Locally

### 1. Rust Workspace & Companion Host
```powershell
cargo fmt --all --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
cargo build -p moonlight-controller-host --release
```

### 2. Cross-Compile Rust JNI for Android (`arm64-v8a`)
```powershell
rustup target add aarch64-linux-android
$ndk = "$env:ANDROID_HOME\ndk\29.0.14206865\toolchains\llvm\prebuilt\windows-x86_64\bin"
$env:CC_aarch64_linux_android = "$ndk\aarch64-linux-android21-clang.cmd"
$env:AR_aarch64_linux_android = "$ndk\llvm-ar.exe"
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = "$ndk\aarch64-linux-android21-clang.cmd"
cargo build -p moonlight-android-bridge --target aarch64-linux-android --release
Copy-Item target\aarch64-linux-android\release\libmoonlight_android_bridge.so app\src\main\jniLibs\arm64-v8a\
```

### 3. Build Android APK
Requires Android SDK (Platform 37, Build-Tools 36), NDK `29.0.14206865`, and JDK 17/21/25:
```powershell
git submodule update --init --recursive
.\gradlew.bat assembleNonRootDebug
```

---

## Documentation

- [AGENTS.md](AGENTS.md) — Multi-agent engineering rules and verification commands
- [docs/FUNCTIONAL_AUDIT.md](docs/FUNCTIONAL_AUDIT.md) — End-to-end functional audit & real-device verification log
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — System boundaries and Rust/Kotlin architecture
- [docs/ROADMAP.md](docs/ROADMAP.md) — Phased implementation plan
- [docs/PROGRESS.md](docs/PROGRESS.md) — Implementation status
- [docs/decisions/](docs/decisions/) — Architectural Decision Records (ADRs)

---

## License & Upstream Attribution

Moonlight Rust is a hard fork of [Moonlight Android](https://github.com/moonlight-stream/moonlight-android) (originally authored by Cameron Gutman, Diego Waxemberg, Aaron Neyer, and Andrew Hennessy) and includes `moonlight-common-c`.

This repository and all Rust crates are licensed under the **GNU General Public License v3.0 (GPL-3.0-or-later)** — see [LICENSE.txt](LICENSE.txt) for full terms.

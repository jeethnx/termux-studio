# Termux Studio 🚀

**Termux Studio** (`com.termux`) is an advanced, modern adaptation of the open-source **[Termux](https://github.com/termux/termux-app)** Android terminal emulator and Linux environment.

> **📢 Maintenance & Community Note**
>
> I probably won't be adding updates to this repository regularly going forward, as the core build is now feature-complete for my needs. However, **anyone is warmly welcome to fork this project, maintain it, improve it, fix any bugs or errors they find, and publish their own builds** under the GPLv3 license!
>
> If you fix a bug or build an improvement and would like to contribute it back to this repository, **Pull Requests and Issues are always welcome** — and if you'd rather take the project in your own direction as a community fork or independent release, you have my full support.

---

## ⭐️ Credits & Attribution

This project is built directly upon the foundation of the official **[Termux](https://github.com/termux/termux-app)** project. All credit for the core terminal emulation, PTY engine, and package infrastructure goes to **Fredrik Fornwall** and the incredible **Termux open-source maintainers and community**.

Termux Studio is an independent adaptation created to explore enhanced Material 3 UI capabilities, integrated desktop X11 rendering, native hardware & privilege bridges, multi-environment AI assistance, and modern developer workflows.

---

## ⚡️ Vibecoded Development

This repository has been **vibecoded** — architected, enhanced, and refactored using AI-assisted rapid development. Features across the app — from Material 3 dialogs and native bridges to the built-in NFC HCE emulator and multi-environment AI engine — were designed and iterated through natural-language developer prompting.

---

## ✨ Features & Enhancements

* 📦 **Official Termux Bootstrap & Repo Compatibility (`com.termux`):** Uses the standard `com.termux` package ID for full compatibility with official Termux bootstraps and APT repositories (`pkg`, `tur-repo`, `x11-repo`, `root-repo`, `glibc-repo`).
* 🤖 **Universal Multi-Environment AI (Atlas):** Works across **Termux Native**, **PRoot Linux distros**, and **Remote SSH Servers** — featuring inline ghost-text autocomplete & autocorrect, live terminal/package/tool awareness, instant error diagnosis, and a one-tap **Stop / Interrupt** button in Sidebar, Full-View, and Transparent HUD chat.
* 📡 **Dedicated Full-Page NFC & HCE Emulator Suite (`studio-nfc` / `nfc-bridge`):** Full-page Material 3 NFC workspace with a built-in ISO 7816-4 Type 4 NDEF Host Card Emulator (`HostApduService`), custom APDU signal mimicry rules, live APDU RX/TX monitor, physical tag scanner/writer, 1-tap *Mimic Last Scanned Tag*, and full terminal CLI control.
* 🌐 **Smart Remote Server Manager:** Auto-detects active CLI SSH sessions, supports universal multi-strategy SSH connections, and secures credentials natively with per-character asterisk masking and biometric (fingerprint) authentication.
* 🔌 **Hardware, USB OTG & Privilege Bridges:** Instant wired USB OTG detection & storage tools (`usb-bridge`), auto-reconnecting Wireless ADB pairing, optional Shizuku bridge (`rish`), SAF storage bridge, and one-tap Device Admin privilege controls.
* 🖥️ **Built-in Termux:X11 / Lorie Engine:** Embedded X11 GUI rendering support (`:lorie`) for running Linux desktop environments (XFCE, LXDE, etc.) directly inside the app.
* 🎨 **Material 3 Studio UI & Byte Mixer:** Cohesive curved Material 3 surfaces, custom themes & global fonts, live HUD telemetry, customizable extra keys, and **Byte Mixer** (interactive canvas, universal file/media viewer, and sandboxed GUI/code previewer).
* 🛡️ **Hardware Secret Key Vault:** Hardware-backed (TEE / AES-256-GCM) local credential and secret storage.
* 🛠️ **Distro Provisioner:** Automated setup for PRoot Linux distributions (Debian, Ubuntu, Alpine, Arch).

---

## 📦 Installation

Download the latest release binary from the [GitHub Releases](https://github.com/jeethnx/termux-studio/releases/latest) page:

* **Universal APK (recommended):** `termux-studio-v0.119.1-universal-debug.apk`
* **ARM64 APK (smaller, modern phones):** `termux-studio-v0.119.1-arm64-v8a-debug.apk`
* **Package ID:** `com.termux`

Download and install the APK on your Android device (Android 7.0+).

---

## 🔨 Building from Source

To build **Termux Studio** yourself:

```bash
# Clone the repository
git clone https://github.com/jeethnx/termux-studio.git
cd termux-studio

# Run unit tests
./gradlew :terminal-emulator:testDebugUnitTest :app:testDebugUnitTest

# Build debug APKs
./gradlew :app:assembleDebug
```

The compiled APKs will be output to `app/build/outputs/apk/debug/`, including:
* `termux-app_apt-android-7-debug_universal.apk`
* `termux-app_apt-android-7-debug_arm64-v8a.apk`

---

## 🤝 Contributing & Forking

* **Want to contribute to this repo?** Fork the repository, commit your fixes or improvements on a branch, and open a **Pull Request**.
* **Want to maintain or publish your own version?** Fork the repository and publish your own releases under the GPLv3 license — you're completely free and encouraged to build on top of this work.

---

## 📜 License & Original Project Links

* **License:** GPLv3 (same as official Termux)
* **Official Termux Repository:** [https://github.com/termux/termux-app](https://github.com/termux/termux-app)
* **Official Termux Packages:** [https://github.com/termux/termux-packages](https://github.com/termux/termux-packages)

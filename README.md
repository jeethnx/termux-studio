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

This repository has been **vibecoded** — architected, enhanced, and refactored using AI-assisted rapid development. Features across the app — from Material 3 dialogs and native bridges to the remote server manager and multi-environment AI engine — were designed and iterated through natural-language developer prompting.

---

## ✨ Features & Enhancements

* 📦 **Official Termux Bootstrap & Repo Compatibility (`com.termux`):** Uses the standard `com.termux` package ID for full compatibility with official Termux bootstraps and APT repositories (`pkg`, `tur-repo`, `x11-repo`, `root-repo`, `glibc-repo`).
* 🤖 **Universal Multi-Environment AI (Atlas & Copilot):** Works across **Termux Native**, **PRoot Linux distros**, and **Remote SSH Servers** — featuring inline ghost-text autocomplete & autocorrect, live terminal/package/tool awareness, instant error diagnosis, one-tap **Stop / Interrupt**, **1-Tap Provider API Key Portal & Auto-Capture** (jumps straight to the selected model's official API keys page — OpenAI, OpenRouter, Gemini AI Studio, DeepSeek, Groq, xAI, Mistral, Together, Cerebras — and auto-captures your copied key into Secret Vault on return, plus Vault/env/`~/.env` scanning), and expanded **Local AI** support (**embedded `llama.cpp`** with 14+ GGUF catalog models, direct `.gguf` URL downloader, CPU threads, 2K–16K context, and Vulkan GPU offload `-ngl`, plus **Local / LAN AI Servers** with 1-tap port scanning & live model discovery for **Ollama, LM Studio, external `llama-server`, KoboldCpp, vLLM/LocalAI, and Jan**).
* 🌐 **Smart Remote Server Manager:** Auto-detects active CLI SSH sessions, supports universal multi-strategy SSH connections, and secures credentials natively with per-character asterisk masking and biometric (fingerprint) authentication.
* 🔌 **Hardware, USB OTG & Privilege Bridges:** Instant wired USB OTG detection & storage tools (`usb-bridge`), auto-reconnecting Wireless ADB pairing, optional Shizuku bridge (`rish`), SAF storage bridge, and one-tap Device Admin privilege controls.
* 🖥️ **Built-in Termux:X11 / Lorie Engine:** Embedded X11 GUI rendering support (`:lorie`) for running Linux desktop environments (XFCE, LXDE, etc.) directly inside the app, with a clean once-per-session drawer notification that respects dismissal.
* 🎨 **Material 3 Studio UI & Byte Mixer:** Cohesive curved Material 3 surfaces, custom themes & global fonts, live HUD telemetry, customizable extra keys, and **Byte Mixer** (interactive canvas, universal file/media viewer, and sandboxed GUI/code previewer).
* 🛡️ **Hardware Secret Key Vault:** Hardware-backed (TEE / AES-256-GCM) local credential and secret storage.
* 🛠️ **Distro Provisioner:** Automated setup for PRoot Linux distributions (Debian, Ubuntu, Alpine, Arch).

---

## 📦 Installation

Download the latest release binary from the [GitHub Releases](https://github.com/jeethnx/termux-studio/releases/latest) page:

* **Universal APK (recommended):** `termux-studio-v0.119.3-universal-debug.apk`
* **ARM64 APK (smaller, modern phones):** `termux-studio-v0.119.3-arm64-v8a-debug.apk`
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

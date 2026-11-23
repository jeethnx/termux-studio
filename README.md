# Termux Studio 🚀

**Termux Studio** (`com.termux`) is an advanced, modern adaptation of the open-source **[Termux](https://github.com/termux/termux-app)** Android terminal emulator and Linux environment.

---

## ⭐️ Credits & Attribution

This project is built directly upon the foundation of the official **[Termux](https://github.com/termux/termux-app)** project. All credit for the core terminal emulation, PTY engine, and package infrastructure goes to **Fredrik Fornwall** and the incredible **Termux open-source maintainers and community**. 

Termux Studio is an independent adaptation created to explore enhanced UI capabilities, integrated desktop X11 rendering, native privilege bridges, and modern developer workflows.

---

## ⚡️ Vibecoded Development

This repository has been **vibecoded** — architected, enhanced, and refactored using AI-assisted rapid development. Every feature, from the customized UI components to the embedded Shizuku bridges and isolated package bindings, was designed and iterated through natural-language developer prompting.

---

## ✨ Features & Enhancements

* 📦 **Official Termux Bootstrap & Repo Compatibility (`com.termux`):** Uses the standard `com.termux` package ID for full compatibility with official Termux bootstraps and APT repositories (`pkg`, `tur-repo`, `x11-repo`, `root-repo`, `glibc-repo`).
* 🖥️ **Built-in Termux:X11 / Lorie Engine:** Includes embedded X11 GUI rendering support (`:lorie`), enabling Linux desktop environments (XFCE, LXDE, etc.) directly within the app.
* ⚡ **Native Shizuku & Wireless ADB (`rish`):** Embedded privileged shell support via Shizuku auto-bootstrapping and Wireless ADB pairing without requiring root access.
* 🎨 **Enhanced Studio UI & Custom Themes:** Redesigned drawer navigation, charcoal dark theme, live status badges (ADB, Shizuku, VPN, WiFi), and customizable extra keys.
* 🛡️ **Hardware Secret Vault:** Encrypted local credential and key storage for SSH and remote connections.
* 📂 **SAF (Storage Access Framework) Bridge:** Internal server allowing seamless access and file transfer between Android storage mounts and Linux terminal sessions.
* 🛠️ **Distro & Remote Launcher:** Automated script provisioners for launching proot Linux distros (Debian, Ubuntu, Alpine, Arch) and SSH/SFTP remote sessions.
* 🤖 **Studio AI Integration:** Built-in AI assistant overlay for terminal hints, command auto-correction, and error log inspection.

---

## 📦 Installation

Download the latest release binary from the [GitHub Releases](https://github.com/jeethnx/termux-studio/releases) page:

* **File:** `termux-studio-v0.119.0-universal-debug.apk`
* **Package ID:** `com.termux`

Simply download and install the APK on your Android device (Android 7.0+).

---

## 🔨 Building from Source

To build **Termux Studio** yourself:

```bash
# Clone the repository
git clone https://github.com/jeethnx/termux-studio.git
cd termux-studio

# Build debug APK
./gradlew app:assembleDebug
```

The compiled universal APK will be output to:
`app/build/outputs/apk/debug/termux-app_apt-android-7-debug_universal.apk`

---

## 📜 License & Original Project Links

* **License:** GPLv3 (same as official Termux)
* **Official Termux Repository:** [https://github.com/termux/termux-app](https://github.com/termux/termux-app)
* **Official Termux Packages:** [https://github.com/termux/termux-packages](https://github.com/termux/termux-packages)

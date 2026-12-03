![ProBearVPN Banner](docs/banner.jpg)

# ProBearVPN

<p align="center">
  <strong>Desktop anti-censorship VPN client tailored for Iran's restricted internet — rewritten for Desktop from <a href="https://github.com/Qorvhex/QobearVPN">Qorvhex/QobearVPN</a> with fast, reliable connectivity to Proton & TunnelBear servers</strong>
</p>

<p align="center">
  <a href="README.md">نسخه فارسی</a> ·
  <a href="https://github.com/Qorvhex/QobearVPN">Original Repo (QobearVPN)</a> ·
  <a href="LICENSE">Apache 2.0 License</a>
</p>

---

## Overview

**ProBearVPN** is a **Desktop** rewrite (Windows, macOS, Linux) of the open-source **[Qorvhex/QobearVPN](https://github.com/Qorvhex/QobearVPN)** project. It is purpose-built for **Iran's restricted internet**, providing fast and reliable connections to **Proton VPN** and **TunnelBear** servers alongside custom `.ovpn` / `.zip` profiles.

---

## Desktop Features

### 🚀 Native OpenVPN 3 Daemon & Anti-Censorship
- **Native C++20 Daemon (`qobear-daemon`)**: Built on OpenVPN 3 for Windows (Wintun + Named Pipe), macOS, and Linux (Unix Domain Socket) for high stability and low-overhead tunneling.
- **Split-Bypass Local TCP Relay (`SplitBypassRelay`)**: Client-side TCP segmentation and randomized TLS ClientHello timing designed to circumvent heavy DPI filtering.
- **Proton & TunnelBear + Custom Profiles**: Fast connectivity to **Proton VPN** and **TunnelBear** servers, plus batch `.ovpn` and `.zip` archive import with strict X.509 CA validation and weak-cipher rejection.
- **DNS & IPv6 Leak Protection**: Custom DNS resolver selection (`Cloudflare`, `Quad9`, `AdGuard`, server-pushed DNS, or custom IPv4) and IPv6 leak blocking while connected.

### 🌍 Server Discovery & Real TLS Probing
- **Real TLS Handshake Probing**: Single-node or batch latency testing with automatic selection of the fastest reachable server.
- **Smart Filters & Management**: Filter by **All**, **Favorites**, **Reachable**, or **Custom**, with secure credential prompts for custom profiles.

### 🔀 Geo-Bypass & Split Routing
- **Regional Route Exclusions**: Direct domestic routing for **Iran (IR)**, **China (CN)**, and **Russia (RU)** alongside **100% Global Tunnel** mode.
- **Dedicated LAN Bypass**: Direct access to local network devices and routers without disconnecting the VPN.

### 🔐 Security & Desktop UI
- **Encrypted Desktop Vault (`DesktopVaultStorage`)**: Local encryption for saved accounts and custom server credentials; your credentials are never sent to third-party servers.
- **Bilingual Desktop UI**: Full Dark/Light themes with English and RTL Persian (`Vazirmatn`) support, plus System Tray integration.

---

## Installation (Desktop)

### Windows (x64)
Run `ProBearVPN-Setup-<version>-win-x64.exe`. The installer automatically registers and starts the `QobearVpnDaemon` Windows service.

### macOS (arm64 / x64)
Open the `.dmg` and drag `ProBearVPN.app` to `/Applications`. If macOS Gatekeeper warns on unsigned builds, run:

```bash
xattr -cr /Applications/ProBearVPN.app
```

### Linux (x64)
Install the `.deb` package:

```bash
sudo apt install ./probearvpn_<version>_amd64.deb
```

---

## Building from Source

```bash
# Compile desktop application
./gradlew.bat :desktopApp:compileKotlinJvm -PskipNativeBuild=true --console=plain

# Run desktop application
./gradlew.bat :desktopApp:run -PskipNativeBuild=true

# Build Windows installer (requires Inno Setup 6 & daemon build tools)
powershell -ExecutionPolicy Bypass -File packaging/windows/build-installer.ps1 -Version 1.2.0
```

---

## Credits & License

- **ProBearVPN** is a desktop rewrite of **[Qorvhex/QobearVPN](https://github.com/Qorvhex/QobearVPN)**. Full credit for the original architecture and implementation goes to **Qorvhex**.
- Licensed under the **[Apache License 2.0](LICENSE)**.

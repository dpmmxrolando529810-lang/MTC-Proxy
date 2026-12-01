# MTC Proxy — 100% Native Android Application (Phone / Tablet / Android TV)

100% Native Kotlin + Pure C JNI (`hev-socks5-tunnel` + `mtc-http-bridge`) proxy client built for **ProxyPorts.com** maximum full speed.

## Key Features
- **100% Real Maximum Speed Core:** Pure C JNI (`heiher/hev-socks5-tunnel`, lwIP, zero-GC, MTU 8500, `RLIMIT_NOFILE=65535`, `setMetered(false)`, separate `:vpn` process) + Smart Auto-Protocol Probe (direct SOCKS5 when supported, Pure C `libmtc-http-bridge.so` fallback for HTTP CONNECT).
- **1-Click Add Server:**
  - **CLI Command:** Copy `$ curl -v -x http://user:pass@ip:port https://ipv4.icanhazip.com` from ProxyPorts and tap **1-Click CLI Add**.
  - **Manual Input:** Enter IP Address, Port, Username, Password, and Protocol.
- **1-Click Tap Connect & Disconnect:** Large single-tap button, Android Quick Settings Tile, and Android TV D-Pad OK support.
- **3 Separate APKs:** `MTC-Proxy-Phone`, `MTC-Proxy-Tablet` (2-pane large-screen adaptive), and `MTC-Proxy-TV` (Leanback D-Pad UI).
- **Android 5.0 (API 21) – Android 17 (API 37) compatible.**
- **Built-in Auto-Update:** Checks GitHub Releases automatically, downloads the matching Phone/Tablet/TV APK, and launches `PackageInstaller`.

## How to Build All 3 APKs Free Without a PC (GitHub Actions)
1. Create a new GitHub repository named **`MTC-Proxy`** (e.g. `https://github.com/dpmmxrolando529810-lang/MTC-Proxy`).
2. Extract this ZIP and upload all files (including `.github/workflows/build-release.yml`) to the repository.
3. Open the **Actions** tab → **Build & Release MTC Proxy (Phone, Tablet, TV)** → wait ~3–4 minutes.
4. Download all 3 ready-to-install APKs (`MTC-Proxy-Phone-v1.0.0.apk`, `MTC-Proxy-Tablet-v1.0.0.apk`, `MTC-Proxy-TV-v1.0.0.apk`) from **Releases**!
5. For future updates that install over the old version without uninstalling, save your keystore once in GitHub Repository Secrets (`MTC_KEYSTORE_BASE64`, `MTC_KEYSTORE_PASSWORD`, `MTC_KEY_ALIAS`, `MTC_KEY_PASSWORD`).

# ProxyBridge

[![Android CI & APK Build](https://github.com/AshkanTheFirst/ProxyBridge/actions/workflows/android-build.yml/badge.svg)](https://github.com/AshkanTheFirst/ProxyBridge/actions/workflows/android-build.yml)

Share an Android device's active VPN connection over a Wi-Fi hotspot **without root** — designed for **Android 6–10 and newer** (tested on **Huawei Nova 7i / EMUI 10 / Android 10** with zero Google Play Services dependencies).

## Features

- **HTTP / HTTPS Proxy** (`CONNECT` tunneling supported) — default port `8080`
- **Built-in PAC Auto-Config** (`http://<hotspot-ip>:8080/proxy.pac`) & status page at `/`
- **SOCKS5 Proxy** (RFC 1928: IPv4, domain names, and IPv6) — default port `1080`
- **Upstream Bridge Mode** — forwards traffic through a VPN app's local SOCKS5 port (`127.0.0.1:<port>`) when the VPN does not bypass hotspot LAN traffic (`192.168.43.0/24`)
- **Auto-Scan for Local VPN Ports** — probes common local ports (`10810` Arman VPN / Xray, `10808` v2rayNG, `10809` v2rayNG Mixed, `2334` Hiddify, `12334` Hiddify Mixed, `2080` NekoBox, `7890` Clash, `10800` Local SOCKS5)
- **Persistent Foreground Service** — `PARTIAL_WAKE_LOCK`, `WifiLock`, live connection/byte counters, and notification stop action
- **Huawei / HMS Compatible** — pure Jetpack Compose + Material 3 with zero Google Play Services dependencies and built-in EMUI 10 battery optimization tips

## Download

Grab the latest prebuilt APK from [GitHub Releases](https://github.com/AshkanTheFirst/ProxyBridge/releases/latest) or from the [Actions artifacts](https://github.com/AshkanTheFirst/ProxyBridge/actions).

## Quick Start (Android 10 + Arman VPN / V2Ray)

> **Why Upstream Bridge Mode?** Some Android VPNs (such as Arman VPN) route `0.0.0.0/0` into `tun0`/`tun1` without bypassing the hotspot subnet (`192.168.43.0/24`), which causes Android's policy routing to hijack proxy replies away from `wlan0`. Bypassing **ProxyBridge** in the VPN's per-app proxy list while bridging outbound traffic to the VPN's local SOCKS5 port (`127.0.0.1:10810`) solves this cleanly without root.

1. Turn on your **VPN** and **Wi-Fi Hotspot** on the Android phone.
2. In your VPN app's **Per-app proxy** settings:
   - Enable **Bypass selected apps**.
   - Check **ProxyBridge**.
   - Disconnect and reconnect the VPN once.
3. Open **ProxyBridge**:
   - Enable **Upstream Bridge** (`127.0.0.1:10810`, or tap **Auto-scan** to detect the active VPN port).
   - Tap **Start Sharing**.
4. **Huawei (EMUI 10):** Disable battery optimization for ProxyBridge, and under **Settings → Battery → App launch**, set ProxyBridge to **Manage manually** (enable all three toggles).

## Connecting Your iPhone

Connect your iPhone to the Android phone's hotspot, then choose one method:

- **Automatic (PAC — recommended for system apps & Safari):**
  `Settings → Wi-Fi → (i) → Configure Proxy → Automatic`
  URL: `http://192.168.43.1:8080/proxy.pac`
- **Manual (HTTP / HTTPS):**
  `Settings → Wi-Fi → (i) → Configure Proxy → Manual`
  Server: `192.168.43.1` | Port: `8080`
- **All Apps (SOCKS5 via V2Box / Shadowrocket / Streisand):**
  Import this URI (or configure manually as SOCKS5 `192.168.43.1:1080`):
  ```text
  socks://192.168.43.1:1080#ProxyBridge
  ```
  If your client requires explicit empty credentials:
  ```text
  socks://Og==@192.168.43.1:1080#ProxyBridge
  ```

## Project Structure

```text
app/src/main/java/com/proxybridge/app/
├── MainActivity.kt                  # Jetpack Compose Material 3 UI (Persian RTL)
├── proxy/
│   ├── HttpProxyServer.kt           # HTTP/HTTPS proxy, /proxy.pac, status page
│   ├── Socks5ProxyServer.kt         # RFC 1928 SOCKS5 TCP CONNECT server
│   ├── UpstreamConnector.kt         # SOCKS5 upstream client & local port scanner
│   ├── StreamRelay.kt               # Bidirectional socket relay
│   ├── NetworkUtils.kt              # Hotspot IP & VPN detection
│   └── ProxyStats.kt                # Thread-safe connection/byte counters
└── service/
    └── ProxyForegroundService.kt    # Foreground service, wake/wifi locks, notification
```

## Build from Source

Requires **JDK 17** and **Gradle 9.1.0**:

```bash
gradle testDebugUnitTest assembleDebug --no-daemon
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

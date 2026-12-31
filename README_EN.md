<p align="center">
  <a href="https://github.com/riftglow/Rift">
    <img src="docs/banner.jpg" alt="Rift — sing-box Android Proxy Client" width="100%" />
  </a>
</p>

<h1 align="center">Rift</h1>

<p align="center">
  <strong>A clean, reliable, leak-resistant Android proxy client based on sing-box</strong><br />
  Supports VLESS (REALITY / XHTTP), VMess, Trojan, Shadowsocks, SOCKS, HTTP, SSH, ShadowTLS, AnyTLS, Hysteria2, TUIC, Snell, MASQUE, Naive, Sudoku (incl. v2 server-key), and WireGuard
</p>

<p align="center">
  <a href="https://developer.android.com"><img src="https://img.shields.io/badge/Platform-Android%205.0%2B-blue.svg" alt="Platform Android 5.0+" /></a>
  <a href="https://github.com/riftglow/Rift/releases"><img src="https://img.shields.io/github/v/release/riftglow/Rift" alt="Latest Release" /></a>
  <a href="https://github.com/SagerNet/sing-box"><img src="https://img.shields.io/badge/sing--box-1.15-orange.svg" alt="sing-box 1.15" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-green.svg" alt="License GPL-3.0" /></a>
</p>

<p align="center">
  <a href="README.md">简体中文</a> · <b>English</b>
  <br />
  <a href="https://github.com/riftglow/Rift/releases">Download APK</a> ·
  <a href="#key-features">Features</a> ·
  <a href="#supported-protocols">Protocols</a> ·
  <a href="#download--quick-start">Quick Start</a> ·
  <a href="https://github.com/riftglow/Rift/issues">Issues</a>
</p>

---

**Rift** is an open-source Android proxy client powered by the [sing-box](https://github.com/SagerNet/sing-box) core, forked from [NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid). It focuses on practical daily usability, leak protection, automatic failover, and clean routing presets.

## Why Rift

* **One-Tap Routing Preset**: On first launch, apply the recommended preset for common international apps, direct LAN traffic, and WebRTC STUN blocking. Newly installed domestic apps are automatically placed in the direct list.
* **Auto Failover & Smart Groups**: Configure proxy groups with auto-select (lowest latency), automatic failover (retries the next node on dial failure), or load balancing.
* **Service-Based Routing**: Route 21 major services (Google, Meta, TikTok, Telegram, Discord, etc.) individually to a specific group, node, direct, or block with one tap.
* **Fast Daily Use**: Per-app selection, compact two-line subscription cards, and a persistent status card with the connection switch and latency retest at hand.

|  |  |  |  |
| :---: | :---: | :---: | :---: |
| ![Rift Android proxy client home](docs/screenshots/home.jpg) | ![Rift service routing settings](docs/screenshots/service-routing.jpg) | ![Rift drawer menu](docs/screenshots/drawer.jpg) | ![Rift DNS and WebRTC leak check](docs/screenshots/leak-check.jpg) |

---

## Key Features

* **Leak Detection Dashboard**: Monitor DNS, WebRTC, IPv6, and exit IP status on a single screen. Runs an automatic DNS self-check after connecting (alerts only on anomalies). DoT (port 853) is routed through the proxy by default.
* **Subscription Management**: Automatic or manual subscription updates with regex filtering; quota and expiry are shown directly on subscription cards.
* **Proxy Routing**: Rule / global / direct modes with per-app proxying, a bundled mainland-China bypass rule set, and custom direct, proxy, block, and ad-blocking rules.
* **Traffic Stats**: Daily, billing-cycle (customizable settlement day), and 30-day traffic totals, plus per-node breakdowns.
* **Notification & Quick Settings Tile**: Live speed and traffic in the notification, routing-mode switching without opening the app, and a one-tap Quick Settings tile.
* **WebDAV Backup**: Manual uploads, or automatic backups 5 minutes after config changes (keeping the latest 5 copies), with optional passphrase encryption.
* **Connections & Logs**: Live view of every active connection; core logs are available from the drawer at any time. Settings are searchable across categories — tap a result to jump straight to it, highlighted.
* **Dual Mode & Easy Import**: Standard VPN mode or local-proxy-only mode; import nodes via subscription link, QR code, or clipboard.

---

## Supported Protocols

* **Built-in**: **VLESS** (REALITY / XHTTP) · **VMess** · **Trojan** · **Shadowsocks** · **SOCKS** · **HTTP** · **SSH** · **ShadowTLS** · **AnyTLS** · **Hysteria2** · **TUIC** · **Snell** · **MASQUE** · **Naive** · **Sudoku** (incl. v2 server-key) · **WireGuard**
* **WireGuard**: Supported as an endpoint; imports `.conf`, Clash, and sing-box formats.

---

## Compatibility Notes

Link formats for newer protocols are not yet standardized across clients, so the same link may behave differently in different apps. If an import or connection fails, check the client version and link format first before assuming the node itself is broken.

* **Sudoku v2**: Links currently work mainly in Rift and recent mihomo (v1.19.36+); older clients without v2 support will have the handshake rejected by the server. HTTP masking parameters are `httpmask_disable` / `httpmask_tls` / `httpmask_host`; v2 has no mode / path_root options from v1.
* **MASQUE**: The `masque://` link format is Rift's convention and carries only basic fields (username/password, path, version, SNI). Plain username/password nodes can be imported and shared via links; username/password nodes with extra fields (protocol / headers / tunnel address / MTU / HTTP2 mode, etc.) are shared as SN Links automatically and imported via SN Link or a full sing-box JSON config. Certificate-based nodes (client certificate / private key / public-key pin) can be imported as a full sing-box JSON config or an SN Link, or entered manually on the edit screen. Path-based fields (`client_certificate_path` and other `*_path` fields) are not supported; certificates and keys must be embedded as PEM content.
* **Snell**: For a v5 server, links use `version=4` (the v4/v5 TCP wire protocol is identical; v5 only adds a QUIC proxy mode). Use 6 for a v6 server.
* **XHTTP**: A grafted implementation in Rift; link parameters follow the 3x-ui / Xray convention.

---

## Recommended Server Setup

For self-hosted nodes, [proxy-menu](https://github.com/Bao-ccc/proxy-menu) is the recommended way to set up the server: menu-driven installation with parameters aligned to what Rift has been tested against, and the subscription link it generates imports straight into Rift. This is a recommendation, not a lock-in — provider subscriptions, 3x-ui, and nodes set up any other way work in Rift just the same.

---

## Design Choices

* **Complete the feature set, polish the details.**
* **Bundled Rule Sets with Safe Updates**: Rule sets ship inside the APK, check for updates daily by default, download only on change, take effect on the next connection, and are verified before replacement with the previous version kept for rollback (manual update remains in Resources).
* **Tested on Real Devices**: All supported protocols except **SSH** and **Sudoku v1** have been tested on real devices, including REALITY, XHTTP, chained proxies, and Sudoku v2.

---

## Download & Quick Start

Get the latest stable APK from [GitHub Releases](https://github.com/riftglow/Rift/releases) (preview builds are internal test builds and are not kept there).

1. On first launch, apply the recommended preset to set up common routing and blocking rules (or choose to configure it yourself).
2. Tap **"+"** in the top-right corner and import nodes via subscription link, QR code, or clipboard.
3. Select a node and tap **Retest** to check its current latency.
4. Tap the round connection button on the status card to connect (VPN permission is requested on first use).
5. **Without the preset**: switch routing to Rule mode and enable mainland-China bypass; for per-app proxying, select apps in routing settings.

> **Note**: Some providers' subscription links expire within minutes. Update failures caused by that are a provider-side limitation, not a Rift bug.

---

## Feedback

Found a bug or have a feature request? Open an issue at [GitHub Issues](https://github.com/riftglow/Rift/issues) with the symptom and reproduction steps. Exported logs automatically redact sensitive information.

---

## Acknowledgements

Thanks to these open-source projects; please respect their licenses and attribution:

* [NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid) (MatsuriDayo)
* [sing-box](https://github.com/SagerNet/sing-box) (SagerNet)
* [OwnBoxForAndroid](https://github.com/Own716/OwnBoxForAndroid) (Own716)
* [NextBox-Android](https://github.com/Efah-Dev/NextBox-Android) (Efah-Dev)
* [Xray-core](https://github.com/XTLS/Xray-core) (internal transport code)
* Squircle IDE (Apache-2.0, keyboard and menu components)
* stun (Cong Ding, Apache-2.0)
* [Shadowsocks](https://github.com/shadowsocks/shadowsocks-android) (Max Lv / Mygod)
* Google (Apache-2.0, icon assets)
* [Tabler Icons](https://github.com/tabler/tabler-icons) (MIT, line icons)

---

## License

Released under the [GPL-3.0](LICENSE) License.

Developed collaboratively by the author and AI.

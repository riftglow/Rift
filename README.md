<div align="center">

<img src="docs/banner.png?v=3" alt="Rift — sing-box Android 代理客户端" width="100%">

# 🌌 Rift

**好用、好看、防泄露的 Android 代理客户端**

Rift 是一款基于 sing-box 内核的 Android 代理客户端，从 NekoBoxForAndroid 分叉而来。支持 VLESS（REALITY、XHTTP）、Hysteria2、AnyTLS、WireGuard 等协议，带分应用代理、规则分流、故障切换与泄露检测。

An Android proxy client based on sing-box with VLESS REALITY, XHTTP and Hysteria2 support, forked from NekoBoxForAndroid.

[![Platform](https://img.shields.io/badge/Platform-Android%2010%2B-blue.svg)](https://developer.android.com)
[![Latest Release](https://img.shields.io/github/v/release/riftglow/Rift)](https://github.com/riftglow/Rift/releases)
[![sing-box](https://img.shields.io/badge/sing--box-1.15-orange.svg)](https://github.com/SagerNet/sing-box)
[![License](https://img.shields.io/badge/License-GPL--3.0-green.svg)](LICENSE)

</div>

---

## ✨ 为什么用 Rift

* **一键预设**：首次打开选「应用推荐预设」，常用国外应用走代理、其余与局域网直连、WebRTC STUN 拦截一次配好；之后新装的国内应用会自动归入直连名单，不用自己维护。想自己配也可以跳过。
* **分组自动选节点**：分组可设为自动选择最优（自动测速选最快）、自动故障切换（拨号失败自动换下一个节点重试一次）或负载均衡，主节点断了不用手动换。
* **服务分流**：21 个海外全家桶（Google、Meta、TikTok、Telegram、Discord 等）各一行，点一下把整个全家桶指到指定分组 / 节点 / 直连 / 拦截。
* **跟手**：按应用勾选是最省事的日常用法；订阅卡两行紧凑版；状态卡常驻，连接开关就在状态卡右侧，随时点测速。

| 首页 | 服务分流 |
| --- | --- |
| ![Rift 首页](docs/screenshots/home.png?v=2) | ![Rift 服务分流](docs/screenshots/service-routing.png?v=3) |

| 抽屉菜单 | 泄露检测 |
| --- | --- |
| ![Rift 抽屉菜单](docs/screenshots/drawer.png?v=3) | ![Rift 泄露检测](docs/screenshots/leak-check.png?v=4) |

---

## ✨ 核心特性

* **泄露检测**：DNS / WebRTC / IPv6 / 出口 IP 四张卡一页看清；每次连接后自动做一次 DNS 自检，通过不打扰、异常才通知。DoT（853 端口）默认强制走代理，系统流量不被直连名单带偏。
* **订阅管理**：支持自动或手动更新订阅，可用过滤正则在更新时自动排除不需要的节点；流量消耗与到期时间直观显示在订阅卡片上。
* **代理分流**：支持 规则 / 全局 / 直连 模式；支持按应用分流（分应用代理）；内置绕过中国大陆规则集（内置于包内，免去额外下载）；支持自定义直连、代理、屏蔽规则及广告拦截。
* **用量统计**：提供今日、本期（自定义结算日）、最近 30 天的流量统计，以及每个节点的详细流量消耗明细。
* **常驻通知**：通知栏实时显示当前网速、本次与今日流量，支持在通知栏直接切换分流模式，无需频繁打开 App。
* **自动备份**：支持 WebDAV 手动上传，或在配置修改 5 分钟后自动同步备份，默认保留最近 5 份；可设口令加密备份文件。
* **连接与日志**：支持实时查看每一条活跃连接，内核日志可在侧边抽屉菜单中随时调阅。
* **双模运行**：支持标准的 VPN 模式，或仅开启本地代理端口（不接管整机流量）。
* **快捷磁贴**：支持下拉菜单快捷开关，点一下连接，再点一下断开。
* **节点导入**：支持订阅链接复制、扫描二维码、剪贴板粘贴等多种便捷导入方式。

---

## 🛠 支持协议

* **原生支持**：VLESS（已完美接入 REALITY、XHTTP）、VMess、Trojan、Shadowsocks、SOCKS、HTTP、SSH、ShadowTLS、AnyTLS、Hysteria2、TUIC、Snell、MASQUE、Naive、Sudoku（含 v2 server-key）、WireGuard。
* **WireGuard**：以 endpoint 形态支持，可导入 .conf、Clash、sing-box 格式的节点。

---

## 🎯 我们的取舍（图什么）

* **我们的取舍：功能补齐，细节打磨到位！**
* 规则集内置于安装包，默认每天自动检查更新，变了才下载，下次连接生效；更新前会进行校验，并保留旧版以便随时回滚。手动更新仍在资源页。
* **真机实测**：VLESS、VMess、Shadowsocks、Trojan、SOCKS、HTTP、Hysteria2、AnyTLS、TUIC、Snell、Naive、MASQUE、ShadowTLS、WireGuard、Sudoku（含 v2）均经过真机实测（含 REALITY、XHTTP 与链式代理）；SSH 协议主要依赖框架与核心层支持，未做测试。

---

## 📥 下载

* 正式版在 [Releases](releases) 页面获取，具体变更请参考对应的 Release 说明。
* 预览版为测试构建，直接发给测试者，不在 Releases 页面保留。

---

## 🚀 快速上手

1. 首次打开选「应用推荐预设」，常用国外应用走代理、其余与局域网直连一次配好；想自己配也可以选「自己设置」跳过。
2. 点击右上角 **「+」**，通过订阅链接、二维码或剪贴板将节点导入。
3. 点击选中一个节点，点击 **「重测」** 检查当前延迟。
4. 点击状态卡右侧的圆形连接按钮建立连接（首次使用会请求 VPN 权限）。
5. **日常配置建议（未用预设时）**：
   * **国内直连**：将分流切至「规则」，并开启「绕过中国大陆」。
   * **部分代理**：若只想让特定应用走代理，请前往路由设置中按需勾选。

---

## ⚠️ 注意事项

部分机场的订阅链接存在几分钟极速失效的限制。若遇到订阅过期导致更新失败，属于机场侧限制，并非 Rift 的问题。

---

## 💬 反馈问题

Rift 还在打磨中，遇到 bug、连不上、界面别扭，或者有想要的功能，欢迎到 [GitHub Issues](https://github.com/riftglow/Rift/issues) 提一提——说清现象和复现步骤就行，导出的日志已自动隐藏敏感信息，可以放心附上。每一条反馈都会看。

---

## 🙏 鸣谢

感谢以下优秀开源项目，请同时尊重其许可证与原作者署名：

* [NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid) (MatsuriDayo)
* [sing-box](https://github.com/SagerNet/sing-box) (SagerNet)
* [OwnBoxForAndroid](https://github.com/Own716/OwnBoxForAndroid) (Own716)
* [NextBox-Android](https://github.com/Efah-Dev/NextBox-Android) (Efah-Dev)
* [Xray-core](https://github.com/XTLS/Xray-core)（内部传输代码）
* Squircle IDE（Apache-2.0，键盘与菜单组件）
* stun（Cong Ding，Apache-2.0）
* [Shadowsocks](https://github.com/shadowsocks/shadowsocks-android)（Max Lv / Mygod）
* Google（Apache-2.0，图标资源）
* [Tabler Icons](https://github.com/tabler/tabler-icons)（MIT，细线图标）

---

## 📄 许可证

本项目采用 [GPL-3.0](LICENSE) 许可证。

本软件由 AI 与作者人机合作完成。

<div align="center">

<img src="docs/banner.png?v=2" alt="Rift Banner" width="100%">

# 🌌 Rift

**一款按自己心意打造的代理软件！**

Rift 是一款基于 sing-box 内核的 Android 代理客户端，从 NekoBoxForAndroid 分叉而来。

An Android proxy client based on sing-box, forked from NekoBoxForAndroid.

[![Platform](https://img.shields.io/badge/Platform-Android%2010%2B-blue.svg)](https://developer.android.com)
[![Latest Release](https://img.shields.io/github/v/release/riftglow/Rift)](https://github.com/riftglow/Rift/releases)
[![sing-box](https://img.shields.io/badge/sing--box-1.15-orange.svg)](https://github.com/SagerNet/sing-box)
[![License](https://img.shields.io/badge/License-GPL--3.0-green.svg)](LICENSE)

</div>

---

## ✨ 为什么用 Rift

* **自动故障切换**：分组设置里选“自动故障切换”，主节点断了自动切到同组下一个活节点，不用手动换。
* **服务地图**：21 个海外全家桶（Google、Meta、TikTok、Telegram、Discord 等）各一行，点一下把整个全家桶指到指定分组 / 节点 / 直连 / 拦截。
* **跟手**：按应用勾选是最省事的日常用法；订阅卡两行紧凑版；状态卡常驻、迷你栏常驻，随时点测速。

| 首页 | 服务地图 |
| --- | --- |
| ![首页](docs/screenshots/home.png?v=2) | ![服务地图](docs/screenshots/service-map.png?v=2) |

| 实时连接 | 抽屉 |
| --- | --- |
| ![实时连接](docs/screenshots/live-connections.png?v=2) | ![抽屉](docs/screenshots/drawer.png?v=2) |

---

## ✨ 核心特性

* **订阅管理**：支持自动或手动更新订阅，流量消耗与到期时间直观显示在订阅卡片上。
* **灵活分流**：支持 规则 / 全局 / 直连 模式；支持按应用分流；内置绕过中国大陆规则集（内置于包内，免去额外下载）；支持自定义直连、代理、屏蔽规则及广告拦截。
* **用量统计**：提供今日、本期（自定义结算日）、最近 30 天的流量统计，以及每个节点的详细流量消耗明细。
* **常驻通知**：通知栏实时显示当前网速、本次与今日流量，支持在通知栏直接切换分流模式，无需频繁打开 App。
* **自动备份**：支持 WebDAV 手动上传，或在配置修改 5 分钟后自动同步备份，默认保留最近 5 份。
* **连接与日志**：支持实时查看每一条活跃连接，内核日志可在侧边抽屉菜单中随时调阅。
* **双模运行**：支持标准的 VPN 模式，或仅开启本地代理端口（不接管整机流量）。
* **快捷磁贴**：支持下拉菜单快捷开关，点一下连接，再点一下断开。
* **节点导入**：支持订阅链接复制、扫描二维码、剪贴板粘贴等多种便捷导入方式。

---

## 🛠 支持协议

* **原生支持**：VLESS（已完美接入 REALITY、XHTTP）、VMess、Trojan、Shadowsocks、SOCKS、HTTP、SSH、ShadowTLS、AnyTLS、Hysteria2、TUIC、Snell。
* **说明**：WireGuard 已在 sing-box 1.15 中移除，因此本项目不再包含。

---

## 🎯 我们的取舍（图什么）

* 功能补齐，做成自己喜欢的样子！
* 规则集内置于安装包，默认每天自动检查更新，变了才下载，下次连接生效；更新前会进行校验，并保留旧版以便随时回滚。手动更新仍在资源页。
* **真机实测**：VLESS + REALITY、Hysteria2、链式 XHTTP、AnyTLS 均经过真机实测；其余协议主要依赖框架与核心层支持，未逐一深度测试。

---

## 📥 下载

* 正式版在 [Releases](releases) 页面获取，具体变更请参考对应的 Release 说明。
* 预览版为测试构建，直接发给测试者，不在 Releases 页面保留。

---

## 🚀 快速上手

1. 点击右上角 **「+」**，通过订阅链接、二维码或剪贴板将节点导入。
2. 点击选中一个节点，点击 **「重测」** 检查当前延迟。
3. 点击底部中央的圆形按钮建立连接（首次使用会请求 VPN 权限）。
4. **日常配置建议**：
   * **国内直连**：将分流切至「规则」，并开启「绕过中国大陆」。
   * **部分代理**：若只想让特定应用走代理，请前往路由设置中按需勾选。

---

## ⚠️ 注意事项

部分机场的订阅链接存在几分钟极速失效的限制。若遇到订阅过期导致更新失败，属于机场侧限制，并非 Rift 的问题。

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

---

## 📄 许可证

本项目采用 [GPL-3.0](LICENSE) 许可证。

本软件由 AI 与作者人机合作完成。

<p align="center">
  <a href="https://github.com/riftglow/Rift">
    <img src="docs/banner.jpg" alt="Rift — 基于 sing-box 的 Android 代理客户端" width="100%" />
  </a>
</p>

<h1 align="center">Rift</h1>

<p align="center">
  <strong>好用、好看、防泄露的 Android 代理客户端</strong><br />
  基于 sing-box 内核，支持 VLESS（REALITY / XHTTP）、VMess、Trojan、Shadowsocks、SOCKS、HTTP、SSH、ShadowTLS、AnyTLS、Hysteria2、TUIC、Snell、MASQUE、Naive、Sudoku（含 v2 server-key）、WireGuard
</p>

<p align="center">
  <a href="https://developer.android.com"><img src="https://img.shields.io/badge/Platform-Android%205.0%2B-blue.svg" alt="Platform Android 5.0+" /></a>
  <a href="https://github.com/riftglow/Rift/releases"><img src="https://img.shields.io/github/v/release/riftglow/Rift" alt="Latest Release" /></a>
  <a href="https://github.com/SagerNet/sing-box"><img src="https://img.shields.io/badge/sing--box-1.15-orange.svg" alt="sing-box 1.15" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-green.svg" alt="License GPL-3.0" /></a>
</p>

<p align="center">
  <b>简体中文</b> · <a href="README_EN.md">English</a>
  <br />
  <a href="https://github.com/riftglow/Rift/releases">下载 APK</a> ·
  <a href="#核心特性">核心特性</a> ·
  <a href="#支持协议">支持协议</a> ·
  <a href="#下载与快速上手">快速上手</a> ·
  <a href="https://github.com/riftglow/Rift/issues">反馈问题</a>
</p>

---

**Rift** 是一款基于 [sing-box](https://github.com/SagerNet/sing-box) 内核的开源 Android 代理客户端，从 [NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid) 分叉而来。内置分应用代理、规则分流、自动故障切换与泄露检测，专注于把日常使用中的细节打磨到位。

## 为什么选 Rift

* **一键预设**：首次打开选择「应用推荐预设」，常用国外应用走代理、其余与局域网直连、WebRTC STUN 拦截一次配好；之后新装的国内应用自动归入直连名单，省去手动维护。想自行配置也可以跳过。
* **分组自动选节点**：分组可设为自动选择最优（测速选最快）、自动故障切换（拨号失败自动换下一个节点重试）或负载均衡，主节点断开时无需手动切换。
* **服务分流**：21 个海外常用服务全家桶（Google、Meta、TikTok、Telegram、Discord 等）各占一行，一键指定整个服务走特定分组、节点、直连或拦截。
* **跟手高效**：按应用勾选是最省心的日常用法；订阅卡片采用紧凑两行布局；状态卡常驻，连接开关就在右侧，随时点击测速。

|  |  |  |  |
| :---: | :---: | :---: | :---: |
| ![Rift Android 代理客户端首页](docs/screenshots/home.jpg) | ![Rift 服务分流设置](docs/screenshots/service-routing.jpg) | ![Rift 侧边抽屉菜单](docs/screenshots/drawer.jpg) | ![Rift DNS 与 WebRTC 泄露检测](docs/screenshots/leak-check.jpg) |

---

## 核心特性

* **泄露检测**：DNS / WebRTC / IPv6 / 出口 IP 四张卡片一页看清；每次连接后自动执行 DNS 自检，通过不打扰、异常才通知。DoT（853 端口）默认强制走代理，避免系统流量被直连名单带偏。
* **订阅管理**：支持自动或手动更新订阅，可在更新时通过过滤正则自动排除不需要的节点；流量消耗与到期时间直观展示在订阅卡片上。
* **代理分流**：支持规则 / 全局 / 直连模式与分应用代理；内置绕过中国大陆规则集（随包内置，免额外下载），支持自定义直连、代理、屏蔽及广告拦截规则。
* **用量统计**：提供今日、本期（可自定义结算日）、最近 30 天的流量统计，以及每个节点的详细消耗明细。
* **常驻通知与快捷磁贴**：通知栏实时显示当前网速、本次与今日流量，支持直接切换分流模式；下拉快捷磁贴一键连接 / 断开。
* **自动备份**：支持 WebDAV 手动上传，或在配置修改 5 分钟后自动同步备份（默认保留最近 5 份），支持口令加密。
* **连接与日志**：实时查看每一条活跃连接，内核日志可在侧边抽屉菜单随时调阅；设置页可跨分类搜索设置项，点结果直达并高亮。
* **双模运行与便捷导入**：支持标准 VPN 模式或仅开启本地代理端口（不接管整机流量）；支持订阅链接、扫描二维码、剪贴板粘贴快速导入节点。

---

## 支持协议

* **内置支持**：**VLESS**（REALITY / XHTTP） · **VMess** · **Trojan** · **Shadowsocks** · **SOCKS** · **HTTP** · **SSH** · **ShadowTLS** · **AnyTLS** · **Hysteria2** · **TUIC** · **Snell** · **MASQUE** · **Naive** · **Sudoku**（含 v2 server-key） · **WireGuard**
* **WireGuard**：以 endpoint 形态支持，可导入 `.conf`、Clash、sing-box 格式配置。

---

## 兼容说明

新协议的链接规范各家尚未统一，同一条链接在不同客户端上结果可能不同。导入或连接失败时，先确认客户端版本与链接口径，再判断是不是节点本身的问题。

* **Sudoku v2**：链接目前主要在 Rift 与新版 mihomo（v1.19.36 起）上可用；没有 v2 支持的旧客户端握手会被服务端拒绝。HTTP 伪装参数为 `httpmask_disable` / `httpmask_tls` / `httpmask_host`，v2 没有 v1 的 mode / path_root 模式。
* **MASQUE**：`masque://` 链接为 Rift 口径，只带账号密码、路径、版本、SNI 等基本字段。纯账号密码型节点可用链接导入与分享；账号型但带额外字段（protocol / headers / 隧道地址 / MTU / HTTP2 模式等）的节点，复制分享自动走 SN Link，导入用 SN Link 或整份 sing-box JSON。证书型节点（客户端证书 / 私钥 / 公钥固定）用整份 sing-box JSON、SN Link 导入，或在编辑页手动填写。路径形字段（`client_certificate_path` 等 `*_path`）不支持，证书与私钥须内嵌 PEM 内容。
* **Snell**：服务端 v5 的节点链接写 `version=4` 即可（v4/v5 TCP 线协议相同，v5 只多 QUIC Proxy 模式）；服务端 v6 选 6。
* **XHTTP**：Rift 的嫁接实现，链接参数与 3x-ui / Xray 口径对齐。

---

## 推荐的服务端搭建

自建节点时，推荐用 [proxy-menu](https://github.com/Bao-ccc/proxy-menu) 搭建服务端：菜单选装、参数口径与 Rift 实测对齐，生成的订阅链接导入 Rift 即可使用。这只是推荐的搭建方式，不是绑定——机场订阅、3x-ui 以及其它方式搭建的节点，Rift 照常支持。

---

## 设计取舍

* **功能补齐，细节打磨到位**。
* **内置规则集与安全更新**：规则集内置于安装包，默认每天自动检查更新，有变化才下载，下次连接生效；更新前会进行校验，并保留旧版以便随时回滚（手动更新入口仍在资源页）。
* **真机实测**：除 **SSH** 与 **Sudoku v1** 外，其余支持协议均已完成真机实测（含 REALITY、XHTTP、链式代理与 Sudoku v2）。

---

## 下载与快速上手

前往 [GitHub Releases](https://github.com/riftglow/Rift/releases) 获取最新正式版 APK（预览版为内部测试构建，不在此页保留）。

1. 首次打开选择「应用推荐预设」，一次配好常用分流与拦截规则（或选择「自己设置」跳过）。
2. 点击右上角 **「+」**，通过订阅链接、二维码或剪贴板导入节点。
3. 选中节点后点击 **「重测」** 检查当前延迟。
4. 点击状态卡右侧的圆形连接按钮建立连接（首次使用需授予 VPN 权限）。
5. **未用预设时的日常建议**：将分流切至「规则」并开启「绕过中国大陆」；如需仅代理特定应用，前往路由设置按需勾选。

> **注意事项**：部分机场的订阅链接存在极短时间失效的限制，若因此导致更新失败，属于服务端限制而非 Rift 问题。

---

## 反馈问题

Rift 仍在持续打磨中。遇到 bug、连不上、界面别扭或有功能建议，欢迎到 [GitHub Issues](https://github.com/riftglow/Rift/issues) 反馈，说明现象与复现步骤即可。导出的日志已自动隐藏敏感信息，可放心附上。

---

## 鸣谢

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

## 许可证

本项目采用 [GPL-3.0](LICENSE) 许可证开源。

本软件由 AI 与作者人机合作完成。

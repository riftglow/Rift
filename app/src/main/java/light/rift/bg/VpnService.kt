package light.rift.bg

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ProxyInfo
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import light.rift.*
import light.rift.database.DataStore
import light.rift.fmt.LOCALHOST
import light.rift.ktx.*
import light.rift.ui.VpnRequestActivity
import light.rift.utils.Subnet
import android.net.VpnService as BaseVpnService

class VpnService : BaseVpnService(),
    BaseService.Interface {

    companion object {

        const val PRIVATE_VLAN4_CLIENT = "172.19.0.1"
        const val PRIVATE_VLAN4_ROUTER = "172.19.0.2"
        const val FAKEDNS_VLAN4_CLIENT = "198.18.0.0"
        const val PRIVATE_VLAN6_CLIENT = "fdfe:dcba:9876::1"
        const val PRIVATE_VLAN6_ROUTER = "fdfe:dcba:9876::2"

    }

    var conn: ParcelFileDescriptor? = null

    private var metered = false

    override var upstreamInterfaceName: String? = null

    override suspend fun startProcesses() {
        DataStore.vpnService = this
        super.startProcesses() // launch proxy instance
    }

    override var wakeLock: PowerManager.WakeLock? = null

    @SuppressLint("WakelockTimeout")
    override fun acquireWakeLock() {
        wakeLock = RiftApp.power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rift:vpn")
            .apply { acquire() }
    }

    @Suppress("EXPERIMENTAL_API_USAGE")
    override fun killProcesses() {
        // M-2：ParcelFileDescriptor.close() 声明抛 IOException；抛错不能跳过
        // conn = null 与 super.killProcesses()，否则整个停止流程被截断。
        try {
            conn?.close()
        } catch (e: Exception) {
            Logs.w(e)
        }
        conn = null
        super.killProcesses()
    }

    override fun onBind(intent: Intent) = when (intent.action) {
        SERVICE_INTERFACE -> super<BaseVpnService>.onBind(intent)
        else -> super<BaseService.Interface>.onBind(intent)
    }

    override val data = BaseService.Data(this)
    override val tag = "RiftAppVpnService"
    override fun createNotification(profileName: String) =
        ServiceNotification(this, profileName, "service-vpn")

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (DataStore.serviceMode == Key.MODE_VPN) {
            if (prepare(this) != null) {
                startActivity(
                    Intent(
                        this, VpnRequestActivity::class.java
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } else return super<BaseService.Interface>.onStartCommand(intent, flags, startId)
        }
        stopRunner()
        return Service.START_NOT_STICKY
    }

    inner class NullConnectionException : NullPointerException(),
        BaseService.ExpectedException {
        override fun getLocalizedMessage() = getString(R.string.reboot_required)
    }

    fun startVpn(tunOptionsJson: String, tunPlatformOptionsJson: String): Int {
//        Logs.d(tunOptionsJson)
//        Logs.d(tunPlatformOptionsJson)
//        val tunOptions = JSONObject(tunOptionsJson)

        // address & route & MTU ...... use Rift GUI config
        val builder = Builder().setConfigureIntent(RiftApp.configureIntent(this))
            .setSession(getString(R.string.app_name))
            .setMtu(DataStore.mtu)
        val ipv6Mode = DataStore.ipv6Mode

        // address
        builder.addAddress(PRIVATE_VLAN4_CLIENT, 30)
        if (ipv6Mode != IPv6Mode.DISABLE) {
            builder.addAddress(PRIVATE_VLAN6_CLIENT, 126)
        }
        builder.addDnsServer(PRIVATE_VLAN4_ROUTER)

        // route
        // TUN 排除网段（2026-12-21 夜批①）：自定义配置常用项写的
        // route_exclude_address 核心只会透传给平台层，而这里路由
        // 是自己 addRoute 的、不读 tun options——不落实就是假设
        // 置。读同一份 globalCustomConfig 拿到排除清单，把基础
        // 路由减掉排除段再逐条 addRoute（TunExcludeRoutes，相减
        // 法全 API 版本同行为，excludeRoute 要 33+ 用不了）。
        // 路由器/FakeIP 两条保底路由不参与相减：排除段盖住它们
        // 时 DNS 与 FakeIP 仍进 TUN（更具体的路由优先），不因
        // 一条排除把解析打挂。解析失败只记日志按无排除走——
        // 坏配置核心那边会先拒，平台层不猜、不崩 VPN 启动。
        val tunExcludes = try {
            light.rift.fmt.CustomConfigItems.parse(DataStore.globalCustomConfig)
                ?.effectiveTunExcludeAddress() ?: emptyList()
        } catch (e: Exception) {
            Logs.w("TUN exclude parse failed, ignoring: ${e.readableMessage}")
            emptyList()
        }
        val baseRoutes = mutableListOf<String>()
        if (DataStore.bypassLan) {
            baseRoutes.addAll(resources.getStringArray(R.array.bypass_private_route))
            if (ipv6Mode != IPv6Mode.DISABLE) {
                // https://issuetracker.google.com/issues/149636790
                baseRoutes.add("2000::/3")
            }
        } else {
            baseRoutes.add("0.0.0.0/0")
            if (ipv6Mode != IPv6Mode.DISABLE) {
                baseRoutes.add("::/0")
            }
        }
        light.rift.fmt.TunExcludeRoutes.subtract(baseRoutes, tunExcludes).forEach { cidr ->
            val subnet = Subnet.fromString(cidr.toText())
            if (subnet != null) {
                builder.addRoute(subnet.address.hostAddress!!, subnet.prefixSize)
            } else {
                Logs.w("TUN route skipped, unparsable: ${cidr.toText()}")
            }
        }
        // 保底路由无条件加（270 审核）：原只在 bypassLan 时加，
        // 非 bypass 靠 /0 覆盖——但排除网段相减能把 /0 里的
        // 路由器/FakeIP 段切掉，DNS 与 FakeIP 就不进 TUN 了。
        // 更具体的路由优先于相减结果；无排除时与 /0 重叠也无害。
        builder.addRoute(PRIVATE_VLAN4_ROUTER, 32)
        builder.addRoute(FAKEDNS_VLAN4_CLIENT, 15)
        if (ipv6Mode != IPv6Mode.DISABLE) {
            // 191 审计 C⑬：FakeIP v6 段 fc00::/18（ConfigBuilder
            // dns-fake inet6_range）不在 2000::/3 内，不补这条
            // AAAA 拿到的 Fake-IP 根本不进 TUN，与 v4 的
            // FAKEDNS_VLAN4_CLIENT/15 对称。
            builder.addRoute("fc00::", 18)
        }

        updateUnderlyingNetwork(builder)

        // app route
        val packageName = packageName
        val proxyApps = DataStore.proxyApps
        var bypass = DataStore.bypass
        val workaroundSYSTEM = false /* DataStore.tunImplementation == TunImplementation.SYSTEM */
        // 2026-11-07：openTun 可能在服务关闭期间被触发，此时 data.proxy
        // 已被 stopRunner 置 null；原来 data.proxy!! 会 NPE。为空时抛
        // NullConnectionException（本文件已有的“tun 不可用”信号，与
        // establish() == null 同一路），不启动 VPN。
        val proxy = data.proxy ?: throw NullConnectionException()
        // FakeTCP 根 UID 绕过已随 Hysteria v1 删除（2026-11-16），该检查恒假。
        val needBypassRootUid = workaroundSYSTEM

        if (proxyApps || needBypassRootUid) {
            val individual = mutableSetOf<String>()
            val allApps by lazy {
                packageManager.getInstalledPackages(PackageManager.GET_PERMISSIONS).filter {
                    when (it.packageName) {
                        packageName -> false
                        "android" -> true
                        else -> it.requestedPermissions?.contains(Manifest.permission.INTERNET) == true
                    }
                }.map {
                    it.packageName
                }
            }
            if (proxyApps) {
                individual.addAll(DataStore.individual.split('\n').filter { it.isNotBlank() })
                if (bypass && needBypassRootUid) {
                    val individualNew = allApps.toMutableList()
                    individualNew.removeAll(individual)
                    individual.clear()
                    individual.addAll(individualNew)
                    bypass = false
                }
            } else {
                individual.addAll(allApps)
                bypass = false
            }

            val added = mutableListOf<String>()

            individual.apply {
                // Allow Matsuri itself using VPN.
                remove(packageName)
                if (!bypass) add(packageName)
                // 180 系统流量保护：存量绕过名单里可能已有 android（旧预设补集
                // 自动划入），建 VPN 时兜底剔除，系统包流量回 TUN 受路由管辖。
                // 188：VPN 按 uid 生效，android 与大量系统包同 uid 1000，只剔
                // 字面 android 挡不住同胞包——任一同胞包进绕过名单，uid 1000
                // 整体绕 TUN。按 uid 全剔。
                if (DataStore.systemTrafficProtection) {
                    val systemPackages = packageManager
                        .getInstalledPackages(0)
                        .filter { it.applicationInfo?.uid == Process.SYSTEM_UID }
                        .map { it.packageName }
                    if (bypass) {
                        removeAll(systemPackages.toSet())
                        remove("android")
                    } else {
                        // 188：允许模式下保护开关此前是静默无-op——系统包
                        // 不在允许名单就直连。保护开启时自动纳入 TUN，
                        // 与绕过模式剔除同语义（系统流量受路由管辖）。
                        addAll(systemPackages)
                        add("android")
                    }
                }
            }.forEach {
                try {
                    if (bypass) {
                        builder.addDisallowedApplication(it)
                    } else {
                        builder.addAllowedApplication(it)
                    }
                    added.add(it)
                } catch (ex: PackageManager.NameNotFoundException) {
                    Logs.w(ex)
                }
            }

            if (bypass) {
                Logs.d("Add bypass: ${added.joinToString(", ")}")
            } else {
                Logs.d("Add allow: ${added.joinToString(", ")}")
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && DataStore.appendHttpProxy) {
            builder.setHttpProxy(ProxyInfo.buildDirectProxy(LOCALHOST, DataStore.mixedPort))
        }

        metered = DataStore.meteredNetwork
        if (Build.VERSION.SDK_INT >= 29) builder.setMetered(metered)
        conn = builder.establish() ?: throw NullConnectionException()

        return conn!!.fd
    }

    fun updateUnderlyingNetwork(builder: Builder? = null) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            RiftApp.underlyingNetwork?.let {
                builder?.setUnderlyingNetworks(arrayOf(RiftApp.underlyingNetwork))
                    ?: setUnderlyingNetworks(arrayOf(RiftApp.underlyingNetwork))
            }
        }
    }

    override fun onRevoke() = stopRunner()

    override fun onDestroy() {
        DataStore.vpnService = null
        super.onDestroy()
        data.binder.close()
    }
}
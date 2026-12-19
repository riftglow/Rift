package light.rift.group

import light.rift.*
import light.rift.bg.SubscriptionPipeline
import light.rift.database.DataStore
import light.rift.database.GroupManager
import light.rift.database.ProxyGroup
import light.rift.database.SubscriptionBean
import light.rift.database.SubscriptionExtras
import light.rift.fmt.AbstractBean
import light.rift.fmt.http.HttpBean
import light.rift.fmt.hysteria.HysteriaBean
import light.rift.fmt.trojan.TrojanBean
import light.rift.fmt.v2ray.StandardV2RayBean
import light.rift.fmt.v2ray.isTLS
import light.rift.ktx.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.*
import java.util.concurrent.atomic.AtomicInteger

@Suppress("EXPERIMENTAL_API_USAGE")
abstract class GroupUpdater {

    /** 返回核心是否拒绝更新后的配置（235，见 RawUpdater 校验）。 */
    abstract suspend fun doUpdate(
        proxyGroup: ProxyGroup,
        subscription: SubscriptionBean,
        userInterface: GroupManager.Interface?,
        byUser: Boolean
    ): Boolean

    data class Progress(
        var max: Int
    ) {
        var progress by AtomicInteger()
    }

    protected suspend fun forceResolve(
        profiles: List<AbstractBean>, groupId: Long?
    ) {
        val ipv6Mode = DataStore.ipv6Mode
        val progress = Progress(profiles.size)
        if (groupId != null) {
            GroupUpdater.progress[groupId] = progress
            GroupManager.postReload(groupId)
        }
        val ipv6First = ipv6Mode >= IPv6Mode.PREFER

        // S-B5: resolve inside this update's coroutine scope (not
        // GlobalScope), at most 5 concurrent lookups, each with its
        // own 10s deadline — a hung DNS server can no longer stall
        // the update forever, and cancelling the update cancels the
        // lookups with it. (A blocking getAllByName may keep its IO
        // thread busy past the deadline; the coroutine itself no
        // longer waits for it.)
        val semaphore = Semaphore(5)
        coroutineScope {
            for (profile in profiles) {
                if (profile.serverAddress.isIpAddress()) continue

                launch {
                    semaphore.withPermit {
                        try {
                            val results = withTimeoutOrNull(10_000) {
                                withContext(Dispatchers.IO) {
                                    if (
                                        RiftApp.underlyingNetwork != null &&
                                        DataStore.enableFakeDns &&
                                        DataStore.serviceState.started &&
                                        DataStore.serviceMode == Key.MODE_VPN
                                    ) {
                                        // FakeDNS
                                        RiftApp.underlyingNetwork!!
                                            .getAllByName(profile.serverAddress)
                                            .filterNotNull()
                                    } else {
                                        // System DNS is enough (when VPN connected, it uses v2ray-core)
                                        InetAddress.getAllByName(profile.serverAddress).filterNotNull()
                                    }
                                }
                            } ?: error("DNS lookup timed out")
                            if (results.isEmpty()) error("empty response")
                            rewriteAddress(profile, results, ipv6First)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // 只记节点名，不记服务器地址：这里 serverAddress 一定是
                            // 域名（IP 在上面就跳过了），域名进日志脱敏拦不住。
                            Logs.d("Lookup ${profile.displayName()} failed: ${e.readableMessage}", e)
                        }
                        if (groupId != null) {
                            progress.progress++
                            GroupManager.postReload(groupId)
                        }
                    }
                }
            }
        }
    }

    protected fun rewriteAddress(
        bean: AbstractBean, addresses: List<InetAddress>, ipv6First: Boolean
    ) {
        // I18：与 OwnBox 同函数一致的排序键（旧键 `(it is Inet4Address) xor
        // ipv6First` 在两种模式下都取反了族系）。
        val address = addresses.sortedBy { if (ipv6First) (it !is Inet6Address) else (it !is Inet4Address) }[0].hostAddress

        with(bean) {
            when (this) {
                is HttpBean -> {
                    if (isTLS() && sni.isBlank()) sni = bean.serverAddress
                }
                is StandardV2RayBean -> {
                    when (security) {
                        "tls" -> if (sni.isBlank()) sni = bean.serverAddress
                    }
                }
                is TrojanBean -> {
                    if (sni.isBlank()) sni = bean.serverAddress
                }
                is HysteriaBean -> {
                    if (sni.isBlank()) sni = bean.serverAddress
                }
            }

            bean.serverAddress = address
        }
    }

    companion object {

        val updating = Collections.synchronizedSet<Long>(mutableSetOf())
        val progress = Collections.synchronizedMap<Long, Progress>(mutableMapOf())

        fun startUpdate(proxyGroup: ProxyGroup, byUser: Boolean) {
            runOnDefaultDispatcher {
                executeUpdate(proxyGroup, byUser)
            }
        }

        suspend fun executeUpdate(proxyGroup: ProxyGroup, byUser: Boolean): Boolean {
            return coroutineScope {
                // G35：重复更新直接返回，不再 cancel()——cancel 只标记取消，
                // 后续没有挂起点时（本地文件订阅 + 不开 forceResolve）会
                // 一路跑到写库，两个同组更新并发写；且旧 cancel 会让外层
                // catch 误清首个更新的 updating 标志。
                if (!updating.add(proxyGroup.id)) return@coroutineScope false
                try {
                    GroupManager.postReload(proxyGroup.id)

                    val subscription = proxyGroup.subscription
                    if (subscription == null) {
                        Logs.w("Group ${proxyGroup.id} has no subscription, skip update")
                        finishUpdate(proxyGroup)
                        return@coroutineScope false
                    }
                    val connected = DataStore.serviceState.connected
                    val userInterface = GroupManager.userInterface

                    // 201：镜像里有明文 http 也要警告——主链接挂了
                    // 会自动切过去，用户得先知道。
                    // M7：scheme 大小写不敏感，HTTP:// 同样是明文。
                    val hasPlaintextLink =
                        subscription.link?.startsWith("http://", ignoreCase = true) == true ||
                        SubscriptionExtras.mirrorLinks(proxyGroup.id)
                            .any { it.startsWith("http://", ignoreCase = true) }
                    if (byUser && (hasPlaintextLink || subscription.updateWhenConnectedOnly) && !connected) {
                        if (userInterface == null || !userInterface.confirm(app.getString(R.string.update_subscription_warning))) {
                            finishUpdate(proxyGroup)
                            cancel()
                            return@coroutineScope true
                        }
                    }

                    try {
                        // 235：doUpdate 内已做核心校验（拒绝原因并入
                        // notices 一次弹）；238 起只有坏配置真进当前
                        // 连接才停机+主屏明示并返回 true 跳过流水线，
                        // 非在用坏成员只提示，流水线照常（测速会把
                        // 它标失败、删无效可清掉它）。
                        val coreRejected = RawUpdater.doUpdate(
                            proxyGroup, subscription, userInterface, byUser
                        )
                        if (coreRejected) return@coroutineScope true
                        // A4 (-116)：订阅更新后流水线——测速 / 删无效 / 按延迟排。
                        // 三开关任一开着才跑；流水线内部兜底一切异常（取消除外），
                        // 绝不把这里的 true 翻成 false。304 未变时 doUpdate
                        // 照样正常返回，第一版接受 304 也跑一轮流水线。
                        if (DataStore.subscriptionPipelineAutoTest ||
                            DataStore.subscriptionPipelinePruneInvalid ||
                            DataStore.subscriptionPipelineSortByDelay
                        ) {
                            SubscriptionPipeline.runAfterUpdate(proxyGroup)
                        }
                        true
                    } catch (e: CancellationException) {
                        // N5：取消的更新不是失败——重抛，外层只清标志、
                        // 不弹“更新失败”。
                        throw e
                    } catch (e: Throwable) {
                        Logs.w(e)
                        userInterface?.onUpdateFailure(proxyGroup, e.readableMessage)
                        finishUpdate(proxyGroup)
                        false
                    }
                } catch (e: CancellationException) {
                    // N3/N5：取消（重复更新，或 postReload 在取消后
                    // 抛错）——清标志、不报失败。
                    finishUpdate(proxyGroup)
                    throw e
                } catch (e: Throwable) {
                    // N3：postReload / 更新前步骤抛错——清标志、不让
                    // updating 卡死。
                    Logs.w(e)
                    GroupManager.userInterface?.onUpdateFailure(proxyGroup, e.readableMessage)
                    finishUpdate(proxyGroup)
                    false
                }
            }
        }


        suspend fun finishUpdate(proxyGroup: ProxyGroup) {
            updating.remove(proxyGroup.id)
            progress.remove(proxyGroup.id)
            // G35：取消分支里 postUpdate 也要跑完（监听方刷新状态），
            // 用 NonCancellable 包住，取消不中途打断它。
            withContext(NonCancellable) {
                GroupManager.postUpdate(proxyGroup)
            }
        }

    }

}
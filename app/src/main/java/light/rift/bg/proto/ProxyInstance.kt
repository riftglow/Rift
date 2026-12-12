package light.rift.bg.proto

import light.rift.BuildConfig
import light.rift.bg.BaseService
import light.rift.bg.ServiceNotification
import light.rift.database.DataStore
import light.rift.database.ProxyEntity
import light.rift.database.RiftDatabase
import light.rift.ktx.Logs
import light.rift.ktx.runOnDefaultDispatcher
import kotlinx.coroutines.runBlocking
import light.rift.core.utils.JavaUtil

/**
 * The core instance behind a running profile: builds the config, starts
 * the sing-box core, and owns the [TrafficLooper] that samples its traffic
 * while it runs.
 */
class ProxyInstance(
    profile: ProxyEntity,
    var service: BaseService.Interface? = null,
) : BoxInstance(profile) {

    /** False for throwaway instances built only to preview a config. */
    var notTmp = true

    /** Selector group the built config landed in, for the UI to highlight. */
    var lastSelectorGroupId = -1L

    /**
     * 全部组出站模式（建配置时快照）。191 C⑭：reload 的 selector
     * 快捷路径只比 selectorGroupId，isSelector 分组改模式后 groupId
     * 不变，快捷路径会只切节点、模式静默不生效；规则引用的非主分组
     * 改模式同理。canReloadSelector 还须比这个快照，任一组模式变了
     * 走全量重建。
     */
    var lastGroupOutboundModes: Map<Long, String> = emptyMap()

    /** Title shown in the foreground notification. */
    var displayProfileName = ServiceNotification.genTitle(profile)

    /** Traffic sampler, alive only while the core runs. */
    var looper: TrafficLooper? = null

    override fun buildConfig() {
        super.buildConfig()
        lastSelectorGroupId = super.config.selectorGroupId
        lastGroupOutboundModes = RiftDatabase.groupDao.allGroups()
            .associate { it.id to DataStore.groupOutboundMode(it.id) }
        if (notTmp) {
            Logs.d(config.config)
            if (BuildConfig.DEBUG) {
                Logs.d(JavaUtil.gson.toJson(config.trafficMap))
            }
        }
    }

    /** Build the config without logging it — only for temporary instances. */
    fun buildConfigTmp() {
        notTmp = false
        buildConfig()
    }

    override suspend fun loadConfig() {
        super.loadConfig()
    }

    override fun launch() {
        box.setAsMain()
        super.launch() // start box
        runOnDefaultDispatcher {
            looper = service?.let { TrafficLooper(it.data, this) }
            looper?.start()
        }
    }

    override fun close() {
        super.close()
        runBlocking {
            looper?.stop()
            looper = null
        }
    }

}

package light.rift.ui.profile

import android.annotation.SuppressLint
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.Parcelable
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.component1
import androidx.activity.result.component2
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.LayoutRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceDataStore
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceViewHolder
import androidx.preference.SwitchPreference
import light.rift.core.ui.Empty
import light.rift.core.ui.RowAnchor
import light.rift.core.ui.AlertDialogFragment
import light.rift.*
import light.rift.core.proxy.anytls.AnyTLSBean
import light.rift.database.DataStore
import light.rift.database.GroupManager
import light.rift.database.ProfileManager
import light.rift.database.ProxyEntity
import light.rift.database.RiftDatabase
import light.rift.database.preference.OnPreferenceDataStoreChangeListener
import light.rift.fmt.AbstractBean
import light.rift.fmt.KryoConverters
import light.rift.fmt.toUniversalLink
import light.rift.fmt.hysteria.HysteriaBean
import light.rift.fmt.shadowsocks.ShadowsocksBean
import light.rift.ktx.*
import light.rift.ui.GenerationGuard
import light.rift.ui.GlassMenuItem
import light.rift.ui.RuleTransferDialog
import light.rift.ui.GlassMenuSection
import light.rift.ui.groupProfilesForPicker
import light.rift.ui.showGlassGroupedProfileMenu
import light.rift.ui.showGlassMenu
import light.rift.ui.SettingsCardItemDecoration
import light.rift.ui.ThemedActivity
import light.rift.widget.ListListener
import light.rift.widget.QRCodeDialog
import kotlinx.coroutines.CancellationException
import kotlinx.parcelize.Parcelize
import kotlin.properties.Delegates

/**
 * 「更多操作」里选完直接 finish 的前置代理点击守卫纯逻辑：
 * 页面数据未就绪先明示稍候（链页加载中），有未保存改动先弹
 * 未保存提示（保存退出/放弃退出/取消留页，与顶栏 ✕ 同口径），
 * 都不静默丢编辑；两者皆无才打开选择弹窗。
 */
internal object MoreActionGate {
    enum class Decision { NOT_READY, UNSAVED, PROCEED }

    fun decide(ready: Boolean, dirty: Boolean): Decision = when {
        !ready -> Decision.NOT_READY
        dirty -> Decision.UNSAVED
        else -> Decision.PROCEED
    }
}

/**
 * 「移动分组」入口显隐（335 复审恢复）：334 收三项时连带删了它，
 * 普通组节点没法换组、订阅组手动节点被困在订阅组。平时不占位，
 * 只有可移时才在更多操作里多一行：普通组节点照旧可移；订阅组
 * 里只有手动节点（manualProfile_ 标记）可移出到普通组——订阅
 * 自己的节点移走后下次更新会被重新拉回来一份、原组那份还可能
 * 被清理对不上，不放行。目标只列普通组，故须至少有一个非当前
 * 组的普通组可落（未分组种子组也算）。
 */
internal fun canMoveProfile(editingId: Long, groupId: Long): Boolean {
    if (editingId == 0L) return false
    val source = RiftDatabase.groupDao.getById(groupId) ?: return false
    val sourceOk = source.type == GroupType.BASIC ||
        (source.type == GroupType.SUBSCRIPTION &&
            DataStore.isManualProfile(editingId))
    if (!sourceOk) return false
    return RiftDatabase.groupDao.allGroups().any {
        it.type == GroupType.BASIC && it.id != groupId
    }
}

/**
 * 「更多操作」动作行：弱引用记住最后绑定的行 view，前置代理
 * 分组弹窗锚到这一行（同服务分流锚胶囊）；行被回收/离开窗口
 * 时 attachedRow 返回 null，调用方退到工具栏锚点。
 */
private class AnchoredActionPreference(context: Context) : Preference(context) {
    val anchor = RowAnchor()

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        anchor.bind(holder.itemView)
    }
}

@Suppress("UNCHECKED_CAST")
abstract class ProfileSettingsActivity<T : AbstractBean>(
    @LayoutRes resId: Int = R.layout.layout_config_settings,
) : ThemedActivity(resId), OnPreferenceDataStoreChangeListener {

    class UnsavedChangesDialogFragment : AlertDialogFragment<Empty, Empty>() {
        override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
            setTitle(R.string.unsaved_changes_prompt)
            setPositiveButton(R.string.yes) { _, _ ->
                runOnDefaultDispatcher {
                    (requireActivity() as ProfileSettingsActivity<*>).saveAndExit()
                }
            }
            setNegativeButton(R.string.no) { _, _ ->
                requireActivity().finish()
            }
            setNeutralButton(android.R.string.cancel, null)
        }
    }

    @Parcelize
    data class ProfileIdArg(val profileId: Long, val groupId: Long) : Parcelable
    class DeleteConfirmationDialogFragment : AlertDialogFragment<ProfileIdArg, Empty>() {
        override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
            setTitle(R.string.delete_confirm_prompt)
            setPositiveButton(R.string.yes) { _, _ ->
                // -115 A9：编辑页删除没有 undo。确认前先查规则：有规则先弹
                // 转移窗，确认目标后先改规则、再删节点（deleteProfile 的悬空
                // 计数就不含已转移的规则）；没规则走老路。确定按钮一点本框
                // 就关，后续回调里 fragment 已 detach，先把 activity 存下来。
                val activity = requireActivity()
                runOnDefaultDispatcher {
                    val rules = ProfileManager.rulesReferencingProfiles(listOf(arg.profileId))
                    onMainDispatcher {
                        if (rules.isEmpty()) {
                            runOnDefaultDispatcher {
                                ProfileManager.deleteProfile(arg.groupId, arg.profileId)
                            }
                            activity.finish()
                        } else {
                            RuleTransferDialog.show(
                                activity, rules, setOf(arg.profileId)
                            ) { target ->
                                runOnDefaultDispatcher {
                                    ProfileManager.retargetRules(arg.profileId, target)
                                    ProfileManager.deleteProfile(arg.groupId, arg.profileId)
                                }
                                activity.finish()
                            }
                        }
                    }
                }
            }
            setNegativeButton(R.string.no, null)
        }
    }

    companion object {
        const val EXTRA_PROFILE_ID = "id"
        const val EXTRA_IS_SUBSCRIPTION = "sub"
    }

    abstract fun createEntity(): T
    abstract fun T.init()
    abstract fun T.serialize()

    // 节点编辑卡片模板（2026-12-21）：圆角卡片分组、顶栏只留 ✕+✓、
    // 删除挪底部、原 ⋮ 功能迁入「更多操作」卡。
    open val useCardTemplate: Boolean = true

    // 链设置图形化（2026-12-21）：「更多操作」卡与节点编辑页同口径
    // 追加进 Preference 区（链页在名称卡下方）；删除卡链页不在
    // Preference 区追加——删除按钮在链页自定义区最底部，由链页自己放。
    open val appendTemplateActions: Boolean = true
    open val appendTemplateDelete: Boolean = true

    // 「更多操作」死项显隐（2026-12-21 复核）：链页剪贴板解析无
    // ChainBean 分支、链不生成出站，粘贴套用与自定义出站 JSON 在
    // 链页永不生效，隐藏。节点页默认全显。
    open val showPasteAction: Boolean = true
    open val showCustomOutboundAction: Boolean = true

    // 前置代理选完直接 finish 的就绪守卫：节点页无异步
    // 加载阶段（更多操作卡在 init 后才挂载），默认就绪；链页数据
    // 未加载完返回 false 并明示稍候，不让选择绕过加载状态。
    open fun finishActionsReady(): Boolean = true
    open fun onFinishActionsNotReady() = Unit

    val proxyEntity by lazy { RiftDatabase.proxyDao.getById(DataStore.editingId) }
    protected var isSubscription by Delegates.notNull<Boolean>()

    // 异步加载守卫：实体 init 完成、表单 fragment 挂载前 loaded=false，
    // ✓/✕/返回一律拦截明示稍候——此前 ✓ 转发 child 强转 null 崩溃，
    // ✕/返回读到上一页残留 dirty 误弹未保存、点是还会把上一页缓存
    // serialize 进当前节点（与 ChainSettingsActivity 守卫同法；链页
    // 节点列表的 dataLoaded 是另一层，✓ 仍由链页先拦）。
    private var loaded = false

    private fun showNotLoadedToast() {
        Toast.makeText(this, R.string.chain_loading_wait, Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.profile_config)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.ic_navigation_close)
        }

        // 加载途中旋转时系统无表单 fragment 可恢复，须重走 init，
        // 否则 loaded=true 后点 ✓ 转发不存在的 child 崩溃。
        if (savedInstanceState == null ||
            supportFragmentManager.findFragmentById(R.id.settings) == null
        ) {
            // 先清上一页残留 dirty 并置未加载，异步 init 完成前
            // ✓/✕/返回都拦下（见 loaded 注释）。
            DataStore.dirty = false
            loaded = false
            val editingId = intent.getLongExtra(EXTRA_PROFILE_ID, 0L)
            isSubscription = intent.getBooleanExtra(EXTRA_IS_SUBSCRIPTION, false)
            DataStore.editingId = editingId
            runOnDefaultDispatcher {
                if (editingId == 0L) {
                    DataStore.editingGroup = DataStore.selectedGroupForImport()
                    createEntity().applyDefaultValues().init()
                } else {
                    val entity = proxyEntity
                    if (entity == null) {
                        onMainDispatcher {
                            finish()
                        }
                        return@runOnDefaultDispatcher
                    }
                    DataStore.editingGroup = entity.groupId
                    (entity.requireBean() as T).init()
                }

                onMainDispatcher {
                    attachPreferenceFragment()
                }
            }


        } else {
            // 旋转重建：表单 fragment 由系统恢复，视为已加载，
            // 不拦 ✓/✕/返回；dirty 不重置，保留旋转前状态。
            loaded = true
        }

    }

    private fun attachPreferenceFragment() {
        supportFragmentManager.beginTransaction()
            .replace(R.id.settings, MyPreferenceFragmentCompat())
            .commit()
        // 同步执行挂载再置 loaded：commit 只是排队，loaded 先置位的话
        // 事务执行前点 ✓ 仍会转发到不存在的 child 崩溃。粘贴套用
        // 重挂表单走同一路，loaded 本就为 true，不受影响。
        supportFragmentManager.executePendingTransactions()
        loaded = true
    }

    open suspend fun saveAndExit() {

        // 未加载完不保存：缓存里还是上一页的值，serialize 会写进当前节点。
        if (!loaded) {
            onMainDispatcher { showNotLoadedToast() }
            return
        }

        val editingId = DataStore.editingId
        if (editingId == 0L) {
            val editingGroup = DataStore.editingGroup
            val bean = createEntity().apply { serialize() }
            // 保存前校验（与导入同一把尺子 validateBean）：
            // 以前编辑页不校验，ShadowTLS 开了但伪装 host 空
            // 时 shadowTlsActive 为假、保存后静默按普通 SS
            // 直连，v2/v3 密码空保存后核心起不来，都不提示。
            // 校验不过明示原因、不保存、不退出，改好再存。
            val reason = validateForSave(bean)
            if (reason != null) {
                showSaveRejected(reason)
                return
            }
            ProfileManager.createProfile(editingGroup, bean)
        } else {
            val entity = proxyEntity
            if (entity == null) {
                finish()
                return
            }
            // 保存前快照断言：serialize() 只应改 UI 绑定字段。未绑定字段
            // （如 Hysteria 的 hopIntervalMax/bbrProfile、AnyTLS 的
            // echConfig/会话复用）若被改动，说明某处误写——拦下保存、
            // 把内存 bean 恢复到快照，只记日志，不静默覆盖。
            val bean = entity.requireBean()
            val snapshot = bean.clone()
            (bean as T).serialize()
            val lost = unboundFieldsChanged(snapshot, bean)
            if (lost.isNotEmpty()) {
                Logs.e(
                    "saveAndExit: refusing to save ${bean.javaClass.simpleName} " +
                            "id=$editingId, serialize() changed unbound fields: $lost"
                )
                KryoConverters.deserialize(bean, KryoConverters.serialize(snapshot))
                return
            }
            // 同新建路：校验不过恢复内存 bean 到快照（表单
            // 值在 DataStore 缓存里，改好再存会重新 serialize），
            // 明示原因、不写库、不停服务、不退出。
            val reason = validateForSave(bean)
            if (reason != null) {
                KryoConverters.deserialize(bean, KryoConverters.serialize(snapshot))
                showSaveRejected(reason)
                return
            }
            if (entity.id == DataStore.selectedProxy) {
                RiftApp.stopService()
            }
            ProfileManager.updateProfile(entity)
        }
        finish()

    }

    /**
     * 保存校验：导入的 validateBean 全量跑（ShadowTLS 合成层
     * host 必填、v2/v3 密码必填、版本/指纹白名单都在里面，
     * 独立 ShadowTLS 节点同理），外加一条 validateBean 没
     * 管的并存冲突——SS 的 ShadowTLS 开关与 plugin 串同时
     * 有值时两层谁生效含糊（plugin 是 SIP003 形、安卓无
     * 二进制可跑），不静默丢任一层、也不静默直连，拦下
     * 让用户关掉其中一个再存。返回 null = 可保存。
     */
    private fun validateForSave(bean: AbstractBean): String? {
        if (bean is ShadowsocksBean && bean.shadowTlsEnabled &&
            bean.plugin.isNotBlank()
        ) {
            return "ShadowTLS 与 plugin 不能同时设置，请关掉其中一个"
        }
        return validateBean(bean)
    }

    /** 校验不过明示：saveAndExit 在后台线程被调，Toast 回主线程。 */
    private suspend fun showSaveRejected(reason: String) {
        Logs.w("saveAndExit: refusing to save, $reason")
        onMainDispatcher {
            Toast.makeText(
                this@ProfileSettingsActivity, "未保存：$reason", Toast.LENGTH_LONG
            ).show()
        }
    }

    // serialize() 只应改 UI 绑定字段。返回被改动的未绑定字段名；
    // 未覆盖的 Bean 类型返回空（其未绑定字段尚未逐项核对）。
    private fun unboundFieldsChanged(before: AbstractBean, after: AbstractBean): List<String> {
        return when {
            before is HysteriaBean && after is HysteriaBean -> buildList {
                // 已绑定（HysteriaSettingsActivity init/serialize 双向映射）：
                // name/protocolVersion/protocol/serverAddress/serverPorts/hopPorts/
                // obfuscation/authPayload/sni/caText/certificateSha256/allowInsecure/
                // uploadMbps/downloadMbps/hopInterval —— 不断言。
                if (before.hopIntervalMax != after.hopIntervalMax) add("hopIntervalMax")
                if (before.bbrProfile != after.bbrProfile) add("bbrProfile")
                if (before.disableChromeParrot != after.disableChromeParrot) add("disableChromeParrot")
                if (before.brutalDebug != after.brutalDebug) add("brutalDebug")
                if (before.streamReceiveWindow != after.streamReceiveWindow) add("streamReceiveWindow")
                if (before.connectionReceiveWindow != after.connectionReceiveWindow) add("connectionReceiveWindow")
                if (before.disableMtuDiscovery != after.disableMtuDiscovery) add("disableMtuDiscovery")
                if (before.authPayloadType != after.authPayloadType) add("authPayloadType")
                if (before.alpn != after.alpn) add("alpn")
            }
            before is AnyTLSBean && after is AnyTLSBean -> buildList {
                // 已绑定（AnyTLSSettingsActivity pbm）：name/serverAddress/serverPort/
                // password/sni/alpn/certificates/clientCertificate/clientKey/
                // allowInsecure/utlsFingerprint —— 不断言。
                if (before.echConfig != after.echConfig) add("echConfig")
                if (before.idleSessionCheckInterval != after.idleSessionCheckInterval) add("idleSessionCheckInterval")
                if (before.idleSessionTimeout != after.idleSessionTimeout) add("idleSessionTimeout")
                if (before.minIdleSession != after.minIdleSession) add("minIdleSession")
            }
            else -> emptyList()
        }
    }

    val child by lazy { supportFragmentManager.findFragmentById(R.id.settings) as MyPreferenceFragmentCompat }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        if (useCardTemplate) {
            // 顶栏只留保存 ✓；删除在页面底部，⋮ 功能在「更多操作」卡。
            menuInflater.inflate(R.menu.node_config_menu, menu)
            return true
        }
        menuInflater.inflate(R.menu.profile_config_menu, menu)
        // shared menu items（死项显隐与更多操作卡同口径，链页隐藏两项）
        menu.findItem(R.id.action_custom_outbound_json)?.isVisible = showCustomOutboundAction
        // 粘贴套用只对已有节点：新建节点页没有可套用的实体，新建走列表页剪贴板导入。
        menu.findItem(R.id.action_paste_link)?.isVisible =
            DataStore.editingId != 0L && showPasteAction
        // 前置代理只对已有节点：新建节点页没有可设前置的实体。
        menu.findItem(R.id.action_front_proxy)?.isVisible = DataStore.editingId != 0L
        // 移动分组只在可移时出现（canMoveProfile 与更多操作卡同口径）。
        menu.findItem(R.id.action_move)?.isVisible =
            canMoveProfile(DataStore.editingId, DataStore.editingGroup)
        // 节点自定义配置入口已删；存量非空时才露一行供查看/清空，
        // 否则已设的值仍在合并生效却无处可清（335 复审）。
        menu.findItem(R.id.action_custom_config_json)?.isVisible =
            proxyEntity?.requireBean()?.customConfigJson?.isNotBlank() == true
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        // ✓ 在表单挂载前也可见：未加载完先拦下明示，不走 child 转发
        // （fragment 还不在时转发强转 null 崩溃）。链页 ✓ 由其
        // dataLoaded 守卫先拦，不会走到这里。
        if (item.itemId == R.id.action_apply && !loaded) {
            showNotLoadedToast()
            return true
        }
        if (item.itemId == R.id.action_paste_link) {
            pasteLinkToCurrent()
            return true
        }
        return child.onOptionsItemSelected(item)
    }

    // 编辑页粘贴（2026-12-02）：读剪贴板解析出节点，类型与当前页一致时
    // 套用到当前节点。只改内存 bean + DataStore 键，重新挂载表单刷新显示；
    // 未绑定字段按保存逻辑保留，不随粘贴丢。保存前快照断言照常守 serialize()。
    internal fun pasteLinkToCurrent() {
        val text = RiftApp.getClipboardText()
        if (text.isBlank()) {
            Toast.makeText(this, R.string.clipboard_empty, Toast.LENGTH_SHORT).show()
            return
        }
        runOnDefaultDispatcher {
            try {
                val parsed = parseProxies(text).profiles.firstOrNull()
                if (parsed == null) {
                    onMainDispatcher {
                        Toast.makeText(
                            this@ProfileSettingsActivity,
                            R.string.no_proxies_found_in_clipboard, Toast.LENGTH_SHORT
                        ).show()
                    }
                    return@runOnDefaultDispatcher
                }
                val entity = proxyEntity ?: return@runOnDefaultDispatcher
                val current = entity.requireBean()
                if (parsed::class != current::class) {
                    onMainDispatcher {
                        Toast.makeText(
                            this@ProfileSettingsActivity,
                            R.string.paste_type_mismatch, Toast.LENGTH_SHORT
                        ).show()
                    }
                    return@runOnDefaultDispatcher
                }
                onMainDispatcher {
                    // 整 bean 换内容（同实例原地反序列化），再经 init() 把值
                    // 推回 DataStore 键，重新挂载表单刷新显示。
                    KryoConverters.deserialize(current, KryoConverters.serialize(parsed))
                    (current as T).init()
                    attachPreferenceFragment()
                    // 新表单 onViewCreated 会把 dirty 清掉，先把挂起的事务
                    // 执行完再置位，否则粘贴改动丢了也不提示。
                    supportFragmentManager.executePendingTransactions()
                    DataStore.dirty = true
                }
            } catch (e: SubscriptionFoundException) {
                // 订阅链接不是节点，编辑页不处理，只提示。
                onMainDispatcher {
                    Toast.makeText(
                        this@ProfileSettingsActivity,
                        R.string.no_proxies_found_in_clipboard, Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (e: Exception) {
                Logs.w(e)
                onMainDispatcher {
                    Toast.makeText(this@ProfileSettingsActivity, e.readableMessage, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    override fun onBackPressed() {
        if (!loaded) {
            showNotLoadedToast()
        } else if (DataStore.dirty) {
            UnsavedChangesDialogFragment().apply { key() }
                .show(supportFragmentManager, null)
        } else {
            super.onBackPressed()
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        // 顶栏 ✕ 与系统返回同口径：未加载完先拦下明示稍候；
        // 有未保存改动先弹提示，不静默丢弃。
        if (!loaded) {
            showNotLoadedToast()
        } else if (DataStore.dirty) {
            UnsavedChangesDialogFragment().apply { key() }
                .show(supportFragmentManager, null)
        } else if (!super.onSupportNavigateUp()) finish()
        return true
    }

    override fun onDestroy() {
        DataStore.profileCacheStore.unregisterChangeListener(this)
        super.onDestroy()
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        if (key != Key.PROFILE_DIRTY) {
            DataStore.dirty = true
        }
    }

    abstract fun PreferenceFragmentCompat.createPreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    )

    open fun PreferenceFragmentCompat.viewCreated(view: View, savedInstanceState: Bundle?) {
    }

    open fun PreferenceFragmentCompat.displayPreferenceDialog(preference: Preference): Boolean {
        return false
    }

    class MyPreferenceFragmentCompat : PreferenceFragmentCompat() {

        companion object {
            private var pendingExportConfigHolder: String? = null
        }

        var activity: ProfileSettingsActivity<*>? = null

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            preferenceManager.preferenceDataStore = DataStore.profileCacheStore
            try {
                // activity 先赋值、卡片样式先套（2026-12-21 真机节点
                // 编辑整页老平铺）：此前 activity 在 apply 块返回后才
                // 赋值、样式排在追加卡之后，追加/创建任一步抛异常被
                // 下方 catch 吞掉后，样式与 onViewCreated 的卡片装饰
                // 一并跳过，整页退回原生平铺且无提示。现样式紧跟
                // createPreferences，追加卡各自隔离异常只记日志。
                activity = requireActivity() as ProfileSettingsActivity<*>
                activity!!.apply {
                    createPreferences(savedInstanceState, rootKey)
                    if (useCardTemplate) {
                        applyCardStyling()
                        if (appendTemplateActions) runCatching { appendMoreActions() }
                            .onFailure { Logs.e(it) }
                        // 导出卡是 SN/配置导出的唯一入口（360 起），
                        // 挂载失败不能静默消失，明示给用户。
                        if (appendTemplateActions) runCatching { appendExportCard() }
                            .onFailure {
                                Logs.e(it)
                                Toast.makeText(
                                    requireContext(), R.string.action_export_err,
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        if (appendTemplateDelete) runCatching { appendDeleteCard() }
                            .onFailure { Logs.e(it) }
                        // 追加卡的行也要套样式（更多操作/删除行）。
                        applyCardStyling()
                    }
                }
            } catch (e: Exception) {
                Toast.makeText(
                    RiftApp.application,
                    "Error on createPreferences, please try again.",
                    Toast.LENGTH_SHORT
                ).show()
                Logs.e(e)
            }
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)

            if (activity?.useCardTemplate == true) {
                // 卡片分组装饰（标题入卡）+ 关框架分隔线，与分组设置同法。
                listView.addItemDecoration(
                    SettingsCardItemDecoration(requireContext(), headerInsideCard = true)
                )
                setDivider(null)
                // 兜底复套行样式并刷新：onCreatePreferences 若有一步
                // 异常跳过样式，这里补上，不让整页退回原生平铺。
                applyCardStyling()
                listView.adapter?.notifyDataSetChanged()
            }

            ViewCompat.setOnApplyWindowInsetsListener(listView, ListListener)

            activity?.apply {
                viewCreated(view, savedInstanceState)
                // 只在首次挂载清 dirty：旋转重建（savedInstanceState 非空）
                // 不能清，否则未保存改动旋转后返回不弹提示、静默丢弃。
                if (savedInstanceState == null) DataStore.dirty = false
                DataStore.profileCacheStore.registerChangeListener(this)
            }
        }

        // 自定义 JSON 编辑结果按 key 读回当前 bean，不靠启动
        // 前存的回调 lambda：编辑页里旋转重建后 fragment 是
        // 新的、lambda 字段已丢，旧写法结果回来无人接收、
        // 改动静默丢失。ConfigEditActivity 保存时写 DataStore
        // 对应 key，取消时 key 仍是启动前种下的原值，读回
        // 应用等于没改，不误伤。
        val resultCallbackCustomOutbound = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { (_, _) ->
            applyCustomJsonResult(outbound = true)
        }

        // 存量节点自定义配置（入口已删、非空才露行）的编辑结果。
        val resultCallbackCustom = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { (_, _) ->
            applyCustomJsonResult(outbound = false)
        }

        private fun applyCustomJsonResult(outbound: Boolean) {
            val host = runCatching {
                requireActivity() as ProfileSettingsActivity<*>
            }.getOrNull() ?: activity ?: return
            val bean = host.proxyEntity?.requireBean() ?: return
            val value = if (outbound) {
                DataStore.serverCustomOutbound
            } else {
                DataStore.serverCustom
            }
            val changed = if (outbound) {
                (bean.customOutboundJson != value).also {
                    bean.customOutboundJson = value
                }
            } else {
                (bean.customConfigJson != value).also {
                    bean.customConfigJson = value
                }
            }
            if (changed) DataStore.dirty = true
        }

        @SuppressLint("CheckResult")
        override fun onOptionsItemSelected(item: MenuItem) = when (item.itemId) {
            R.id.action_delete -> {
                if (DataStore.editingId == 0L) {
                    requireActivity().finish()
                } else {
                    DeleteConfirmationDialogFragment().apply {
                        arg(
                            ProfileIdArg(
                                DataStore.editingId, DataStore.editingGroup
                            )
                        )
                        key()
                    }.show(parentFragmentManager, null)
                }
                true
            }

            R.id.action_apply -> {
                runOnDefaultDispatcher {
                    activity?.saveAndExit()
                }
                true
            }

            R.id.action_custom_outbound_json -> {
                editCustomJson(outbound = true)
                true
            }

            R.id.action_custom_config_json -> {
                editCustomJson(outbound = false)
                true
            }

            R.id.action_move -> {
                showMoveDialog(null)
                true
            }

            R.id.action_front_proxy -> {
                showFrontProxyDialog(null)
                true
            }

            else -> false
        }

        // 节点编辑卡片模板（2026-12-21）：原顶栏垃圾桶与 ⋮ 功能迁入页面。
        // 「更多操作」只剩三项直接显示（2026-12-25 定，不收起）：
        // 前置代理/从剪贴板粘贴/自定义出站 JSON，
        // 显隐条件与原菜单一致（新建节点无实体可套用/可设前置，
        // 整卡不出；链页粘贴与自定义出站是死项，只剩前置一项）。
        // 创建快捷方式已删（点了桌面不生成、要申请权限，用的人少）；
        // 节点页自定义配置入口已删（全局自定义配置在设置里，节点里
        // 再放一份易误改）；存量 customConfigJson 非空时才露一行供
        // 查看/清空，否则它仍合并生效却无处可清（335 复审）。
        // 移动分组同理只在可移时多一行，平时仍是三项。
        // 删除独立一卡在最底，新建节点隐藏，点击走原二次确认
        // （含规则转移）。链页复用更多操作卡、删除卡自放页面底部
        // （appendTemplateDelete=false）。
        private fun appendMoreActions() {
            val screen = preferenceScreen ?: return
            val existing = DataStore.editingId != 0L
            // 本 fragment 的 activity 字段在 apply 块返回后才赋值，
            // 显隐判定直接取宿主 Activity，不读 activity 字段。
            val host = requireActivity() as ProfileSettingsActivity<*>
            val actions = PreferenceCategory(requireContext()).apply {
                key = "moreActionsCategory"
                title = getString(R.string.more_actions)
            }
            // 329：分类先挂到 screen 再往里加行。游离的
            // PreferenceGroup.preferenceManager 为 null，
            // addPreference 取 getNextId 直接 NPE（真机日志证实，
            // 此前被 runCatching 吞掉、整卡不出）。行加完若
            // 一行都没有再摘掉，不留空卡。
            screen.addPreference(actions)
            var rowCount = 0
            fun actionRow(
                key: String,
                titleRes: Int,
                iconRes: Int,
                visible: Boolean,
                summary: String? = null,
                onClick: (AnchoredActionPreference) -> Unit,
            ) {
                if (!visible) return
                val row = AnchoredActionPreference(requireContext()).apply {
                    this.key = key
                    title = getString(titleRes)
                    this.summary = summary
                    setIcon(iconRes)
                    setOnPreferenceClickListener {
                        onClick(this)
                        true
                    }
                }
                actions.addPreference(row)
                rowCount++
            }
            // 前置行摘要显已选节点名，未选显「无」、目标已删显
            // 「节点已删除」——不点开也看得出当前链式怎么走。
            // 选完直接 finish 回列表，下次进页摘要自然是新值。
            val frontSummary = if (!existing) {
                null
            } else {
                val frontId = host.proxyEntity?.frontProxyId ?: 0L
                when {
                    frontId == 0L -> getString(R.string.front_proxy_none)
                    // 摘要读库失败只丢摘要，不拖垮整卡（appendMoreActions
                    // 外层 runCatching 会把整卡吞掉）。
                    else -> runCatching {
                        RiftDatabase.proxyDao.getById(frontId)?.displayName()
                    }.getOrNull()
                        ?: getString(R.string.route_profile_deleted)
                }
            }
            actionRow(
                "actionFrontProxy", R.string.front_proxy,
                R.drawable.ic_baseline_link_24, existing,
                summary = frontSummary,
            ) { row -> showFrontProxyDialog(row.anchor.attachedRow()) }
            actionRow(
                "actionPasteLink", R.string.paste_from_clipboard,
                R.drawable.ic_baseline_content_paste_24,
                existing && host.showPasteAction,
            ) { activity?.pasteLinkToCurrent() }
            actionRow(
                "actionCustomOutboundJson", R.string.custom_outbound_json,
                R.drawable.ic_baseline_swap_horiz_24,
                existing && host.showCustomOutboundAction,
            ) { editCustomJson(outbound = true) }
            // 显隐判定各自隔离（审核 C5，同 frontSummary 口径）：
            // canMoveProfile 读库/requireBean 解 bean 任一抛错只丢
            // 自己这一行，不拖垮后面行、也不让整卡被外层
            // runCatching 吞掉一半。
            actionRow(
                "actionMove", R.string.move,
                R.drawable.ic_baseline_rule_folder_24,
                runCatching {
                    canMoveProfile(DataStore.editingId, DataStore.editingGroup)
                }.onFailure { Logs.w(it) }.getOrDefault(false),
            ) { row -> showMoveDialog(row.anchor.attachedRow()) }
            actionRow(
                "actionCustomConfigJson", R.string.custom_config_json,
                R.drawable.ic_baseline_code_24,
                existing && runCatching {
                    host.proxyEntity?.requireBean()
                        ?.customConfigJson?.isNotBlank() == true
                }.onFailure { Logs.w(it) }.getOrDefault(false),
                summary = getString(R.string.backup_passphrase_is_set),
            ) { editCustomJson(outbound = false) }
            if (rowCount == 0) screen.removePreference(actions)
        }

        // 「导出」卡（2026-12-30 分享扁平化）：节点 ⋮ 只留一键复制
        // 标准链接与二维码直达，SN Link（复制/二维码）与配置导出
        // （剪贴板/文件）收进编辑页底部、删除卡上方。只给已有且有
        // 链接的节点：新建无实体、链式原分享入口本就不出，不新增
        // 链式 SN Link（成员 id 跨设备无意义）。导出读已存实体，
        // 有未保存改动先明示保存，不静默导出旧值。
        // 待写出的配置文本放 companion：不能走 DataStore.serverConfig
        // 中转（原分享菜单在列表页无此问题）——编辑页里写它会触发
        // dirty 监听误报未保存，自定义配置节点还会把导出全文写进
        // 自己的 config 字段。旋转重建 companion 不丢；进程被杀则
        // 文本丢失、明示失败，不写空文件冒充成功。
        private val exportConfigFile =
            registerForActivityResult(ActivityResultContracts.CreateDocument()) { data ->
                val text = pendingExportConfigHolder
                pendingExportConfigHolder = null
                if (data != null) {
                    if (text == null) {
                        Toast.makeText(
                            requireContext(), R.string.action_export_err,
                            Toast.LENGTH_SHORT,
                        ).show()
                        return@registerForActivityResult
                    }
                    runOnDefaultDispatcher {
                        try {
                            requireActivity().contentResolver.openOutputStream(data)!!
                                .bufferedWriter()
                                .use { it.write(text) }
                            onMainDispatcher {
                                Toast.makeText(
                                    requireContext(), R.string.action_export_msg,
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        } catch (e: Exception) {
                            Logs.w(e)
                            onMainDispatcher {
                                Toast.makeText(
                                    requireContext(), e.readableMessage,
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    }
                }
            }

        private fun appendExportCard() {
            val screen = preferenceScreen ?: return
            if (DataStore.editingId == 0L) return
            val host = requireActivity() as ProfileSettingsActivity<*>
            val entity = runCatching { host.proxyEntity }.getOrNull() ?: return
            if (!entity.haveLink()) return
            val category = PreferenceCategory(requireContext()).apply {
                key = "exportCategory"
                title = getString(R.string.action_export)
            }
            // 同 appendMoreActions：先挂 screen 再加行。
            screen.addPreference(category)

            fun exportRow(key: String, titleRes: Int, iconRes: Int, action: () -> Unit) {
                category.addPreference(Preference(requireContext()).apply {
                    this.key = key
                    title = getString(titleRes)
                    setIcon(iconRes)
                    setOnPreferenceClickListener {
                        if (DataStore.dirty) {
                            Toast.makeText(
                                requireContext(), R.string.export_unsaved_first,
                                Toast.LENGTH_SHORT,
                            ).show()
                        } else {
                            runCatching { action() }.onFailure { e ->
                                Logs.w(e)
                                Toast.makeText(
                                    requireContext(),
                                    if (e is IllegalArgumentException) {
                                        getString(R.string.export_link_invalid)
                                    } else {
                                        e.readableMessage
                                    },
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                        true
                    }
                })
            }

            fun copyToClipboard(text: String, successRes: Int) {
                val success = RiftApp.trySetPrimaryClip(text)
                Toast.makeText(
                    requireContext(),
                    if (success) successRes else R.string.action_export_err,
                    Toast.LENGTH_SHORT,
                ).show()
            }

            exportRow(
                "exportSnLinkClipboard", R.string.copy_sn_link,
                R.drawable.ic_baseline_content_paste_24,
            ) {
                copyToClipboard(
                    entity.requireBean().toUniversalLink(), R.string.link_copied,
                )
            }
            exportRow(
                "exportSnLinkQr", R.string.sn_link_qr,
                R.drawable.ic_image_camera_alt,
            ) {
                QRCodeDialog(
                    entity.requireBean().toUniversalLink(),
                    entity.displayName() ?: "",
                ).showAllowingStateLoss(parentFragmentManager)
            }
            exportRow(
                "exportConfigClipboard", R.string.export_config_clipboard,
                R.drawable.ic_action_description,
            ) {
                copyToClipboard(entity.exportConfig().first, R.string.action_export_msg)
            }
            exportRow(
                "exportConfigFile", R.string.export_config_file,
                R.drawable.ic_action_description,
            ) {
                val cfg = entity.exportConfig()
                pendingExportConfigHolder = cfg.first
                try {
                    exportConfigFile.launch(cfg.second)
                } catch (e: Exception) {
                    // launch 失败清暂存（含凭据的配置全文不留）。
                    pendingExportConfigHolder = null
                    throw e
                }
            }
            // 373：单节点 JSON 只读查看，遮盖后才显示/复制
            // （NodeJsonView，与导出日志脱敏同口径）；dirty
            // 拦截与解析失败明示都走 exportRow 同一条路。
            // 373 审核：走单链构建而非整份导出——组模式/规则
            // 引用下整份 outbounds 带全组，与「单节点」名实
            // 不符；主链 tag 交 NodeJsonView 做可达闭包过滤。
            exportRow(
                "viewNodeJson", R.string.view_node_json,
                R.drawable.ic_baseline_code_24,
            ) {
                val built = entity.buildSingleChainConfig()
                val nodeJson = NodeJsonView.extractRedacted(
                    built.config,
                    built.profileTagMap[entity.id],
                )
                if (nodeJson == null) {
                    Toast.makeText(
                        requireContext(), R.string.node_json_empty,
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    showNodeJsonDialog(nodeJson) {
                        copyToClipboard(nodeJson, R.string.node_json_copied)
                    }
                }
            }
        }

        // 节点 JSON 弹窗：只读可滚动等宽文本。自定义 view
        // 而非 setMessage（与列表同用会被静默丢的坑不踩，
        // 这里也无需 message）。复制的是遮盖后文本。
        private fun showNodeJsonDialog(nodeJson: String, onCopy: () -> Unit) {
            val context = requireContext()
            val text = TextView(context).apply {
                this.text = nodeJson
                typeface = Typeface.MONOSPACE
                textSize = 12f
                setTextIsSelectable(true)
                setPadding(dp2px(24), dp2px(8), dp2px(24), dp2px(8))
            }
            val view = ScrollView(context).apply { addView(text) }
            RiftAlertDialogBuilder(context)
                .setTitle(R.string.view_node_json)
                .setView(view)
                .setPositiveButton(R.string.action_copy) { _, _ -> onCopy() }
                .setNegativeButton(R.string.action_close, null)
                .create()
                .tryToShow()
        }

        private fun appendDeleteCard() {
            val screen = preferenceScreen ?: return
            if (DataStore.editingId != 0L) {
                val deleteCategory = PreferenceCategory(requireContext()).apply {
                    key = "deleteCategory"
                }
                // 同 appendMoreActions：先挂 screen 再加行，
                // 游离分类 addPreference 会 NPE。
                screen.addPreference(deleteCategory)
                deleteCategory.addPreference(Preference(requireContext()).apply {
                    key = "deleteNode"
                    title = getString(R.string.delete_this_node)
                    setOnPreferenceClickListener {
                        DeleteConfirmationDialogFragment().apply {
                            arg(
                                ProfileIdArg(
                                    DataStore.editingId, DataStore.editingGroup
                                )
                            )
                            key()
                        }.show(parentFragmentManager, null)
                        true
                    }
                })
            }
        }

        // 卡片化样式（与分组设置同法）：分组标题进卡内、行套图标块布局、
        // 可跳转项右侧箭头；配置名称卡与删除卡无卡标题，标题行隐藏；
        // 删除行套砖红居中布局。卡片背景由 SettingsCardItemDecoration 画。
        private fun applyCardStyling() {
            fun walk(group: PreferenceGroup) {
                for (i in 0 until group.preferenceCount) {
                    val pref = group.getPreference(i)
                    when {
                        pref is PreferenceCategory -> {
                            pref.layoutResource =
                                if (pref.key == "nameCategory" ||
                                    pref.key == "deleteCategory"
                                ) {
                                    R.layout.preference_category_header_hidden
                                } else {
                                    R.layout.preference_category_header_inside
                                }
                            walk(pref)
                        }
                        pref is PreferenceGroup -> walk(pref)
                        pref.key == "deleteNode" ->
                            pref.layoutResource = R.layout.preference_delete_group
                        else -> {
                            pref.layoutResource = R.layout.preference_row_group
                            if (pref.isSelectable && pref !is SwitchPreference) {
                                pref.widgetLayoutResource = R.layout.preference_chevron
                            }
                        }
                    }
                }
            }
            preferenceScreen?.let { walk(it) }
        }

        private fun editCustomJson(outbound: Boolean) {
            activity?.proxyEntity?.apply {
                val bean = requireBean()
                if (outbound) {
                    DataStore.serverCustomOutbound = bean.customOutboundJson
                    resultCallbackCustomOutbound.launch(
                        Intent(
                            requireContext(),
                            ConfigEditActivity::class.java
                        ).apply {
                            putExtra("key", Key.SERVER_CUSTOM_OUTBOUND)
                        })
                } else {
                    DataStore.serverCustom = bean.customConfigJson
                    resultCallbackCustom.launch(
                        Intent(
                            requireContext(),
                            ConfigEditActivity::class.java
                        ).apply {
                            putExtra("key", Key.SERVER_CUSTOM)
                        })
                }
            }
        }

        // 前置代理选完直接 finish：点击先过守卫——数据未就绪
        // 明示稍候（链页加载中），有未保存改动先弹未保存提示
        // （保存退出/放弃退出/取消留页，与顶栏 ✕ 同口径，弹窗不
        // 打开），不静默丢编辑。节点页与链页同走此守卫。
        private fun guardFinishAction(action: () -> Unit) {
            val host = requireActivity() as ProfileSettingsActivity<*>
            when (MoreActionGate.decide(host.finishActionsReady(), DataStore.dirty)) {
                MoreActionGate.Decision.NOT_READY -> host.onFinishActionsNotReady()
                MoreActionGate.Decision.UNSAVED ->
                    UnsavedChangesDialogFragment().apply { key() }
                        .show(parentFragmentManager, null)
                MoreActionGate.Decision.PROCEED -> action()
            }
        }

        // 移动/前置弹窗的异步读库写库兜底（审核 C6）：两弹窗都跑在
        // GlobalScope（runOnDefaultDispatcher），裸抛会直接闪退。
        // 包一层 runCatching 等价的 try/catch（块内有 suspend
        // 调用，runCatching 的普通 lambda 装不下）：失败记日志 +
        // Toast 明示，不静默、不闪退；取消异常照常重抛，不吞
        // 结构化取消。Toast 用 application context，页面已走也
        // 发得出去。
        private suspend fun runPickerGuarded(
            failureMessage: String,
            block: suspend () -> Unit,
        ) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
                runOnMainDispatcher {
                    Toast.makeText(
                        RiftApp.application, failureMessage, Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        // 移动分组（336）：同节点 ⋮ 菜单的磨砂紧凑款——锚在
        // 移动行上弹 GlassMenu（36dp 行、真半透明），不再是
        // 整页平铺的旧大卡列表（分组卡布局套进弹窗，每组一张
        // 高白卡，与全软件菜单语言不一致，真机圈出）。
        // 分组后台加载 + 代次守卫 + 弹前复核守卫，同前置代理
        // 选择器口径；选完直接写库 finish，下次连接生效。
        private val movePickerGuard = GenerationGuard()

        private fun showMoveDialog(anchor: View?) =
            guardFinishAction { showMoveDialogInner(anchor) }

        private fun showMoveDialogInner(anchor: View?) {
            val activity = requireActivity() as ProfileSettingsActivity<*>
            val entity = activity.proxyEntity ?: return
            val token = movePickerGuard.next()
            fun moveTo(newGroupId: Long) {
                runOnDefaultDispatcher {
                    runPickerGuarded("移动分组失败，请重试") {
                        val oldGroupId = entity.groupId
                        // 点击时复核（弹窗打开期间状态可能已变）：
                        // 目标仍是普通组，且源组资格仍成立（普通组，
                        // 或订阅组手动节点）——订阅自己的节点不许
                        // 借道移出。
                        val target = RiftDatabase.groupDao.getById(newGroupId)
                        if (target?.type != GroupType.BASIC ||
                            !canMoveProfile(entity.id, oldGroupId)
                        ) {
                            onMainDispatcher {
                                Toast.makeText(
                                    activity,
                                    "未移动：分组状态已变化",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                            return@runPickerGuarded
                        }
                        // 列级写只改 groupId/userOrder 两列（审核 C1，
                        // 排到目标组末尾、不带旧组序号撞进目标组已有
                        // 顺序）：整实体 updateProfile 会把编辑页打开
                        // 时加载的旧 ping/status/error/dnsServer/
                        // frontProxyId 盖回库里，盖掉期间的并发写入
                        // （同前置代理 updateFrontProxy 口径）。清
                        // WARP meta/通知/AutoBackup 副作用由
                        // ProfileManager 等价保留，内存实体亦由它同步。
                        val userOrder =
                            RiftDatabase.proxyDao.nextOrder(newGroupId) ?: 1
                        ProfileManager.updateProfileGroup(
                            entity, newGroupId, userOrder
                        )
                        // 移出订阅组后手动标记无意义（普通组节点
                        // 本就不打标），清掉免得日后误护；原组主
                        // 节点/故障切换优先指向它的一并清，不留
                        // 悬空引用。
                        DataStore.unmarkManualProfile(entity.id)
                        if (DataStore.groupPrimaryProfile(oldGroupId) == entity.id) {
                            DataStore.clearGroupPrimaryProfile(oldGroupId)
                        }
                        if (DataStore.groupFailoverPreferred(oldGroupId) == entity.id) {
                            DataStore.setGroupFailoverPreferred(oldGroupId, 0L)
                        }
                        GroupManager.postUpdate(oldGroupId) // reload
                        GroupManager.postUpdate(newGroupId)
                        DataStore.editingGroup = newGroupId // post switch animation
                        runOnMainDispatcher {
                            activity.finish()
                        }
                    }
                }
            }
            runOnDefaultDispatcher {
                runPickerGuarded("移动分组失败，请重试") {
                    val groups = RiftDatabase.groupDao.allGroups()
                        .filter { it.type == GroupType.BASIC && it.id != entity.groupId }
                    // 名字后台读好并兜底：损坏分组 displayName 抛错
                    // 只丢名字，不崩弹窗（同前置选择器口径）。
                    val names = groups.associate { group ->
                        group.id to runCatching { group.displayName() }
                            .getOrDefault("")
                    }
                    onMainDispatcher {
                        if (!isAdded || !movePickerGuard.isCurrent(token)) {
                            return@onMainDispatcher
                        }
                        // 异步加载期间状态可能已变（改了字段变 dirty、
                        // 页面在 finishing）：弹前复核守卫，不通过不
                        // 弹，不让选完 finish 静默丢未保存编辑。
                        if (activity.isFinishing || activity.isDestroyed) {
                            return@onMainDispatcher
                        }
                        when (MoreActionGate.decide(
                            activity.finishActionsReady(), DataStore.dirty
                        )) {
                            MoreActionGate.Decision.NOT_READY -> {
                                activity.onFinishActionsNotReady()
                                return@onMainDispatcher
                            }
                            MoreActionGate.Decision.UNSAVED -> {
                                UnsavedChangesDialogFragment().apply { key() }
                                    .show(parentFragmentManager, null)
                                return@onMainDispatcher
                            }
                            MoreActionGate.Decision.PROCEED -> Unit
                        }
                        if (groups.isEmpty()) return@onMainDispatcher
                        // 锚点行拿不到（菜单路/行已回收）退到工具栏，
                        // 功能不丢；工具栏也不在窗口上说明页面已走，
                        // 不弹。
                        val anchorView = anchor?.takeIf { it.isAttachedToWindow }
                            ?: activity.findViewById<View>(R.id.toolbar)
                                ?.takeIf { it.isAttachedToWindow }
                            ?: return@onMainDispatcher
                        showGlassMenu(
                            anchorView,
                            listOf(
                                GlassMenuSection(
                                    getString(R.string.move),
                                    groups.map { group ->
                                        GlassMenuItem(
                                            id = group.id.toInt(),
                                            title = names[group.id].orEmpty(),
                                            iconRes = R.drawable
                                                .ic_baseline_rule_folder_24,
                                            onClick = { moveTo(group.id) },
                                        )
                                    },
                                )
                            ),
                            alignToAnchorEnd = true,
                        ) { }
                    }
                }
            }
        }

        // 节点级前置代理（ShadowTLS Tier 2）：选另一节点作前置（出站经
        // detour 走它），或选“无”清除；不选自己。目标被删后首行显示
        // “节点已删除”，点它可清除悬空指针。改完直接写库（frontProxyId
        // 不是 bean 字段，不走 serialize/保存断言），下次连接生效。
        // 弹窗同服务分流选节点（334）：先分组（组名 · 个数 ›）、
        // 点分组再看组内节点，不再整页平铺全部节点。
        private val frontPickerGuard = GenerationGuard()

        private fun showFrontProxyDialog(anchor: View?) =
            guardFinishAction { showFrontProxyDialogInner(anchor) }

        private fun showFrontProxyDialogInner(anchor: View?) {
            val activity = requireActivity() as ProfileSettingsActivity<*>
            val entity = activity.proxyEntity ?: return
            val token = frontPickerGuard.next()
            fun setFront(frontId: Long) {
                runOnDefaultDispatcher {
                    runPickerGuarded("前置代理设置失败，请重试") {
                        // I8：列级写，只改 frontProxyId 一列，不再整实体
                        // updateProfile——整实体写回会把编辑页打开时加载的旧
                        // ping/status/error/dnsServer 盖回库里（与 DNS 对话框
                        // 的 updateDnsServer 同路子）。内存同步保留。
                        entity.frontProxyId = frontId
                        RiftDatabase.proxyDao.updateFrontProxy(entity.id, frontId)
                        runOnMainDispatcher {
                            activity.finish()
                        }
                    }
                }
            }
            runOnDefaultDispatcher {
                runPickerGuarded("前置代理列表加载失败，请重试") {
                    val groups = RiftDatabase.groupDao.allGroups()
                    val frontDeleted = entity.frontProxyId != 0L &&
                        RiftDatabase.proxyDao.getById(entity.frontProxyId) == null
                    val profiles = RiftDatabase.proxyDao.getAll()
                        // 不选自己；节点前置不再新选链节点（构建层对存量
                        // 链展开兜底）：链滤掉，只留当前已选的存量链可见
                        // 带勾。
                        .filter {
                            it.id != entity.id &&
                                (it.type != ProxyEntity.TYPE_CHAIN ||
                                    it.id == entity.frontProxyId)
                        }
                        .sortedWith(compareBy({ it.groupId }, { it.userOrder }))
                    // 同名副标题素材在后台读好（协议·地址），主线程只组装。
                    val subtitles = profiles.associate { profile ->
                        profile.id to runCatching {
                            if (profile.type == ProxyEntity.TYPE_CHAIN) {
                                profile.displayType()
                            } else {
                                "${profile.displayType()} · " +
                                    profile.displayAddress()
                            }
                        }.getOrDefault("")
                    }
                    // 名字也在后台读好并兜底：损坏节点 displayName 抛错
                    // 只丢名字，不崩弹窗（同副标题口径）。
                    val names = profiles.associate { profile ->
                        profile.id to runCatching { profile.displayName() }
                            .getOrDefault("")
                    }
                    // 分组名同理后台读好并兜底（审核 C6）：此前主线程
                    // 组装时裸调 displayName()，损坏分组抛错直接崩弹窗。
                    val groupNames = groups.associate { group ->
                        group.id to runCatching { group.displayName() }
                            .getOrDefault("")
                    }
                    onMainDispatcher {
                        if (!isAdded || !frontPickerGuard.isCurrent(token)) {
                            return@onMainDispatcher
                        }
                        // 异步加载期间状态可能已变（改了字段变 dirty、
                        // 页面在 finishing）：弹前复核守卫，不通过不弹，
                        // 不让选完 finish 静默丢未保存编辑（335 复审）。
                        if (activity.isFinishing || activity.isDestroyed) {
                            return@onMainDispatcher
                        }
                        when (MoreActionGate.decide(
                            activity.finishActionsReady(), DataStore.dirty
                        )) {
                            MoreActionGate.Decision.NOT_READY -> {
                                activity.onFinishActionsNotReady()
                                return@onMainDispatcher
                            }
                            MoreActionGate.Decision.UNSAVED -> {
                                UnsavedChangesDialogFragment().apply { key() }
                                    .show(parentFragmentManager, null)
                                return@onMainDispatcher
                            }
                            MoreActionGate.Decision.PROCEED -> Unit
                        }
                        // 锚点行拿不到（菜单路/行已回收）退到工具栏，
                        // 功能不丢；工具栏也不在窗口上说明页面已走，不弹。
                        val anchorView = anchor?.takeIf { it.isAttachedToWindow }
                            ?: activity.findViewById<View>(R.id.toolbar)
                                ?.takeIf { it.isAttachedToWindow }
                            ?: return@onMainDispatcher
                        val grouped = groupProfilesForPicker(
                            groups.map { it.id to groupNames[it.id].orEmpty() },
                            profiles.map {
                                Triple(it.id, it.groupId, names[it.id].orEmpty())
                            },
                            getString(R.string.group_default),
                            subtitles,
                        )
                        val leading = buildList {
                            add(
                                GlassMenuItem(
                                    id = -2,
                                    title = getString(R.string.front_proxy_none),
                                    checked = entity.frontProxyId == 0L,
                                    onClick = { setFront(0L) },
                                )
                            )
                            if (frontDeleted) {
                                add(
                                    GlassMenuItem(
                                        id = -3,
                                        title = getString(
                                            R.string.route_profile_deleted
                                        ),
                                        checked = true,
                                        onClick = { setFront(0L) },
                                    )
                                )
                            }
                        }
                        showGlassGroupedProfileMenu(
                            anchorView,
                            getString(R.string.service_map_profile_pick),
                            grouped,
                            entity.frontProxyId.takeIf { it != 0L },
                            leadingItems = leading,
                        ) { id -> setFront(id) }
                    }
                }
            }
        }

        override fun onDisplayPreferenceDialog(preference: Preference) {
            activity?.apply {
                if (displayPreferenceDialog(preference)) return
            }
            super.onDisplayPreferenceDialog(preference)
            // 框架弹窗（EditTextPreference 等）不会自己上玻璃，手动上。
            childFragmentManager.applyGlassToPreferenceDialog()
        }

    }

    object PasswordSummaryProvider : Preference.SummaryProvider<EditTextPreference> {

        override fun provideSummary(preference: EditTextPreference): CharSequence {
            val text = preference.text
            return if (text.isNullOrBlank()) {
                preference.context.getString(androidx.preference.R.string.not_set)
            } else {
                // 圆点封顶 16：长 UUID/私钥摘要不铺满整行。
                "\u2022".repeat(minOf(text.length, 16))
            }
        }

    }

    /** 可含凭据的配置文本（extraHeaders/pluginConfig/xhttpExtra）：
     *  摘要只显已设置/未设置，不铺原文（361 审核）。 */
    object MaskedSummaryProvider : Preference.SummaryProvider<EditTextPreference> {

        override fun provideSummary(preference: EditTextPreference): CharSequence {
            return if (preference.text.isNullOrBlank()) {
                preference.context.getString(androidx.preference.R.string.not_set)
            } else {
                preference.context.getString(R.string.config_is_set)
            }
        }

    }

}

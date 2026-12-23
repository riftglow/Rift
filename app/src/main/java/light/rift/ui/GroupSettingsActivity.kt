package light.rift.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.os.Parcelable
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Toast
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.LayoutRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.preference.*
import light.rift.core.ui.Empty
import light.rift.core.ui.AlertDialogFragment
import light.rift.GroupType
import light.rift.Key
import light.rift.R
import light.rift.RiftApp
import light.rift.database.*
import light.rift.database.preference.EditTextPreferenceModifiers
import light.rift.database.preference.OnPreferenceDataStoreChangeListener
import light.rift.ktx.Logs
import light.rift.ktx.applyGlassToPreferenceDialog
import light.rift.ktx.applyDefaultValues
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.runOnDefaultDispatcher
import light.rift.widget.ListListener
import light.rift.widget.OutboundPreference
import kotlinx.parcelize.Parcelize
import light.rift.core.ui.SimpleMenuPreference

@Suppress("UNCHECKED_CAST")
class GroupSettingsActivity(
    @LayoutRes resId: Int = R.layout.layout_config_settings,
) : ThemedActivity(resId),
    OnPreferenceDataStoreChangeListener {

    private lateinit var frontProxyPreference: OutboundPreference
    private lateinit var landingProxyPreference: OutboundPreference

    // 前置/落地选择器异步代次守卫：连点前置又点落地时，旧
    // 回调不许把过期弹窗弹回来盖掉新操作。
    private val pickerGuard = GenerationGuard()

    fun ProxyGroup.init() {
        // group basics
        DataStore.groupName = name ?: ""
        DataStore.groupType = type
        DataStore.groupOrder = order
        DataStore.groupIsSelector = isSelector
        // Batch 3 (2026-11-17): group outbound mode lives in the main kv store
        // (dynamic key, no entity field); load it into the editing cache.
        DataStore.profileCacheStore.putString(
            Key.GROUP_OUTBOUND_MODE, DataStore.groupOutboundMode(id)
        )

        // front/landing proxy: value 3 means "a profile picked by hand", anything else means none
        DataStore.frontProxy = frontProxy
        DataStore.landingProxy = landingProxy
        DataStore.frontProxyTmp = if (frontProxy >= 0) 3 else 0
        DataStore.landingProxyTmp = if (landingProxy >= 0) 3 else 0

        // 183：新建订阅的自动更新间隔固定为 1440 分钟（原全局默认值）；
        // 已有订阅走存量值，仍可在分组设置里逐组修改。
        loadSubscriptionIntoCache(
            subscription ?: SubscriptionBean().applyDefaultValues()
                .also { it.autoUpdateDelay = 1440 },
            id
        )
    }

    private fun loadSubscriptionIntoCache(subscription: SubscriptionBean, groupId: Long) {
        DataStore.subscriptionLink = subscription.link
        DataStore.subscriptionForceResolve = subscription.forceResolve
        DataStore.subscriptionDeduplication = subscription.deduplication
        DataStore.subscriptionExcludeRegex = subscription.excludeRegex
        // 201 第 2 批：镜像/不安全过滤真值在 JSON 旁路，载入编辑缓存；
        // 新建分组 id=0 无旁路，空/关。
        DataStore.subscriptionMirrorLinks =
            SubscriptionExtras.mirrorLinks(groupId).joinToString("\n")
        DataStore.subscriptionFilterUnsafe =
            SubscriptionExtras.filterUnsafe(groupId)
        DataStore.subscriptionUpdateWhenConnectedOnly = subscription.updateWhenConnectedOnly
        DataStore.subscriptionUserAgent = subscription.customUserAgent
        DataStore.subscriptionAutoUpdate = subscription.autoUpdate
        DataStore.subscriptionAutoUpdateDelay = subscription.autoUpdateDelay
    }

    fun ProxyGroup.serialize() {
        // 未分组种子组：名字留空时显示“未分组”，不要兜底成 "My group"；
        // 改回空名字即恢复显示“未分组”。
        name = DataStore.groupName.takeIf { it.isNotBlank() }
            ?: if (ungrouped) null else "My group"
        type = DataStore.groupType
        order = DataStore.groupOrder
        isSelector = DataStore.groupIsSelector
        // Batch 3 (2026-11-17): write the mode back to the main kv store.
        // A brand-new group has id 0 here (assigned by createGroup afterwards);
        // it keeps the default "selector", the mode can be set once it exists.
        if (id != 0L) {
            DataStore.setGroupOutboundMode(
                id,
                DataStore.profileCacheStore.getString(Key.GROUP_OUTBOUND_MODE, "selector")
                    ?: "selector"
            )
        }

        frontProxy = if (DataStore.frontProxyTmp == 3) DataStore.frontProxy else -1
        landingProxy = if (DataStore.landingProxyTmp == 3) DataStore.landingProxy else -1

        if (type == GroupType.SUBSCRIPTION) {
            val oldLink = subscription?.link
            val oldExcludeRegex = subscription?.excludeRegex
            subscription = (subscription ?: SubscriptionBean().applyDefaultValues()).apply {
                link = DataStore.subscriptionLink
                forceResolve = DataStore.subscriptionForceResolve
                deduplication = DataStore.subscriptionDeduplication
                excludeRegex = DataStore.subscriptionExcludeRegex
                updateWhenConnectedOnly = DataStore.subscriptionUpdateWhenConnectedOnly
                customUserAgent = DataStore.subscriptionUserAgent
                autoUpdate = DataStore.subscriptionAutoUpdate
                autoUpdateDelay = DataStore.subscriptionAutoUpdateDelay
            }
            // -100：订阅链接换了，旧 URL 的校验头对新 URL 无效，清掉，免得下次更新带错头。
            if (id != 0L && oldLink != null && oldLink != subscription?.link) {
                DataStore.setSubEtag(id, "")
                DataStore.setSubLastModified(id, "")
            }
            // 186：过滤正则变了也要清校验头，否则服务端 304 时
            // 更新直接跳过解析，新正则永远不生效。
            if (id != 0L && oldExcludeRegex != null &&
                oldExcludeRegex != subscription?.excludeRegex
            ) {
                DataStore.setSubEtag(id, "")
                DataStore.setSubLastModified(id, "")
            }
            // 201 第 2 批：镜像/不安全过滤写 JSON 旁路（新建分组
            // id=0 时 serialize 还没拿到 id，由 saveAndExit 补写）。
            // 镜像列表或过滤开关变了同样清校验头：前者旧 ETag 可能
            // 配错来源，后者 304 会让新开关永远不生效。
            if (id != 0L) {
                val mirrors = SubscriptionExtras.parseMirrorText(
                    DataStore.subscriptionMirrorLinks,
                    DataStore.subscriptionLink
                )
                val extrasChanged =
                    mirrors != SubscriptionExtras.mirrorLinks(id) ||
                        DataStore.subscriptionFilterUnsafe !=
                        SubscriptionExtras.filterUnsafe(id)
                SubscriptionExtras.applySettings(
                    id, mirrors, DataStore.subscriptionFilterUnsafe
                )
                if (extrasChanged) {
                    DataStore.setSubEtag(id, "")
                    DataStore.setSubLastModified(id, "")
                }
            }
        }
    }

    fun needSave(): Boolean {
        return DataStore.dirty
    }

    // front/landing proxy picker: choosing "custom" opens the profile picker instead of
    // committing a value; the picked profile fills the value in afterwards
    private fun OutboundPreference.bindProxyPicker(
        onPickCustom: (View?) -> Unit,
    ) {
        setEntries(R.array.front_proxy_entry)
        setEntryValues(R.array.front_proxy_value)
        setOnPreferenceChangeListener { _, newValue ->
            if (newValue.toString() == "3") {
                onPickCustom(anchorRow())
                false
            } else {
                true
            }
        }
        // 已选了节点（当前值就是「选择配置」）再点这一档也要能
        // 打开选择器换节点，同值不走 change listener（295）。
        sameValuePickListener = { value ->
            if (value == "3") onPickCustom(anchorRow())
        }
    }

    // 295：前置/落地选节点改分组磨砂弹窗（先分组、再组内节点），
    // 不再跳整页节点列表；锚点行拿不到（回收/切页）才回退整页
    // 选择，功能不丢。选完写 id 再标「选择配置」档，摘要随之刷新。
    private fun pickProxyProfile(front: Boolean, anchor: View?) {
        val token = pickerGuard.next()
        val selectedId = if (front) {
            DataStore.frontProxy.takeIf {
                DataStore.frontProxyTmp == 3 && it > 0
            }
        } else {
            DataStore.landingProxy.takeIf {
                DataStore.landingProxyTmp == 3 && it > 0
            }
        }
        if (anchor == null || !anchor.isAttachedToWindow) {
            launchProfilePicker(front)
            return
        }
        runOnDefaultDispatcher {
            val groups = RiftDatabase.groupDao.allGroups()
            // 前置/落地不再新选链节点（构建层对存量链展开兜底，
            // 见 ConfigBuilder.resolveChain）：链节点滤掉，只留
            // 当前已选的那条存量链可见带勾，用户能看清现状、
            // 改选普通节点或无。
            val profiles = RiftDatabase.proxyDao.getAll()
                .filter {
                    it.type != ProxyEntity.TYPE_CHAIN || it.id == selectedId
                }
                .sortedWith(compareBy({ it.groupId }, { it.userOrder }))
            val subtitles = profiles.associate { profile ->
                profile.id to runCatching {
                    if (profile.type == light.rift.database.ProxyEntity.TYPE_CHAIN) {
                        profile.displayType()
                    } else {
                        "${profile.displayType()} · ${profile.displayAddress()}"
                    }
                }.getOrDefault("")
            }
            onMainDispatcher {
                if (isFinishing || isDestroyed ||
                    !pickerGuard.isCurrent(token)
                ) {
                    return@onMainDispatcher
                }
                if (profiles.isEmpty()) {
                    Toast.makeText(
                        this@GroupSettingsActivity,
                        R.string.service_map_profile_none, Toast.LENGTH_SHORT
                    ).show()
                    return@onMainDispatcher
                }
                if (!anchor.isAttachedToWindow) {
                    launchProfilePicker(front)
                    return@onMainDispatcher
                }
                val grouped = groupProfilesForPicker(
                    groups.map { it.id to it.displayName() },
                    profiles.map {
                        Triple(it.id, it.groupId, it.displayName())
                    },
                    getString(R.string.group_default),
                    subtitles,
                )
                showGlassGroupedProfileMenu(
                    anchor,
                    getString(
                        if (front) R.string.front_proxy
                        else R.string.landing_proxy
                    ),
                    grouped,
                    selectedId,
                ) { id ->
                    if (front) {
                        DataStore.frontProxy = id
                        frontProxyPreference.value = "3"
                    } else {
                        DataStore.landingProxy = id
                        landingProxyPreference.value = "3"
                    }
                }
            }
        }
    }

    private fun launchProfilePicker(front: Boolean) {
        val intent = Intent(this, ProfileSelectActivity::class.java)
        if (front) selectProfileForAddFront.launch(intent)
        else selectProfileForAddLanding.launch(intent)
    }

    fun PreferenceFragmentCompat.createPreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        addPreferencesFromResource(R.xml.group_preferences)
        applyCardStyling()

        // 删除分组底部按钮：二次确认弹窗（原顶栏垃圾桶同流程）；
        // 新建分组（id=0）与种子组（未分组）隐藏，见 refreshDeleteVisibility。
        findPreference<Preference>("deleteGroup")?.setOnPreferenceClickListener {
            if (DataStore.editingId != 0L && !editingUngrouped) {
                DeleteConfirmationDialogFragment().apply {
                    arg(GroupIdArg(DataStore.editingId))
                    key()
                }.show(childFragmentManager, null)
            }
            true
        }
        refreshDeleteVisibility()

        frontProxyPreference = findPreference(Key.GROUP_FRONT_PROXY)!!
        frontProxyPreference.bindProxyPicker { anchor ->
            pickProxyProfile(front = true, anchor)
        }
        landingProxyPreference = findPreference(Key.GROUP_LANDING_PROXY)!!
        landingProxyPreference.bindProxyPicker { anchor ->
            pickProxyProfile(front = false, anchor)
        }

        val groupType = findPreference<SimpleMenuPreference>(Key.GROUP_TYPE)!!
        // 订阅设置第 4 张卡（2026-12-21）：原「订阅设置」+「更新设置」
        // 两区合并一卡，仅订阅型分组显示，链式代理卡保留在它上方。
        val groupSubscription = findPreference<PreferenceCategory>(Key.GROUP_SUBSCRIPTION)!!

        fun updateGroupType(groupType: Int = DataStore.groupType) {
            groupSubscription.isVisible = groupType == GroupType.SUBSCRIPTION
        }
        updateGroupType()
        groupType.setOnPreferenceChangeListener { _, newValue ->
            updateGroupType((newValue as String).toInt())
            true
        }

        val subscriptionAutoUpdate =
            findPreference<SwitchPreference>(Key.SUBSCRIPTION_AUTO_UPDATE)!!
        val subscriptionAutoUpdateDelay =
            findPreference<EditTextPreference>(Key.SUBSCRIPTION_AUTO_UPDATE_DELAY)!!

        // 自动更新关时折叠更新间隔（不再置灰占位），存值保留。
        subscriptionAutoUpdateDelay.isVisible = subscriptionAutoUpdate.isChecked
        subscriptionAutoUpdateDelay.setOnPreferenceChangeListener { _, newValue ->
            val delay = (newValue as String).toIntOrNull()
            if (delay == null) {
                false
            } else {
                delay >= 15
            }
        }
        subscriptionAutoUpdate.setOnPreferenceChangeListener { _, newValue ->
            subscriptionAutoUpdateDelay.isVisible = (newValue as Boolean)
            true
        }
        // 186 过滤正则：非法正则拒绝保存并提示；更新层另有兜底
        // （视为无过滤），双层都不让它清空订阅。
        findPreference<EditTextPreference>(Key.SUBSCRIPTION_EXCLUDE_REGEX)
            ?.setOnPreferenceChangeListener { _, newValue ->
                val pattern = (newValue as String).trim()
                val valid = pattern.isEmpty() ||
                    (pattern.length <= 512 &&
                        runCatching { Regex(pattern) }.isSuccess)
                if (!valid) {
                    Toast.makeText(
                        this@GroupSettingsActivity,
                        R.string.subscription_exclude_regex_invalid,
                        Toast.LENGTH_SHORT
                    ).show()
                }
                valid
            }
        // 201 第 2 批镜像链接：一行一个、多行输入；摘要只显个数
        // （链接带 token，不整串铺在设置列表上）。逐行校验
        // http(s) 与个数上限，非法拒绝保存并提示；更新侧另有
        // candidateLinks 兜底过滤。
        findPreference<EditTextPreference>(Key.SUBSCRIPTION_MIRROR_LINKS)
            ?.apply {
                setOnBindEditTextListener(EditTextPreferenceModifiers.Multiline)
                summaryProvider =
                    Preference.SummaryProvider<EditTextPreference> { pref ->
                        val count = SubscriptionExtras.parseMirrorText(
                            pref.text ?: ""
                        ).size
                        if (count == 0) {
                            pref.context.getString(
                                androidx.preference.R.string.not_set
                            )
                        } else {
                            pref.context.getString(
                                R.string.subscription_mirror_count, count
                            )
                        }
                    }
                setOnPreferenceChangeListener { _, newValue ->
                    val lines = (newValue as String).lineSequence()
                        .map { it.trim() }.filter { it.isNotEmpty() }
                        .toList()
                    // M7：scheme 大小写不敏感，HTTPS:// 不再被
                    // 判非法（更新侧 candidateLinks 同口径）。
                    val valid = lines.size <= SubscriptionExtras.MAX_MIRRORS &&
                        lines.all {
                            it.startsWith("http://", ignoreCase = true) ||
                                it.startsWith("https://", ignoreCase = true)
                        }
                    if (!valid) {
                        Toast.makeText(
                            this@GroupSettingsActivity,
                            R.string.subscription_mirror_links_invalid,
                            Toast.LENGTH_SHORT
                        ).show()
                    } else if (lines.isNotEmpty() &&
                        DataStore.subscriptionLink.trim()
                            .startsWith("content://", ignoreCase = true)
                    ) {
                        // M7：主链接是本地文件时镜像不生效，此前
                        // 静默无效。允许保存（以后换回 http 主链
                        // 接还能用），但当场明说。
                        Toast.makeText(
                            this@GroupSettingsActivity,
                            R.string.subscription_mirror_local_ignored,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    valid
                }
            }
    }

    // 分组设置卡片化（2026-12-21）：分组标题进卡内、行套图标块布局、
    // 可跳转项右侧箭头（出站模式右侧显当前值，单独 widget 布局）；
    // 删除按钮套砖红居中布局。卡片背景由 SettingsCardItemDecoration 画。
    private fun PreferenceFragmentCompat.applyCardStyling() {
        fun walk(group: PreferenceGroup) {
            for (i in 0 until group.preferenceCount) {
                val pref = group.getPreference(i)
                when {
                    pref is PreferenceCategory -> {
                        pref.layoutResource = R.layout.preference_category_header_inside
                        walk(pref)
                    }
                    pref is PreferenceGroup -> walk(pref)
                    pref.key == "deleteGroup" ->
                        pref.layoutResource = R.layout.preference_delete_group
                    else -> {
                        pref.layoutResource = R.layout.preference_row_group
                        if (pref.isSelectable && pref !is SwitchPreference) {
                            pref.widgetLayoutResource =
                                if (pref.key == Key.GROUP_OUTBOUND_MODE) {
                                    R.layout.preference_widget_value_chevron
                                } else {
                                    R.layout.preference_chevron
                                }
                        }
                    }
                }
            }
        }
        preferenceScreen?.let { walk(it) }
    }

    // 删除按钮显隐：新建分组无可删、种子组（未分组）不可删，其余显示。
    // 旋转重建时 createPreferences 可能先于 editingUngrouped 恢复，
    // fragment onResume 再刷一次兜底。
    fun PreferenceFragmentCompat.refreshDeleteVisibility() {
        findPreference<Preference>("deleteGroup")?.isVisible =
            DataStore.editingId != 0L && !editingUngrouped
    }

    class UnsavedChangesDialogFragment : AlertDialogFragment<Empty, Empty>() {
        override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
            setTitle(R.string.unsaved_changes_prompt)
            setPositiveButton(R.string.yes) { _, _ ->
                runOnDefaultDispatcher {
                    (requireActivity() as GroupSettingsActivity).saveAndExit()
                }
            }
            setNegativeButton(R.string.no) { _, _ ->
                requireActivity().finish()
            }
            setNeutralButton(android.R.string.cancel, null)
        }
    }

    @Parcelize
    data class GroupIdArg(val groupId: Long) : Parcelable
    class DeleteConfirmationDialogFragment : AlertDialogFragment<GroupIdArg, Empty>() {
        override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
            setTitle(R.string.delete_group_prompt)
            setPositiveButton(R.string.yes) { _, _ ->
                runOnDefaultDispatcher {
                    // 种子组（未分组）不可删：万一从别处进了删除流程也拦住。
                    if (RiftDatabase.groupDao.getById(arg.groupId)?.ungrouped != true) {
                        GroupManager.deleteGroup(arg.groupId)
                    }
                }
                requireActivity().finish()
            }
            setNegativeButton(R.string.no, null)
        }
    }

    companion object {
        const val EXTRA_GROUP_ID = "id"
        private const val KEY_EDITING_UNGROUPED = "editingUngrouped"
    }

    // -30：未分组允许改名，但它是种子组，设置页里不许删（删组会连组内节点一起删）。
    private var editingUngrouped = false

    // 异步加载守卫：实体 init 完成、表单 fragment 挂载前 loaded=false，
    // ✓/✕/返回一律拦截明示稍候——此前 ✓ 转发 child 强转 null 崩溃，
    // ✕/返回读到上一页残留 dirty 误弹未保存、点是还会把上一页缓存
    // serialize 进当前分组（与 ChainSettingsActivity 守卫同法）。
    private var loaded = false

    @SuppressLint("CommitTransaction")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.group_settings)
            setDisplayHomeAsUpEnabled(true)
            // 顶栏只留关闭 ✕ + 保存 ✓，与节点编辑/路由编辑一致。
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
            val editingId = intent.getLongExtra(EXTRA_GROUP_ID, 0L)
            DataStore.editingId = editingId
            runOnDefaultDispatcher {
                var ungrouped = false
                if (editingId == 0L) {
                    ProxyGroup().init()
                } else {
                    val entity = RiftDatabase.groupDao.getById(editingId)
                    if (entity == null) {
                        onMainDispatcher {
                            finish()
                        }
                        return@runOnDefaultDispatcher
                    }
                    ungrouped = entity.ungrouped
                    entity.init()
                }

                onMainDispatcher {
                    editingUngrouped = ungrouped
                    attachPreferenceFragment()
                }
            }

        } else {
            // 旋转重建：editingUngrouped 不再走加载分支，从 bundle 恢复，
            // 否则未分组的删除按钮会复现（库层有底线防线删不掉，但按钮不该出现）。
            editingUngrouped = savedInstanceState.getBoolean(KEY_EDITING_UNGROUPED, false)
            // 188：旋转重建也要重注册 dirty 监听（attachPreferenceFragment
            // 只在首次创建走），否则旋转后改任何设置都不置 dirty，
            // 保存直接退出、改动静默丢失。dirty 本身不重置，保留旋转前状态。
            // 表单 fragment 由系统恢复，视为已加载，不拦 ✓/✕/返回。
            loaded = true
            DataStore.profileCacheStore.registerChangeListener(this)
        }

    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_EDITING_UNGROUPED, editingUngrouped)
    }

    private fun attachPreferenceFragment() {
        supportFragmentManager.beginTransaction()
            .replace(R.id.settings, MyPreferenceFragmentCompat())
            .commit()
        // 同步执行挂载再置 loaded：commit 只是排队，loaded 先置位的话
        // 事务执行前点 ✓ 仍会转发到不存在的 child 崩溃。
        supportFragmentManager.executePendingTransactions()
        loaded = true

        DataStore.dirty = false
        DataStore.profileCacheStore.registerChangeListener(this)
    }

    private fun showNotLoadedToast() {
        Toast.makeText(this, R.string.chain_loading_wait, Toast.LENGTH_SHORT).show()
    }

    suspend fun saveAndExit() {
        // 未加载完不保存：缓存里还是上一页的值，serialize 会写进当前分组。
        if (!loaded) {
            onMainDispatcher { showNotLoadedToast() }
            return
        }

        val editingId = DataStore.editingId
        if (editingId == 0L) {
            // 新建分组：serialize() 里 id 还是 0，出站模式写不回去（id != 0 守卫），
            // 这里拿到 createGroup 返回的带 id 分组后补写一次，否则新建时选的
            // urltest 会静默丢掉、落盘仍是默认 selector。
            val created = GroupManager.createGroup(ProxyGroup().apply { serialize() })
            DataStore.setGroupOutboundMode(
                created.id,
                DataStore.profileCacheStore.getString(Key.GROUP_OUTBOUND_MODE, "selector")
                    ?: "selector"
            )
            // 201 第 2 批：新建订阅的镜像/不安全过滤同样补写旁路，
            // 否则新建时填的镜像静默丢失。
            if (created.type == GroupType.SUBSCRIPTION) {
                SubscriptionExtras.applySettings(
                    created.id,
                    SubscriptionExtras.parseMirrorText(
                        DataStore.subscriptionMirrorLinks,
                        DataStore.subscriptionLink
                    ),
                    DataStore.subscriptionFilterUnsafe
                )
            }
        } else if (needSave()) {
            val entity = RiftDatabase.groupDao.getById(DataStore.editingId)
            if (entity == null) {
                finish()
                return
            }
            // 191 审计 C⑭：出站模式在 serialize() 里落盘，先记旧值，
            // 保存后比对——连接中改 failover/balancer 此前不提示重连、
            // 静默不生效（-144 起主分组模式已生效，不再是「仅规则引用」）。
            val oldMode = DataStore.groupOutboundMode(entity.id)
            // the subscription user info belongs to the old link; if the link changed,
            // drop it so stale info never leaks into a different subscription
            if (!keepsSameSubscription(entity)) {
                entity.subscription?.subscriptionUserinfo = ""
            }
            GroupManager.updateGroup(entity.apply { serialize() })
            if (DataStore.groupOutboundMode(entity.id) != oldMode &&
                DataStore.serviceState.started
            ) {
                RiftApp.reloadService()
            }
        }

        finish()

    }

    private fun keepsSameSubscription(entity: ProxyGroup): Boolean {
        return entity.type == GroupType.SUBSCRIPTION &&
                DataStore.groupType == GroupType.SUBSCRIPTION &&
                entity.subscription?.link == DataStore.subscriptionLink
    }

    val child by lazy { supportFragmentManager.findFragmentById(R.id.settings) as MyPreferenceFragmentCompat }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        // 2026-12-21 重构：顶栏只留保存 ✓。删除挪页面底部按钮；
        // 原 ⋮ 里唯一的「从剪贴板粘贴」在本页无处理函数，是死项，去掉。
        menuInflater.inflate(R.menu.group_config_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        // ✓ 在表单挂载前也可见：未加载完先拦下明示，不走 child 转发
        // （fragment 还不在时转发强转 null 崩溃）。
        if (item.itemId == R.id.action_apply && !loaded) {
            showNotLoadedToast()
            return true
        }
        return child.onOptionsItemSelected(item)
    }

    override fun onBackPressed() {
        if (!loaded) {
            showNotLoadedToast()
        } else if (needSave()) {
            UnsavedChangesDialogFragment().apply { key() }.show(supportFragmentManager, null)
        } else super.onBackPressed()
    }

    override fun onSupportNavigateUp(): Boolean {
        // 顶栏 ✕ 与系统返回同口径：未加载完先拦下明示稍候；
        // 有未保存改动先弹提示，不静默丢弃。
        if (!loaded) {
            showNotLoadedToast()
        } else if (needSave()) {
            UnsavedChangesDialogFragment().apply { key() }.show(supportFragmentManager, null)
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

    class MyPreferenceFragmentCompat : PreferenceFragmentCompat() {

        var activity: GroupSettingsActivity? = null

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            preferenceManager.preferenceDataStore = DataStore.profileCacheStore
            try {
                activity = (requireActivity() as GroupSettingsActivity).apply {
                    createPreferences(savedInstanceState, rootKey)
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

        override fun onDisplayPreferenceDialog(preference: Preference) {
            super.onDisplayPreferenceDialog(preference)
            // 框架弹窗（EditTextPreference 等）统一暖白圆角磨砂。
            childFragmentManager.applyGlassToPreferenceDialog()
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)

            // 卡片分组装饰（标题入卡）+ 关框架分隔线，与设置子页同法。
            listView.addItemDecoration(
                SettingsCardItemDecoration(requireContext(), headerInsideCard = true)
            )
            setDivider(null)

            ViewCompat.setOnApplyWindowInsetsListener(listView, ListListener)
        }

        override fun onResume() {
            super.onResume()
            activity?.apply { refreshDeleteVisibility() }
        }

        override fun onOptionsItemSelected(item: MenuItem) = when (item.itemId) {
            R.id.action_apply -> {
                runOnDefaultDispatcher {
                    activity?.saveAndExit()
                }
                true
            }

            else -> false
        }

    }

    object PasswordSummaryProvider : Preference.SummaryProvider<EditTextPreference> {

        override fun provideSummary(preference: EditTextPreference): CharSequence {
            val text = preference.text
            return if (text.isNullOrBlank()) {
                preference.context.getString(androidx.preference.R.string.not_set)
            } else {
                "\u2022".repeat(text.length)
            }
        }

    }

    // both proxy pickers share one flow: resolve the picked profile, store its id,
    // then mark the preference as "custom" on the main thread
    private fun onProxyProfilePicked(
        result: ActivityResult,
        setProxyId: (Long) -> Unit,
        markCustomChoice: () -> Unit,
    ) {
        if (result.resultCode != Activity.RESULT_OK) return
        runOnDefaultDispatcher {
            val profile = ProfileManager.getProfile(
                result.data!!.getLongExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, 0)
            ) ?: return@runOnDefaultDispatcher
            // 整页选择回退路同样不新选链节点（同分组弹窗口径），
            // 明示拒绝、不静默写进去。
            if (profile.type == ProxyEntity.TYPE_CHAIN) {
                onMainDispatcher {
                    Toast.makeText(
                        this@GroupSettingsActivity,
                        "前置/落地不能选链式节点，请选普通节点",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return@runOnDefaultDispatcher
            }
            setProxyId(profile.id)
            onMainDispatcher {
                markCustomChoice()
            }
        }
    }

    val selectProfileForAddFront = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        onProxyProfilePicked(
            result,
            setProxyId = { DataStore.frontProxy = it },
            markCustomChoice = { frontProxyPreference.value = "3" },
        )
    }

    val selectProfileForAddLanding = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        onProxyProfilePicked(
            result,
            setProxyId = { DataStore.landingProxy = it },
            markCustomChoice = { landingProxyPreference.value = "3" },
        )
    }

}

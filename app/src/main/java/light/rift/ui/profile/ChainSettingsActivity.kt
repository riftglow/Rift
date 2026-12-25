package light.rift.ui.profile

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceDataStore
import androidx.preference.PreferenceFragmentCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import light.rift.Key
import light.rift.R
import light.rift.database.DataStore
import light.rift.database.ProxyEntity
import light.rift.database.RiftDatabase
import light.rift.fmt.internal.ChainBean
import light.rift.ktx.Logs
import light.rift.ktx.RiftAlertDialogBuilder
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.runOnDefaultDispatcher

/**
 * 链设置图形化（2026-12-21，驿站式）：名称卡 + 更多操作卡 +
 * 前置节点（先拨号）单选卡 + 落地节点（最终出口）单选卡，分组
 * 默认折叠、搜索过滤，选中打勾；点另一区已选节点自动交换两段。
 * 数据层零改动，落盘 ChainBean.proxies=[前置id, 落地id]；
 * 旧多跳链（>2 跳）只读呈现、保存原样，可确认后转两段。
 */
class ChainSettingsActivity : ProfileSettingsActivity<ChainBean>(R.layout.layout_chain_settings) {

    // 套卡片模板顶栏（✕+✓）、名称卡与「更多操作」卡（条件与节点
    // 编辑页一致，新建链隐藏）；删除卡不追加进 Preference 区，
    // 删除按钮在本页底部自定义区。
    override val appendTemplateDelete: Boolean = false

    // 更多操作死项隐藏：剪贴板解析无 ChainBean 分支（粘贴套用
    // 永远类型不符），链不生成出站（自定义出站 JSON 永不生效），
    // 链页更多操作剩前置代理（移动分组/存量自定义配置条件行同节点页）。
    override val showPasteAction: Boolean = false
    override val showCustomOutboundAction: Boolean = false

    override fun createEntity() = ChainBean()

    private var initialProxies: List<Long> = emptyList()
    private var mode: ChainSelection.Mode = ChainSelection.Mode.TwoSegment(null, null)
    private var modeRestored = false
    private var dataLoaded = false
    private var loading = false
    private var loadFailed = false

    private var entitiesById: Map<Long, ProxyEntity> = emptyMap()
    private var chainMembers: Map<Long, List<Long>> = emptyMap()

    // 前置代理选完直接 finish：数据未加载完不给选，
    // 明示稍候（与删除/保存同口径）；dirty 守卫在基类统一弹
    // 未保存提示。
    override fun finishActionsReady(): Boolean = dataLoaded
    override fun onFinishActionsNotReady() = showNotLoadedToast()

    private var userEditedName = false
    private var lastAutoName: String? = null
    private var settingAutoName = false

    // 搜索防抖：大列表逐字全量过滤+双列表刷新会卡输入，
    // 停顿 200ms 才应用最新查询，中间查询直接作废。
    private val searchHandler = Handler(Looper.getMainLooper())
    private var pendingSearch: Runnable? = null

    private lateinit var frontAdapter: ChainNodePickerAdapter
    private lateinit var landingAdapter: ChainNodePickerAdapter
    private lateinit var frontSelectedText: TextView
    private lateinit var landingSelectedText: TextView
    private lateinit var loadingText: TextView

    override fun ChainBean.init() {
        DataStore.profileName = name
        initialProxies = proxies?.toList() ?: emptyList()
        // 粘贴套用后 init 在已加载的页面上重跑：选中态按粘贴的链
        // 重置并重新加载，否则保存写的还是粘贴前的两段。首次加载
        // dataLoaded/modeRestored 皆 false，不动（loadData 完成时按
        // initialProxies 映射；粘贴发生在加载途中同理，
        // initialProxies 已更新）。旋转恢复后重载途中粘贴
        // modeRestored 为 true，也须重置，否则完成块按恢复态跳过
        // 映射、粘贴选中被旧选中盖掉。（链页粘贴入口已隐藏，此为
        // 防御性一致。）
        if (dataLoaded || modeRestored) {
            mode = ChainSelection.fromProxies(initialProxies)
            modeRestored = false
            dataLoaded = false
            loadFailed = false
        }
    }

    override fun ChainBean.serialize() {
        name = DataStore.profileName
        proxies = ChainSelection.serializeProxies(mode)
        initializeDefaultValues()
    }

    override fun PreferenceFragmentCompat.createPreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        addPreferencesFromResource(R.xml.chain_preferences)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.setTitle(R.string.chain_settings)

        if (savedInstanceState != null) {
            // 原链成员与改名状态无条件恢复：旋转后 init 不重跑，
            // 只改名放行靠 initialProxies 比对；加载完成前旋转时
            // mode 不保存（见 onSaveInstanceState），重建后 loadData
            // 按 initialProxies 映射选中，两段/多跳都不丢。
            if (savedInstanceState.containsKey(STATE_INITIAL)) {
                initialProxies =
                    savedInstanceState.getLongArray(STATE_INITIAL)?.toList() ?: emptyList()
            }
            userEditedName = savedInstanceState.getBoolean(STATE_USER_EDITED_NAME)
            lastAutoName = savedInstanceState.getString(STATE_LAST_AUTO_NAME)
            if (savedInstanceState.containsKey(STATE_MODE)) {
                modeRestored = true
                mode = if (savedInstanceState.getBoolean(STATE_MULTI)) {
                    ChainSelection.Mode.MultiHop(
                        savedInstanceState.getLongArray(STATE_MEMBERS)?.toList() ?: emptyList()
                    )
                } else {
                    ChainSelection.Mode.TwoSegment(
                        savedInstanceState.getLong(STATE_FRONT).takeIf { it != 0L },
                        savedInstanceState.getLong(STATE_LANDING).takeIf { it != 0L },
                    )
                }
            }
        }

        frontSelectedText = findViewById(R.id.chain_front_selected)
        landingSelectedText = findViewById(R.id.chain_landing_selected)

        // 加载态：数据回来前两区/多跳卡都不露（布局默认 gone），
        // 只显加载行；加载失败点它重试。
        loadingText = findViewById(R.id.chain_loading)
        loadingText.setOnClickListener {
            if (loadFailed && !dataLoaded) loadData()
        }

        frontAdapter = ChainNodePickerAdapter { id -> selectNode(front = true, id) }
        landingAdapter = ChainNodePickerAdapter { id -> selectNode(front = false, id) }
        findViewById<RecyclerView>(R.id.chain_front_list).apply {
            layoutManager = LinearLayoutManager(this@ChainSettingsActivity)
            adapter = frontAdapter
            itemAnimator = null
        }
        findViewById<RecyclerView>(R.id.chain_landing_list).apply {
            layoutManager = LinearLayoutManager(this@ChainSettingsActivity)
            adapter = landingAdapter
            itemAnimator = null
        }

        findViewById<EditText>(R.id.chain_search_input)
            .addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val query = s?.toString() ?: ""
                    pendingSearch?.let { searchHandler.removeCallbacks(it) }
                    val runnable = Runnable {
                        pendingSearch = null
                        frontAdapter.setQuery(query)
                        landingAdapter.setQuery(query)
                    }
                    pendingSearch = runnable
                    searchHandler.postDelayed(runnable, 200)
                }
            })

        findViewById<View>(R.id.chain_convert_button).setOnClickListener {
            confirmConvertMultiHop()
        }

        // 删除底部砖红卡：新建链隐藏，点击走原二次确认（含规则转移）；
        // 只在加载中（未加载完且未失败）挡下明示稍候，防加载途中误删/
        // 状态不一致；加载失败后放行走原二次确认——此前失败也挡，
        // 重试一直失败就永远删不掉这条链。
        findViewById<View>(R.id.chain_delete_card).apply {
            isVisible = DataStore.editingId != 0L
            setOnClickListener {
                if (DataStore.editingId == 0L) return@setOnClickListener
                if (!dataLoaded && !loadFailed) {
                    showNotLoadedToast()
                    return@setOnClickListener
                }
                DeleteConfirmationDialogFragment().apply {
                    arg(ProfileIdArg(DataStore.editingId, DataStore.editingGroup))
                    key()
                }.show(supportFragmentManager, null)
            }
        }
    }

    override fun onDestroy() {
        pendingSearch?.let { searchHandler.removeCallbacks(it) }
        pendingSearch = null
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // 加载完成前 mode 还是默认空两段，不保存 mode/STATE_MODE：
        // 存了重建后会误判已恢复、选中变空。此时只存
        // initialProxies，重建后 loadData 按它映射。已恢复的 mode
        // （重载途中再旋转）是可信选中态，照存。
        if (ChainSelection.shouldPersistMode(dataLoaded, modeRestored)) {
            outState.putBoolean(STATE_MODE, true)
            when (val current = mode) {
                is ChainSelection.Mode.MultiHop -> {
                    outState.putBoolean(STATE_MULTI, true)
                    outState.putLongArray(STATE_MEMBERS, current.memberIds.toLongArray())
                }
                is ChainSelection.Mode.TwoSegment -> {
                    outState.putBoolean(STATE_MULTI, false)
                    outState.putLong(STATE_FRONT, current.frontId ?: 0L)
                    outState.putLong(STATE_LANDING, current.landingId ?: 0L)
                }
            }
        }
        outState.putLongArray(STATE_INITIAL, initialProxies.toLongArray())
        outState.putBoolean(STATE_USER_EDITED_NAME, userEditedName)
        outState.putString(STATE_LAST_AUTO_NAME, lastAutoName)
    }

    override fun PreferenceFragmentCompat.viewCreated(view: View, savedInstanceState: Bundle?) {
        // 名称卡 Preference 列表在 NestedScrollView 里按内容高度展开。
        view.rootView.findViewById<RecyclerView>(R.id.recycler_view)?.apply {
            (layoutParams ?: LinearLayout.LayoutParams(-1, -2)).apply {
                height = -2
                layoutParams = this
            }
            isNestedScrollingEnabled = false
        }
        if (!dataLoaded) loadData()
    }

    private fun loadData() {
        if (dataLoaded || loading) return
        loading = true
        loadFailed = false
        runCatching { refreshModeUi() }.onFailure {
            Logs.e("ChainSettings refreshModeUi failed", it)
        }
        runOnDefaultDispatcher {
            try {
                val groups = RiftDatabase.groupDao.allGroups()
                val entities = RiftDatabase.proxyDao.getAll()
                    .sortedWith(compareBy({ it.groupId }, { it.userOrder }))
                val byId = entities.associateBy { it.id }
                val members = entities
                    .filter { it.type == ProxyEntity.TYPE_CHAIN }
                    .associate { it.id to (it.chainBean?.proxies?.toList() ?: emptyList()) }

                // 当前编辑的链不进选择列表（选自己必成环）；其它链可嵌套选。
                val selectable = entities.filter { it.id != DataStore.editingId }
                val byGroup = selectable.groupBy { it.groupId }
                val sections = ArrayList<ChainNodePickerAdapter.GroupSection>()
                for (group in groups) {
                    val nodes = byGroup[group.id].orEmpty()
                    if (nodes.isEmpty()) continue
                    sections.add(
                        ChainNodePickerAdapter.GroupSection(
                            group.id, group.displayName(), nodes.map { it.toNodeItem() }
                        )
                    )
                }
                val knownGroupIds = groups.map { it.id }.toSet()
                val orphans = selectable.filter { it.groupId !in knownGroupIds }
                if (orphans.isNotEmpty()) {
                    sections.add(
                        ChainNodePickerAdapter.GroupSection(
                            -1L, getString(R.string.group_default),
                            orphans.map { it.toNodeItem() }
                        )
                    )
                }

                onMainDispatcher {
                    entitiesById = byId
                    chainMembers = members
                    if (!modeRestored) {
                        mode = ChainSelection.fromProxies(initialProxies)
                    }
                    // 旧链非法选中态即时明示：成员已删/首=末/含环，
                    // 不等保存才拦。旋转恢复时首=末/含环已提示过不
                    // 重复弹；已删成员仍提示（置空只发生这一次）。
                    val issues = (mode as? ChainSelection.Mode.TwoSegment)?.let { two ->
                        val all = ChainSelection.selectionIssues(
                            two.frontId, two.landingId, { it in byId }, ::isCircular
                        )
                        if (modeRestored) {
                            all.filter {
                                it == ChainSelection.SelectionIssue.FRONT_DELETED ||
                                    it == ChainSelection.SelectionIssue.LANDING_DELETED
                            }
                        } else {
                            all
                        }
                    } ?: emptyList()
                    // 已被删掉的成员不算已选：置空并明示（见上），
                    // 不把悬空 id 静默写回（多跳只读卡除外，原样保留）。
                    (mode as? ChainSelection.Mode.TwoSegment)?.let { two ->
                        mode = ChainSelection.Mode.TwoSegment(
                            two.frontId?.takeIf { it in byId },
                            two.landingId?.takeIf { it in byId },
                        )
                    }
                    // dataLoaded 在 UI 完成（列表提交+界面刷新）之后
                    // 才置位：完成块任一步异常都落到 catch，状态回
                    // 未加载+加载失败、重试行可见，不出现「已加载却
                    // 报失败、无重试入口」的误报。loading 同步到
                    // 完成才清，防完成途中重复触发加载。
                    frontAdapter.submit(sections, frontId())
                    landingAdapter.submit(sections, landingId())
                    refreshModeUi(loaded = true)
                    dataLoaded = true
                    loadFailed = false
                    loading = false
                    if (issues.isNotEmpty() && !isFinishing && !isDestroyed) {
                        // 提示弹窗失败不回滚已完成的加载，只记日志。
                        runCatching { showIssuesDialog(issues) }
                            .onFailure { Logs.e("ChainSettings issues dialog failed", it) }
                    }
                }
            } catch (e: Exception) {
                Logs.e("ChainSettings loadData failed", e)
                onMainDispatcher {
                    try {
                        // 已置位 dataLoaded 的异常不误报加载失败
                        // （完成块置位后只剩已单独兜底的弹窗）。
                        if (!dataLoaded) {
                            loadFailed = true
                            // 重试入口必须留住：刷新失败也手动把
                            // 加载行显出来（点它重试）。
                            runCatching { refreshModeUi() }.onFailure {
                                Logs.e("ChainSettings refreshModeUi failed", it)
                                runCatching {
                                    loadingText.isVisible = true
                                    loadingText.setText(R.string.chain_load_failed)
                                }
                            }
                            if (!isFinishing && !isDestroyed) {
                                Toast.makeText(
                                    this@ChainSettingsActivity,
                                    R.string.chain_load_failed, Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    } finally {
                        loading = false
                    }
                }
            }
        }
    }

    private fun ProxyEntity.toNodeItem(): ChainNodePickerAdapter.NodeItem {
        val name = runCatching { displayName() }.getOrDefault("#$id")
        val type = runCatching { displayType() }.getOrDefault("")
        val address = runCatching { displayAddress() }.getOrDefault("")
        val sub = when {
            type.isNotBlank() && address.isNotBlank() -> "$type · $address"
            type.isNotBlank() -> type
            else -> address
        }
        return ChainNodePickerAdapter.NodeItem(id, name, sub)
    }

    private fun frontId(): Long? =
        (mode as? ChainSelection.Mode.TwoSegment)?.frontId

    private fun landingId(): Long? =
        (mode as? ChainSelection.Mode.TwoSegment)?.landingId

    private fun isCircular(candidateId: Long): Boolean =
        ChainSelection.chainContains(candidateId, DataStore.editingId) { chainMembers[it] }

    private fun selectNode(front: Boolean, id: Long) {
        val two = mode as? ChainSelection.Mode.TwoSegment ?: return
        // 同区重复点已选：无变化，不置 dirty。
        val newMode = ChainSelection.select(two, front, id) ?: return
        val swapped = id == if (front) two.landingId else two.frontId
        // 交换不引入新成员（集合不变），不查环；新选节点查环拦截。
        if (!swapped && isCircular(id)) {
            RiftAlertDialogBuilder(this)
                .setTitle(R.string.circular_reference)
                .setMessage(R.string.chain_circular_message)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        mode = newMode
        DataStore.dirty = true
        frontAdapter.setSelected(frontId())
        landingAdapter.setSelected(landingId())
        refreshSelectedLabels()
        if (swapped) {
            Toast.makeText(this, R.string.chain_swapped, Toast.LENGTH_SHORT).show()
        }
        val newLanding = landingId()
        if (newLanding != null && newLanding != two.landingId) {
            maybeAutoName(newLanding)
        }
    }

    /** 新建链选中落地后自动预填「链·落地名」（中间点不带空格，链名紧凑），用户改过名不覆盖。 */
    private fun maybeAutoName(landingId: Long) {
        if (DataStore.editingId != 0L) return
        if (!ChainSelection.shouldAutoName(
                DataStore.profileName, userEditedName, lastAutoName
            )
        ) return
        val landingName = entitiesById[landingId]
            ?.let { runCatching { it.displayName() }.getOrNull() } ?: return
        val autoName = getString(R.string.chain_default_name, landingName)
        settingAutoName = true
        try {
            val preference = runCatching {
                child.findPreference<EditTextPreference>(Key.PROFILE_NAME)
            }.getOrNull()
            if (preference != null) {
                preference.text = autoName
            } else {
                DataStore.profileName = autoName
            }
        } finally {
            settingAutoName = false
        }
        lastAutoName = autoName
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        super.onPreferenceDataStoreChanged(store, key)
        if (key == Key.PROFILE_NAME && !settingAutoName) {
            userEditedName = true
        }
    }

    private fun refreshSelectedLabels() {
        frontSelectedText.text = selectedLabel(frontId())
        landingSelectedText.text = selectedLabel(landingId())
    }

    private fun selectedLabel(id: Long?): String {
        if (id == null) return getString(R.string.chain_not_selected)
        val entity = entitiesById[id] ?: return getString(R.string.route_profile_deleted)
        return runCatching { entity.displayName() }.getOrDefault("#$id")
    }

    // loaded=true 供 loadData 完成块在 dataLoaded 置位前先按已
    // 加载呈现（UI 成功后才置位，见 loadData）。
    private fun refreshModeUi(loaded: Boolean = dataLoaded) {
        if (!loaded) {
            // 加载前/加载失败：两区与多跳卡都不露，只显加载行
            // （多跳链加载前不闪现两段 UI；失败行可点重试）。
            findViewById<View>(R.id.chain_search_bar).isVisible = false
            findViewById<View>(R.id.chain_front_card).isVisible = false
            findViewById<View>(R.id.chain_landing_card).isVisible = false
            findViewById<View>(R.id.chain_multi_card).isVisible = false
            loadingText.isVisible = true
            loadingText.setText(
                if (loadFailed) R.string.chain_load_failed else R.string.chain_loading
            )
            return
        }
        loadingText.isVisible = false
        val multi = mode as? ChainSelection.Mode.MultiHop
        findViewById<View>(R.id.chain_search_bar).isVisible = multi == null
        findViewById<View>(R.id.chain_front_card).isVisible = multi == null
        findViewById<View>(R.id.chain_landing_card).isVisible = multi == null
        findViewById<View>(R.id.chain_multi_card).isVisible = multi != null
        refreshSelectedLabels()
        if (multi != null) {
            findViewById<TextView>(R.id.chain_multi_title).text =
                getString(R.string.chain_multi_hop_title, multi.memberIds.size)
            val container = findViewById<LinearLayout>(R.id.chain_multi_members)
            container.removeAllViews()
            val inflater = LayoutInflater.from(this)
            multi.memberIds.forEachIndexed { index, memberId ->
                val row = inflater.inflate(R.layout.layout_chain_node_row, container, false)
                val entity = entitiesById[memberId]
                row.findViewById<TextView>(R.id.node_name).text =
                    "${index + 1}. ${selectedLabel(memberId)}"
                val sub = entity?.let { it.toNodeItem().sub } ?: ""
                row.findViewById<TextView>(R.id.node_sub).apply {
                    text = sub
                    isVisible = sub.isNotBlank()
                }
                container.addView(row)
            }
        }
    }

    private fun issueText(issue: ChainSelection.SelectionIssue): String = getString(
        when (issue) {
            ChainSelection.SelectionIssue.FRONT_DELETED -> R.string.chain_front_deleted
            ChainSelection.SelectionIssue.LANDING_DELETED -> R.string.chain_landing_deleted
            ChainSelection.SelectionIssue.SAME_NODE -> R.string.chain_same_node
            ChainSelection.SelectionIssue.FRONT_CIRCULAR -> R.string.chain_front_circular
            ChainSelection.SelectionIssue.LANDING_CIRCULAR -> R.string.chain_landing_circular
        }
    )

    private fun showIssuesDialog(issues: List<ChainSelection.SelectionIssue>) {
        RiftAlertDialogBuilder(this)
            .setTitle(R.string.chain_check_members)
            .setMessage(issues.joinToString("\n") { issueText(it) })
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun confirmConvertMultiHop() {
        val multi = mode as? ChainSelection.Mode.MultiHop ?: return
        // 转两段非法态写进确认文案：首/末已删（转后变未选）、
        // 首=末、首/末含环，哪段有问题当场说清，不等保存才拦。
        val issues = ChainSelection.convertIssues(
            multi.memberIds, { it in entitiesById }, ::isCircular
        )
        val message = buildString {
            append(
                getString(
                    R.string.chain_convert_confirm_message,
                    (multi.memberIds.size - 2).coerceAtLeast(0),
                )
            )
            if (issues.isNotEmpty()) {
                append("\n\n")
                append(issues.joinToString("\n") { issueText(it) })
            }
        }
        RiftAlertDialogBuilder(this)
            .setTitle(R.string.chain_convert_two_segment)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val converted = ChainSelection.convertMultiHop(multi.memberIds)
                mode = ChainSelection.Mode.TwoSegment(
                    converted.frontId?.takeIf { it in entitiesById },
                    converted.landingId?.takeIf { it in entitiesById },
                )
                DataStore.dirty = true
                frontAdapter.setSelected(frontId())
                landingAdapter.setSelected(landingId())
                refreshModeUi()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        // ✓ 在 Preference fragment 挂载前也可见：未加载完先拦下明示，
        // 不走 child 转发（fragment 还不在时转发会崩）。
        if (item.itemId == R.id.action_apply && !dataLoaded) {
            showNotLoadedToast()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun showNotLoadedToast() {
        Toast.makeText(
            this,
            if (loadFailed) R.string.chain_load_failed else R.string.chain_loading_wait,
            Toast.LENGTH_SHORT
        ).show()
    }

    override suspend fun saveAndExit() {
        // 数据未加载完不保存：选中态还没映射/校验，保存会把空段
        // 或旧状态写回去。明示稍候，留在页面。
        if (!dataLoaded) {
            onMainDispatcher { showNotLoadedToast() }
            return
        }
        val two = mode as? ChainSelection.Mode.TwoSegment
        if (two != null) {
            // 旧 1 跳/空链未改成员只改名放行；改了成员按两段校验。
            val validation = ChainSelection.validateForSave(
                two, initialProxies, DataStore.editingId != 0L, ::isCircular
            )
            if (validation != ChainSelection.Validation.OK) {
                onMainDispatcher { showValidation(validation) }
                return
            }
        }
        super.saveAndExit()
    }

    private fun showValidation(validation: ChainSelection.Validation) {
        when (validation) {
            ChainSelection.Validation.MISSING_FRONT ->
                Toast.makeText(this, R.string.chain_missing_front, Toast.LENGTH_SHORT).show()
            ChainSelection.Validation.MISSING_LANDING ->
                Toast.makeText(this, R.string.chain_missing_landing, Toast.LENGTH_SHORT).show()
            ChainSelection.Validation.MISSING_BOTH ->
                Toast.makeText(this, R.string.chain_missing_both, Toast.LENGTH_SHORT).show()
            ChainSelection.Validation.SAME_NODE ->
                Toast.makeText(this, R.string.chain_same_node, Toast.LENGTH_SHORT).show()
            ChainSelection.Validation.CIRCULAR ->
                RiftAlertDialogBuilder(this)
                    .setTitle(R.string.circular_reference)
                    .setMessage(R.string.chain_circular_message)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            ChainSelection.Validation.OK -> Unit
        }
    }

    companion object {
        private const val STATE_MODE = "chainMode"
        private const val STATE_MULTI = "chainMulti"
        private const val STATE_MEMBERS = "chainMembers"
        private const val STATE_FRONT = "chainFront"
        private const val STATE_LANDING = "chainLanding"
        private const val STATE_INITIAL = "chainInitial"
        private const val STATE_USER_EDITED_NAME = "chainUserEditedName"
        private const val STATE_LAST_AUTO_NAME = "chainLastAutoName"
    }
}

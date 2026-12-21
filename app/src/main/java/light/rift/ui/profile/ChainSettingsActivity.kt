package light.rift.ui.profile

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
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
import light.rift.ktx.RiftAlertDialogBuilder
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.runOnDefaultDispatcher

/**
 * 链设置图形化（2026-12-21，驿站式）：名称卡 + 前置节点（先拨号）
 * 单选卡 + 落地节点（最终出口）单选卡，分组默认折叠、搜索过滤，
 * 选中打勾。数据层零改动，落盘 ChainBean.proxies=[前置id, 落地id]；
 * 旧多跳链（>2 跳）只读呈现、保存原样，可确认后转两段。
 */
class ChainSettingsActivity : ProfileSettingsActivity<ChainBean>(R.layout.layout_chain_settings) {

    // 套卡片模板顶栏（✕+✓）与名称卡样式；更多操作/删除卡不追加进
    // Preference 区，删除按钮在本页底部自定义区。
    override val appendTemplateActions: Boolean = false

    override fun createEntity() = ChainBean()

    private var initialProxies: List<Long> = emptyList()
    private var mode: ChainSelection.Mode = ChainSelection.Mode.TwoSegment(null, null)
    private var modeRestored = false
    private var dataLoaded = false

    private var entitiesById: Map<Long, ProxyEntity> = emptyMap()
    private var chainMembers: Map<Long, List<Long>> = emptyMap()

    private var userEditedName = false
    private var lastAutoName: String? = null
    private var settingAutoName = false

    private lateinit var frontAdapter: ChainNodePickerAdapter
    private lateinit var landingAdapter: ChainNodePickerAdapter
    private lateinit var frontSelectedText: TextView
    private lateinit var landingSelectedText: TextView

    override fun ChainBean.init() {
        DataStore.profileName = name
        initialProxies = proxies?.toList() ?: emptyList()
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

        if (savedInstanceState != null && savedInstanceState.containsKey(STATE_MODE)) {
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
            userEditedName = savedInstanceState.getBoolean(STATE_USER_EDITED_NAME)
            lastAutoName = savedInstanceState.getString(STATE_LAST_AUTO_NAME)
        }

        frontSelectedText = findViewById(R.id.chain_front_selected)
        landingSelectedText = findViewById(R.id.chain_landing_selected)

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
                    frontAdapter.setQuery(query)
                    landingAdapter.setQuery(query)
                }
            })

        findViewById<View>(R.id.chain_convert_button).setOnClickListener {
            confirmConvertMultiHop()
        }

        // 删除底部砖红卡：新建链隐藏，点击走原二次确认（含规则转移）。
        findViewById<View>(R.id.chain_delete_card).apply {
            isVisible = DataStore.editingId != 0L
            setOnClickListener {
                if (DataStore.editingId != 0L) {
                    DeleteConfirmationDialogFragment().apply {
                        arg(ProfileIdArg(DataStore.editingId, DataStore.editingGroup))
                        key()
                    }.show(supportFragmentManager, null)
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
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
        outState.putBoolean(STATE_USER_EDITED_NAME, userEditedName)
        outState.putString(STATE_LAST_AUTO_NAME, lastAutoName)
    }

    override fun PreferenceFragmentCompat.viewCreated(view: View, savedInstanceState: Bundle?) {
        // 名称卡 Preference 列表在 ScrollView 里按内容高度展开。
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
        runOnDefaultDispatcher {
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
                // 已被删掉的成员不算已选：置空，保存时明示缺哪段，
                // 不把悬空 id 静默写回（多跳只读卡除外，原样保留）。
                (mode as? ChainSelection.Mode.TwoSegment)?.let { two ->
                    mode = ChainSelection.Mode.TwoSegment(
                        two.frontId?.takeIf { it in byId },
                        two.landingId?.takeIf { it in byId },
                    )
                }
                dataLoaded = true
                frontAdapter.submit(sections, frontId())
                landingAdapter.submit(sections, landingId())
                refreshModeUi()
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
        val otherId = if (front) two.landingId else two.frontId
        if (id == otherId) {
            Toast.makeText(this, R.string.chain_same_node, Toast.LENGTH_SHORT).show()
            return
        }
        if (isCircular(id)) {
            RiftAlertDialogBuilder(this)
                .setTitle(R.string.circular_reference)
                .setMessage(R.string.chain_circular_message)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        mode = if (front) two.copy(frontId = id) else two.copy(landingId = id)
        DataStore.dirty = true
        frontAdapter.setSelected(frontId())
        landingAdapter.setSelected(landingId())
        refreshSelectedLabels()
        if (!front) maybeAutoName(id)
    }

    /** 新建链选中落地后自动预填「链 · 落地名」，用户改过名不覆盖。 */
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

    private fun refreshModeUi() {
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

    private fun confirmConvertMultiHop() {
        val multi = mode as? ChainSelection.Mode.MultiHop ?: return
        RiftAlertDialogBuilder(this)
            .setTitle(R.string.chain_convert_two_segment)
            .setMessage(
                getString(
                    R.string.chain_convert_confirm_message,
                    (multi.memberIds.size - 2).coerceAtLeast(0),
                )
            )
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

    override suspend fun saveAndExit() {
        val two = mode as? ChainSelection.Mode.TwoSegment
        if (two != null) {
            val validation = ChainSelection.validate(
                two.frontId, two.landingId, ::isCircular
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
        private const val STATE_USER_EDITED_NAME = "chainUserEditedName"
        private const val STATE_LAST_AUTO_NAME = "chainLastAutoName"
    }
}

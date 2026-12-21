package light.rift.ui

import android.app.Activity
import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.os.Parcelable
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Toast
import androidx.activity.result.component1
import androidx.activity.result.component2
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.LayoutRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceDataStore
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.SwitchPreference
import com.github.shadowsocks.plugin.Empty
import com.github.shadowsocks.plugin.fragment.AlertDialogFragment
import light.rift.ktx.RiftAlertDialogBuilder
import light.rift.ktx.applyGlassToPreferenceDialog
import light.rift.Key
import light.rift.R
import light.rift.RiftApp
import light.rift.database.DataStore
import light.rift.database.ProfileManager
import light.rift.database.RuleEntity
import light.rift.database.RiftDatabase
import light.rift.database.preference.OnPreferenceDataStoreChangeListener
import light.rift.ktx.Logs
import light.rift.ktx.app
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.runOnDefaultDispatcher
import light.rift.utils.PackageCache
import light.rift.widget.AppListPreference
import light.rift.widget.ListListener
import light.rift.widget.OutboundPreference
import kotlinx.parcelize.Parcelize
import light.rift.core.ui.EditConfigPreference

@Suppress("UNCHECKED_CAST")
class RouteSettingsActivity(
    @LayoutRes resId: Int = R.layout.layout_settings_activity,
) : ThemedActivity(resId),
    OnPreferenceDataStoreChangeListener {

    fun init(packageName: String?) {
        RuleEntity().apply {
            if (!packageName.isNullOrBlank()) {
                packages = setOf(packageName)
                name = app.getString(R.string.route_for, PackageCache.loadLabel(packageName))
            }
        }.init()
    }

    fun RuleEntity.init() {
        DataStore.routeName = name
        DataStore.serverConfig = config
        DataStore.routeDomain = domains
        DataStore.routeIP = ip
        DataStore.routePort = port
        DataStore.routeSourcePort = sourcePort
        DataStore.routeNetwork = network
        DataStore.routeSource = source
        DataStore.routeProtocol = protocol
        DataStore.routeOutboundRule = outbound
        DataStore.routeOutbound = when (outbound) {
            0L -> 0
            -1L -> 1
            -2L -> 2
            // Batch 2 item 5: group sentinel (<= -10000) maps to value 4.
            else -> if (light.rift.fmt.outboundGroupId(outbound) != null) 4 else 3
        }
        DataStore.routePackages = packages.joinToString("\n")
    }

    fun RuleEntity.serialize() {
        name = DataStore.routeName
        config = DataStore.serverConfig
        domains = DataStore.routeDomain
        ip = DataStore.routeIP
        port = DataStore.routePort
        sourcePort = DataStore.routeSourcePort
        network = DataStore.routeNetwork
        source = DataStore.routeSource
        protocol = DataStore.routeProtocol
        outbound = when (DataStore.routeOutbound) {
            0 -> 0L
            1 -> -1L
            2 -> -2L
            // Values 3 (profile) and 4 (group) both keep the stored id:
            // a profile id, or a group sentinel from routeOutboundRule.
            else -> DataStore.routeOutboundRule
        }
        packages = DataStore.routePackages.split("\n").filter { it.isNotBlank() }.toSet()

        if (DataStore.editingId == 0L) {
            enabled = true
        }
    }

    private lateinit var editConfigPreference: EditConfigPreference

    fun needSave(): Boolean {
        return DataStore.dirty
    }

    fun PreferenceFragmentCompat.createPreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        addPreferencesFromResource(R.xml.route_preferences)
        applyCardStyling()

        // 删除规则底部按钮：二次确认弹窗（原顶栏垃圾桶同流程）；
        // 新建规则（id=0）隐藏，见 refreshDeleteVisibility。
        findPreference<Preference>("deleteRoute")?.setOnPreferenceClickListener {
            if (DataStore.editingId != 0L) {
                DeleteConfirmationDialogFragment().apply {
                    arg(ProfileIdArg(DataStore.editingId))
                    key()
                }.show(childFragmentManager, null)
            }
            true
        }
        refreshDeleteVisibility()

        editConfigPreference = findPreference(Key.SERVER_CONFIG)!!
    }

    // 路由规则编辑卡片化（2026-12-21，与分组设置同法）：分组标题进
    // 卡内、行套图标块布局、可跳转项右侧箭头；删除按钮套砖红居中
    // 布局。卡片背景由 SettingsCardItemDecoration 画。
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
                    pref.key == "deleteRoute" ->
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

    // 删除按钮显隐：新建规则无可删，其余显示。旋转重建时
    // createPreferences 可能先于 editingId 恢复，fragment onResume
    // 再刷一次兜底。
    fun PreferenceFragmentCompat.refreshDeleteVisibility() {
        findPreference<Preference>("deleteRoute")?.isVisible =
            DataStore.editingId != 0L
    }

    override fun onResume() {
        super.onResume()

        if (::editConfigPreference.isInitialized) {
            editConfigPreference.notifyChanged()
        }
    }

    val selectProfileForAdd = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { (resultCode, data) ->
        if (resultCode == Activity.RESULT_OK) runOnDefaultDispatcher {
            val profile = ProfileManager.getProfile(
                data!!.getLongExtra(
                    ProfileSelectActivity.EXTRA_PROFILE_ID, 0
                )
            ) ?: return@runOnDefaultDispatcher
            DataStore.routeOutboundRule = profile.id
            onMainDispatcher {
                outbound.value = "3"
            }
        }
    }

    val selectAppList = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { (_, _) ->
        apps.postUpdate()
    }

    lateinit var outbound: OutboundPreference
    lateinit var apps: AppListPreference

    fun PreferenceFragmentCompat.viewCreated(view: View, savedInstanceState: Bundle?) {
        outbound = findPreference(Key.ROUTE_OUTBOUND)!!
        apps = findPreference(Key.ROUTE_PACKAGES)!!

        outbound.setOnPreferenceChangeListener { _, newValue ->
            if (newValue.toString() == "3") {
                selectProfileForAdd.launch(
                    Intent(
                        this@RouteSettingsActivity, ProfileSelectActivity::class.java
                    )
                )
                false
            } else if (newValue.toString() == "4") {
                // Batch 2 item 5: pick a group; the stored value is the
                // group sentinel, resolved by ConfigBuilder at start.
                runOnDefaultDispatcher {
                    val groups = RiftDatabase.groupDao.allGroups()
                    onMainDispatcher {
                        if (groups.isEmpty()) {
                            Toast.makeText(
                                this@RouteSettingsActivity,
                                R.string.route_group_none,
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            val names = groups.map { it.displayName() }.toTypedArray()
                            RiftAlertDialogBuilder(this@RouteSettingsActivity)
                                .setTitle(R.string.route_group_pick)
                                .setItems(names) { _, which ->
                                    DataStore.routeOutboundRule =
                                        light.rift.fmt.groupOutboundId(groups[which].id)
                                    outbound.value = "4"
                                }
                                .setNegativeButton(android.R.string.cancel, null)
                                .show()
                        }
                    }
                }
                false
            } else {
                true
            }
        }

        apps.setOnPreferenceClickListener {
            selectAppList.launch(
                Intent(
                    this@RouteSettingsActivity, AppListActivity::class.java
                )
            )
            true
        }
    }

    fun displayPreferenceDialog(preference: Preference): Boolean {
        return false
    }

    class UnsavedChangesDialogFragment : AlertDialogFragment<Empty, Empty>() {
        override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
            setTitle(R.string.unsaved_changes_prompt)
            setPositiveButton(R.string.yes) { _, _ ->
                runOnDefaultDispatcher {
                    (requireActivity() as RouteSettingsActivity).saveAndExit()
                }
            }
            setNegativeButton(R.string.no) { _, _ ->
                requireActivity().finish()
            }
            setNeutralButton(android.R.string.cancel, null)
        }
    }

    @Parcelize
    data class ProfileIdArg(val ruleId: Long) : Parcelable
    class DeleteConfirmationDialogFragment : AlertDialogFragment<ProfileIdArg, Empty>() {
        override fun AlertDialog.Builder.prepare(listener: DialogInterface.OnClickListener) {
            setTitle(R.string.delete_route_prompt)
            setPositiveButton(R.string.yes) { _, _ ->
                runOnDefaultDispatcher {
                    ProfileManager.deleteRule(arg.ruleId)
                }
                requireActivity().finish()
            }
            setNegativeButton(R.string.no, null)
        }
    }

    companion object {
        const val EXTRA_ROUTE_ID = "id"
        const val EXTRA_PACKAGE_NAME = "pkg"
    }

    // 异步加载守卫：实体 init 完成、表单 fragment 挂载前 loaded=false，
    // ✓/✕/返回一律拦截明示稍候——此前 ✓ 转发 child 强转 null 崩溃，
    // ✕/返回读到上一页残留 dirty 误弹未保存、点是还会把上一页缓存
    // serialize 进当前规则（与 ChainSettingsActivity 守卫同法）。
    private var loaded = false

    private fun showNotLoadedToast() {
        Toast.makeText(this, R.string.chain_loading_wait, Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.cag_route)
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
            val editingId = intent.getLongExtra(EXTRA_ROUTE_ID, 0L)
            DataStore.editingId = editingId
            runOnDefaultDispatcher {
                if (editingId == 0L) {
                    init(intent.getStringExtra(EXTRA_PACKAGE_NAME))
                } else {
                    val ruleEntity = RiftDatabase.rulesDao.getById(editingId)
                    if (ruleEntity == null) {
                        onMainDispatcher {
                            finish()
                        }
                        return@runOnDefaultDispatcher
                    }
                    ruleEntity.init()
                }

                onMainDispatcher {
                    supportFragmentManager.beginTransaction()
                        .replace(R.id.settings, MyPreferenceFragmentCompat())
                        .commit()
                    // 同步执行挂载再置 loaded：commit 只是排队，loaded
                    // 先置位的话事务执行前点 ✓ 仍会转发到不存在的
                    // child 崩溃。
                    supportFragmentManager.executePendingTransactions()
                    loaded = true

                    DataStore.dirty = false
                    DataStore.profileCacheStore.registerChangeListener(this@RouteSettingsActivity)
                }
            }


        } else {
            // 旋转重建也要重注册 dirty 监听（注册只在首次创建的异步
            // 加载回调里走，与 GroupSettingsActivity 同法），否则旋转后
            // 改任何设置都不置 dirty，保存直接退出/返回不弹未保存提示、
            // 改动静默丢失。dirty 本身不重置，保留旋转前状态。
            // 表单 fragment 由系统恢复，视为已加载，不拦 ✓/✕/返回。
            loaded = true
            DataStore.profileCacheStore.registerChangeListener(this)
        }

    }

    suspend fun saveAndExit() {

        // 未加载完不保存：缓存里还是上一页的值，serialize 会写进当前规则。
        if (!loaded) {
            onMainDispatcher { showNotLoadedToast() }
            return
        }

        if (!needSave()) {
            onMainDispatcher {
                RiftAlertDialogBuilder(this@RouteSettingsActivity).setTitle(R.string.empty_route)
                    .setMessage(R.string.empty_route_notice)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
            return
        }

        val editingId = DataStore.editingId
        if (editingId == 0L) {
            if (intent.hasExtra(EXTRA_PACKAGE_NAME)) {
                setResult(RESULT_OK, Intent())
            }

            ProfileManager.createRule(RuleEntity().apply { serialize() })
        } else {
            val entity = RiftDatabase.rulesDao.getById(DataStore.editingId)
            if (entity == null) {
                finish()
                return
            }
            ProfileManager.updateRule(entity.apply { serialize() })
        }
        finish()

    }

    val child by lazy { supportFragmentManager.findFragmentById(R.id.settings) as MyPreferenceFragmentCompat }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        // 2026-12-21 重构：顶栏只留保存 ✓。删除挪页面底部按钮；
        // 原 ⋮ 里唯一的「从剪贴板粘贴」在本页无处理函数，是死项，去掉。
        menuInflater.inflate(R.menu.route_config_menu, menu)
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

        var activity: RouteSettingsActivity? = null

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            preferenceManager.preferenceDataStore = DataStore.profileCacheStore
            try {
                activity = (requireActivity() as RouteSettingsActivity).apply {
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

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)

            // 卡片分组装饰（标题入卡）+ 关框架分隔线，与分组设置同法。
            listView.addItemDecoration(
                SettingsCardItemDecoration(requireContext(), headerInsideCard = true)
            )
            setDivider(null)

            ViewCompat.setOnApplyWindowInsetsListener(listView, ListListener)

            activity?.apply {
                viewCreated(view, savedInstanceState)
            }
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
                "\u2022".repeat(text.length)
            }
        }

    }

}
package light.rift.ui

import android.content.Context
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import light.rift.R
import light.rift.core.ServiceMap
import light.rift.database.RiftDatabase
import light.rift.database.RuleEntity
import light.rift.fmt.groupOutboundId
import light.rift.ktx.RiftAlertDialogBuilder
import light.rift.ktx.dp2px
import light.rift.ktx.onMainDispatcher
import light.rift.ktx.runOnDefaultDispatcher
import light.rift.ktx.tryToShow

/**
 * -115 A9：删节点时引用它的规则转移出口。三路共用：列表单删
 * （ConfigurationFragment）、三个批量删除动作、编辑页删除
 * （ProfileSettingsActivity.DeleteConfirmationDialogFragment）。
 *
 * 流程：先列出引用规则（确认删），再选转移目标（代理/直连/拦截/
 * 分组…/节点…），选定后才由调用方执行删除 + 改规则；中途取消
 * = 不删。分组/节点选择器照 RouteFragment.pickGroup/pickProfile
 * 的写法复用（setItems 列表、节点名后挂分组），不重造；节点候选
 * 同样走 ServiceMap.eligibleProfiles（滤掉链式成员），再排除正
 * 被删的节点本身。
 */
object RuleTransferDialog {

    /** 规则列表封顶条数，照批量动作确认框的写法，超出只留一行省略号。 */
    private const val MAX_RULES_SHOWN = 20

    fun show(
        context: Context,
        rules: List<RuleEntity>,
        excludeProfileIds: Set<Long>,
        onTarget: (Long) -> Unit,
    ) {
        // 规则名只做列表（自定义 view）：AlertDialog 上 setMessage +
        // setItems 并存时列表会被静默丢掉，所以不用 setMessage。
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp2px(24), dp2px(4), dp2px(24), dp2px(4))
            rules.take(MAX_RULES_SHOWN).forEach { rule ->
                addView(TextView(context).apply {
                    text = rule.displayName()
                    setPadding(0, dp2px(6), 0, dp2px(6))
                })
            }
            if (rules.size > MAX_RULES_SHOWN) {
                addView(TextView(context).apply {
                    text = "......"
                    setPadding(0, dp2px(6), 0, dp2px(6))
                })
            }
        }
        val view = ScrollView(context).apply { addView(list) }
        RiftAlertDialogBuilder(context)
            .setTitle(context.getString(R.string.rule_transfer_title, rules.size))
            .setView(view)
            .setPositiveButton(R.string.rule_transfer_pick_target) { _, _ ->
                pickTarget(context, excludeProfileIds, onTarget)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
            .tryToShow()
    }

    private fun pickTarget(
        context: Context,
        excludeProfileIds: Set<Long>,
        onTarget: (Long) -> Unit,
    ) {
        val items = arrayOf(
            context.getString(R.string.route_proxy),
            context.getString(R.string.route_bypass),
            context.getString(R.string.route_block),
            context.getString(R.string.route_group),
            context.getString(R.string.route_profile),
        )
        RiftAlertDialogBuilder(context)
            .setTitle(R.string.rule_transfer_target_title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> onTarget(0L)
                    1 -> onTarget(-1L)
                    2 -> onTarget(-2L)
                    3 -> pickGroup(context, onTarget)
                    4 -> pickProfile(context, excludeProfileIds, onTarget)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
            .tryToShow()
    }

    /** 分组选择器：照 RouteFragment.pickGroup 的写法（setItems 列表）。 */
    private fun pickGroup(context: Context, onTarget: (Long) -> Unit) {
        runOnDefaultDispatcher {
            val groups = RiftDatabase.groupDao.allGroups()
            onMainDispatcher {
                if (groups.isEmpty()) {
                    Toast.makeText(context, R.string.route_group_none, Toast.LENGTH_SHORT).show()
                    return@onMainDispatcher
                }
                val names = groups.map { it.displayName() }.toTypedArray()
                RiftAlertDialogBuilder(context)
                    .setTitle(R.string.route_group_pick)
                    .setItems(names) { _, which ->
                        onTarget(groupOutboundId(groups[which].id))
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .create()
                    .tryToShow()
            }
        }
    }

    /** 节点选择器：照 RouteFragment.pickProfile 的写法（节点名后挂分组）；
     * 正被删的节点排除在外，选不到自己。 */
    private fun pickProfile(
        context: Context,
        excludeProfileIds: Set<Long>,
        onTarget: (Long) -> Unit,
    ) {
        runOnDefaultDispatcher {
            val profiles = ServiceMap.eligibleProfiles()
                .filter { it.id !in excludeProfileIds }
            val groupNames = RiftDatabase.groupDao.allGroups()
                .associate { it.id to it.displayName() }
            onMainDispatcher {
                if (profiles.isEmpty()) {
                    Toast.makeText(
                        context, R.string.service_map_profile_none, Toast.LENGTH_SHORT
                    ).show()
                    return@onMainDispatcher
                }
                val names = profiles.map { profile ->
                    val group = groupNames[profile.groupId]
                    if (group.isNullOrBlank()) profile.displayName()
                    else "${profile.displayName()}（$group）"
                }.toTypedArray()
                RiftAlertDialogBuilder(context)
                    .setTitle(R.string.service_map_profile_pick)
                    .setItems(names) { _, which ->
                        onTarget(profiles[which].id)
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .create()
                    .tryToShow()
            }
        }
    }
}

package light.rift.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.RecyclerView
import light.rift.R
import light.rift.ktx.FixedLinearLayoutManager

// 设置分类总表（2026-11-11 -9 起，2026-12-21 设置整理精简为 6 项）：
// 每项一张独立小卡片、无副标题。点一行进该分类子页，返回键回总表。
// hub 只是导航入口，不用 Preference 框架，改用普通 Fragment + RecyclerView。
// 页底用 colorPrimary（白天 #F2F4F3、夜间 #121212），跟备份页一致；
// 背景只设在 hub 自己的根视图上，不碰共用的 layout_config_settings，
// 所以分类子页的偏好列表底色保持原样。
// 364：顶部搜索框跨六个子页搜设置项（SettingsSearch 解析
// settings_*.xml 建索引），输入后列表切结果，点结果进对应
// 子页并滚动高亮该项；清空回分类总表。
class SettingsHubFragment : Fragment() {

    // 分类与标题一一对应（标题取自 SettingsPreferenceFragment.Category.titleRes，
    // 跟 settings_*.xml 里的分类标题是同一批字符串）。
    private val categories = listOf(
        SettingsPreferenceFragment.Category.GENERAL,
        SettingsPreferenceFragment.Category.ROUTE,
        SettingsPreferenceFragment.Category.DNS,
        SettingsPreferenceFragment.Category.PROTOCOL,
        SettingsPreferenceFragment.Category.INBOUND,
        SettingsPreferenceFragment.Category.MISC,
    )

    // 搜索索引懒建：进设置页不搜就不解析 XML，第一次输入才建。
    private var searchIndex: List<SettingsSearch.Entry>? = null
    private var results: List<SettingsSearch.Entry>? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View? = inflater.inflate(R.layout.layout_settings_hub, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val list = view.findViewById<RecyclerView>(R.id.hub_list)
        list.layoutManager = FixedLinearLayoutManager(list)
        val adapter = HubAdapter()
        list.adapter = adapter
        val empty = view.findViewById<TextView>(R.id.hub_search_empty)
        view.findViewById<EditText>(R.id.hub_search)
            .addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val query = s?.toString().orEmpty()
                    results = if (query.isBlank()) {
                        null
                    } else {
                        val index = searchIndex
                            ?: SettingsSearch.buildIndex(requireContext())
                                .also { searchIndex = it }
                        SettingsSearch.search(index, query)
                    }
                    empty.visibility =
                        if (results?.isEmpty() == true) View.VISIBLE else View.GONE
                    adapter.notifyDataSetChanged()
                }
            })
    }

    private inner class HubAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemViewType(position: Int): Int =
            if (results == null) TYPE_CATEGORY else TYPE_RESULT

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == TYPE_CATEGORY) {
                HubHolder(inflater.inflate(R.layout.item_settings_hub, parent, false))
            } else {
                ResultHolder(
                    inflater.inflate(R.layout.item_settings_search_result, parent, false)
                )
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val currentResults = results
            if (currentResults == null) {
                val category = categories[position]
                holder as HubHolder
                holder.title.setText(category.titleRes)
                holder.icon.setImageResource(categoryIcon(category))
                holder.itemView.setOnClickListener {
                    (activity as MainActivity?)?.displayFragment(
                        SettingsCategoryFragment.newInstance(category)
                    )
                }
            } else {
                val entry = currentResults[position]
                holder as ResultHolder
                holder.title.text = entry.title
                holder.subtitle.text = listOf(entry.categoryTitle, entry.groupTitle)
                    .filter { it.isNotBlank() }
                    .joinToString(" · ")
                holder.itemView.setOnClickListener { item ->
                    // 跳子页前收键盘，不让键盘盖住定位到的行。
                    val imm = item.context
                        .getSystemService(Context.INPUT_METHOD_SERVICE)
                        as? InputMethodManager
                    imm?.hideSoftInputFromWindow(item.windowToken, 0)
                    (activity as MainActivity?)?.displayFragment(
                        SettingsCategoryFragment.newInstance(entry.category, entry.key)
                    )
                }
            }
        }

        override fun getItemCount(): Int = results?.size ?: categories.size

        inner class HubHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val icon: ImageView = itemView.findViewById(R.id.hub_icon)
            val title: TextView = itemView.findViewById(R.id.hub_title)
        }

        inner class ResultHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val title: TextView = itemView.findViewById(R.id.search_result_title)
            val subtitle: TextView = itemView.findViewById(R.id.search_result_subtitle)
        }
    }

    // 分类图标（201 第 5 批，提案表末）：与各子页内图标不重，
    // 盾牌只留路由页系统流量保护一处，hub 不用盾。
    private fun categoryIcon(
        category: SettingsPreferenceFragment.Category,
    ): Int = when (category) {
        SettingsPreferenceFragment.Category.GENERAL -> R.drawable.ic_action_settings
        SettingsPreferenceFragment.Category.ROUTE -> R.drawable.ic_maps_directions
        SettingsPreferenceFragment.Category.DNS -> R.drawable.ic_action_dns
        SettingsPreferenceFragment.Category.PROTOCOL -> R.drawable.ic_action_lock
        SettingsPreferenceFragment.Category.INBOUND -> R.drawable.ic_baseline_input_24
        SettingsPreferenceFragment.Category.MISC -> R.drawable.baseline_widgets_24
    }

    private companion object {
        const val TYPE_CATEGORY = 0
        const val TYPE_RESULT = 1
    }
}

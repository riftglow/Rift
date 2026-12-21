package light.rift.ui.profile

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import light.rift.R

/**
 * 链设置节点单选折叠适配器（2026-12-21）：按分组折叠，默认收起，
 * 点组头展开；选中行打勾高亮。前置/落地两区各一份实例，
 * 展开状态与选中 id 独立；搜索过滤时命中组自动展开。
 */
class ChainNodePickerAdapter(
    private val onSelect: (Long) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    data class NodeItem(val id: Long, val name: String, val sub: String)
    data class GroupSection(val groupId: Long, val groupName: String, val nodes: List<NodeItem>)

    private sealed interface Row {
        data class Group(val section: GroupSection, val expanded: Boolean, val shownCount: Int) : Row
        data class Node(val item: NodeItem) : Row
        data object Empty : Row
    }

    private var sections: List<GroupSection> = emptyList()
    private var rows: List<Row> = emptyList()
    private var query: String = ""

    var selectedId: Long? = null
        private set

    private val expandedGroups = HashSet<Long>()
    private val filterCollapsedGroups = HashSet<Long>()

    fun submit(sections: List<GroupSection>, selectedId: Long?) {
        this.sections = sections
        this.selectedId = selectedId
        rebuild()
    }

    fun setSelected(id: Long?) {
        selectedId = id
        notifyDataSetChanged()
    }

    fun setQuery(query: String) {
        val normalized = query.trim()
        if (normalized == this.query) return
        this.query = normalized
        if (normalized.isEmpty()) filterCollapsedGroups.clear()
        rebuild()
    }

    private fun isExpanded(groupId: Long): Boolean =
        if (query.isEmpty()) groupId in expandedGroups
        else groupId !in filterCollapsedGroups

    private fun rebuild() {
        val result = ArrayList<Row>()
        for (section in sections) {
            val nodes = if (query.isEmpty()) {
                section.nodes
            } else {
                section.nodes.filter {
                    it.name.contains(query, ignoreCase = true) ||
                        it.sub.contains(query, ignoreCase = true)
                }
            }
            if (query.isNotEmpty() && nodes.isEmpty()) continue
            val expanded = isExpanded(section.groupId)
            result.add(Row.Group(section, expanded, nodes.size))
            if (expanded) nodes.forEach { result.add(Row.Node(it)) }
        }
        if (result.isEmpty()) result.add(Row.Empty)
        rows = result
        notifyDataSetChanged()
    }

    private fun toggleGroup(groupId: Long) {
        if (query.isEmpty()) {
            if (!expandedGroups.remove(groupId)) expandedGroups.add(groupId)
        } else {
            if (!filterCollapsedGroups.remove(groupId)) filterCollapsedGroups.add(groupId)
        }
        rebuild()
    }

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is Row.Group -> 0
        is Row.Node -> 1
        Row.Empty -> 2
    }

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            0 -> GroupHolder(inflater.inflate(R.layout.layout_chain_group_row, parent, false))
            1 -> NodeHolder(inflater.inflate(R.layout.layout_chain_node_row, parent, false))
            else -> EmptyHolder(inflater.inflate(R.layout.layout_chain_empty_row, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is Row.Group -> (holder as GroupHolder).bind(row)
            is Row.Node -> (holder as NodeHolder).bind(row.item)
            Row.Empty -> Unit
        }
    }

    private inner class GroupHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val name: TextView = view.findViewById(R.id.group_name)
        private val count: TextView = view.findViewById(R.id.group_count)
        private val arrow: ImageView = view.findViewById(R.id.group_arrow)

        fun bind(row: Row.Group) {
            name.text = row.section.groupName
            count.text = row.shownCount.toString()
            arrow.rotation = if (row.expanded) 90f else 0f
            itemView.setOnClickListener { toggleGroup(row.section.groupId) }
        }
    }

    private inner class NodeHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val name: TextView = view.findViewById(R.id.node_name)
        private val sub: TextView = view.findViewById(R.id.node_sub)
        private val check: ImageView = view.findViewById(R.id.node_check)

        fun bind(item: NodeItem) {
            val selected = item.id == selectedId
            name.text = item.name
            sub.text = item.sub
            sub.isVisible = item.sub.isNotBlank()
            check.visibility = if (selected) View.VISIBLE else View.INVISIBLE
            val context = itemView.context
            name.setTextColor(
                ContextCompat.getColor(
                    context,
                    if (selected) R.color.color_rift_accent_dark else R.color.color_rift_icon,
                )
            )
            name.typeface = if (selected) {
                android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            } else {
                android.graphics.Typeface.DEFAULT
            }
            itemView.setOnClickListener { onSelect(item.id) }
        }
    }

    private class EmptyHolder(view: View) : RecyclerView.ViewHolder(view)
}

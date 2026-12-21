package light.rift.widget

import android.content.Context
import android.util.AttributeSet
import android.widget.TextView
import androidx.preference.PreferenceViewHolder
import light.rift.R
import light.rift.core.ui.SimpleMenuPreference

/**
 * 分组出站模式（2026-12-21 分组设置重构）：右侧直接显示当前值 + 箭头，
 * 副标题只留短说明，不再把当前模式藏在弹窗里。存值与 SimpleMenuPreference 一致。
 */
class GroupOutboundModePreference
@JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : SimpleMenuPreference(context, attrs) {

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        holder.findViewById(R.id.group_outbound_value)?.let { view ->
            (view as TextView).text = entry
        }
    }
}

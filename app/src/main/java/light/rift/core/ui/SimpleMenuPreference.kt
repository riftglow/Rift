package light.rift.core.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Spinner
import androidx.core.content.ContextCompat
import androidx.preference.DropDownPreference
import androidx.preference.PreferenceViewHolder
import light.rift.R
import light.rift.ktx.getColorAttr

/**
 * Dropdown preference row. Tapping it opens Rift's glass choice menu
 * (2026-12-21: 真半透明+36dp 行高+分割线+选中 ✓, anchored under the
 * row, flipping up when space runs out) instead of the platform Spinner
 * popup; see [openGlassChoice] for the shared selection/fallback rules.
 * Stored values and entries are unchanged.
 *
 * The hidden Spinner from [DropDownPreference] is still bound (it is the
 * fallback when the glass menu cannot open, and some row layouts show
 * it), so its adapter keeps highlighting the current entry.
 */
open class SimpleMenuPreference
@JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.preference.R.attr.dropdownPreferenceStyle,
    defStyleRes: Int = 0
) : DropDownPreference(context, attrs, defStyleAttr, defStyleRes) {

    private var menuAdapter: HighlightAdapter? = null
    private val anchor = RowAnchor()

    /** 点中当前值时的回调（动作型档位再点开选择器用，295）。 */
    var sameValuePickListener: ((String) -> Unit)? = null

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        anchor.bind(holder.itemView)
        val spinner = holder.itemView.findViewById<Spinner>(R.id.spinner)
        // 卡片行布局（preference_row_group）里 Spinner 是隐藏的下拉
        // 锚点（1dp、alpha=0，值由副标题/右侧值显示）：不能改回
        // WRAP_CONTENT，否则它按选中项文字占宽、把右侧 chevron
        // 顶离右缘。默认下拉布局里 Spinner 可见显示当前值，仍按
        // 内容自适应宽度。锚点保留 1dp 在行右缘，下拉弹窗由
        // ListPopupWindow 自行贴屏内对齐。
        if (spinner.alpha != 0f) {
            spinner.layoutParams.width = ViewGroup.LayoutParams.WRAP_CONTENT
        }
    }

    override fun onClick() {
        openGlassChoice(anchor, onSameValuePick = sameValuePickListener) {
            super.onClick()
        }
    }

    /** 当前绑定的行视图（还挂在窗口上才给），供二级选择器锚定。 */
    fun anchorRow(): View? = anchor.attachedRow()

    override fun createAdapter(): ArrayAdapter<CharSequence?> =
        HighlightAdapter(context, R.layout.simple_menu_dropdown_item)
            .also { menuAdapter = it }

    override fun setValue(value: String?) {
        super.setValue(value)
        menuAdapter?.let { adapter ->
            adapter.currentPosition = entryValues?.indexOf(value) ?: -1
            adapter.notifyDataSetChanged()
        }
    }

    /** Spinner adapter that tints the currently selected entry's row. */
    private class HighlightAdapter(context: Context, resource: Int) :
        ArrayAdapter<CharSequence?>(context, resource) {

        var currentPosition = -1

        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = super.getDropDownView(position, convertView, parent)
            row.setBackgroundColor(
                if (position == currentPosition) {
                    context.getColorAttr(R.attr.colorMaterial100)
                } else {
                    ContextCompat.getColor(
                        context,
                        R.color.preference_simple_menu_background
                    )
                }
            )
            return row
        }
    }
}

package light.rift.core.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import androidx.preference.ListPreference
import androidx.preference.PreferenceViewHolder
import light.rift.R

/**
 * A [ListPreference] that also reports long presses on its row, so screens
 * can offer a secondary action (for example a custom-value editor) without
 * adding another row. Without a listener, a long press is consumed and
 * does nothing.
 *
 * Tapping the row opens Rift's glass choice menu (2026-12-21) instead of
 * the platform list dialog; see [openGlassChoice] for the shared
 * selection/fallback rules. Stored values and entries are unchanged.
 */
class LongClickListPreference
@JvmOverloads
constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = R.attr.dropdownPreferenceStyle,
) : ListPreference(context, attrs, defStyle, 0) {

    private var longClickListener: View.OnLongClickListener? = null
    private val anchor = RowAnchor()

    init {
        // 专属行布局隔离回收池（见 preference_long_click_row.xml）：
        // 长按监听挂在行 view 上，行被回收给别的偏好时监听
        // 不会自动清，会在别的行上串行触发。
        layoutResource = R.layout.preference_long_click_row
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        anchor.bind(holder.itemView)
        holder.itemView.setOnLongClickListener { view ->
            longClickListener?.onLongClick(view) ?: true
        }
    }

    override fun onClick() {
        openGlassChoice(anchor) { super.onClick() }
    }

    /** Set the listener invoked on a long press of the row. */
    fun setOnLongClickListener(listener: View.OnLongClickListener) {
        longClickListener = listener
    }
}

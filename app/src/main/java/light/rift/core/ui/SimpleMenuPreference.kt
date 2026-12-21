/*
 * Copyright (C) 2020 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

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
 * A [DropDownPreference] restyled as a
 * [Simple Menu](https://material.google.com/components/menus.html#menus-behavior):
 * the popup is width-wrapped and the currently selected entry is highlighted.
 */


open class SimpleMenuPreference
@JvmOverloads constructor(
    context: Context?,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.preference.R.attr.dropdownPreferenceStyle,
    defStyleRes: Int = 0
) : DropDownPreference(context!!, attrs, defStyleAttr, defStyleRes) {

    private lateinit var menuAdapter: SimpleMenuAdapter

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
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

    override fun createAdapter(): ArrayAdapter<CharSequence?> {
        menuAdapter = SimpleMenuAdapter(getContext(), R.layout.simple_menu_dropdown_item)
        return menuAdapter
    }

    override fun setValue(value: String?) {
        super.setValue(value)
        if (::menuAdapter.isInitialized) {
            menuAdapter.currentPosition = entryValues.indexOf(value)
            menuAdapter.notifyDataSetChanged()
        }
    }

    private class SimpleMenuAdapter(context: Context, resource: Int) :
        ArrayAdapter<CharSequence?>(context, resource) {

        var currentPosition = -1

        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view: View = super.getDropDownView(position, convertView, parent)
            if (position == currentPosition) {
                view.setBackgroundColor(context.getColorAttr(R.attr.colorMaterial100))
            } else {
                view.setBackgroundColor(
                    ContextCompat.getColor(
                        context,
                        R.color.preference_simple_menu_background
                    )
                )
            }
            return view
        }
    }
}

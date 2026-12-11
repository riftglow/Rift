package light.rift.ui

import android.os.Bundle
import android.view.View
import androidx.fragment.app.Fragment
import androidx.viewpager2.adapter.FragmentStateAdapter
import com.google.android.material.tabs.TabLayoutMediator
import light.rift.R
import light.rift.databinding.LayoutToolsBinding

/**
 * The tools screen: a two-tab pager holding the network diagnostics page
 * and the backup page. Long-pressing a tab does nothing (it only exists to
 * swallow the toast the tab view would otherwise show).
 */
class ToolsFragment : ToolbarFragment(R.layout.layout_tools) {

    companion object {
        // 泄露检测标签下标（184：连后 DNS 自检通知点开直达这一页）。
        const val TAB_LEAK_CHECK = 1

        private const val ARG_INITIAL_TAB = "initialTab"

        fun newInstance(initialTab: Int = 0) = ToolsFragment().apply {
            arguments = Bundle().apply { putInt(ARG_INITIAL_TAB, initialTab) }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        toolbar.setTitle(R.string.menu_tools)

        val pages = listOf<NamedFragment>(NetworkFragment(), LeakCheckFragment(), RouteQueryFragment(), BackupFragment())
        val binding = LayoutToolsBinding.bind(view)
        binding.toolsPager.adapter = ToolsAdapter(pages)

        TabLayoutMediator(binding.toolsTab, binding.toolsPager) { tab, position ->
            tab.text = pages[position].name()
            tab.view.setOnLongClickListener { true }
        }.attach()

        // 指定初始标签时直接落到那一页（不跑滑动动画）；越界值忽略。
        val initialTab = arguments?.getInt(ARG_INITIAL_TAB, 0) ?: 0
        if (initialTab in pages.indices && initialTab != 0) {
            binding.toolsPager.setCurrentItem(initialTab, false)
        }
    }

    /** Pager adapter over the fixed [pages] list. */
    inner class ToolsAdapter(val tools: List<Fragment>) : FragmentStateAdapter(this) {

        override fun getItemCount(): Int = tools.size

        override fun createFragment(position: Int): Fragment = tools[position]

    }

}

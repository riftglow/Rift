package light.rift.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import light.rift.R
import light.rift.databinding.LayoutNetworkBinding
import light.rift.ktx.app

/**
 * 工具页网络卡片区：五张卡全是入口，点「开始」跳独立页面
 * （242 起 URL Check 也独立，不再卡片下拉，一个页面一种逻辑）。
 */
class NetworkFragment : NamedFragment(R.layout.layout_network) {

    override fun name0() = app.getString(R.string.tools_network)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val binding = LayoutNetworkBinding.bind(view)
        binding.stunTest.setOnClickListener {
            startActivity(Intent(requireContext(), StunActivity::class.java))
        }
        binding.networkQualityStart.setOnClickListener {
            startActivity(Intent(requireContext(), NetworkQualityActivity::class.java))
        }
        binding.urlCheckTest.setOnClickListener {
            startActivity(Intent(requireContext(), UrlCheckActivity::class.java))
        }
        binding.streamingTest.setOnClickListener {
            startActivity(Intent(requireContext(), ServiceDiagnosticsActivity::class.java))
        }
        binding.udpProbeTest.setOnClickListener {
            startActivity(Intent(requireContext(), UdpProbeActivity::class.java))
        }
    }
}

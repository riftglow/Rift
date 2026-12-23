package light.rift.fmt

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 299 复核 M2：profileTagMap / lastRouteWarning 只在核心启动
 * 成功后落盘（ProxyInstance.launch 调 persistRuntimeState），
 * buildConfig 构建本身永不写——临时构建（buildConfigTmp 探测、
 * 测速/导出/校验）与启动失败不覆盖运行中核心的表。这里钉住
 * 落盘内容就是结果里带出的那份（tag 表 + 警告文案原样）。
 */
class ConfigRuntimeStateTest {

    private fun result(
        tagMap: Map<Long, String>,
        warning: String,
    ) = ConfigBuildResult(
        config = "{}",
        externalIndex = emptyList(),
        mainEntId = 1L,
        trafficMap = emptyMap(),
        profileTagMap = tagMap,
        selectorGroupId = -1L,
        routeWarning = warning,
    )

    @Test
    fun persistRuntimeState_writesTagMapAndWarningVerbatim() {
        var writtenMap: Map<Long, String>? = null
        var writtenWarning: String? = null
        result(mapOf(1L to "proxy", 2L to "节点甲"), "失效规则警告")
            .persistRuntimeState { tagMap, warning ->
                writtenMap = tagMap
                writtenWarning = warning
            }
        assertEquals(mapOf(1L to "proxy", 2L to "节点甲"), writtenMap)
        assertEquals("失效规则警告", writtenWarning)
    }

    @Test
    fun persistRuntimeState_emptyWarningClearsStaleWarning() {
        // 自定义配置/规则修好后 routeWarning 为空，落盘即清掉
        // 上次连接的残留警告，不永久残留。
        var writtenWarning: String? = "旧警告"
        result(mapOf(1L to TAG_PROXY), "")
            .persistRuntimeState { _, warning -> writtenWarning = warning }
        assertEquals("", writtenWarning)
    }

    @Test
    fun routeWarning_defaultsEmpty() {
        val r = ConfigBuildResult(
            config = "{}", externalIndex = emptyList(), mainEntId = 1L,
            trafficMap = emptyMap(), profileTagMap = emptyMap(),
            selectorGroupId = -1L,
        )
        assertEquals("", r.routeWarning)
    }
}

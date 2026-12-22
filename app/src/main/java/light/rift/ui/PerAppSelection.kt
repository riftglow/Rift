package light.rift.ui

/**
 * 分应用开关的卸载记忆（250）：存值名单里已卸载的应用不因
 * 一次 refresh 被洗掉，重装后 initProxiedUids 按包名回填、
 * 开关自动恢复。纯逻辑可单测。
 */
object PerAppSelection {

    /**
     * 297 分应用行排序档位：可操作行在前，分身置灰行次之，
     * 系统流量保护置灰行沉底。保护行数量多（uid1000 同胞包
     * 一大片）、开关锁死，混在可操作行中间看着像没生效；
     * 沉底后首屏只见可勾行，保护行滚动/搜索仍找得到，逻辑
     * 与「显示系统应用」开关口径都不变（关开关仍整批隐藏
     * 系统应用，GMS/Gemini 等预设行是可操作行、位置不变）。
     */
    fun rowRank(systemTrafficProtected: Boolean, cloneOnly: Boolean): Int = when {
        systemTrafficProtected -> 2
        cloneOnly -> 1
        else -> 0
    }

    /**
     * 合并写回名单：已装且勾选的 + 存值里未装的（记忆）。
     * 已装未勾选的不进名单（用户取消就是取消）；顺序稳定：
     * 已装勾选在前（按传入序），记忆包名按存值序在后，去重。
     */
    fun mergeForStore(
        stored: Collection<String>,
        installedSelected: Collection<String>,
        installedPackages: Set<String>,
    ): List<String> {
        val out = LinkedHashSet<String>()
        out.addAll(installedSelected)
        for (pkg in stored) {
            val name = pkg.trim()
            if (name.isNotEmpty() && name !in installedPackages) out.add(name)
        }
        return out.toList()
    }
}

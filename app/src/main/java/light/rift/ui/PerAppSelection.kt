package light.rift.ui

/**
 * 分应用开关的卸载记忆（250）：存值名单里已卸载的应用不因
 * 一次 refresh 被洗掉，重装后 initProxiedUids 按包名回填、
 * 开关自动恢复。纯逻辑可单测。
 */
object PerAppSelection {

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

    /** 分身枚举去重：同包名多 profile 只留一行，profile 标签合并。 */
    fun dedupeCloneProfiles(
        entries: List<Pair<String, String>>,
    ): Map<String, List<String>> {
        val out = LinkedHashMap<String, MutableList<String>>()
        for ((pkg, label) in entries) {
            val labels = out.getOrPut(pkg) { mutableListOf() }
            if (label.isNotBlank() && label !in labels) labels.add(label)
        }
        return out
    }
}

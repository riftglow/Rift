package light.rift.group

/**
 * 235：Clash YAML 只取 proxies 节点，rules/proxy-groups/dns 等段
 * 以前静默丢弃——用户拿完整 Clash 配置导入，以为规则也进来了。
 * 这里纯判定哪些段被忽略，调用方把明示行拼进导入/订阅结果。
 */
object ClashYamlSections {

    // 会被用户误以为已生效的段：分流规则、策略组、DNS、规则集与
    // 节点提供者。其余顶层键（port/mode/log-level 等）是 Clash
    // 客户端自身设置，Rift 有自己的对应设置，不逐个报。
    private val IGNORED = listOf(
        "rules", "proxy-groups", "dns", "rule-providers", "proxy-providers",
    )

    private fun present(value: Any?): Boolean = when (value) {
        null -> false
        is Collection<*> -> value.isNotEmpty()
        is Map<*, *> -> value.isNotEmpty()
        is String -> value.isNotBlank()
        else -> true
    }

    /** yaml 里实际存在且非空的被忽略段，按固定顺序。 */
    fun ignoredSections(yaml: Map<*, *>): List<String> =
        IGNORED.filter { present(yaml[it]) }

    /**
     * proxy-providers 型配置：proxies 缺失/为空、节点全靠 provider
     * 拉取。Rift 不拉 provider，须明说不支持，不能只报没有节点，
     * 更不能落穿到明文扫描把 provider 的 url 捡成假节点。
     */
    fun isProvidersOnly(yaml: Map<*, *>): Boolean {
        if (!present(yaml["proxy-providers"])) return false
        val proxies = yaml["proxies"]
        return proxies !is Collection<*> || proxies.isEmpty()
    }
}

package light.rift.ui

// 236：出口 tag -> 显示名，实时连接与路由查询共用一份。
// tag 规则见 ConfigBuilder.buildChain：
//  g-<id>            全局/单节点出站
//  c-<链id>-<节点id> 链式出口（落地）成员，撞名时再加 -<位置> 后缀
//  proxy             单节点/单链主代理（当前节点）
//  bypass/direct     直连；block 拦截
//  其余（selector 模式成员 tag 本身就是节点名、group-<分组名> 等）
//  没有 id 可映射，原样显示。

/** 出口 tag 里埋的节点 id；没有 id 的 tag 返回 null。 */
internal fun outboundTagProfileId(leaf: String): Long? {
    val id = Regex("""^g-(\d+)$""").matchEntire(leaf)?.groupValues?.get(1)
        ?: Regex("""^c-\d+-(\d+)(?:-\d+)?$""").matchEntire(leaf)?.groupValues?.get(1)
    return id?.toLongOrNull()
}

/**
 * 组出站（failover/urltest/balancer）当前成员 tag -> 组成员实体 id。
 * 与 [outboundTagProfileId] 语义不同：实时连接要的是实际出口（链的
 * 落地成员），这里要的是组里那一行本身——链式成员 tag
 * c-<链id>-<落地id> 取链 id，普通成员 g-<id> 取 id。272 前
 * MainActivity 取最后一段，链式成员被误认成落地节点：状态卡显
 * 落地名、列表高亮跟到落地行，链卡自己没有选中竖条。
 */
internal fun groupMemberTagProfileId(tag: String): Long? {
    val id = Regex("""^g-(\d+)(?:-\d+)?$""").matchEntire(tag)?.groupValues?.get(1)
        ?: Regex("""^c-(\d+)-\d+(?:-\d+)?$""").matchEntire(tag)?.groupValues?.get(1)
    return id?.toLongOrNull()
}

/**
 * 组员 tag -> 实体 id，tagMap 优先：selector 模式成员 tag
 * 是节点/链显示名（重名还带 -1 去重后缀），正则解析不出来、
 * 硬解析会误认；有本次构建的 profileTagMap 时先反查
 * （id -> tag），反查不到再走 g-/c- 正则兜底。tagMap 里
 * 同 tag 出现两次（不应发生，selectorName 已去重）取先到
 * 的，不猜。
 */
internal fun groupMemberTagProfileId(
    tag: String,
    tagMap: Map<Long, String>,
): Long? =
    tagMap.entries.firstOrNull { it.value == tag }?.key
        ?: groupMemberTagProfileId(tag)

/**
 * 规则文本只显规则名：核心 rule String 形如
 * "rule_set=geosite-cn => route(proxy)" / "final => route(bypass)"，
 * 去掉 " => route(...)" 后半截与 rule_set= 前缀（234 同口径）。
 */
internal fun connRuleLabel(rule: String): String =
    // 先 trim 再去前缀：前导空格会让 removePrefix 匹配不上 rule_set=。
    rule.substringBefore(" =>").trim().removePrefix("rule_set=").trim()

/**
 * 出口 tag 映射成节点名/直连/拦截。文案与节点名查询由调用方注入：
 * 实时连接走 id->名字缓存（每 2 秒轮询不能逐行查库），路由查询
 * 单次查询直接查库。查不到名字（节点已删）时原样显示 tag，
 * 不假装成别的出口。
 * 文案与当前节点 id 以 supplier 注入、只在对应分支才求值（236
 * 复核 L1）：实时连接逐行调用，急切传值会让每行都白读两次
 * getString 与一次 DataStore.currentProfile，多数行根本用不上。
 */
internal fun resolveOutboundName(
    leaf: String,
    directLabel: () -> String,
    blockLabel: () -> String,
    currentProfileId: () -> Long,
    // 本次构建的 profileTagMap（有就传）：selector 命名 tag
    // （显示名/重名 -1 后缀）正则解析不出，先反查实体 id
    // 再查名，链显示链名、重名节点不串。没有就走 g-/c- 解析。
    tagMap: Map<Long, String> = emptyMap(),
    profileName: (Long) -> String?,
): String = when {
    leaf.isBlank() -> leaf
    leaf == "bypass" || leaf == "direct" -> directLabel()
    leaf == "block" -> blockLabel()
    leaf == "proxy" -> profileName(currentProfileId()) ?: leaf
    // g-/c- tag 沿用落地成员语义；只有正则解析不出的
    // selector 命名 tag 才走 tagMap 反查实体。
    else -> outboundTagProfileId(leaf)?.let { profileName(it) }
        ?: tagMap.entries.firstOrNull { it.value == leaf }?.key
            ?.let { profileName(it) }
        ?: leaf
}

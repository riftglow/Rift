package light.rift.fmt

import java.math.BigInteger

/**
 * TUN 排除网段的平台层落实（2026-12-21 夜批①）。
 *
 * Android VpnService 的路由是 Rift 自己 addRoute 的，核心传来
 * 的 tun options（route_exclude_address 在内）平台层不读——
 * 只把字段写进自定义配置等于没设。落实办法：建 VPN 时把
 * 基础路由（全量 /0 或绕过局域网的互补段）减去用户排除
 * 网段，剩下的 CIDR 逐条 addRoute。excludeRoute 要 API 33+，
 * minSdk 21 用不了，相减法全版本同行为。
 *
 * 纯函数，单测覆盖。输入非法 CIDR 直接忽略（保存时已校验、
 * 核心也会拒坏配置，平台层不猜不崩）。
 */
object TunExcludeRoutes {

    data class Cidr(val network: BigInteger, val prefix: Int, val isV6: Boolean) {
        val bits: Int get() = if (isV6) 128 else 32
        val endExclusive: BigInteger
            get() = network.add(BigInteger.ONE.shiftLeft(bits - prefix))

        /** 渲染回 "地址/前缀" 文本（addRoute 用）。 */
        fun toText(): String {
            if (!isV6) {
                val bytes = ByteArray(4)
                var rest = network
                for (i in bytes.indices.reversed()) {
                    bytes[i] = rest.and(BigInteger.valueOf(0xFF)).toByte()
                    rest = rest.shiftRight(8)
                }
                val address = bytes.joinToString(".") { (it.toInt() and 0xFF).toString() }
                return "$address/$prefix"
            }
            // IPv6 手工压缩渲染：InetAddress.hostAddress 在 JVM
            // 上不压缩零段（"0:0:...:0"），与 Android 表现不一，
            // 单测与落盘文本都以这里的规范形为准。
            val groups = IntArray(8) { i ->
                network.shiftRight((7 - i) * 16)
                    .and(BigInteger.valueOf(0xFFFF)).toInt()
            }
            var bestStart = -1
            var bestLen = 0
            var i = 0
            while (i < 8) {
                if (groups[i] == 0) {
                    var j = i
                    while (j < 8 && groups[j] == 0) j++
                    if (j - i > bestLen) {
                        bestStart = i
                        bestLen = j - i
                    }
                    i = j
                } else {
                    i++
                }
            }
            val address = if (bestLen < 2) {
                groups.joinToString(":") { it.toString(16) }
            } else {
                val head = groups.slice(0 until bestStart)
                    .joinToString(":") { it.toString(16) }
                val tail = groups.slice(bestStart + bestLen until 8)
                    .joinToString(":") { it.toString(16) }
                "$head::$tail"
            }
            return "$address/$prefix"
        }
    }

    fun parse(text: String): Cidr? =
        CustomConfigItems.parseCidr(text)?.let { (network, prefix, isV6) ->
            Cidr(network, prefix, isV6)
        }

    /**
     * 基础路由减排除网段，返回剩余 CIDR 列表。v4/v6 各算各的，
     * 排除网段与基础路由不重叠时原样保留基础路由。
     */
    fun subtract(baseRoutes: List<String>, excludes: List<String>): List<Cidr> {
        val bases = baseRoutes.mapNotNull { parse(it) }
        val cuts = excludes.mapNotNull { parse(it) }
        if (cuts.isEmpty()) return bases
        val result = mutableListOf<Cidr>()
        for (base in bases) {
            var pieces = listOf(base)
            for (cut in cuts) {
                if (cut.isV6 != base.isV6) continue
                pieces = pieces.flatMap { piece -> subtractOne(piece, cut) }
                if (pieces.isEmpty()) break
            }
            result.addAll(pieces)
        }
        return result
    }

    /** 单块减单块：不重叠原样、被全覆盖返回空、部分重叠切成互补 CIDR。 */
    private fun subtractOne(base: Cidr, cut: Cidr): List<Cidr> {
        val overlapStart = maxOf(base.network, cut.network)
        val overlapEnd = minOf(base.endExclusive, cut.endExclusive)
        if (overlapStart >= overlapEnd) return listOf(base)
        val result = mutableListOf<Cidr>()
        result.addAll(rangeToCidrs(base.network, overlapStart, base.isV6))
        result.addAll(rangeToCidrs(overlapEnd, base.endExclusive, base.isV6))
        return result
    }

    /** [start, endExclusive) 地址区间拆成最少 CIDR 块。 */
    private fun rangeToCidrs(start: BigInteger, endExclusive: BigInteger, isV6: Boolean): List<Cidr> {
        val bits = if (isV6) 128 else 32
        val result = mutableListOf<Cidr>()
        var current = start
        while (current < endExclusive) {
            // 当前地址对齐能取的最大块（低位零个数），且不越过区间尾。
            val alignBits = if (current.signum() == 0) bits else current.lowestSetBit
            var blockBits = minOf(alignBits, bits)
            while (blockBits > 0 &&
                current.add(BigInteger.ONE.shiftLeft(blockBits)) > endExclusive
            ) {
                blockBits--
            }
            result.add(Cidr(current, bits - blockBits, isV6))
            current = current.add(BigInteger.ONE.shiftLeft(blockBits))
        }
        return result
    }
}

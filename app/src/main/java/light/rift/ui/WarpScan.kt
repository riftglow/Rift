package light.rift.ui

/**
 * WARP endpoint 优选扫描的纯判定（263 审核）：回包校验与
 * 复测中位。无 Android 依赖，单测覆盖。
 */
object WarpScan {

    const val HANDSHAKE_RESPONSE_SIZE = 92
    const val COOKIE_REPLY_SIZE = 64

    /**
     * 校验 WG 回包：handshake response 恰 92 字节 type 2，
     * cookie reply 恰 64 字节 type 3；reserved 三字节须与发出
     * 的 initiation 一致（WARP client_id）或全零（服务端回包
     * 不回显 client_id 时为零，放宽收），receiver index
     * （回包 8..12 小端）须等于 initiation 的 sender index
     * （4..8 小端）。任一不对都不是这次握手的回包（伪造/串包
     * /随机 UDP 垃圾），不算通。
     */
    fun isValidReply(
        initiation: ByteArray,
        reply: ByteArray,
        replyLength: Int,
    ): Boolean {
        if (initiation.size < 8 || replyLength < 12 || replyLength > reply.size) {
            return false
        }
        val type = reply[0].toInt()
        val sizeOk = when (type) {
            2 -> replyLength == HANDSHAKE_RESPONSE_SIZE
            3 -> replyLength == COOKIE_REPLY_SIZE
            else -> false
        }
        if (!sizeOk) return false
        val reservedZero = (1..3).all { reply[it].toInt() == 0 }
        if (!reservedZero) {
            for (i in 1..3) {
                if (reply[i] != initiation[i]) return false
            }
        }
        for (i in 0..3) {
            if (reply[8 + i] != initiation[4 + i]) return false
        }
        return true
    }

    /**
     * 复测夺冠：样本 ≥2 的候选才有资格（单次侥幸/伪造回包
     * 中位就是那一次，不许凭一次极低 RTT 夺冠）；全员都
     * <2 时放宽到全员（网络差时复测普遍只回一次，不因此
     * 判全不通）。返回 (候选, 中位 RTT)，无样本 null。
     */
    fun <K> pickRetestWinner(samples: List<Pair<K, Long>>): Pair<K, Long>? {
        if (samples.isEmpty()) return null
        val grouped = samples.groupBy({ it.first }, { it.second })
        val eligible = grouped.filterValues { it.size >= 2 }
            .ifEmpty { grouped }
        return eligible.mapNotNull { (key, rtts) ->
            medianRtt(rtts)?.let { key to it }
        }.minByOrNull { it.second }
    }

    /** 复测 RTT 中位；空返回 null。 */
    fun medianRtt(samples: List<Long>): Long? {
        if (samples.isEmpty()) return null
        val sorted = samples.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) {
            sorted[mid]
        } else {
            (sorted[mid - 1] + sorted[mid]) / 2
        }
    }
}

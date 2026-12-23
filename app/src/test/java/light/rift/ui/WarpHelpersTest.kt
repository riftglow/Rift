package light.rift.ui

import light.rift.fmt.wireguard.WarpMetaIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WARP 优选端口与绑 license 刷新完整性纯判定。 */
class WarpHelpersTest {

    private val defaults = listOf(2408, 500, 1701, 4500)

    @Test
    fun rescanPortsIncludeCurrentFirst() {
        assertEquals(
            listOf(854, 2408, 500, 1701, 4500),
            warpRescanPorts(854, defaults),
        )
        // 当前口已在默认里不重复。
        assertEquals(
            listOf(2408, 500, 1701, 4500),
            warpRescanPorts(2408, defaults),
        )
        // 非法当前口滤掉，只剩默认。
        assertEquals(defaults, warpRescanPorts(0, defaults))
        assertEquals(defaults, warpRescanPorts(70000, defaults))
    }

    @Test
    fun refreshCompleteNeedsV4AndPeer() {
        assertTrue(warpRefreshComplete("172.16.0.2/32", "peerkey"))
        // 部分刷新：缺一即不完整，报失败。
        assertFalse(warpRefreshComplete("172.16.0.2/32", ""))
        assertFalse(warpRefreshComplete("", "peerkey"))
        assertFalse(warpRefreshComplete("", ""))
        assertFalse(warpRefreshComplete("  ", "peerkey"))
    }

    @Test
    fun bindIdentityGateBlocksOrphanMetaWrite() {
        val key = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val otherKey = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB="
        val meta = """{"device_id":"d","token":"t",""" +
            """"key_hash":"${WarpMetaIdentity.keyHash(key)}"}"""
        // 节点还在、密钥没换、meta 原样：可写。
        assertTrue(warpBindIdentityIntact(key, key, meta, meta))
        // 绑定期间节点被删（密钥读不到）：不写孤儿 meta。
        assertFalse(warpBindIdentityIntact(null, key, meta, meta))
        // 节点换了密钥：旧 token 不挂新身份。
        assertFalse(warpBindIdentityIntact(otherKey, key, meta, meta))
        // meta 已被清（删节点/备份恢复）或被换掉：不复活。
        assertFalse(warpBindIdentityIntact(key, key, meta, null))
        assertFalse(
            warpBindIdentityIntact(
                key, key, meta, meta.replace("\"t\"", "\"other\"")
            )
        )
        assertFalse(warpBindIdentityIntact(key, key, null, null))
        // 旧 meta 无 key_hash（回填没写上）：密钥没换仍可写，
        // 换了密钥照样拦。
        val legacyMeta = """{"device_id":"d","token":"t"}"""
        assertTrue(warpBindIdentityIntact(key, key, legacyMeta, legacyMeta))
        assertFalse(
            warpBindIdentityIntact(otherKey, key, legacyMeta, legacyMeta)
        )
    }
}

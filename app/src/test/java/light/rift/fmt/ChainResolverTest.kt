package light.rift.fmt

import light.rift.database.ProxyEntity
import light.rift.database.ProxyGroup
import light.rift.fmt.internal.ChainBean
import light.rift.fmt.socks.SOCKSBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 299 复核 M1/M3：链展开按位置记账（重复 id 的每个位置都展开
 * 自己的前置，不被 id 去重吞掉）；空链作主节点抛错明示。
 * 列表顺序 exit→entry，前置紧跟在所属位置之后。
 */
class ChainResolverTest {

    private fun node(
        id: Long, name: String, front: Long = 0L, groupId: Long = 0L,
    ) = ProxyEntity(
        id = id, groupId = groupId, type = ProxyEntity.TYPE_SOCKS,
        frontProxyId = front,
        socksBean = SOCKSBean().apply { this.name = name },
    )

    private fun chain(
        id: Long, name: String, proxies: List<Long>,
        front: Long = 0L, groupId: Long = 0L,
    ) = ProxyEntity(
        id = id, groupId = groupId, type = ProxyEntity.TYPE_CHAIN,
        frontProxyId = front,
        chainBean = ChainBean().apply {
            this.name = name
            this.proxies = proxies
        },
    )

    private fun resolver(
        entities: List<ProxyEntity>,
        mainId: Long,
        groups: List<ProxyGroup> = emptyList(),
    ): ChainResolver {
        val byId = entities.associateBy { it.id }
        val groupById = groups.associateBy { it.id }
        return ChainResolver(
            lookupProxy = { byId[it] },
            lookupProxies = { ids -> ids.mapNotNull { byId[it] } },
            lookupGroup = { groupById[it] },
            mainProfileId = mainId,
            logWarning = {},
        )
    }

    private fun ids(list: List<ProxyEntity>) = list.map { it.id }

    @Test
    fun chainOrder_exitToEntry() {
        val a = node(1, "A"); val b = node(2, "B"); val c = node(3, "C")
        val main = chain(9, "main", listOf(1, 2, 3))
        val r = resolver(listOf(a, b, c, main), mainId = 9)
        assertEquals(listOf(3L, 2L, 1L), ids(r.resolveChain(main)))
    }

    @Test
    fun plainFrontChain_expandsInOrder() {
        val d = node(3, "D")
        val b = node(2, "B", front = 3)
        val a = node(1, "A", front = 2)
        val r = resolver(listOf(a, b, d), mainId = 1)
        assertEquals(listOf(1L, 2L, 3L), ids(r.resolveChain(a)))
    }

    // M1：同一成员在链里出现两次，两个位置的前置都要展开。
    // 旧 expanded 按 id 去重，第二个 A 的前置 D 被吞。
    @Test
    fun duplicateMember_eachPositionExpandsFront() {
        val d = node(3, "D")
        val a = node(1, "A", front = 3)
        val main = chain(9, "main", listOf(1, 1))
        val r = resolver(listOf(a, d, main), mainId = 9)
        assertEquals(listOf(1L, 3L, 1L, 3L), ids(r.resolveChain(main)))
    }

    // M1：成员与分组落地同 id，落地位置与成员位置各展开前置。
    @Test
    fun memberEqualsGroupLanding_eachPositionExpandsFront() {
        val d = node(3, "D")
        val b = node(2, "B", front = 3)
        val main = chain(9, "main", listOf(2), groupId = 10)
        val group = ProxyGroup(id = 10, name = "g", landingProxy = 2)
        val r = resolver(listOf(b, d, main), mainId = 9, groups = listOf(group))
        assertEquals(listOf(2L, 3L, 2L, 3L), ids(r.resolveChain(main)))
    }

    // M1：成员与分组前置同 id，同上。
    @Test
    fun memberEqualsGroupFront_eachPositionExpandsFront() {
        val d = node(3, "D")
        val b = node(2, "B", front = 3)
        val main = chain(9, "main", listOf(2), groupId = 10)
        val group = ProxyGroup(id = 10, name = "g", frontProxy = 2)
        val r = resolver(listOf(b, d, main), mainId = 9, groups = listOf(group))
        assertEquals(listOf(2L, 3L, 2L, 3L), ids(r.resolveChain(main)))
    }

    // M1：头链的前置就是链成员本身，成员位置与前置位置各展开。
    @Test
    fun headFrontEqualsMember_eachPositionExpandsFront() {
        val d = node(3, "D")
        val b = node(2, "B", front = 3)
        val main = chain(9, "main", listOf(2), front = 2)
        val r = resolver(listOf(b, d, main), mainId = 9)
        assertEquals(listOf(2L, 3L, 2L, 3L), ids(r.resolveChain(main)))
    }

    // 菱形复用：两名成员共用同一前置（含前置的前置），各插一份。
    @Test
    fun diamondSharedFront_expandsPerPosition() {
        val e = node(5, "E")
        val d = node(4, "D", front = 5)
        val a = node(1, "A", front = 4)
        val b = node(2, "B", front = 4)
        // proxies 顺序 entry→exit，展开后成员 [A, B]。
        val main = chain(9, "main", listOf(2, 1))
        val r = resolver(listOf(a, b, d, e, main), mainId = 9)
        assertEquals(
            listOf(1L, 4L, 5L, 2L, 4L, 5L),
            ids(r.resolveChain(main)),
        )
    }

    // 前置是链：链成员自己的前置、链实体自己的前置都展开，
    // 顺序 A → B（链成员）→ D（B 的前置）→ E（链的前置）。
    @Test
    fun chainFront_memberAndChainFrontsExpand() {
        val d = node(4, "D")
        val e = node(5, "E")
        val b = node(2, "B", front = 4)
        val frontChain = chain(8, "front", listOf(2), front = 5)
        val a = node(1, "A", front = 8)
        val r = resolver(listOf(a, b, d, e, frontChain), mainId = 1)
        assertEquals(listOf(1L, 2L, 4L, 5L), ids(r.resolveChain(a)))
    }

    // 分组落地是链：落地成员前置、落地链前置、主节点顺序不变。
    @Test
    fun groupLandingChain_frontsExpandInPlace() {
        val d = node(4, "D")
        val e = node(5, "E")
        val b = node(2, "B", front = 4)
        val landing = chain(8, "landing", listOf(2), front = 5)
        val a = node(1, "A", groupId = 10)
        val group = ProxyGroup(id = 10, name = "g", landingProxy = 8)
        val r = resolver(
            listOf(a, b, d, e, landing), mainId = 1, groups = listOf(group),
        )
        assertEquals(listOf(2L, 4L, 5L, 1L), ids(r.resolveChain(a)))
    }

    // 真环仍抛错：A↔B 互为前置。
    @Test
    fun frontCycle_throws() {
        val a = node(1, "A", front = 2)
        val b = node(2, "B", front = 1)
        val r = resolver(listOf(a, b), mainId = 1)
        val e = assertThrows(IllegalStateException::class.java) {
            r.resolveChain(a)
        }
        assertTrue(e.message!!.contains("环路"))
    }

    // 链内两成员互为前置也是真环（旧按 id 去重会静默截断，
    // detour 指向重复跳），现在明示抛错。
    @Test
    fun memberFrontCycle_throws() {
        val a = node(1, "A", front = 2)
        val b = node(2, "B", front = 1)
        val main = chain(9, "main", listOf(2, 1))
        val r = resolver(listOf(a, b, main), mainId = 9)
        val e = assertThrows(IllegalStateException::class.java) {
            r.resolveChain(main)
        }
        assertTrue(e.message!!.contains("环路"))
    }

    // M3：空链作主节点抛错明示（无成员 / 成员全删两种）。
    @Test
    fun emptyChainAsMain_throws() {
        val empty = chain(9, "empty", emptyList())
        val r = resolver(listOf(empty), mainId = 9)
        val e = assertThrows(IllegalStateException::class.java) {
            r.resolveChain(empty)
        }
        assertTrue(e.message!!.contains("空链"))

        val dangling = chain(9, "dangling", listOf(99))
        val r2 = resolver(listOf(dangling), mainId = 9)
        assertThrows(IllegalStateException::class.java) {
            r2.resolveChain(dangling)
        }
    }

    // M3：分组落地拼不出出口，空链主节点照样抛错。
    @Test
    fun emptyChainAsMain_groupLandingDoesNotRescue() {
        val b = node(2, "B")
        val empty = chain(9, "empty", emptyList(), groupId = 10)
        val group = ProxyGroup(id = 10, name = "g", landingProxy = 2)
        val r = resolver(listOf(b, empty), mainId = 9, groups = listOf(group))
        assertThrows(IllegalStateException::class.java) {
            r.resolveChain(empty)
        }
    }

    // 非主节点空链保持旧行为：返回空列表，不抛错。
    @Test
    fun emptyChainNotMain_returnsEmpty() {
        val empty = chain(9, "empty", emptyList())
        val main = node(1, "A")
        val r = resolver(listOf(main, empty), mainId = 1)
        assertEquals(emptyList<Long>(), ids(r.resolveChain(empty)))
    }
}

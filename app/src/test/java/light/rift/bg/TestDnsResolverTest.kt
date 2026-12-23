package light.rift.bg

import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 300 测速解析预算：解析报错/超时/名额被僵尸占满全落未知
 * （底层直连解析失败的节点核心 DNS 可能仍能解析、实际可
 * 用，不标红、清理跳过），只有连接阶段失败才不可用。阻塞
 * lookup 用闩模拟死域名静默丢包，不碰真实 DNS。
 */
class TestDnsResolverTest {

    private fun daemonPool() = Executors.newCachedThreadPool { r ->
        Thread(r).apply { isDaemon = true }
    }

    @Test
    fun resolutionFailure_fallsToUnknownNotUnavailable() {
        // 解析失败/超时/池满 → 未知（status=4，清理跳过、
        // 只重测失败捞回）；解析成功 → 继续连接阶段判定。
        assertTrue(
            TestDnsResolver.fallsToUnknown(TestDnsResolver.Outcome.NotFound)
        )
        assertTrue(
            TestDnsResolver.fallsToUnknown(TestDnsResolver.Outcome.TimedOut)
        )
        assertTrue(
            TestDnsResolver.fallsToUnknown(TestDnsResolver.Outcome.PoolFull)
        )
        assertTrue(
            !TestDnsResolver.fallsToUnknown(
                TestDnsResolver.Outcome.Resolved("93.184.216.34")
            )
        )
    }

    @Test
    fun resolved_firstAddress() = runBlocking {
        val outcome = TestDnsResolver.resolve(
            timeoutMs = 1000, executor = daemonPool(), slots = Semaphore(1)
        ) {
            arrayOf(
                InetAddress.getByName("93.184.216.34"),
                InetAddress.getByName("93.184.216.35"),
            )
        }
        assertEquals(
            TestDnsResolver.Outcome.Resolved("93.184.216.34"), outcome
        )
    }

    @Test
    fun lookupThrows_notFound() = runBlocking {
        val outcome = TestDnsResolver.resolve(
            timeoutMs = 1000, executor = daemonPool(), slots = Semaphore(1)
        ) {
            throw UnknownHostException("dead.example")
        }
        assertEquals(TestDnsResolver.Outcome.NotFound, outcome)
    }

    @Test
    fun emptyResult_notFound() = runBlocking {
        val outcome = TestDnsResolver.resolve(
            timeoutMs = 1000, executor = daemonPool(), slots = Semaphore(1)
        ) {
            emptyArray<InetAddress>()
        }
        assertEquals(TestDnsResolver.Outcome.NotFound, outcome)
    }

    @Test
    fun hungLookup_timesOutWithinBudget() = runBlocking {
        val release = CountDownLatch(1)
        try {
            val start = System.nanoTime()
            // 外层 5 秒兜底：预算失效时测试失败而非挂死 CI。
            val outcome = withTimeout(5000) {
                TestDnsResolver.resolve(
                    timeoutMs = 150, executor = daemonPool(),
                    slots = Semaphore(1)
                ) {
                    release.await(30, TimeUnit.SECONDS)
                    arrayOf(InetAddress.getByName("93.184.216.34"))
                }
            }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertEquals(TestDnsResolver.Outcome.TimedOut, outcome)
            assertTrue("elapsed=${elapsedMs}ms", elapsedMs < 3000)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun slotsHeldByZombies_poolFullFastFail() = runBlocking {
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val pool = daemonPool()
        val slots = Semaphore(1)
        try {
            // 第一个解析占住唯一名额变僵尸（调用方 150ms 超时）。
            // 必须换调度器：async 继承 runBlocking 单线程时，
            // 下方 entered.await() 阻塞该线程，子协程永远跑不
            // 起来、闩永远等不到（CI #321 就是这么挂的）。
            val first = async(Dispatchers.Default) {
                TestDnsResolver.resolve(
                    timeoutMs = 150, executor = pool, slots = slots
                ) {
                    entered.countDown()
                    release.await(30, TimeUnit.SECONDS)
                    arrayOf(InetAddress.getByName("93.184.216.34"))
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(TestDnsResolver.Outcome.TimedOut, first.await())
            // 名额仍被僵尸持有：第二个解析立即 PoolFull，
            // 不排队等僵尸、也不误报域名不存在。
            val start = System.nanoTime()
            val second = withTimeout(5000) {
                TestDnsResolver.resolve(
                    timeoutMs = 3000, executor = pool, slots = slots
                ) {
                    arrayOf(InetAddress.getByName("93.184.216.34"))
                }
            }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertEquals(TestDnsResolver.Outcome.PoolFull, second)
            assertTrue("elapsed=${elapsedMs}ms", elapsedMs < 1000)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun slotReleasedAfterLookupReturns() = runBlocking {
        val pool = daemonPool()
        val slots = Semaphore(1)
        repeat(3) {
            val outcome = TestDnsResolver.resolve(
                timeoutMs = 1000, executor = pool, slots = slots
            ) {
                arrayOf(InetAddress.getByName("93.184.216.34"))
            }
            assertTrue(outcome is TestDnsResolver.Outcome.Resolved)
        }
        assertEquals(1, slots.availablePermits())
    }

    @Test
    fun callerCancellation_doesNotWaitForBudget() = runBlocking {
        val release = CountDownLatch(1)
        try {
            val job = async {
                TestDnsResolver.resolve(
                    timeoutMs = 30_000, executor = daemonPool(),
                    slots = Semaphore(1)
                ) {
                    release.await(30, TimeUnit.SECONDS)
                    arrayOf(InetAddress.getByName("93.184.216.34"))
                }
            }
            delay(100)
            val start = System.nanoTime()
            job.cancel()
            // 取消应立即生效，不等 30 秒预算。
            withTimeout(5000) { job.join() }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertTrue(job.isCancelled)
            assertTrue("elapsed=${elapsedMs}ms", elapsedMs < 3000)
        } finally {
            release.countDown()
        }
    }
}

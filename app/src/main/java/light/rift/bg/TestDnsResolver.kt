package light.rift.bg

import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 300：TCP 测速（批量/单节点/自动）的域名解析加 3 秒预算。
 *
 * getAllByName 是阻塞调用、没有超时参数，死域名在 DNS 静默丢包
 * 时能卡几十秒，批量测速进度跟着冻结（并发 worker 全堵在解析
 * 上）。withTimeoutOrNull 只能让调用方不等，堵住的线程收不回
 * 来——若解析跑在测速共用的 Dispatchers.IO 上，僵尸解析会一
 * 个个吃掉 IO 线程，后面的节点连排队都排不上。所以解析隔离
 * 到独立池，并用信号量封顶同时在飞的解析数。解析阶段的任
 * 何失败（报错/超时/名额被僵尸占满）一律落未知（灰，
 * status=4）：真机证实底层网络直连解析失败的节点，核心 DNS
 * 仍能解析、实际连接可用——解析失败证明不了节点死了，不许
 * 标红、清理跳过，「只重测失败」会把未知捞回来。301 起
 * 连接阶段失败也落未知，TCP 直连判不了死活。
 * - 名额由解析任务持有到系统解析器真正返回才释放，调用方
 *   超时/取消不提前放行，僵尸数因此封顶；线程是 daemon，
 *   空闲后由缓存池回收，不常驻。
 *
 * 名额 32：默认测速并发 5（用户可调大），健康解析毫秒级，
 * 32 足够吸收开轮突发；死域名一轮最多留下 32 个僵尸，之后
 * 的节点快速落未知，进度不再冻结。用信号量而非有界队列池，
 * 是避开 SynchronousQueue 在线程刚空出来、还没回到等待点时
 * 的假拒绝——健康解析不该被误判池满落未知。
 */
object TestDnsResolver {

    /** 解析预算，与 TCP 连接超时同档（3 秒）。 */
    const val TIMEOUT_MS = 3000L

    /** 同时在飞的解析上限，僵尸解析最多占这么多名额。 */
    const val MAX_IN_FLIGHT = 32

    sealed class Outcome {
        /** 解析成功，全部地址（301 多 IP 错峰拨号）。 */
        data class Resolved(val addresses: List<String>) : Outcome()

        /** 解析报错/空结果：落未知，文案可保留域名不存在。 */
        object NotFound : Outcome()

        /** 超过预算还没回来：落未知，文案可保留域名不存在。 */
        object TimedOut : Outcome()

        /** 名额被僵尸占满、根本没解析：落未知。 */
        object PoolFull : Outcome()
    }

    /**
     * 解析结果是否落未知态（status=4）：除解析成功继续连接
     * 阶段外，报错/超时/池满全未知——解析失败证明不了节点
     * 死了（核心 DNS 可能仍能解析），不标红、不参与清理。
     */
    fun fallsToUnknown(outcome: Outcome): Boolean =
        outcome !is Outcome.Resolved

    private val permits = Semaphore(MAX_IN_FLIGHT)

    private val pool: Executor = Executors.newCachedThreadPool(
        object : ThreadFactory {
            private val seq = AtomicInteger()
            override fun newThread(r: Runnable): Thread =
                Thread(r, "rift-test-dns-${seq.incrementAndGet()}").apply {
                    isDaemon = true
                }
        }
    )

    /**
     * 在独立池里跑一次阻塞解析，[timeoutMs] 内等结果。
     * [lookup] 抛任何 Exception 都算解析失败（NotFound），
     * 调用方按 [fallsToUnknown] 落未知，不标不可用。
     * 调用方协程取消时立即抛 CancellationException，不等预算；
     * 在飞的解析留在池里占名额，直到系统解析器自己返回。
     */
    suspend fun resolve(
        timeoutMs: Long = TIMEOUT_MS,
        executor: Executor = pool,
        slots: Semaphore = permits,
        lookup: () -> List<String>,
    ): Outcome {
        val deferred = CompletableDeferred<Outcome>()
        try {
            executor.execute {
                if (!slots.tryAcquire()) {
                    deferred.complete(Outcome.PoolFull)
                    return@execute
                }
                val outcome = try {
                    lookup().filter { it.isNotBlank() }
                        .takeIf { it.isNotEmpty() }
                        ?.let { Outcome.Resolved(it) }
                        ?: Outcome.NotFound
                } catch (e: Exception) {
                    Outcome.NotFound
                } finally {
                    // 先放名额再通知调用方：调用方拿到结果时
                    // 名额已回池，下一节点立刻能用。
                    slots.release()
                }
                // 超时/取消后 complete 返回 false，无害丢弃。
                deferred.complete(outcome)
            }
        } catch (e: RejectedExecutionException) {
            return Outcome.PoolFull
        }
        return withTimeoutOrNull(timeoutMs) { deferred.await() }
            ?: Outcome.TimedOut
    }
}

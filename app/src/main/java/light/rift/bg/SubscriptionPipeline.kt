package light.rift.bg

import kotlinx.coroutines.CancellationException
import light.rift.GroupOrder
import light.rift.database.DataStore
import light.rift.database.GroupManager
import light.rift.database.ProfileManager
import light.rift.database.ProxyGroup
import light.rift.ktx.Logs

/**
 * A4 (2026-12-05, -116): subscription post-update pipeline.
 *
 * Runs once after a subscription update succeeds (hooked in
 * GroupUpdater.executeUpdate, right after RawUpdater.doUpdate returns
 * normally). Three opt-in switches, all off by default; any one of
 * them on runs the pipeline. Steps, in order:
 *
 *  1. Test — one URL round over the updated group (not the current
 *     group). The round is the prerequisite for both later steps:
 *     prune only trusts results this round just measured, and sorting
 *     needs fresh delays. Fixed URL mode, never follows
 *     DataStore.autoSpeedTestMode (TCP dials the server directly and
 *     cannot prove a node dead). Runs even when VPN is down — UrlTest
 *     spins up a throwaway core and never touches the running service.
 *     If the test mutex is held by another round/batch, or the whole
 *     round fails, prune and sort are skipped together — never queued.
 *  2. Prune — silently delete nodes this round just measured as
 *     invalid (status 2/3). Nodes the round did not touch keep their
 *     old status, and stale 2/3 leftovers in the DB are not evidence.
 *     Referenced nodes are skipped, never retargeted (:bg has no UI
 *     for RuleTransferDialog) — see ProfileManager.pruneBlockers.
 *  3. Sort — set group.order = BY_DELAY (display order only;
 *     userOrder, i.e. the user's manual drag order, is untouched, and
 *     switching back to ORIGIN restores it).
 *
 * Hard rules: one step failing never blocks the next (except a failed
 * test round, which prunes and sorts nothing); nothing here may flip
 * executeUpdate's true to false — every non-cancellation failure is
 * caught and logged, here and per step. Cancellation propagates.
 */
object SubscriptionPipeline {

    /** Entry point from GroupUpdater. Never throws except CancellationException. */
    suspend fun runAfterUpdate(group: ProxyGroup) {
        try {
            runAfterUpdateInternal(group)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 最后一道防线：流水线任何未预料的错只记日志，绝不能把
            // executeUpdate 的 true 翻成 false。
            Logs.w("SubscriptionPipeline: group ${group.id} failed", e)
        }
    }

    private suspend fun runAfterUpdateInternal(group: ProxyGroup) {
        val doTest = DataStore.subscriptionPipelineAutoTest
        val doPrune = DataStore.subscriptionPipelinePruneInvalid
        val doSort = DataStore.subscriptionPipelineSortByDelay
        if (!doTest && !doPrune && !doSort) return

        // 测速是删与排序的前提：任一开关开着都要先跑一轮本组 URL 测速。
        val results = testGroup(group.id) ?: return
        var deleted = 0
        if (doPrune) {
            deleted = try {
                pruneInvalid(group, results)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w("SubscriptionPipeline: prune group ${group.id} failed", e)
                0
            }
        }
        var orderChanged = false
        if (doSort) {
            orderChanged = try {
                sortByDelay(group)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w("SubscriptionPipeline: sort group ${group.id} failed", e)
                false
            }
        }
        if (deleted > 0 || orderChanged) {
            // 删完 / 改完排序后刷新一次列表。排序本身经 updateGroup 已
            // 发过一次通知，这里是给删节点补的（deleteProfile2 不通知）。
            try {
                GroupManager.postUpdate(group)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(e)
            }
        }
        Logs.d(
            "SubscriptionPipeline: group ${group.id} done, " +
                "tested ${results.size}, pruned $deleted, sorted=$orderChanged"
        )
    }

    /**
     * One URL round over [groupId]. Returns id -> fresh status, or null
     * when the round must be skipped: another test round/batch holds
     * the mutex, or the round itself failed. Never queues or waits.
     */
    private suspend fun testGroup(groupId: Long): Map<Long, Int>? {
        val now = System.currentTimeMillis()
        // 互斥：单前缀 API 一次只能拦一侧。先预读——auto:/manual: 任一
        // 新鲜键在跑都跳过；再原子抢占（拦 manual:）。预读与抢占之间
        // 有竞态，最坏是两轮并跑：写回是列级的互不覆盖，删只认本轮
        // 内存里的结果集，不受影响。
        val cur = try {
            DataStore.configurationStore.getString(AutoSpeedTest.MUTEX_KEY, "") ?: ""
        } catch (e: Exception) {
            Logs.w(e)
            ""
        }
        if (cur.startsWith("auto:") || cur.startsWith("manual:")) {
            val ts = cur.substringAfter(":").toLongOrNull() ?: 0L
            if (now - ts < AutoSpeedTest.MUTEX_TTL_MS) {
                Logs.d("SubscriptionPipeline: test already running ($cur), skip")
                return null
            }
        }
        if (!DataStore.configurationStore.tryAcquireTestMutex(
                AutoSpeedTest.MUTEX_KEY, "pipeline:$now", "manual:", now, AutoSpeedTest.MUTEX_TTL_MS
            )
        ) {
            Logs.d("SubscriptionPipeline: test mutex busy, skip")
            return null
        }
        try {
            return AutoSpeedTest.runRoundForGroup(groupId, mode = "url", broadcast = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logs.w("SubscriptionPipeline: test round group $groupId failed", e)
            return null
        } finally {
            // 只清自己的键——抢占后别人可能已接管（与 worker 同款）。
            try {
                val current =
                    DataStore.configurationStore.getString(AutoSpeedTest.MUTEX_KEY, "") ?: ""
                if (current == "pipeline:$now") {
                    DataStore.configurationStore.putString(AutoSpeedTest.MUTEX_KEY, "")
                }
            } catch (e: Exception) {
                Logs.w(e)
            }
        }
    }

    /**
     * Delete nodes this round just measured invalid. Returns how many
     * were deleted. Only the fresh result map counts — nodes the round
     * did not touch keep their old status, and stale 2/3 leftovers in
     * the DB are not evidence.
     */
    private suspend fun pruneInvalid(group: ProxyGroup, results: Map<Long, Int>): Int {
        // ConfigurationFragment:1109 同款判定：未测（0）与测通（1）之外
        // 都是无效；本轮 URL 模式只会写出 1/3，2 是给以后留的口子。
        val candidates = results.filter { (_, status) -> status != 0 && status != 1 }.keys
        if (candidates.isEmpty()) return 0
        val blockers = ProfileManager.pruneBlockers(group, candidates)
        var deleted = 0
        var orphanedRules = 0
        for (id in candidates) {
            val reason = blockers[id]
            if (reason != null) {
                Logs.d("SubscriptionPipeline: keep $id ($reason)")
                continue
            }
            try {
                // 静默删（deleteProfile2）：不弹 RuleTransferDialog，
                // 不 Toast；主节点 key 与动态 key 由它内部清理。
                orphanedRules += ProfileManager.deleteProfile2(group.id, id)
                deleted++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w("SubscriptionPipeline: delete profile $id failed", e)
            }
        }
        if (orphanedRules > 0) {
            // 删前已排除规则引用；走到这里是有规则在检查与删除之间新指
            // 过来，并发所致，只记日志（规则本身不动，等下次用户处理）。
            Logs.w(
                "SubscriptionPipeline: pruned $deleted but " +
                    "$orphanedRules rules lost their outbound"
            )
        }
        if (deleted > 0) {
            Logs.d("SubscriptionPipeline: pruned $deleted invalid profiles from group ${group.id}")
        }
        return deleted
    }

    /**
     * Sort the group by delay. Only touches group.order (display order);
     * userOrder is untouched, so the manual drag order survives and
     * switching back to ORIGIN restores it. Returns true when the
     * stored order actually changed.
     */
    private suspend fun sortByDelay(group: ProxyGroup): Boolean {
        if (group.order == GroupOrder.BY_DELAY) return false
        group.order = GroupOrder.BY_DELAY
        // 与手动“按延迟排”同款调用：落盘 + 发通知（还会重排自动更新
        // 计划与排一次自动备份，都是幂等的）。
        GroupManager.updateGroup(group)
        return true
    }
}

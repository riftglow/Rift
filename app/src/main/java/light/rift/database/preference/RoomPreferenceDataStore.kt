package light.rift.database.preference

import light.rift.ktx.Logs
import androidx.preference.PreferenceDataStore

@Suppress("MemberVisibilityCanBePrivate", "unused")
open class RoomPreferenceDataStore(private val kvPairDao: KeyValuePair.Dao) :
    PreferenceDataStore() {

    // 2026-11-22 -59: 读缓存已删。缓存是按进程的，UI 进程和 :bg 服务进程
    // 各有一份；UI 写了新节点，:bg 进程还读着自己缓存里的旧值，切换
    // 永远切不到新节点（出口冻住、只有重开应用才变）。回到正式版
    // 0.2.29 的做法：每次读都直接查库（Room 读的是两进程共享的
    // SQLite 文件），:bg 永远拿到 UI 刚写的值。代价是列表滚动时
    // 每行要查 2–3 次库——正确优先，正式版就是这么跑的。

    // 不带默认值的读取：键不存在时返回 null，缺省值由调用方决定。
    fun getBoolean(key: String) = read(key)?.boolean
    fun getFloat(key: String) = read(key)?.float
    fun getInt(key: String) = read(key)?.long?.toInt()
    fun getLong(key: String) = read(key)?.long
    fun getString(key: String) = read(key)?.string

    fun getStringSet(key: String): Set<String>? {
        val pair = read(key) ?: return null
        val set = pair.stringSet
        if (set == null && pair.valueType == KeyValuePair.TYPE_STRING_SET) {
            // 损坏的 StringSet（旧 put 字符数/字节数错位，见
            // KeyValuePair）：读到即删掉这个键，下次写入即新格式，
            // 不让每次订阅更新都重复报 Warning。空集合解析出来是
            // 空集不是 null，所以 null 在这里只代表损坏。
            remove(key)
        }
        return set
    }

    // -79 B-I3：测速互斥的原子抢占（见 KeyValuePair.Dao.tryAcquireTestMutex）。
    // 返回 true 表示抢到了（本方已写入新值），false 表示对方的键还新鲜、
    // 本轮 / 本批不跑。
    fun tryAcquireTestMutex(
        key: String, newValue: String, blockingPrefix: String, nowMs: Long, ttlMs: Long
    ): Boolean = kvPairDao.tryAcquireTestMutex(key, newValue, blockingPrefix, nowMs, ttlMs)

    /** 342 优化：按前缀批量读字符串键（出口国家整表快照用）。 */
    fun getStringsByPrefix(prefix: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (pair in kvPairDao.getByPrefix(prefix)) {
            pair.string?.let { out[pair.key] = it }
        }
        return out
    }

    fun reset() {
        kvPairDao.reset()
    }

    override fun getBoolean(key: String, defValue: Boolean) = getBoolean(key) ?: defValue
    override fun getFloat(key: String, defValue: Float) = getFloat(key) ?: defValue
    override fun getInt(key: String, defValue: Int) = getInt(key) ?: defValue
    override fun getLong(key: String, defValue: Long) = getLong(key) ?: defValue
    override fun getString(key: String, defValue: String?) = getString(key) ?: defValue
    override fun getStringSet(key: String, defValue: MutableSet<String>?) =
        getStringSet(key) ?: defValue

    // 允许传 null 的写入：null 表示删掉这个键。
    fun putBoolean(key: String, value: Boolean?) =
        putOrRemove(key, value) { k, v -> putBoolean(k, v) }

    fun putFloat(key: String, value: Float?) =
        putOrRemove(key, value) { k, v -> putFloat(k, v) }

    fun putInt(key: String, value: Int?) =
        putOrRemove(key, value) { k, v -> putLong(k, v.toLong()) }

    fun putLong(key: String, value: Long?) =
        putOrRemove(key, value) { k, v -> putLong(k, v) }

    override fun putBoolean(key: String, value: Boolean) =
        write(key, KeyValuePair(key).put(value))

    override fun putFloat(key: String, value: Float) =
        write(key, KeyValuePair(key).put(value))

    override fun putInt(key: String, value: Int) =
        write(key, KeyValuePair(key).put(value.toLong()))

    override fun putLong(key: String, value: Long) =
        write(key, KeyValuePair(key).put(value))

    override fun putString(key: String, value: String?) =
        putOrRemove(key, value) { k, v -> write(k, KeyValuePair(k).put(v)) }

    override fun putStringSet(key: String, values: MutableSet<String>?) =
        putOrRemove(key, values) { k, v -> write(k, KeyValuePair(k).put(v)) }

    fun remove(key: String) {
        // 审核 #21：键本不存在时删除不是变更，不触发监听（设置
        // 监听会据此排自动备份，无变化不该排）。
        val existed = read(key) != null
        kvPairDao.delete(key)
        if (existed) fireChangeListener(key)
    }

    /** 多键原子写入（185 首启预设）：Room 列表插入同一事务，要么全落盘要么全不落。 */
    fun putAll(values: List<KeyValuePair>) {
        val changed = values.filter { !sameValue(read(it.key), it) }
        kvPairDao.insertOrReplace(values)
        changed.forEach { fireChangeListener(it.key) }
    }

    // 同值判定：类型与字节都相同才算没变。审核 #21 后设置监听
    // 会排自动备份，设置页打开时框架落默认值、同值重写不能误触发。
    private fun sameValue(old: KeyValuePair?, new: KeyValuePair): Boolean =
        old != null && old.valueType == new.valueType &&
            old.value.contentEquals(new.value)

    fun registerChangeListener(listener: OnPreferenceDataStoreChangeListener) {
        synchronized(listeners) {
            listeners.add(listener)
        }
    }

    fun unregisterChangeListener(listener: OnPreferenceDataStoreChangeListener) {
        synchronized(listeners) {
            listeners.remove(listener)
        }
    }

    private fun read(key: String): KeyValuePair? = kvPairDao[key]

    private fun write(key: String, pair: KeyValuePair) {
        val changed = !sameValue(read(key), pair)
        kvPairDao.put(pair)
        if (changed) fireChangeListener(key)
    }

    private fun <T> putOrRemove(key: String, value: T?, put: (String, T) -> Unit) {
        if (value == null) remove(key) else put(key, value)
    }

    private val listeners = HashSet<OnPreferenceDataStoreChangeListener>()

    private fun fireChangeListener(key: String) {
        val snapshot = synchronized(listeners) {
            listeners.toList()
        }
        // 188：监听器逐个隔离异常——数据已落盘，某个监听器抛错不许
        // 中断后续通知、更不许冒泡把已提交写入误报成失败（预设
        // putAll 曾因此可能报 FAILED 而六键实际已生效）。
        snapshot.forEach {
            try {
                it.onPreferenceDataStoreChanged(this, key)
            } catch (e: Exception) {
                Logs.w(e)
            }
        }
    }
}

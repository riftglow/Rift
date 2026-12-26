package light.rift.database.preference

import android.os.Parcel
import android.os.Parcelable
import androidx.room.Entity
import androidx.room.Ignore
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction

/**
 * One row of the key/value preference tables: a key, a type code, and
 * the value encoded by [KvCodec]. The table name, column names, type
 * codes and byte format are the persisted schema of every existing
 * install and backup, so they must not drift; only the code around
 * them is ours to rearrange.
 *
 * Typed views ([boolean], [long], ...) return null when the row holds
 * a different type, which is how callers tell "absent or wrong type"
 * apart from a stored value and fall back to their default. The
 * `put` overloads stamp the matching type code and return `this` so a
 * row can be built inline: `KeyValuePair(key).put(value)`. Storing
 * null is not representable here — that is deleting the row, which
 * the data-store layer handles.
 */
@Entity
class KeyValuePair() : Parcelable {

    @PrimaryKey
    var key: String = ""

    var valueType: Int = TYPE_UNINITIALIZED

    var value: ByteArray = ByteArray(0)

    @Ignore
    constructor(key: String) : this() {
        this.key = key
    }

    // Parcel order is key, type, bytes. Backup restore reads rows back
    // through CREATOR, so writer and reader must stay in this order.
    constructor(parcel: Parcel) : this() {
        key = parcel.readString()!!
        valueType = parcel.readInt()
        value = parcel.createByteArray()!!
    }

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        parcel.writeString(key)
        parcel.writeInt(valueType)
        parcel.writeByteArray(value)
    }

    override fun describeContents(): Int = 0

    // ---- typed views ----

    val boolean: Boolean?
        get() = if (valueType == TYPE_BOOLEAN) KvCodec.decodeBoolean(value) else null

    val float: Float?
        get() = if (valueType == TYPE_FLOAT) KvCodec.decodeFloat(value) else null

    @Suppress("DEPRECATION")
    @Deprecated("Use long.", ReplaceWith("long"))
    val int: Int?
        get() = if (valueType == TYPE_INT) KvCodec.decodeInt(value) else null

    /** Long view; legacy int rows (4 bytes) widen, see [KvCodec.decodeLongView]. */
    val long: Long?
        get() = KvCodec.decodeLongView(valueType, value)

    val string: String?
        get() = if (valueType == TYPE_STRING) KvCodec.decodeString(value) else null

    /** Null for other types and for corrupt bytes alike; see [KvCodec.decodeStringSet]. */
    val stringSet: Set<String>?
        get() = if (valueType == TYPE_STRING_SET) KvCodec.decodeStringSet(value) else null

    // ---- writers ----

    fun put(value: Boolean): KeyValuePair = stamp(TYPE_BOOLEAN, KvCodec.encodeBoolean(value))

    fun put(value: Float): KeyValuePair = stamp(TYPE_FLOAT, KvCodec.encodeFloat(value))

    @Suppress("DEPRECATION")
    @Deprecated("Use long.")
    fun put(value: Int): KeyValuePair = stamp(TYPE_INT, KvCodec.encodeInt(value))

    fun put(value: Long): KeyValuePair = stamp(TYPE_LONG, KvCodec.encodeLong(value))

    fun put(value: String): KeyValuePair = stamp(TYPE_STRING, KvCodec.encodeString(value))

    fun put(value: Set<String>): KeyValuePair =
        stamp(TYPE_STRING_SET, KvCodec.encodeStringSet(value))

    private fun stamp(type: Int, bytes: ByteArray): KeyValuePair {
        valueType = type
        value = bytes
        return this
    }

    @Suppress("IMPLICIT_CAST_TO_ANY")
    override fun toString(): String = when (valueType) {
        TYPE_BOOLEAN -> boolean
        TYPE_FLOAT -> float
        TYPE_LONG -> long
        TYPE_STRING -> string
        TYPE_STRING_SET -> stringSet
        else -> null
    }?.toString() ?: "null"

    companion object {
        // Persisted type codes. Literals on purpose: these values are
        // already sitting in users' databases, and KvCodecTest pins
        // them (and their agreement with KvCodec's copies).
        const val TYPE_UNINITIALIZED = 0
        const val TYPE_BOOLEAN = 1
        const val TYPE_FLOAT = 2

        @Deprecated("Use TYPE_LONG.")
        const val TYPE_INT = 3
        const val TYPE_LONG = 4
        const val TYPE_STRING = 5
        const val TYPE_STRING_SET = 6

        @JvmField
        val CREATOR = object : Parcelable.Creator<KeyValuePair> {
            override fun createFromParcel(parcel: Parcel): KeyValuePair =
                KeyValuePair(parcel)

            override fun newArray(size: Int): Array<KeyValuePair?> = arrayOfNulls(size)
        }
    }

    // Fully qualified on purpose: an imported @Dao would be shadowed
    // by this nested interface's own name and Room would not see it.
    @androidx.room.Dao
    interface Dao {

        @Query("SELECT * FROM `KeyValuePair`")
        fun all(): List<KeyValuePair>

        @Query("SELECT * FROM `KeyValuePair` WHERE `key` = :key")
        operator fun get(key: String): KeyValuePair?

        // 342 优化：前缀批量读，列表快照整表取出口国家代替每行
        // 一次 get。正式版前审核中危：substr 逐行算、全表扫描，
        // 改 key 范围条件走主键索引（上界 = 前缀 + 最大码点，
        // 前缀开头的 key 必然落在区间内），不用 LIKE 免下划线
        // 通配；只 select 实体三列（valueType 不能省，string
        // 视图靠它判类型，省了整表读成 null）。
        @Query(
            "SELECT `key`, `valueType`, `value` FROM `KeyValuePair` " +
                "WHERE `key` >= :prefix " +
                "AND `key` < :prefix || char(1114111)"
        )
        fun getByPrefix(prefix: String): List<KeyValuePair>

        @Insert(onConflict = OnConflictStrategy.REPLACE)
        fun put(value: KeyValuePair): Long

        @Query("DELETE FROM `KeyValuePair` WHERE `key` = :key")
        fun delete(key: String): Int

        @Query("DELETE FROM `KeyValuePair`")
        fun reset(): Int

        @Insert
        fun insert(list: List<KeyValuePair>)

        // Merge restore (2026-11-10): settings from the backup win on
        // conflict, everything else is kept.
        @Insert(onConflict = OnConflictStrategy.REPLACE)
        fun insertOrReplace(list: List<KeyValuePair>)

        // -79 B-I3：测速互斥的原子抢占。原先是先读、再判断、再写
        // （check-then-act）：主进程与 :bg 的自动轮次同时读到空/过期
        // 键，会双双认为是自己持有，同时跑两轮。整个“读-判-写”包在
        // 一个 SQLite 写事务里（Android 用 BEGIN EXCLUSIVE），另一进
        // 程的事务会阻塞到本事务提交、再读到新值，于是只有一个抢得到。
        // blockingPrefix 是对方的前缀（自动轮次只认 "manual:"，手动
        // 只认 "auto:"）；同侧的键（新一轮 / 新一批手动）直接覆盖。
        // 键不存在、已清空、或对方键已过期（now - ts >= ttlMs）都可抢。
        @Transaction
        fun tryAcquireTestMutex(
            key: String,
            newValue: String,
            blockingPrefix: String,
            nowMs: Long,
            ttlMs: Long
        ): Boolean {
            val cur = get(key)?.string
            if (cur != null && cur.startsWith(blockingPrefix)) {
                val ts = cur.substringAfter(blockingPrefix).toLongOrNull() ?: 0L
                if (nowMs - ts < ttlMs) return false
            }
            put(KeyValuePair(key).put(newValue))
            return true
        }
    }
}

package light.rift.database.preference

import android.os.Parcel
import android.os.Parcelable
import androidx.room.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

@Entity
class KeyValuePair() : Parcelable {
    companion object {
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
            override fun createFromParcel(parcel: Parcel): KeyValuePair {
                return KeyValuePair(parcel)
            }

            override fun newArray(size: Int): Array<KeyValuePair?> {
                return arrayOfNulls(size)
            }
        }
    }

    @androidx.room.Dao
    interface Dao {

        @Query("SELECT * FROM `KeyValuePair`")
        fun all(): List<KeyValuePair>

        @Query("SELECT * FROM `KeyValuePair` WHERE `key` = :key")
        operator fun get(key: String): KeyValuePair?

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

    @PrimaryKey
    var key: String = ""
    var valueType: Int = TYPE_UNINITIALIZED
    var value: ByteArray = ByteArray(0)

    val boolean: Boolean?
        get() = if (valueType == TYPE_BOOLEAN) ByteBuffer.wrap(value).get() != 0.toByte() else null
    val float: Float?
        get() = if (valueType == TYPE_FLOAT) ByteBuffer.wrap(value).float else null

    @Suppress("DEPRECATION")
    @Deprecated("Use long.", ReplaceWith("long"))
    val int: Int?
        get() = if (valueType == TYPE_INT) ByteBuffer.wrap(value).int else null
    val long: Long?
        get() = when (valueType) {
            @Suppress("DEPRECATION") TYPE_INT,
            -> ByteBuffer.wrap(value).int.toLong()
            TYPE_LONG -> ByteBuffer.wrap(value).long
            else -> null
        }
    val string: String?
        get() = if (valueType == TYPE_STRING) String(value) else null
    val stringSet: Set<String>?
        get() {
            if (valueType != TYPE_STRING_SET) return null
            val buffer = ByteBuffer.wrap(value)
            val result = HashSet<String>()
            while (buffer.hasRemaining()) {
                // 损坏防护（2026-12-07 闪退）：长度前缀本身要占 4 字节；
                // 长度为负、或超过剩余字节数，说明字节流已错位——旧
                // put 写的是字符数、存的却是 UTF-8 字节，含非 ASCII
                // （如中文节点名）的集合读回时必然错位，下一段长度读
                // 成负数就抛 NegativeArraySizeException。停止解析、返
                // 回 null 走调用方默认值，不抛。
                if (buffer.remaining() < 4) return null
                val len = buffer.int
                if (len < 0 || len > buffer.remaining()) return null
                val chArr = ByteArray(len)
                buffer.get(chArr)
                result.add(String(chArr))
            }
            return result
        }

    @Ignore
    constructor(key: String) : this() {
        this.key = key
    }

    // putting null requires using DataStore
    fun put(value: Boolean): KeyValuePair {
        valueType = TYPE_BOOLEAN
        this.value = ByteBuffer.allocate(1).put((if (value) 1 else 0).toByte()).array()
        return this
    }

    fun put(value: Float): KeyValuePair {
        valueType = TYPE_FLOAT
        this.value = ByteBuffer.allocate(4).putFloat(value).array()
        return this
    }

    @Suppress("DEPRECATION")
    @Deprecated("Use long.")
    fun put(value: Int): KeyValuePair {
        valueType = TYPE_INT
        this.value = ByteBuffer.allocate(4).putInt(value).array()
        return this
    }

    fun put(value: Long): KeyValuePair {
        valueType = TYPE_LONG
        this.value = ByteBuffer.allocate(8).putLong(value).array()
        return this
    }

    fun put(value: String): KeyValuePair {
        valueType = TYPE_STRING
        this.value = value.toByteArray()
        return this
    }

    fun put(value: Set<String>): KeyValuePair {
        valueType = TYPE_STRING_SET
        val stream = ByteArrayOutputStream()
        val intBuffer = ByteBuffer.allocate(4)
        for (v in value) {
            // 2026-12-07 闪退：长度前缀必须写 UTF-8 字节数，不能写
            // v.length（字符数）。中文一个字符 3 字节，旧写法读回时
            // 必然错位、下一段长度读成负数炸 NegativeArraySizeException。
            // 旧数据兼容：全 ASCII 的旧数据字符数 = 字节数，新读法照
            // 常读出；含非 ASCII 的旧数据已错位，新 getter 校验到即
            // 返回 null 走默认值，下次订阅更新重写为新格式。
            val bytes = v.toByteArray()
            intBuffer.rewind()
            stream.write(intBuffer.putInt(bytes.size).array())
            stream.write(bytes)
        }
        this.value = stream.toByteArray()
        return this
    }

    @Suppress("IMPLICIT_CAST_TO_ANY")
    override fun toString(): String {
        return when (valueType) {
            TYPE_BOOLEAN -> boolean
            TYPE_FLOAT -> float
            TYPE_LONG -> long
            TYPE_STRING -> string
            TYPE_STRING_SET -> stringSet
            else -> null
        }?.toString() ?: "null"
    }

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

    override fun describeContents(): Int {
        return 0
    }

}

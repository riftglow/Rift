package light.rift.fmt

import androidx.room.TypeConverter
import com.esotericsoftware.kryo.KryoException
import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import light.rift.core.proxy.anytls.AnyTLSBean
import light.rift.core.proxy.config.ConfigBean
import light.rift.core.proxy.shadowtls.ShadowTLSBean
import light.rift.core.utils.JavaUtil
import light.rift.database.SubscriptionBean
import light.rift.fmt.http.HttpBean
import light.rift.fmt.hysteria.HysteriaBean
import light.rift.fmt.internal.ChainBean
import light.rift.fmt.shadowsocks.ShadowsocksBean
import light.rift.fmt.socks.SOCKSBean
import light.rift.fmt.snell.SnellBean
import light.rift.fmt.masque.MasqueBean
import light.rift.fmt.naive.NaiveBean
import light.rift.fmt.sudoku.SudokuBean
import light.rift.fmt.ssh.SSHBean
import light.rift.fmt.trojan.TrojanBean
import light.rift.fmt.tuic.TuicBean
import light.rift.fmt.v2ray.VMessBean
import light.rift.fmt.wireguard.WireGuardBean
import light.rift.ktx.byteBuffer

object KryoConverters {

    private val NULL = ByteArray(0)

    @TypeConverter
    @JvmStatic
    fun serialize(bean: Serializable?): ByteArray {
        if (bean == null) return NULL
        val out = ByteArrayOutputStream()
        val buffer = out.byteBuffer()
        bean.serializeToBuffer(buffer)
        buffer.flush()
        buffer.close()
        return out.toByteArray()
    }

    // 审核 #4：反序列化失败一律上抛，不再吞异常返回半成品对象。
    // 旧做法下损坏的备份节点会被静默导入成字段缺失的半成品、还报
    // 成功；现在 finishImport 的全量预解析会在写库前抛错、旧数据
    // 不动。克隆路径（serialize 自己再 deserialize）不会失败；
    // 深链/通用链接解析的调用方本就 catch 后记 skipped。
    @JvmStatic
    fun <T : Serializable> deserialize(bean: T, bytes: ByteArray?): T {
        if (bytes == null) return bean
        val input = ByteArrayInputStream(bytes)
        val buffer = input.byteBuffer()
        try {
            bean.deserializeFromBuffer(buffer)
        } catch (e: KryoException) {
            throw IllegalStateException(
                "数据损坏或来自更新版本，无法解析（${bean.javaClass.simpleName}）", e
            )
        }
        bean.initializeDefaultValues()
        return bean
    }

    @TypeConverter
    @JvmStatic
    fun socksDeserialize(bytes: ByteArray?): SOCKSBean? {
        if (JavaUtil.isEmpty(bytes)) return null
        return deserialize(SOCKSBean(), bytes)
    }

    @TypeConverter
    @JvmStatic
    fun httpDeserialize(bytes: ByteArray?): HttpBean? {
        if (JavaUtil.isEmpty(bytes)) return null
        return deserialize(HttpBean(), bytes)
    }

    @TypeConverter
    @JvmStatic
    fun shadowsocksDeserialize(bytes: ByteArray?): ShadowsocksBean? {
        if (JavaUtil.isEmpty(bytes)) return null
        return deserialize(ShadowsocksBean(), bytes)
    }

    @TypeConverter
    @JvmStatic
    fun configDeserialize(bytes: ByteArray?): ConfigBean? {
        if (JavaUtil.isEmpty(bytes)) return null
        return deserialize(ConfigBean(), bytes)
    }

    @TypeConverter
    @JvmStatic
    fun vmessDeserialize(bytes: ByteArray?): VMessBean? {
        if (JavaUtil.isEmpty(bytes)) return null
        return deserialize(VMessBean(), bytes)
    }

    @TypeConverter
    @JvmStatic
    fun trojanDeserialize(bytes: ByteArray?): TrojanBean? {
        if (JavaUtil.isEmpty(bytes)) return null
        return deserialize(TrojanBean(), bytes)
    }

    @TypeConverter
    @JvmStatic
    fun hysteriaDeserialize(bytes: ByteArray?): HysteriaBean? {
        if (JavaUtil.isEmpty(bytes)) return null
        return deserialize(HysteriaBean(), bytes)
    }

    @TypeConverter
    @JvmStatic
    fun sshDeserialize(bytes: ByteArray?): SSHBean? {
        if (JavaUtil.isEmpty(bytes)) return null
        return deserialize(SSHBean(), bytes)
    }

    @TypeConverter
    @JvmStatic
    fun wireguardDeserialize(bytes: ByteArray?): WireGuardBean? {
        if (JavaUtil.isEmpty(bytes)) return null
        return deserialize(WireGuardBean(), bytes)
    }

    @TypeConverter
    @JvmStatic
    fun tuicDeserialize(bytes: ByteArray?): TuicBean? {
        if (JavaUtil.isEmpty(bytes)) return null
        return deserialize(TuicBean(), bytes)
    }

    @TypeConverter
    @JvmStatic
    fun shadowTLSDeserialize(bytes: ByteArray?): ShadowTLSBean? {
        if (JavaUtil.isEmpty(bytes)) return null
        return deserialize(ShadowTLSBean(), bytes)
    }

    @TypeConverter
    @JvmStatic
    fun anyTLSDeserialize(bytes: ByteArray?): AnyTLSBean? {
        if (JavaUtil.isEmpty(bytes)) return null
        return deserialize(AnyTLSBean(), bytes)
    }

    @TypeConverter
    @JvmStatic
    fun snellDeserialize(bytes: ByteArray?): SnellBean? {
        if (JavaUtil.isEmpty(bytes)) return null
        return deserialize(SnellBean(), bytes)
    }

    // 第 6 批 MASQUE
    @TypeConverter
    @JvmStatic
    fun masqueDeserialize(bytes: ByteArray?): MasqueBean? {
        if (JavaUtil.isEmpty(bytes)) return null
        return deserialize(MasqueBean(), bytes)
    }

    // NaiveProxy（321）
    @TypeConverter
    @JvmStatic
    fun naiveDeserialize(bytes: ByteArray?): NaiveBean? {
        if (JavaUtil.isEmpty(bytes)) return null
        return deserialize(NaiveBean(), bytes)
    }

    // Sudoku v1（337）
    @TypeConverter
    @JvmStatic
    fun sudokuDeserialize(bytes: ByteArray?): SudokuBean? {
        if (JavaUtil.isEmpty(bytes)) return null
        return deserialize(SudokuBean(), bytes)
    }

    @TypeConverter
    @JvmStatic
    fun chainDeserialize(bytes: ByteArray?): ChainBean? {
        if (JavaUtil.isEmpty(bytes)) return null
        return deserialize(ChainBean(), bytes)
    }

    @TypeConverter
    @JvmStatic
    fun subscriptionDeserialize(bytes: ByteArray?): SubscriptionBean? {
        if (JavaUtil.isEmpty(bytes)) return null
        return deserialize(SubscriptionBean(), bytes)
    }
}

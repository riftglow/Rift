package light.rift.database

import android.content.Context
import android.content.Intent
import androidx.room.*
import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import light.rift.R
import light.rift.fmt.*
import light.rift.fmt.http.HttpBean
import light.rift.fmt.http.toUri
import light.rift.fmt.hysteria.*
import light.rift.fmt.internal.ChainBean
import light.rift.fmt.shadowsocks.*
import light.rift.fmt.snell.SnellBean
import light.rift.fmt.snell.toUri
import light.rift.fmt.masque.MasqueBean
import light.rift.fmt.masque.hasFieldsOutsideStandardLink
import light.rift.fmt.masque.toUri
import light.rift.fmt.naive.NaiveBean
import light.rift.fmt.naive.toUri
import light.rift.fmt.sudoku.SudokuBean
import light.rift.fmt.sudoku.toUri
import light.rift.core.proxy.shadowtls.ShadowTLSBean
import light.rift.fmt.socks.SOCKSBean
import light.rift.fmt.socks.toUri
import light.rift.fmt.ssh.SSHBean
import light.rift.fmt.trojan.TrojanBean
import light.rift.fmt.trojan.toUri
import light.rift.fmt.tuic.TuicBean
import light.rift.fmt.tuic.toUri
import light.rift.fmt.v2ray.*
import light.rift.fmt.wireguard.WireGuardBean
import light.rift.ktx.app
import light.rift.ui.profile.*
import light.rift.core.SingBoxOptions.MultiplexOptions
import light.rift.core.proxy.anytls.AnyTLSBean
import light.rift.core.proxy.anytls.AnyTLSSettingsActivity
import light.rift.core.proxy.anytls.toUri
import light.rift.core.proxy.config.ConfigBean
import light.rift.core.proxy.config.ConfigSettingActivity
import light.rift.core.proxy.shadowtls.ShadowTLSSettingsActivity

@Entity(
    tableName = "proxy_entities", indices = [Index("groupId", name = "groupId")]
)
data class ProxyEntity(
    @PrimaryKey(autoGenerate = true) var id: Long = 0L,
    var groupId: Long = 0L,
    var type: Int = 0,
    var userOrder: Long = 0L,
    var tx: Long = 0L,
    var rx: Long = 0L,
    var status: Int = 0,
    var ping: Int = 0,
    // 下载测速结果（同行批第 4 项）：平均速度 bytes/s，0 = 未测过。
    var downloadSpeed: Long = 0L,
    // 节点级前置代理（ShadowTLS Tier 2）：另一节点的 id，0 = 无。
    // 出站经 detour 走该节点（ConfigBuilder.resolveChain 展开）；
    // 指向不存在 / 自指 / 互指的节点时构建期直接报错，不下发坏配置。
    // 只有这一列参与前置，bean 字段不动（putBean 不碰它，订阅更新保留）。
    var frontProxyId: Long = 0L,
    // 按节点设 DNS：解析该节点服务器域名用的 DNS 服务器，空 = 跟随全局。
    // 出站经 domain_resolver 走 dns-node-<id> 服务器条目（ConfigBuilder 下发）；
    // 只有这一列参与，bean 字段不动（putBean 不碰它，订阅更新保留）。
    // 备份：v2 起进序列化（与 frontProxyId 同批），v1 备份恢复后此列归零。
    var dnsServer: String = "",
    var uuid: String = "",
    var error: String? = null,
    var socksBean: SOCKSBean? = null,
    var httpBean: HttpBean? = null,
    var ssBean: ShadowsocksBean? = null,
    var vmessBean: VMessBean? = null,
    var trojanBean: TrojanBean? = null,
    var hysteriaBean: HysteriaBean? = null,
    var tuicBean: TuicBean? = null,
    var sshBean: SSHBean? = null,
    var wgBean: WireGuardBean? = null,
    var shadowTLSBean: ShadowTLSBean? = null,
    var anyTLSBean: AnyTLSBean? = null,
    var snellBean: SnellBean? = null,
    var masqueBean: MasqueBean? = null,
    var naiveBean: NaiveBean? = null,
    var sudokuBean: SudokuBean? = null,
    var chainBean: ChainBean? = null,
    var configBean: ConfigBean? = null,
) : Serializable() {

    companion object {
        const val TYPE_SOCKS = 0
        const val TYPE_HTTP = 1
        const val TYPE_SS = 2
        const val TYPE_VMESS = 4
        const val TYPE_TROJAN = 6

        const val TYPE_SSH = 17
        const val TYPE_WG = 18

        // 退役类型号，永不复用（2026-11-16 删插件协议）：
        // TYPE_TROJAN_GO = 7、TYPE_NAIVE = 9、TYPE_MIERU = 21
        // TYPE_NEKO = 999（2026-11-16 删 NekoBean，永不复用）
        const val TYPE_HYSTERIA = 15
        const val TYPE_SHADOWTLS = 19
        const val TYPE_TUIC = 20
        const val TYPE_ANYTLS = 22
        const val TYPE_SNELL = 24

        // 第 6 批 MASQUE：新类型号 25（24 是 Snell；退役号永不复用）。
        const val TYPE_MASQUE = 25

        // NaiveProxy（321）：新类型号 26（9 是退役的旧插件 Naive，永不复用）。
        const val TYPE_NAIVE = 26

        // Sudoku v1（337）：新类型号 27（退役号永不复用）。
        const val TYPE_SUDOKU = 27

        const val TYPE_CONFIG = 998

        const val TYPE_CHAIN = 8

        val chainName by lazy { app.getString(R.string.proxy_chain) }

        @JvmField
        val CREATOR = object : CREATOR<ProxyEntity>() {

            override fun newInstance(): ProxyEntity {
                return ProxyEntity()
            }

            override fun newArray(size: Int): Array<ProxyEntity?> {
                return arrayOfNulls(size)
            }
        }
    }

    @Ignore
    @Transient
    var dirty: Boolean = false

    override fun initializeDefaultValues() {
    }

    override fun serializeToBuffer(output: ByteBufferOutput) {
        output.writeInt(2)

        output.writeLong(id)
        output.writeLong(groupId)
        output.writeInt(type)
        output.writeLong(userOrder)
        output.writeLong(tx)
        output.writeLong(rx)
        output.writeInt(status)
        output.writeInt(ping)
        output.writeString(uuid)
        output.writeString(error)

        val data = KryoConverters.serialize(requireBean())
        output.writeVarInt(data.size, true)
        output.writeBytes(data)

        output.writeBoolean(dirty)

        // v1（同行批第 4 项）：字段追加末尾，旧版数据无此字段。
        output.writeLong(downloadSpeed)

        // v2（-108 C2）：末尾追加前置指针与按节点 DNS。旧版读 v2 会错位，
        // 属单向不兼容（2026-11-23 备份方针：新备份导不进旧版可接受）。
        output.writeLong(frontProxyId)
        output.writeString(dnsServer)
    }

    override fun deserializeFromBuffer(input: ByteBufferInput) {
        val version = input.readInt()
        // 审核 #4：载荷版本高于本版认识的上限时明确报错（需升级），
        // 不按旧布局错位解析出半成品节点。顶层备份 version 是第一道
        // 锁，这里是节点载荷自己的第二道。
        if (version > 2) {
            error("节点数据版本 $version 高于本版支持的 2，请先升级 Rift 再导入")
        }

        id = input.readLong()
        groupId = input.readLong()
        type = input.readInt()
        userOrder = input.readLong()
        tx = input.readLong()
        rx = input.readLong()
        status = input.readInt()
        ping = input.readInt()
        uuid = input.readString()
        error = input.readString()
        putByteArray(input.readBytes(input.readVarInt(true)))

        dirty = input.readBoolean()

        // v1（同行批第 4 项）：version 0 的旧数据无此字段，读 0。
        downloadSpeed = if (version >= 1) input.readLong() else 0L

        // v2（-108 C2）：与 serialize 末尾顺序一致；v1 及更旧数据无此二字段，补默认。
        frontProxyId = if (version >= 2) input.readLong() else 0L
        dnsServer = if (version >= 2) input.readString() else ""
    }


    fun putByteArray(byteArray: ByteArray) {
        when (type) {
            TYPE_SOCKS -> socksBean = KryoConverters.socksDeserialize(byteArray)
            TYPE_HTTP -> httpBean = KryoConverters.httpDeserialize(byteArray)
            TYPE_SS -> ssBean = KryoConverters.shadowsocksDeserialize(byteArray)
            TYPE_VMESS -> vmessBean = KryoConverters.vmessDeserialize(byteArray)
            TYPE_TROJAN -> trojanBean = KryoConverters.trojanDeserialize(byteArray)
            TYPE_HYSTERIA -> hysteriaBean = KryoConverters.hysteriaDeserialize(byteArray)
            TYPE_SSH -> sshBean = KryoConverters.sshDeserialize(byteArray)
            TYPE_WG -> wgBean = KryoConverters.wireguardDeserialize(byteArray)
            TYPE_TUIC -> tuicBean = KryoConverters.tuicDeserialize(byteArray)
            TYPE_SHADOWTLS -> shadowTLSBean = KryoConverters.shadowTLSDeserialize(byteArray)
            TYPE_ANYTLS -> anyTLSBean = KryoConverters.anyTLSDeserialize(byteArray)
            TYPE_SNELL -> snellBean = KryoConverters.snellDeserialize(byteArray)
            TYPE_MASQUE -> masqueBean = KryoConverters.masqueDeserialize(byteArray)
            TYPE_NAIVE -> naiveBean = KryoConverters.naiveDeserialize(byteArray)
            TYPE_SUDOKU -> sudokuBean = KryoConverters.sudokuDeserialize(byteArray)
            TYPE_CHAIN -> chainBean = KryoConverters.chainDeserialize(byteArray)
            TYPE_CONFIG -> configBean = KryoConverters.configDeserialize(byteArray)
            // 审核 #4：未知 type（退役号或新版新增协议）不再留 bean=null
            // 的僵尸节点进库，预解析期就明确报错、整份备份不写库。
            else -> error("未知节点类型 $type，备份可能来自更新版本的 Rift，请先升级")
        }
        // 已知 type 但载荷为空时 xxxDeserialize 返回 null，同样在此
        // 点名报错，不把 bean=null 的节点放进库里等连接时才炸。
        requireBean()
    }

    fun displayType(): String = when (type) {
        TYPE_SOCKS -> socksBean!!.protocolName()
        TYPE_HTTP -> if (httpBean!!.isTLS()) "HTTPS" else "HTTP"
        TYPE_SS -> "Shadowsocks"
        TYPE_VMESS -> if (vmessBean!!.isVLESS) "VLESS" else "VMess"
        TYPE_TROJAN -> "Trojan"
        TYPE_HYSTERIA -> "Hysteria" + hysteriaBean!!.protocolVersion
        TYPE_SSH -> "SSH"
        TYPE_WG -> "WireGuard"
        TYPE_TUIC -> "TUIC"
        TYPE_SHADOWTLS -> "ShadowTLS"
        TYPE_ANYTLS -> "AnyTLS"
        TYPE_SNELL -> "Snell"
        TYPE_MASQUE -> "MASQUE"
        TYPE_NAIVE -> "Naive"
        TYPE_SUDOKU -> "Sudoku"
        TYPE_CHAIN -> chainName
        TYPE_CONFIG -> configBean!!.displayType()
        else -> "Undefined type $type"
    }

    fun displayName() = requireBean().displayName()
    fun displayAddress() = requireBean().displayAddress()

    fun requireBean(): AbstractBean {
        return when (type) {
            TYPE_SOCKS -> socksBean
            TYPE_HTTP -> httpBean
            TYPE_SS -> ssBean
            TYPE_VMESS -> vmessBean
            TYPE_TROJAN -> trojanBean
            TYPE_HYSTERIA -> hysteriaBean
            TYPE_SSH -> sshBean
            TYPE_WG -> wgBean
            TYPE_TUIC -> tuicBean
            TYPE_SHADOWTLS -> shadowTLSBean
            TYPE_ANYTLS -> anyTLSBean
            TYPE_SNELL -> snellBean
            TYPE_MASQUE -> masqueBean
            TYPE_NAIVE -> naiveBean
            TYPE_SUDOKU -> sudokuBean
            TYPE_CHAIN -> chainBean
            TYPE_CONFIG -> configBean
            else -> error("Undefined type $type")
            // 不调 displayType() 拼消息：bean 为 null 时它自己先 NPE，
            // 把真正的病因盖掉（审核 #4）。
        } ?: error("节点数据为空（type=$type），该节点已损坏，请删除后重新导入")
    }

    fun haveLink(): Boolean {
        return when (type) {
            TYPE_CHAIN -> false
            else -> true
        }
    }

    fun haveStandardLink(): Boolean {
        return when (val bean = requireBean()) {
            is SSHBean -> false
            is WireGuardBean -> false
            is ShadowTLSBean -> false
            is ConfigBean -> false
            // MASQUE 带链接外字段（证书/headers/隧道地址
            // 等）走 SN Link 整 Bean，标准链接会静默丢
            // 字段；纯账号密码型照常标准链接。
            is MasqueBean -> !bean.hasFieldsOutsideStandardLink()
            else -> true
        }
    }

    /**
     * 375/377：标准链接带不走的有效字段（复制/导出前提示用）。
     * 只报真正生效的；377 起 pcs/ech(config) 链接能带，
     * ECH 只剩开着却无 config 的 enable-only 形带不走。
     * AnyTLS 扩围：证书/mTLS（成对才生效）/会话复用。
     */
    fun standardLinkDroppedFields(): List<String> {
        val bean = requireBean()
        if (bean is AnyTLSBean) {
            return buildList {
                if (bean.certificates.isNotBlank()) add("certificates")
                if (bean.clientCertificate.isNotBlank() &&
                    bean.clientKey.isNotBlank()
                ) add("mtls")
                if ((bean.idleSessionCheckInterval ?: 0) > 0 ||
                    (bean.idleSessionTimeout ?: 0) > 0 ||
                    (bean.minIdleSession ?: 0) > 0
                ) add("session")
            }
        }
        if (bean !is StandardV2RayBean || bean is ShadowTLSBean) {
            return emptyList()
        }
        return buildList {
            if (bean.enableMux && bean !is HttpBean) add("mux")
            if (bean.enableECH && bean.echConfig.isBlank() &&
                bean.isTLS() && bean.realityPubKey.isBlank()
            ) add("ech")
            // HTTP/VMess 链接不带证书（VLESS/Trojan 带 cert）。
            if (bean.isTLS() && bean.certificates.isNotBlank() &&
                (bean is HttpBean ||
                    (bean is VMessBean && !bean.isVLESS))
            ) add("certificates")
            // VMess/HTTP 标准链接不带 Reality 公钥（Trojan 带）。
            if (bean.realityPubKey.isNotBlank() && bean.isTLS() &&
                (bean is HttpBean ||
                    (bean is VMessBean && !bean.isVLESS))
            ) add("reality")
        }
    }

    fun toStdLink(compact: Boolean = false): String = with(requireBean()) {
        when (this) {
            is SOCKSBean -> toUri()
            is HttpBean -> toUri()
            is ShadowsocksBean -> toUri()
            is VMessBean -> toUri()
            is TrojanBean -> toUri()
            is HysteriaBean -> toUri()
            is TuicBean -> toUri()
            is AnyTLSBean -> toUri()
            is SnellBean -> toUri()
            // 带链接外字段的 MASQUE 在此直接回退 SN Link
            // 整 Bean，与 haveStandardLink 同口径收口：
            // 单节点复制/整组导出直调 toStdLink 不查
            // haveStandardLink，走标准链接会静默丢
            // 证书/headers/隧道地址等字段。
            is MasqueBean -> if (hasFieldsOutsideStandardLink()) {
                toUniversalLink()
            } else {
                toUri()
            }
            is NaiveBean -> toUri()
            is SudokuBean -> toUri()
            else -> toUniversalLink()
        }
    }

    fun exportConfig(): Pair<String, String> {
        var name = "${requireBean().displayName()}.json"

        return with(requireBean()) {
            StringBuilder().apply {
                val config = buildConfig(this@ProxyEntity, forExport = true)
                append(config.config)

                if (!config.externalIndex.all { it.chain.isEmpty() }) {
                    name = "profiles.txt"
                }

                // 链式外挂配置：插件协议已删（2026-11-16），不再有外挂配置可导出。
                // 没有任何 Bean 需要外挂。
            }.toString()
        } to name
    }

    /**
     * 单节点 JSON 查看（373 审核）：只建本节点一条链的配置，
     * 不带分组全组/规则引用/全局自定义（见 buildConfig 的
     * singleChain）。整份导出仍走 [exportConfig] 不变。
     * 调用方用结果 profileTagMap[id] 作主链 tag 过滤出站。
     */
    fun buildSingleChainConfig(): ConfigBuildResult =
        buildConfig(this, singleChain = true)

    // 外挂已全部删除（2026-11-16）：没有任何类型需要外部进程，恒为 false。
    // 调用方（ConfigBuilder 的链式外挂分支）保留原结构，恒走内部出站分支。
    fun needExternal(): Boolean {
        return false
    }

    fun singMux(): MultiplexOptions? {
        return when (type) {
            TYPE_VMESS -> MultiplexOptions().apply {
                enabled = vmessBean!!.enableMux
                padding = vmessBean!!.muxPadding
                max_streams = vmessBean!!.muxConcurrency
                protocol = when (vmessBean!!.muxType) {
                    1 -> "smux"
                    2 -> "yamux"
                    else -> "h2mux"
                }
            }

            TYPE_TROJAN -> MultiplexOptions().apply {
                enabled = trojanBean!!.enableMux
                padding = trojanBean!!.muxPadding
                max_streams = trojanBean!!.muxConcurrency
                protocol = when (trojanBean!!.muxType) {
                    1 -> "smux"
                    2 -> "yamux"
                    else -> "h2mux"
                }
            }

            else -> null
        }
    }

    fun putBean(bean: AbstractBean): ProxyEntity {
        socksBean = null
        httpBean = null
        ssBean = null
        vmessBean = null
        trojanBean = null
        hysteriaBean = null
        sshBean = null
        wgBean = null
        tuicBean = null
        shadowTLSBean = null
        anyTLSBean = null
        snellBean = null
        masqueBean = null
        naiveBean = null
        sudokuBean = null
        chainBean = null
        configBean = null

        when (bean) {
            is SOCKSBean -> {
                type = TYPE_SOCKS
                socksBean = bean
            }

            is HttpBean -> {
                type = TYPE_HTTP
                httpBean = bean
            }

            is ShadowsocksBean -> {
                type = TYPE_SS
                ssBean = bean
            }

            is VMessBean -> {
                type = TYPE_VMESS
                vmessBean = bean
            }

            is TrojanBean -> {
                type = TYPE_TROJAN
                trojanBean = bean
            }

            is HysteriaBean -> {
                type = TYPE_HYSTERIA
                hysteriaBean = bean
            }

            is SSHBean -> {
                type = TYPE_SSH
                sshBean = bean
            }

            is WireGuardBean -> {
                type = TYPE_WG
                wgBean = bean
            }

            is TuicBean -> {
                type = TYPE_TUIC
                tuicBean = bean
            }

            is ShadowTLSBean -> {
                type = TYPE_SHADOWTLS
                shadowTLSBean = bean
            }

            is AnyTLSBean -> {
                type = TYPE_ANYTLS
                anyTLSBean = bean
            }

            is SnellBean -> {
                type = TYPE_SNELL
                snellBean = bean
            }

            is NaiveBean -> {
                type = TYPE_NAIVE
                naiveBean = bean
            }

            is SudokuBean -> {
                type = TYPE_SUDOKU
                sudokuBean = bean
            }

            is MasqueBean -> {
                type = TYPE_MASQUE
                masqueBean = bean
            }

            is ChainBean -> {
                type = TYPE_CHAIN
                chainBean = bean
            }

            is ConfigBean -> {
                type = TYPE_CONFIG
                configBean = bean
            }

            else -> error("Undefined type $type")
        }
        return this
    }

    fun settingIntent(ctx: Context, isSubscription: Boolean): Intent {
        return Intent(
            ctx, when (type) {
                TYPE_SOCKS -> SocksSettingsActivity::class.java
                TYPE_HTTP -> HttpSettingsActivity::class.java
                TYPE_SS -> ShadowsocksSettingsActivity::class.java
                TYPE_VMESS -> VMessSettingsActivity::class.java
                TYPE_TROJAN -> TrojanSettingsActivity::class.java
                TYPE_HYSTERIA -> HysteriaSettingsActivity::class.java
                TYPE_SSH -> SSHSettingsActivity::class.java
                TYPE_WG -> WireGuardSettingsActivity::class.java
                TYPE_TUIC -> TuicSettingsActivity::class.java
                TYPE_SHADOWTLS -> ShadowTLSSettingsActivity::class.java
                TYPE_ANYTLS -> AnyTLSSettingsActivity::class.java
                TYPE_SNELL -> SnellSettingsActivity::class.java
                TYPE_MASQUE -> MasqueSettingsActivity::class.java
                TYPE_NAIVE -> NaiveSettingsActivity::class.java
                TYPE_SUDOKU -> SudokuSettingsActivity::class.java
                TYPE_CHAIN -> ChainSettingsActivity::class.java
                TYPE_CONFIG -> ConfigSettingActivity::class.java
                else -> throw IllegalArgumentException()
            }
        ).apply {
            putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, id)
            putExtra(ProfileSettingsActivity.EXTRA_IS_SUBSCRIPTION, isSubscription)
        }
    }

    @androidx.room.Dao
    interface Dao {

        @Query("select * from proxy_entities")
        fun getAll(): List<ProxyEntity>

        // 首启预设判定（185）：只数个数，不加载全部节点 blob。
        @Query("SELECT COUNT(*) FROM proxy_entities")
        fun countAll(): Long

        @Query("SELECT id FROM proxy_entities WHERE groupId = :groupId ORDER BY userOrder")
        fun getIdsByGroup(groupId: Long): List<Long>

        @Query("SELECT * FROM proxy_entities WHERE groupId = :groupId ORDER BY userOrder")
        fun getByGroup(groupId: Long): List<ProxyEntity>

        @Query("SELECT * FROM proxy_entities WHERE id in (:proxyIds)")
        fun getEntities(proxyIds: List<Long>): List<ProxyEntity>

        @Query("SELECT COUNT(*) FROM proxy_entities WHERE groupId = :groupId")
        fun countByGroup(groupId: Long): Long

        @Query("SELECT  MAX(userOrder) + 1 FROM proxy_entities WHERE groupId = :groupId")
        fun nextOrder(groupId: Long): Long?

        @Query("SELECT * FROM proxy_entities WHERE id = :proxyId")
        fun getById(proxyId: Long): ProxyEntity?

        @Query("DELETE FROM proxy_entities WHERE id IN (:proxyId)")
        fun deleteById(proxyId: Long): Int

        @Query("DELETE FROM proxy_entities WHERE groupId = :groupId")
        fun deleteByGroup(groupId: Long)

        @Query("DELETE FROM proxy_entities WHERE groupId in (:groupId)")
        fun deleteByGroup(groupId: LongArray)

        @Delete
        fun deleteProxy(proxy: ProxyEntity): Int

        @Delete
        fun deleteProxy(proxies: List<ProxyEntity>): Int

        @Update
        fun updateProxy(proxy: ProxyEntity): Int

        @Update
        fun updateProxy(proxies: List<ProxyEntity>): Int

        // 只写流量（2026-11-23 -66）：TrafficLooper 回写 rx/tx 时用这个，
        // 不用整实体 @Update——那会把配置里的旧 ping 也写回去，盖掉刚测的
        // 新延时（测完切页面回来延时变回旧值的根因）。流量显示走
        // TrafficData 广播，不依赖 updateProfile 的 onUpdated 通知。
        @Query("UPDATE proxy_entities SET rx = :rx, tx = :tx WHERE id = :id")
        fun updateTraffic(id: Long, rx: Long, tx: Long): Int

        // 只写前置代理（ShadowTLS Tier 2）：导入解析前置链接、编辑页选择器
        // 改前置时用这个，不用整实体 @Update——读-改-写之间别的写入者
        // （流量回写、自动轮次、订阅更新）会被整实体写回盖掉。
        @Query("UPDATE proxy_entities SET frontProxyId = :frontId WHERE id = :id")
        fun updateFrontProxy(id: Long, frontId: Long): Int

        // 只写按节点 DNS（2026-12-02）：长按菜单“设置 DNS”改 dnsServer 时
        // 用这个，不用整实体 @Update——同 updateFrontProxy 的理由。
        @Query("UPDATE proxy_entities SET dnsServer = :server WHERE id = :id")
        fun updateDnsServer(id: Long, server: String): Int

        // 只写分组与组内顺序（审核 C1）：编辑页移动分组用这个，不用
        // 整实体 @Update——同 updateFrontProxy 的理由，打开编辑页时
        // 加载的旧快照整实体写回会盖掉期间库内的测速/流量/DNS/前置
        // 等更新。
        @Query("UPDATE proxy_entities SET groupId = :groupId, userOrder = :userOrder WHERE id = :id")
        fun updateGroup(id: Long, groupId: Long, userOrder: Long): Int

        // 整组挪节点（2026-12-09，168：去重未分组种子组时，把多余行的节点
        // 并进保留行）。单条 UPDATE，不用逐实体读-改-写。
        @Query("UPDATE proxy_entities SET groupId = :toGroupId WHERE groupId = :fromGroupId")
        fun moveGroup(fromGroupId: Long, toGroupId: Long): Int

        // 只写测速结果（-79 B-I5）：自动轮次写回 status/ping/error 时用
        // 这个，不用整实体 @Update——读-改-写之间别的写入者（流量回写、
        // 订阅更新、用户改配置）会被整实体写回盖掉。
        @Query("UPDATE proxy_entities SET status = :status, ping = :ping, error = :error WHERE id = :id")
        fun updateTestResult(id: Long, status: Int, ping: Int, error: String?): Int

        // 只写下载结果（同行批第 4 项）：与 updateTestResult 同理，列级写回，
        // 不用整实体 @Update 盖掉并发的流量回写与自动轮次的延迟。status 必须
        // 一起写，否则重进列表读库还是旧状态、速度行又被藏起来。
        @Query("UPDATE proxy_entities SET status = :status, downloadSpeed = :downloadSpeed, error = :error WHERE id = :id")
        fun updateDownloadResult(id: Long, status: Int, downloadSpeed: Long, error: String?): Int

        @Insert
        fun addProxy(proxy: ProxyEntity): Long

        @Insert
        fun insert(proxies: List<ProxyEntity>)

        // Merge restore (2026-11-10): insert without clearing, skip
        // rows whose id already exists instead of aborting.
        @Insert(onConflict = OnConflictStrategy.IGNORE)
        fun insertIgnore(proxies: List<ProxyEntity>)

        @Query("DELETE FROM proxy_entities WHERE groupId = :groupId")
        fun deleteAll(groupId: Long): Int

        @Query("DELETE FROM proxy_entities")
        fun reset()

    }

    override fun describeContents(): Int {
        return 0
    }
}
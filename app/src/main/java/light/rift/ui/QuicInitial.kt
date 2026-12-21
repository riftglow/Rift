package light.rift.ui

import java.io.ByteArrayOutputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 最小 QUIC v1 Initial 构造（RFC 9000/9001），只为 UDP 443 探测发一包
 * 真 Initial、看服务器回不回 Initial/Retry/Version Negotiation。
 *
 * 为什么不能发垃圾包：QUIC 服务器对解不开的 Initial 直接丢弃、不回包，
 * 垃圾包测不出「443 通不通」。必须按 RFC 9001 §5.2 从 DCID 派生 Initial
 * 密钥、AES-128-GCM 加密 CRYPTO 帧（TLS 1.3 ClientHello，ALPN h3）、
 * 再做头部保护，服务器才会应答。应答哪怕是 CONNECTION_CLOSE 的 Initial
 * 也证明 UDP 443 路径通且对端是 QUIC 服务。
 *
 * 纯函数、无 Android 依赖，密钥派生与整包保护有 RFC 9001 Appendix A
 * 向量单测（QuicInitialTest）。随机数由调用方传入，构造可复现。
 */
object QuicInitial {

    /** 客户端 Initial 数据报下限（RFC 9000 §14.1），不足补 PADDING。 */
    const val DATAGRAM_SIZE = 1200

    private val INITIAL_SALT_V1 = hex("38762cf7f55934b34d179ae6a4c80cadccbb7f0a")
    private const val PACKET_NUMBER_LENGTH = 4

    /** Initial 密钥三件套，单测对 RFC 向量用。 */
    class Keys(val key: ByteArray, val iv: ByteArray, val hp: ByteArray)

    /** RFC 9001 §5.2：initial_secret → client_initial_secret → key/iv/hp。 */
    fun deriveClientKeys(dcid: ByteArray): Keys {
        val initialSecret = hkdfExtract(INITIAL_SALT_V1, dcid)
        val clientSecret = hkdfExpandLabel(initialSecret, "client in", 32)
        return Keys(
            key = hkdfExpandLabel(clientSecret, "quic key", 16),
            iv = hkdfExpandLabel(clientSecret, "quic iv", 12),
            hp = hkdfExpandLabel(clientSecret, "quic hp", 16),
        )
    }

    /**
     * 造一包可发的 Initial：CRYPTO 帧装 ClientHello（SNI=[serverName]、
     * ALPN h3），补 PADDING 到 [DATAGRAM_SIZE]。
     * [random] 至少 64 字节（ClientHello random 32 + session id 32 的素材，
     * key_share 借用前 32——我们不完成握手，服务器回 Initial 即达目的；
     * key_share 不是真 X25519 公钥也只会换来 alert/close，仍是应答）。
     */
    fun buildInitial(
        dcid: ByteArray,
        scid: ByteArray,
        serverName: String,
        random: ByteArray,
    ): ByteArray {
        require(dcid.size in 1..20 && scid.size in 0..20) { "bad connection id length" }
        require(random.size >= 64) { "random too short" }
        val clientHello = buildClientHello(serverName, random)
        val cryptoFrame = ByteArrayOutputStream().apply {
            write(0x06) // CRYPTO 帧
            writeVarint(0) // offset
            writeVarint(clientHello.size)
            write(clientHello)
        }.toByteArray()
        // 头长：1 + 4 版本 + 1 + dcid + 1 + scid + 1 token 长 + 2 length + 4 PN。
        val headerLength = 1 + 4 + 1 + dcid.size + 1 + scid.size + 1 + 2 + PACKET_NUMBER_LENGTH
        val plaintextLength = DATAGRAM_SIZE - headerLength - 16 // 16 = GCM tag
        require(cryptoFrame.size <= plaintextLength) { "client hello too large" }
        val plaintext = cryptoFrame + ByteArray(plaintextLength - cryptoFrame.size)
        return protectInitial(dcid, scid, packetNumber = 0, plaintext = plaintext)
    }

    /**
     * 给明文载荷做 Initial 包保护（AEAD + 头部保护）。单测拿 RFC 9001
     * Appendix A.2 的载荷与 PN=2 对整包前缀。
     */
    fun protectInitial(
        dcid: ByteArray,
        scid: ByteArray,
        packetNumber: Long,
        plaintext: ByteArray,
    ): ByteArray {
        val keys = deriveClientKeys(dcid)
        val lengthValue = PACKET_NUMBER_LENGTH + plaintext.size + 16
        val header = ByteArrayOutputStream().apply {
            // 长头 + fixed bit + Initial(00) + reserved 00 + PN 长 4（11）。
            write(0xC3)
            write(byteArrayOf(0, 0, 0, 1)) // QUIC v1
            write(dcid.size)
            write(dcid)
            write(scid.size)
            write(scid)
            writeVarint(0) // token 长度
            writeVarint(lengthValue)
            for (i in PACKET_NUMBER_LENGTH - 1 downTo 0) {
                write((packetNumber shr (8 * i)).toInt() and 0xFF)
            }
        }.toByteArray()

        val nonce = keys.iv.copyOf()
        for (i in 0 until 8) {
            nonce[nonce.size - 1 - i] =
                (nonce[nonce.size - 1 - i].toInt() xor ((packetNumber shr (8 * i)) and 0xFF).toInt())
                    .toByte()
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(keys.key, "AES"),
            GCMParameterSpec(128, nonce),
        )
        cipher.updateAAD(header)
        val packet = header + cipher.doFinal(plaintext)

        // 头部保护（RFC 9001 §5.4）：sample 取 PN 之后 4 字节起的 16 字节
        // 密文，AES-ECB 加密得 mask，掩首字节低 4 位与 PN 字节。
        val pnOffset = header.size - PACKET_NUMBER_LENGTH
        val sample = packet.copyOfRange(pnOffset + 4, pnOffset + 4 + 16)
        val hpCipher = Cipher.getInstance("AES/ECB/NoPadding")
        hpCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.hp, "AES"))
        val mask = hpCipher.doFinal(sample)
        packet[0] = (packet[0].toInt() xor (mask[0].toInt() and 0x0F)).toByte()
        for (i in 0 until PACKET_NUMBER_LENGTH) {
            packet[pnOffset + i] = (packet[pnOffset + i].toInt() xor mask[1 + i].toInt()).toByte()
        }
        return packet
    }

    /**
     * 认服务器应答：长头 Initial/Retry，或 Version Negotiation（版本字段
     * 为 0）。Initial/Retry 的 DCID 应是我们发出的 SCID、VN 的 SCID 应是
     * 我们的 DCID，对不上视为杂包不计数。解析不了返回 false，不假绿。
     */
    fun isServerResponse(data: ByteArray, length: Int, ourDcid: ByteArray, ourScid: ByteArray): Boolean {
        if (length < 7) return false
        val first = data[0].toInt() and 0xFF
        if (first and 0x80 == 0) return false // 不是长头
        val version = ((data[1].toInt() and 0xFF) shl 24) or
            ((data[2].toInt() and 0xFF) shl 16) or
            ((data[3].toInt() and 0xFF) shl 8) or
            (data[4].toInt() and 0xFF)
        var off = 5
        val dcidLen = data[off++].toInt() and 0xFF
        if (off + dcidLen > length) return false
        val dcid = data.copyOfRange(off, off + dcidLen)
        off += dcidLen
        if (off >= length) return false
        val scidLen = data[off++].toInt() and 0xFF
        if (off + scidLen > length) return false
        val scid = data.copyOfRange(off, off + scidLen)
        return if (version == 0) {
            // Version Negotiation：DCID=我们的 SCID，SCID=我们的 DCID。
            dcid.contentEquals(ourScid) && scid.contentEquals(ourDcid)
        } else {
            if (version != 1) return false
            if (first and 0x40 == 0) return false // fixed bit 须为 1
            val type = (first shr 4) and 0x03
            // 0=Initial，3=Retry；1=0-RTT、2=Handshake 不该是第一包应答。
            (type == 0 || type == 3) && dcid.contentEquals(ourScid)
        }
    }

    /** 最小 TLS 1.3 ClientHello：SNI + ALPN h3 + x25519 key_share 占位。 */
    private fun buildClientHello(serverName: String, random: ByteArray): ByteArray {
        val extensions = ByteArrayOutputStream().apply {
            // server_name (0)
            val name = serverName.toByteArray(Charsets.US_ASCII)
            writeExtension(0) {
                writeShort(name.size + 3)
                write(0) // host_name
                writeShort(name.size)
                write(name)
            }
            // supported_groups (10)：x25519, secp256r1
            writeExtension(10) {
                writeShort(4)
                writeShort(0x001D)
                writeShort(0x0017)
            }
            // signature_algorithms (13)
            writeExtension(13) {
                val schemes = intArrayOf(0x0403, 0x0804, 0x0401, 0x0503, 0x0805, 0x0501, 0x0806, 0x0601)
                writeShort(schemes.size * 2)
                schemes.forEach { writeShort(it) }
            }
            // ALPN (16)：h3
            writeExtension(16) {
                writeShort(3)
                write(2)
                write("h3".toByteArray(Charsets.US_ASCII))
            }
            // supported_versions (43)：TLS 1.3
            writeExtension(43) {
                write(2)
                writeShort(0x0304)
            }
            // psk_key_exchange_modes (45)：psk_dhe_ke
            writeExtension(45) {
                write(1)
                write(1)
            }
            // key_share (51)：x25519 占位 32 字节（不完成握手，见类注释）。
            writeExtension(51) {
                writeShort(2 + 2 + 32)
                writeShort(0x001D)
                writeShort(32)
                write(random.copyOfRange(0, 32))
            }
        }.toByteArray()

        val body = ByteArrayOutputStream().apply {
            writeShort(0x0303) // legacy_version
            write(random.copyOfRange(0, 32)) // random
            write(32) // legacy_session_id 长度
            write(random.copyOfRange(32, 64))
            writeShort(6) // cipher_suites 长度
            writeShort(0x1301)
            writeShort(0x1302)
            writeShort(0x1303)
            write(1) // compression_methods 长度
            write(0) // null
            writeShort(extensions.size)
            write(extensions)
        }.toByteArray()

        return ByteArrayOutputStream().apply {
            write(0x01) // ClientHello
            write((body.size shr 16) and 0xFF)
            write((body.size shr 8) and 0xFF)
            write(body.size and 0xFF)
            write(body)
        }.toByteArray()
    }

    private fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray =
        hmacSha256(salt, ikm)

    private fun hkdfExpandLabel(secret: ByteArray, label: String, length: Int): ByteArray {
        val fullLabel = "tls13 $label".toByteArray(Charsets.US_ASCII)
        val info = ByteArrayOutputStream().apply {
            writeShort(length)
            write(fullLabel.size)
            write(fullLabel)
            write(0) // 空 context 长度
        }.toByteArray()
        // HKDF-Expand（RFC 5869），length ≤ 32 一轮足够，仍写全循环。
        val out = ByteArrayOutputStream()
        var t = ByteArray(0)
        var counter = 1
        while (out.size() < length) {
            t = hmacSha256(secret, t + info + byteArrayOf(counter.toByte()))
            out.write(t)
            counter++
        }
        return out.toByteArray().copyOf(length)
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun ByteArrayOutputStream.writeShort(value: Int) {
        write((value shr 8) and 0xFF)
        write(value and 0xFF)
    }

    private fun ByteArrayOutputStream.writeVarint(value: Int) {
        when {
            value < 64 -> write(value)
            value < 16384 -> {
                write(0x40 or (value shr 8))
                write(value and 0xFF)
            }
            else -> {
                write(0x80 or (value shr 24))
                write((value shr 16) and 0xFF)
                write((value shr 8) and 0xFF)
                write(value and 0xFF)
            }
        }
    }

    private fun ByteArrayOutputStream.writeExtension(
        type: Int,
        body: ByteArrayOutputStream.() -> Unit,
    ) {
        val content = ByteArrayOutputStream().apply(body).toByteArray()
        writeShort(type)
        writeShort(content.size)
        write(content)
    }

    private fun hex(text: String): ByteArray =
        ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

package light.rift.core.utils

import android.annotation.SuppressLint
import android.content.Context
import android.util.Base64
import libcore.StringBox
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.*
import java.util.zip.Deflater
import java.util.zip.Inflater

object Util {

    // Base64 for all

    fun b64EncodeUrlSafe(s: String): String {
        return b64EncodeUrlSafe(s.toByteArray())
    }

    fun b64EncodeUrlSafe(b: ByteArray): String {
        return String(Base64.encode(b, Base64.NO_PADDING or Base64.NO_WRAP or Base64.URL_SAFE))
    }

    fun b64Decode(b: String): ByteArray {
        var ret: ByteArray? = null

        // padding 自动处理，不用理
        // URLSafe 需要替换这两个，不要用 URL_SAFE 否则处理非 Safe 的时候会乱码
        val str = b.replace("-", "+").replace("_", "/")

        val flags = listOf(
            Base64.DEFAULT, // 多行
            Base64.NO_WRAP, // 单行
        )

        for (flag in flags) {
            try {
                ret = Base64.decode(str, flag)
            } catch (_: Exception) {
            }
            if (ret != null) return ret
        }

        throw IllegalStateException("Cannot decode base64")
    }

    fun zlibCompress(input: ByteArray, level: Int): ByteArray {
        // Compress the bytes
        // 1 to 4 bytes/char for UTF-8
        val output = ByteArray(input.size * 4)
        val compressor = Deflater(level).apply {
            setInput(input)
            finish()
        }
        val compressedDataLength: Int = compressor.deflate(output)
        compressor.end()
        return output.copyOfRange(0, compressedDataLength)
    }

    fun zlibDecompress(input: ByteArray): ByteArray {
        val inflater = Inflater()
        val outputStream = ByteArrayOutputStream()

        return outputStream.use {
            val buffer = ByteArray(1024)

            inflater.setInput(input)

            var count = -1
            while (count != 0) {
                count = inflater.inflate(buffer)
                outputStream.write(buffer, 0, count)
            }

            inflater.end()
            outputStream.toByteArray()
        }
    }

    fun map2StringMap(m: Map<*, *>): MutableMap<String, Any?> {
        val o = mutableMapOf<String, Any?>()
        m.forEach {
            if (it.key is String) {
                o[it.key as String] = it.value as Any
            }
        }
        return o
    }

    fun mergeMap(dst: MutableMap<String, Any?>, src: Map<String, Any?>): MutableMap<String, Any?> {
        src.forEach { (k, v) ->
            if (v is Map<*, *> && dst[k] is Map<*, *>) {
                val currentMap = (dst[k] as Map<*, *>).toMutableMap()
                dst[k] = mergeMap(map2StringMap(currentMap), map2StringMap(v))
            } else if (v is List<*>) {
                if (k.startsWith("+")) {  // prepend
                    val dstKey = k.removePrefix("+")
                    val currentList = (dst[dstKey] as? List<*>)?.toMutableList() ?: mutableListOf()
                    dst[dstKey] = mergeTaggedList(dstKey, currentList, v, prepend = true)
                } else if (k.endsWith("+")) {  // append
                    val dstKey = k.removeSuffix("+")
                    val currentList = (dst[dstKey] as? List<*>)?.toMutableList() ?: mutableListOf()
                    dst[dstKey] = mergeTaggedList(dstKey, currentList, v, prepend = false)
                } else {
                    dst[k] = v
                }
            } else {
                dst[k] = v
            }
        }
        return dst
    }

    /**
     * `+key`/`key+` 列表合并（2026-12-21 夜批①）：条目是带 tag
     * 的对象、且目标列表里已有同 tag 条目时，把补丁深合并进
     * 已有条目，不再前插出第二个同 tag 条目（核心按 tag 索引，
     * 重复 tag 只会报错或丢一条）。自定义配置「常用项」的 TUN
     * 三项靠这条：`+inbounds` 里一条只有 type/tag/三项的 tun
     * 段并进生成的 tun-in，不顶掉 mixed 入站。无同 tag 的条目
     * 照旧前插/追加；唯一例外是 tag=tun-in 的补丁在目标里没有
     * tun-in 时（仅代理模式、测速临时实例）直接丢弃——它是给
     * 生成 TUN 打的补丁，不是新入站，硬插进去会让仅代理模式
     * 平白起一个 TUN。
     */
    private fun mergeTaggedList(
        dstKey: String,
        currentList: MutableList<Any?>,
        patch: List<*>,
        prepend: Boolean,
    ): MutableList<Any?> {
        val inserts = mutableListOf<Any?>()
        for (entry in patch) {
            val tag = (entry as? Map<*, *>)?.get("tag") as? String
            val existingIndex = if (tag == null) -1 else currentList.indexOfFirst {
                (it as? Map<*, *>)?.get("tag") == tag
            }
            when {
                existingIndex >= 0 -> {
                    val existing = currentList[existingIndex] as Map<*, *>
                    currentList[existingIndex] = mergeMap(
                        map2StringMap(existing.toMutableMap()),
                        map2StringMap(entry as Map<*, *>),
                    )
                }
                dstKey == "inbounds" && tag == "tun-in" -> Unit // 无 TUN 可补，丢弃补丁
                else -> inserts.add(entry)
            }
        }
        return if (prepend) (inserts + currentList).toMutableList()
        else (currentList + inserts).toMutableList()
    }

    fun mergeJSON(dst: MutableMap<String, Any?>, j: String) {
        if (j.isBlank()) return
        val src = JavaUtil.gson.fromJson(j, dst.javaClass)
        mergeMap(dst, src)
    }

    // Format Time

    // SimpleDateFormat 不是线程安全的：ReminderTask 在后台线程调
    // timeStamp2Text，共享同一个 sdf1 会并发错乱。用 ThreadLocal，
    // 每线程一份。
    private val sdf1Local = ThreadLocal.withInitial {
        @SuppressLint("SimpleDateFormat")
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
    }

    fun timeStamp2Text(t: Long): String {
        return sdf1Local.get()!!.format(Date(t))
    }

    @SuppressLint("WrongConstant")
    fun collapseStatusBar(context: Context) {
        try {
            val statusBarManager = context.getSystemService("statusbar")
            val collapse = statusBarManager.javaClass.getMethod("collapsePanels")
            collapse.invoke(statusBarManager)
        } catch (_: Exception) {
        }
    }

    fun getStringBox(b: StringBox?): String {
        if (b != null && b.value != null) {
            return b.value
        }
        return ""
    }

    fun decodeFilename(headerValue: String): String {
        val regex = Regex("filename\\*=[^']*''(.+)")
        val match = regex.find(headerValue)
        val encoded = match?.groupValues?.get(1) ?: ""
        return URLDecoder.decode(encoded, StandardCharsets.UTF_8.name())
    }
}

package light.rift.ui

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import light.rift.database.DataStore
import light.rift.ktx.Logs
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Minimal WebDAV backup: one file (name configurable on the backup
 * page, default rift_backup.json) plus timestamped history copies.
 * Manual upload/download and the auto-backup worker (AutoBackup,
 * 5 min after a config change) both go through here.
 * Server / username are stored in DataStore; the password is never stored in
 * plain text -- it is AES/GCM encrypted with a key held in AndroidKeyStore
 * and only the ciphertext is stored in DataStore.
 */
object WebDavBackup {

    const val FILE_NAME = "rift_backup.json"

    // The file name the user set on the backup page (DataStore,
    // default FILE_NAME). Every upload, download, history name and
    // local export goes through here, so all of them use the same name.
    // A stored value that somehow fails validation (e.g. hand-edited
    // in an imported backup) falls back to the default, never to a
    // broken name.
    fun currentFileName(): String {
        return normalizeFileName(DataStore.backupFileName) ?: FILE_NAME
    }

    /** File name without the .json suffix, for history / anonymous variants. */
    fun fileBaseName(): String {
        val name = currentFileName()
        return if (name.endsWith(".json", ignoreCase = true)) name.dropLast(5) else name
    }

    /** Timestamped history copy: <base>_yyyyMMdd_HHmmss.json. */
    fun historyFileName(stamp: String): String = "${fileBaseName()}_$stamp.json"

    /**
     * Suggested name for a local export / share: the configured name,
     * with _anonymous inserted before .json for anonymous exports.
     */
    fun exportFileName(anonymous: Boolean): String =
        if (anonymous) "${fileBaseName()}_anonymous.json" else currentFileName()

    /**
     * Normalize a user-typed file name, or null when it cannot be used:
     * empty, "." / "..", or containing a path separator, one of
     * : * ? " < > |, or a control character. A missing .json suffix
     * is added.
     */
    fun normalizeFileName(raw: String): String? {
        val name = raw.trim()
        if (name.isEmpty() || name == "." || name == "..") return null
        if (name.any { it in "/\\:*?\"<>|" || it < ' ' || it == '\u007F' }) return null
        return if (name.endsWith(".json", ignoreCase = true)) name else "$name.json"
    }
    // Like Legado and other WebDAV clients: the server field takes the
    // bare root (e.g. https://dav.jianguoyun.com/dav/), and the client
    // itself creates and uses a subfolder under it. The user never has
    // to type the subfolder into the server address. Older builds stored
    // the full .../dav/Rift/ address; folderUrl() treats that as already
    // being the subfolder, so it is not doubled.
    const val SUBFOLDER = "Rift"
    const val DEFAULT_SERVER = "https://dav.jianguoyun.com/dav/"
    const val LEGACY_FOLDER_SERVER = "https://dav.jianguoyun.com/dav/Rift/"

    private const val KEY_ALIAS = "rift_webdav"

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    fun folderUrl(server: String): String {
        val base = server.trim().trimEnd('/')
        require(base.isNotEmpty()) { "WebDAV server is empty" }
        // 只接受 https：http:// 会把 Basic 认证账号密码与完整备份（含全部
        // 节点凭据与订阅链接）明文传出去。本地 NAS 也请用 https。
        require(base.startsWith("https://", ignoreCase = true)) {
            "WebDAV server must use https://"
        }
        return if (base.endsWith("/$SUBFOLDER")) base else "$base/$SUBFOLDER"
    }

    /**
     * 文件名作 URL 路径段的百分号编码（审核 #34）：normalizeFileName
     * 允许空格、#、%、中文等字符，直接拼 URL 时 # 会被当 fragment
     * 截断、% 构成非法转义、空格让 OkHttp 报错。只放行 RFC 3986
     * unreserved，其余 UTF-8 逐字节 %XX。不能用 URLEncoder——它把
     * 空格编成 +，路径段里 + 是字面加号不是空格。
     */
    fun encodePathSegment(name: String): String {
        val sb = StringBuilder()
        for (byte in name.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt().toChar()
            if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
                c == '-' || c == '.' || c == '_' || c == '~'
            ) {
                sb.append(c)
            } else {
                sb.append('%')
                sb.append(
                    (byte.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0')
                )
            }
        }
        return sb.toString()
    }

    fun fileUrl(server: String): String {
        return "${folderUrl(server)}/${encodePathSegment(currentFileName())}"
    }

    // Uploads before the subfolder change went straight to the server
    // root (e.g. .../dav/rift_backup.json). Downloads still check there
    // as a fallback so an old backup is not silently lost. Those old
    // uploads were always named FILE_NAME, so the legacy path keeps
    // the fixed name even after the user renames the current file.
    private fun legacyFileUrl(server: String): String {
        val base = server.trim().trimEnd('/')
        return "$base/$FILE_NAME"
    }

    fun upload(server: String, username: String, password: String, content: String) {
        uploadTo(server, username, password, currentFileName(), content)
    }

    /**
     * 201：手动「立即备份」与自动备份共用同一条上传路——先写
     * 时间戳历史副本、再写主文件、最后把历史轮转到保留份数。
     * 此前手动只写主文件，一次误操作（或内容本身坏了）就把云端
     * 唯一一份顶掉、无从恢复；自动备份早有历史，手动没有是
     * 口径不一致。
     *
     * 失败语义（不静默、也不误报）：
     * - 历史副本上传失败：抛错且主文件不动，旧备份原样保留；
     *   错误信息点名是历史副本那一步，调用方原样提示用户。
     * - 主文件上传失败：抛错点名主文件；历史副本已上云（内容
     *   与本次相同），不算丢数据。
     * - 轮转清理失败：主文件与历史都已落盘，备份本身成功，
     *   不能记成失败骗用户重传；把原因放进返回值的 pruneError，
     *   手动路径弹提示明示、自动路径写日志留痕。
     *
     * 本地导出/分享不走这里、也不留历史副本：导出是 SAF 单文件
     * 授权，App 拿不到目标目录的写权限，没法在用户选的位置旁
     * 再放副本；分享缓存含完整凭据、按审核 #24 必须及时清理，
     * 留副本与之冲突。历史副本只存在于 WebDAV 文件夹。
     */
    data class UploadResult(val historyFileName: String, val pruneError: String?)

    fun uploadWithHistory(
        server: String, username: String, password: String,
        content: String, historyKeep: Int
    ): UploadResult {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val historyName = historyFileName(stamp)
        try {
            uploadTo(server, username, password, historyName, content)
        } catch (e: Exception) {
            throw IllegalStateException(
                "History copy upload failed: ${e.message ?: e.javaClass.simpleName}", e
            )
        }
        try {
            upload(server, username, password, content)
        } catch (e: Exception) {
            throw IllegalStateException(
                "Main backup upload failed: ${e.message ?: e.javaClass.simpleName}", e
            )
        }
        var pruneError: String? = null
        try {
            val files = listHistoryFiles(server, username, password).sorted()
            files.dropLast(historyKeep).forEach { name ->
                try {
                    deleteFile(server, username, password, name)
                } catch (e: Exception) {
                    // 一份删不掉不挡其余的删；原因留给调用方明示。
                    if (pruneError == null) {
                        pruneError = e.message ?: e.javaClass.simpleName
                    }
                    Logs.w(e)
                }
            }
        } catch (e: Exception) {
            pruneError = e.message ?: e.javaClass.simpleName
            Logs.w(e)
        }
        return UploadResult(historyName, pruneError)
    }

    /**
     * PUT to an arbitrary file name inside the Rift folder. The main
     * file uses currentFileName(); auto backup also writes timestamped
     * history copies (<base>_yyyyMMdd_HHmmss.json) through this.
     */
    fun uploadTo(
        server: String, username: String, password: String,
        fileName: String, content: String
    ) {
        require(username.isNotBlank()) { "WebDAV username is empty" }
        require(password.isNotBlank()) { "WebDAV password is empty" }
        ensureFolder(server, username, password)
        val request = Request.Builder()
            .url("${folderUrl(server)}/${encodePathSegment(fileName)}")
            .header("Authorization", Credentials.basic(username, password))
            .put(content.toByteArray(Charsets.UTF_8).toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("WebDAV upload failed: HTTP ${response.code}")
            }
        }
    }

    /** Lightweight connectivity probe: PROPFIND the Rift folder. 2xx = reachable. */
    fun probe(server: String, username: String, password: String): Boolean {
        require(username.isNotBlank()) { "WebDAV username is empty" }
        require(password.isNotBlank()) { "WebDAV password is empty" }
        val request = Request.Builder()
            .url(folderUrl(server) + "/")
            .header("Authorization", Credentials.basic(username, password))
            .header("Depth", "0")
            .method("PROPFIND", "".toRequestBody(null))
            .build()
        client.newCall(request).execute().use { response ->
            return response.isSuccessful
        }
    }

    /**
     * List timestamped history copies in the Rift folder, newest first
     * is the caller's sort. The PROPFIND body is parsed with a regex
     * over <href> entries: it only ever has to match our own file
     * names, and a full XML parse is not worth the dependency.
     */
    fun listHistoryFiles(server: String, username: String, password: String): List<String> {
        val request = Request.Builder()
            .url(folderUrl(server) + "/")
            .header("Authorization", Credentials.basic(username, password))
            .header("Depth", "1")
            .method("PROPFIND", "".toRequestBody(null))
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("WebDAV list failed: HTTP ${response.code}")
            }
            val body = response.body?.string().orEmpty()
            // 审核 #34：href 里文件名是百分号编码形态（我们上传时
            // 编的），先解码再按原名匹配，否则中文/空格文件名的
            // 历史副本列不出来、轮转清理失效。URLDecoder 把 + 解
            // 成空格：我们编的 + 是 %2B 能正确还原，服务器若把
            // 空格回成 + 也正好对上。
            val decoded = try {
                java.net.URLDecoder.decode(body, "UTF-8")
            } catch (_: Exception) {
                body
            }
            val pattern = Regex(Regex.escape(fileBaseName()) + "_\\d{8}_\\d{6}\\.json")
            return pattern.findAll(decoded).map { it.value }.distinct().toList()
        }
    }

    fun deleteFile(server: String, username: String, password: String, fileName: String) {
        val request = Request.Builder()
            .url("${folderUrl(server)}/${encodePathSegment(fileName)}")
            .header("Authorization", Credentials.basic(username, password))
            .delete()
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful && response.code != 404) {
                throw IllegalStateException("WebDAV delete failed: HTTP ${response.code}")
            }
        }
    }

    /**
     * MKCOL the folder the backup file lives in. Nutstore (and several
     * other providers) only accept PUT inside an existing folder; creating
     * it first is what other WebDAV clients do. 201 = created, 405/409/403 =
     * already exists or root not creatable, 301/302 = redirect: ignore and
     * let PUT report the real result. Only auth failures are surfaced here,
     * so a wrong account/password shows as 401 instead of a misleading PUT 404.
     */
    private fun ensureFolder(server: String, username: String, password: String) {
        val folderUrl = folderUrl(server) + "/"
        val request = Request.Builder()
            .url(folderUrl)
            .header("Authorization", Credentials.basic(username, password))
            .method("MKCOL", "".toRequestBody(null))
            .build()
        client.newCall(request).execute().use { response ->
            if (response.code == 401) {
                throw IllegalStateException("WebDAV auth failed: HTTP ${response.code}")
            }
            // Any other result (created, already exists, redirect, root
            // not creatable) is not fatal: PUT below gives the real answer.
        }
    }

    fun download(server: String, username: String, password: String): String {
        require(username.isNotBlank()) { "WebDAV username is empty" }
        require(password.isNotBlank()) { "WebDAV password is empty" }
        val urls = listOf(fileUrl(server), legacyFileUrl(server)).distinct()
        for (url in urls) {
            val request = Request.Builder()
                .url(url)
                .header("Authorization", Credentials.basic(username, password))
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (response.code == 404) {
                    return@use
                }
                if (!response.isSuccessful) {
                    throw IllegalStateException("WebDAV download failed: HTTP ${response.code}")
                }
                // 与本地导入同上限限量读：云端文件异常大时
                // body.string() 无上限整读会 OOM。
                val body = response.body
                    ?: throw IllegalStateException("WebDAV download returned an empty body")
                return body.byteStream().use {
                    readBackupTextLimited(it, BackupFragment.MAX_BACKUP_BYTES)
                } ?: throw IllegalStateException(
                    "WebDAV backup file is too large"
                )
            }
        }
        throw IllegalStateException("No backup found on WebDAV server")
    }

    // ---- AndroidKeyStore AES/GCM password encryption ----

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        fun deleteDeadKey() {
            try {
                keyStore.deleteEntry(KEY_ALIAS)
            } catch (_: Exception) {
            }
        }
        try {
            (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        } catch (e: KeyPermanentlyInvalidatedException) {
            // The key is genuinely dead (e.g. a lock-screen change
            // invalidated it): drop it so a fresh key can be made
            // below. The stored ciphertext cannot be decrypted with
            // the new key, but keeping the dead entry would fail
            // every encrypt/decrypt call forever.
            Logs.w(e)
            deleteDeadKey()
        } catch (e: InvalidKeyException) {
            // Unusable (corrupt) key entry: same treatment.
            Logs.w(e)
            deleteDeadKey()
        } catch (e: UnrecoverableKeyException) {
            // Key present but cannot be recovered: same treatment.
            Logs.w(e)
            deleteDeadKey()
        } catch (e: Exception) {
            // S-B6: a transient failure (e.g. the keystore is
            // locked while the device is locked) must NOT delete
            // the key — deleting it would permanently destroy the
            // stored WebDAV password ciphertext. Fail loudly and
            // let the caller report it; the key is still there on
            // the next try. (decryptPassword turns this into null,
            // never into an overwrite of the ciphertext.)
            Logs.w(e)
            throw e
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    fun encryptPassword(plain: String): String {
        if (plain.isEmpty()) return ""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    /**
     * Returns the plaintext, "" only when nothing was stored, and null
     * when decryption fails. Callers must NOT treat null as "" : a null
     * here means "stored ciphertext exists but cannot be read", and
     * overwriting it with an empty encryption would destroy it forever.
     */
    fun decryptPassword(encoded: String): String? {
        if (encoded.isEmpty()) return ""
        return try {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            require(combined.size > 12) { "Invalid stored WebDAV password" }
            val iv = combined.copyOfRange(0, 12)
            val ciphertext = combined.copyOfRange(12, combined.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, secretKey(),
                GCMParameterSpec(128, iv)
            )
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (e: Exception) {
            Logs.w(e)
            null
        }
    }
}

package light.rift.core

import light.rift.RiftApp
import light.rift.database.DataStore
import light.rift.core.utils.Util
import light.rift.parseProxyAppsFile
import libcore.Libcore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.*
import java.util.zip.InflaterInputStream

// Rule-set (.srs) download / verify / install, shared by the routing-assets
// page (AssetsActivity) and the service map (ServiceMap). Moved verbatim
// out of AssetsActivity (2026-12-02) so both paths run the same checks:
// the SRS header is the real validation (magic "SRS" + version 1..5 +
// full zlib inflate); the size floor only blocks empty/garbage replies
// and is 32 bytes — never 256, which would reject the legal small sets
// (zoom 69 B, reddit 194 B, linkedin 204 B).
object RuleSetAssets {

    // Rule assets come only from Rift's own compiled table
    // (riftglow/rift-rules, branch "srs"): it merges MetaCubeX +
    // SagerNet + Rift's own supplement, so the old third-party
    // providers (official/soffchen/Iran/Antizapret) are gone.
    const val RIFT_RULES_REPO = "riftglow/rift-rules"
    const val RIFT_RULES_BRANCH = "srs"

    fun srsFile(fileName: String): File =
        File(RiftApp.application.externalAssets, fileName)

    fun versionSha(version: String): String? {
        val parts = version.trim().split(" ")
        return if (parts.size >= 2) parts[1] else null
    }

    fun todayString(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    // Writes text via tmp+rename, never a direct in-place overwrite, so
    // a crash mid-write cannot leave a half-written version file (B10
    // pattern, applied to Kotlin-side version files too).
    fun writeTextAtomic(file: File, text: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            tmp.delete()
            error("Failed to write ${file.name}")
        }
    }

    // Verifies a .srs file. Level implemented (A4): header magic "SRS"
    // plus a supported version byte (1..5), followed by a full inflate
    // of the remaining bytes to EOF. In sing-box's binary format the
    // bytes after the 4-byte header are a zlib stream (see
    // sing-box/common/srs Read: magic + version, then zlib), so
    // inflating catches truncation and corruption that a header-only
    // check cannot — a truncated download still starts with the right
    // 4 bytes. This is a structural integrity check, NOT a full
    // rule-item parse: Kotlin has no srs.Read binding to call, and the
    // kernel does the full srs.Read parse at the next start, with the
    // versioned backup as fallback. A file that passes here but fails
    // there is therefore still caught before it can route traffic.
    fun verifySrsFile(tmp: File) {
        if (!tmp.isFile || tmp.length() < 32) {
            error("Downloaded rule-set is empty or too small: ${tmp.name}")
        }
        FileInputStream(tmp).use { input ->
            val header = ByteArray(4)
            var off = 0
            while (off < 4) {
                val n = input.read(header, off, 4 - off)
                if (n < 0) error("Downloaded rule-set is truncated: ${tmp.name}")
                off += n
            }
            if (!(header[0] == 0x53.toByte() && header[1] == 0x52.toByte() &&
                    header[2] == 0x53.toByte() && header[3].toInt() in 1..5)
            ) {
                error("Downloaded file is not a valid sing-box rule-set (.srs)")
            }
            var decompressed = 0L
            InflaterInputStream(input).use { inflater ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = inflater.read(buf)
                    if (n < 0) break
                    decompressed += n
                    if (decompressed > 64L * 1024 * 1024) {
                        error("Downloaded rule-set is unexpectedly large: ${tmp.name}")
                    }
                }
            }
            if (decompressed == 0L) {
                error("Downloaded rule-set has an empty payload: ${tmp.name}")
            }
        }
    }

    // 审核 #13：文件在盘上是否完好（存在 + verifySrsFile 通过）。
    // 旧逻辑多处只查 isFile：.srs 损坏（截断/写坏）时配置照常引用
    // 它、核心启动砖，且手动更新被版本早退挡住永远不自愈。校验
    // 要全量 inflate，连接构建每条规则都查会重复解压大文件，故按
    // 路径+长度+修改时间缓存结果，文件一变自动失效。
    private val validCache = HashMap<String, Boolean>()

    fun isValidSrsFile(file: File): Boolean {
        if (!file.isFile) return false
        val key = "${file.absolutePath}|${file.length()}|${file.lastModified()}"
        synchronized(validCache) {
            validCache[key]?.let { return it }
        }
        val valid = try {
            verifySrsFile(file)
            true
        } catch (_: Throwable) {
            false
        }
        synchronized(validCache) {
            // 缓存只留最近若干条，防路径/版本堆积无限涨。
            if (validCache.size > 64) validCache.clear()
            validCache[key] = valid
        }
        return valid
    }

    // Versioned backup of the file being replaced (never a single .bak
    // that the next update overwrites). B6: a current file that fails
    // verification is NOT added to the backup chain — a damaged backup
    // is worse than no backup, it only wastes a slot the fallback
    // would have to parse and skip.
    fun backupCurrentFile(file: File, versionFile: File) {
        if (!file.isFile || file.length() == 0L) return
        try {
            verifySrsFile(file)
        } catch (_: Throwable) {
            return
        }
        val localVersion = try {
            if (versionFile.isFile) versionFile.readText().trim() else ""
        } catch (_: Throwable) {
            ""
        }
        val oldKey = if (localVersion.isNotBlank()) {
            localVersion.replace(" ", "-")
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
        } else {
            "unknown-" + SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US)
                .format(Date(file.lastModified()))
        }
        val backup = File(file.parentFile, "${file.name}.bak-$oldKey")
        if (!backup.isFile) {
            // S-B10: stage the backup through a tmp file and rename
            // it into place — a crash mid-copy must not leave a
            // half-written .bak occupying the slot (a rollback
            // would then have to parse and reject it). The tmp name
            // deliberately does NOT start with "<name>.bak-", so a
            // leftover tmp can never show up in the rollback list.
            val tmp = File(file.parentFile, "${file.name}.bak.tmp")
            try {
                file.copyTo(tmp, overwrite = true)
                if (!tmp.renameTo(backup)) {
                    tmp.delete()
                    error("Failed to back up ${file.name}")
                }
            } catch (e: Throwable) {
                tmp.delete()
                throw e
            }
        }
        pruneBackups(file)
    }

    // S-B10: backups are kept per version; prune to the newest 3
    // so repeated updates cannot pile up .bak files forever.
    // Names sort chronologically ("<name>.bak-<date>-<sha>").
    private fun pruneBackups(file: File) {
        val dir = file.parentFile ?: return
        val backups = dir.listFiles()
            ?.filter { it.isFile && it.name.startsWith(file.name + ".bak-") }
            ?.sortedByDescending { it.name }
            ?: return
        backups.drop(3).forEach { it.delete() }
    }

    // A4: replacement is uniformly tmp+rename. There is deliberately no
    // copyTo-overwrite fallback: a failed rename must fail the update
    // (tmp deleted, original untouched), not silently leave a file that
    // may have been half-copied over the good one.
    fun replaceSrsFile(tmpFile: File, target: File) {
        if (!tmpFile.renameTo(target)) {
            tmpFile.delete()
            error("Failed to install rule-set ${target.name}")
        }
    }

    fun newHttpClient() = Libcore.newHttpClient().apply {
        modernTLS()
        keepAlive()
        // 本地代理认证（0.2.29 -26）：mixed 入口开了 users 就得带账号密码。
        if (DataStore.localProxyAuthEnabled) {
            trySocks5Auth(DataStore.mixedPort, DataStore.mixedInboundUser, DataStore.mixedInboundPass)
        } else {
            trySocks5(DataStore.mixedPort)
        }
        // C1：VPN 没连时才回退 H3 直连（照 RawUpdater.kt:86-102 的三档
        // 做法），否则 mixed 入站不存在、启动 prefetch 与恢复后补下永远
        // 跑不通；VPN 连着时绝不直连，避免泄漏。
        if (!DataStore.serviceState.connected) tryH3Direct()
    }

    // Branch HEAD commit (short SHA) for a repo's rule-set branch, via the
    // GitHub API. Best effort: if the API fails or rate-limits, the
    // caller still downloads the file with sha "unknown" rather than
    // failing the whole update — the .srs download itself is the hard gate.
    suspend fun branchHeadSha(repo: String, branch: String): String {
        return try {
            val client = newHttpClient()
            try {
                val response = client.newRequest().apply {
                    setURL("https://api.github.com/repos/$repo/commits?sha=$branch&per_page=1")
                }.execute()
                val commits = JSONArray(Util.getStringBox(response.contentString))
                if (commits.length() > 0) {
                    commits.getJSONObject(0).optString("sha").take(7)
                } else {
                    "unknown"
                }
            } finally {
                client.close()
            }
        } catch (_: Throwable) {
            "unknown"
        }
    }

    // Downloads one .srs file and, only after verification, replaces the
    // current file (keeping it as a versioned backup first).
    // Returns the new version string, or null when already on the latest
    // branch commit (in which case only the checked date is recorded).
    // Any failure throws before the current file is touched.
    // knownBranchSha：prefetch 等批量调用方已取过一次 branch sha 时传下
    // 来共用（G9），不再每文件各调一次 GitHub API；null 时自己取。
    // 下载锁：prefetch 与 setFamilyTarget/资源页可能同时下载同一文件，
    // 共用同一个 <name>.tmp；失败分支的 tmpFile.delete() 会删掉另一路
    // 正在写的 tmp，造成假性失败。各路本就顺序下载，整段串行化代价很小。
    // updateProxyAppsFile 的 tmp 是另一个文件名，不共用，不进这把锁。
    private val downloadMutex = Mutex()

    suspend fun updateSrsFile(
        file: File,
        versionFile: File,
        knownBranchSha: String? = null,
    ): String? = downloadMutex.withLock {
        updateSrsFileLocked(file, versionFile, knownBranchSha)
    }

    private suspend fun updateSrsFileLocked(
        file: File,
        versionFile: File,
        knownBranchSha: String? = null,
    ): String? {
        val fileName = file.name
        val repo = RIFT_RULES_REPO
        val branch = RIFT_RULES_BRANCH
        val localVersion = if (versionFile.isFile) {
            try { versionFile.readText().trim() } catch (_: Throwable) { "" }
        } else {
            ""
        }
        val localSha = versionSha(localVersion)

        val branchSha = knownBranchSha ?: branchHeadSha(repo, branch)
        // I2：只比版本号不看文件会把“文件被删、版本文件还在”判成已是最新，
        // 缺失的 .srs 永远下不回来；早退必须同时确认文件存在。
        // 审核 #13：存在还不够，损坏的 .srs 同样不许早退——手动更新
        // 必须能把坏文件重下覆盖（自愈），否则版本对得上就永远砖。
        if (branchSha != "unknown" && localSha != null && branchSha == localSha &&
            isValidSrsFile(file)
        ) {
            val checkedFile = File(file.parentFile, "${file.nameWithoutExtension}.checked.txt")
            try {
                writeTextAtomic(checkedFile, "${todayString()} $branchSha")
            } catch (_: Throwable) {
            }
            return null
        }

        val client = newHttpClient()
        try {
            val response = client.newRequest().apply {
                setURL("https://raw.githubusercontent.com/$repo/$branch/$fileName")
            }.execute()

            val tmpFile = File(file.parentFile, file.name + ".tmp")
            tmpFile.parentFile?.mkdirs()
            // A4: in gomobile bindings a Go error return surfaces as a
            // Kotlin exception, so writeTo is "checked" by catching it;
            // on top of that, an expected Content-Length (when the
            // server sends one) is compared with the bytes actually
            // written, so a silently short body cannot pass either.
            // Any failure deletes the tmp file and leaves the original
            // untouched.
            try {
                response.writeTo(tmpFile.canonicalPath)
                val expected = try {
                    Util.getStringBox(response.getHeader("Content-Length"))
                        ?.toLongOrNull()
                } catch (_: Throwable) {
                    null
                }
                if (expected != null && expected >= 0 && tmpFile.length() != expected) {
                    error("Downloaded rule-set size mismatch: expected $expected bytes, got ${tmpFile.length()}")
                }
                verifySrsFile(tmpFile)
            } catch (e: Throwable) {
                tmpFile.delete()
                throw e
            }

            backupCurrentFile(file, versionFile)
            replaceSrsFile(tmpFile, file)

            // S-B9: an unknown branch SHA must never overwrite a
            // known version — the download itself succeeded, but
            // stamping it "unknown" would destroy the last good
            // version record (and a "Custom" marker). Leave the
            // version file untouched; the return value still reports
            // the update, and the next update re-checks the SHA.
            if (branchSha != "unknown") {
                // -79 Go I-1：手动下载的规则永远不被新版 APK 自带的覆盖——
                // 版本串第三段打 "downloaded" 标记，libcore 的
                // extractSRSAsset 认这个标记、永不覆盖。Kotlin 侧解析
                // 只取第 0/1 段（日期/sha），标记不影响显示与过期判断；
                // 备份文件名与回滚重建的版本串也会带上它。
                val newVersion = "${todayString()} $branchSha downloaded"
                writeTextAtomic(versionFile, newVersion)
                return newVersion
            }
            return "${todayString()} $branchSha"
        } finally {
            client.close()
        }
    }

    // Validates a downloaded proxy-apps.txt with the same parser the
    // per-app page uses, so a file the Assets screen accepts is one
    // auto-select can read. Same failure-visibility principle as
    // verifySrsFile: a bad download throws before the stored copy is
    // touched. The count band (100..2000, in parseProxyAppsFile) is
    // deliberately looser than the repo-side gate ([550, 700]) so
    // legitimate upstream growth does not brick updates on the phone.
    private fun verifyProxyAppsFile(tmp: File) {
        if (!tmp.isFile || tmp.length() == 0L) {
            error("Downloaded preset list is empty: ${tmp.name}")
        }
        if (tmp.length() > 1024 * 1024) {
            error("Downloaded preset list is unexpectedly large: ${tmp.name}")
        }
        val parsed = try {
            parseProxyAppsFile(tmp.readText())
        } catch (_: Exception) {
            null
        }
        if (parsed == null) {
            error("Downloaded preset list is invalid: ${tmp.name}")
        }
    }

    // Downloads proxy-apps.txt (the per-app preset master list) and, only
    // after validation, replaces the stored copy. Shared by the manual
    // Assets screen and the rule auto-update worker: same rift-rules
    // "srs" branch, same via-proxy HTTP client, same "<date> <sha>"
    // version sidecar and checked sidecar. Returns the new version
    // string, or null when already on the latest branch commit. Any
    // failure throws before the stored file is touched. No versioned
    // backup: the APK-bundled proxy-apps.txt is always the fallback,
    // so a bad download can never strand the user without a preset list.
    // knownBranchSha：批量调用方已取过一次 branch sha 时传下来共用（G9），
    // 不再每文件各调一次 GitHub API；null 时自己取。
    suspend fun updateProxyAppsFile(
        file: File,
        versionFile: File,
        knownBranchSha: String? = null,
    ): String? {
        val fileName = file.name
        val localVersion = if (versionFile.isFile) {
            try { versionFile.readText().trim() } catch (_: Throwable) { "" }
        } else {
            ""
        }
        val localSha = versionSha(localVersion)

        val branchSha = knownBranchSha ?: branchHeadSha(RIFT_RULES_REPO, RIFT_RULES_BRANCH)
        // I2（与 updateSrsFile 同理）：只比版本号不看文件会把“文件被删、
        // 版本文件还在”判成已是最新，缺失的 proxy-apps.txt 永远下不回来。
        // 审核 #13 同理：文件损坏也不许早退，手动更新要能重下自愈。
        val localValid = file.isFile && try {
            verifyProxyAppsFile(file)
            true
        } catch (_: Throwable) {
            false
        }
        if (branchSha != "unknown" && localSha != null && branchSha == localSha && localValid) {
            val checkedFile = File(file.parentFile, "${file.nameWithoutExtension}.checked.txt")
            try {
                writeTextAtomic(checkedFile, "${todayString()} $branchSha")
            } catch (_: Throwable) {
            }
            return null
        }

        val client = newHttpClient()
        try {
            val response = client.newRequest().apply {
                setURL("https://raw.githubusercontent.com/$RIFT_RULES_REPO/$RIFT_RULES_BRANCH/$fileName")
            }.execute()

            val tmpFile = File(file.parentFile, file.name + ".tmp")
            tmpFile.parentFile?.mkdirs()
            // Same checked-download shape as updateSrsFile: Content-Length
            // compared with bytes written, then validation; any failure
            // deletes the tmp file and leaves the stored copy untouched.
            try {
                response.writeTo(tmpFile.canonicalPath)
                val expected = try {
                    Util.getStringBox(response.getHeader("Content-Length"))
                        ?.toLongOrNull()
                } catch (_: Throwable) {
                    null
                }
                if (expected != null && expected >= 0 && tmpFile.length() != expected) {
                    error("Downloaded preset list size mismatch: expected $expected bytes, got ${tmpFile.length()}")
                }
                verifyProxyAppsFile(tmpFile)
            } catch (e: Throwable) {
                tmpFile.delete()
                throw e
            }

            replaceSrsFile(tmpFile, file)

            // No "downloaded" marker here: that marker is only read by
            // libcore's extractSRSAsset for rule-sets, and nothing reads
            // it for the preset list. Date + sha is the whole version.
            if (branchSha != "unknown") {
                val newVersion = "${todayString()} $branchSha"
                writeTextAtomic(versionFile, newVersion)
                return newVersion
            }
            return "${todayString()} $branchSha"
        } finally {
            client.close()
        }
    }
}

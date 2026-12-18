package light.rift.ui

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 备份容器 v4 单测（201 第 1 批）：v3 旧样本迁移读、v4 往返、
 * 未知段/未知字段跳过、单条损坏跳过、旁路读写、匿名掩码。
 * 样本在 src/test/resources/backup/，内芯是占位 Base64 串——
 * 容器层只管分段与容忍，内芯解析（Parcel/Kryo）是 Android
 * 运行时路径，靠真机三条路（旧备份/加密/匿名）验。
 */
class BackupContainerTest {

    private fun fixture(name: String): JSONObject {
        val text = javaClass.getResourceAsStream("/backup/$name")!!
            .bufferedReader().readText()
        return JSONObject(text)
    }

    @Test
    fun v3Sample_legacyTopLevelSectionsReadable() {
        val root = fixture("backup-v3-sample.json")
        assertEquals(3, root.optInt("version"))
        assertTrue(BackupContainer.isRecognized(root))
        assertEquals(
            2,
            BackupContainer.sectionItems(
                root, BackupContainer.SECTION_PROFILES
            )!!.length()
        )
        assertEquals(
            1,
            BackupContainer.sectionItems(
                root, BackupContainer.SECTION_GROUPS
            )!!.length()
        )
        assertEquals(
            2,
            BackupContainer.sectionItems(
                root, BackupContainer.SECTION_SETTINGS
            )!!.length()
        )
        // v3 没有旁路段：null = 不动本机旁路，不是空 map。
        assertNull(BackupContainer.parseSubscriptionExtras(root))
    }

    @Test
    fun v4Sample_sectionsAndExtrasReadable() {
        val root = fixture("backup-v4-sample.json")
        assertEquals(BackupContainer.VERSION, root.optInt("version"))
        assertTrue(BackupContainer.isRecognized(root))
        assertTrue(
            BackupContainer.hasSection(
                root, BackupContainer.SECTION_PROFILES
            )
        )
        val extras = BackupContainer.parseSubscriptionExtras(root)!!
        assertEquals(0, extras.skipped)
        val data = extras.items.getValue(7L)
        assertEquals(
            "https://example.invalid/sub",
            data.getJSONArray("mirrorLinks").getString(0)
        )
        // 未知键原样保留（旧版导入再导出不丢新功能数据）。
        assertTrue(data.getJSONObject("futureKey").getBoolean("nested"))
    }

    @Test
    fun v4RoundTrip_buildAndParseBack() {
        val sections = JSONObject().apply {
            put(
                BackupContainer.SECTION_PROFILES,
                BackupContainer.section(
                    JSONArray().put("aaa").put("bbb")
                )
            )
            put(
                BackupContainer.SECTION_SUBSCRIPTION_EXTRAS,
                BackupContainer.subscriptionExtrasSection(
                    mapOf(
                        3L to JSONObject().put("unsafeFilter", true),
                        9L to JSONObject().put(
                            "mirrorLinks",
                            JSONArray().put("https://example.invalid/a")
                        )
                    )
                )
            )
        }
        val root = JSONObject()
            .put("version", BackupContainer.VERSION)
            .put("sections", sections)
        // 序列化再解析，模拟落盘/读回。
        val restored = JSONObject(root.toString())
        assertEquals(
            2,
            BackupContainer.sectionItems(
                restored, BackupContainer.SECTION_PROFILES
            )!!.length()
        )
        val extras = BackupContainer.parseSubscriptionExtras(restored)!!
        assertEquals(setOf(3L, 9L), extras.items.keys)
        assertTrue(extras.items.getValue(3L).getBoolean("unsafeFilter"))
    }

    @Test
    fun unknownSectionAndFields_skippedNotFatal() {
        val root = JSONObject(
            """
            {"version":4,"futureTopField":1,"sections":{
              "profiles":{"version":99,"futureField":"x",
                          "items":["aaa"]},
              "brandNewSection":{"version":1,"items":["zzz"]},
              "groups":{"version":1}
            }}
            """.trimIndent()
        )
        assertTrue(BackupContainer.isRecognized(root))
        // 段 version 更高、带未知字段：照读 items。
        assertEquals(
            1,
            BackupContainer.sectionItems(
                root, BackupContainer.SECTION_PROFILES
            )!!.length()
        )
        // 段在但无 items：视为没有该段，不崩。
        assertFalse(
            BackupContainer.hasSection(
                root, BackupContainer.SECTION_GROUPS
            )
        )
        // 不认识的段从不被索取，自然跳过；已知段缺席返回 null。
        assertNull(
            BackupContainer.sectionItems(
                root, BackupContainer.SECTION_RULES
            )
        )
    }

    @Test
    fun badItems_skippedIndividually() {
        val items = JSONArray()
            .put("good-1")
            .put(42)
            .put("bad")
            .put(JSONObject().put("not", "a string"))
            .put("good-2")
        val result = BackupContainer.parseItems(items) { raw ->
            if (raw == "bad") error("corrupt core") else raw
        }
        assertEquals(listOf("good-1", "good-2"), result.items)
        assertEquals(3, result.skipped)
    }

    @Test
    fun duplicateItems_firstKeptRestSkipped() {
        val result = BackupContainer.dedup(
            listOf(1L to "a", 2L to "b", 1L to "a-copy")
        ) { it.first }
        assertEquals(listOf(1L to "a", 2L to "b"), result.items)
        assertEquals(1, result.skipped)
    }

    @Test
    fun extrasBadEntries_skippedIndividually() {
        val root = JSONObject(
            """
            {"version":4,"sections":{"subscriptionExtras":
              {"version":1,"items":[
                {"subscriptionId":5,"data":{"k":"v"}},
                {"data":{"k":"no id"}},
                {"subscriptionId":6,"data":"not an object"},
                {"subscriptionId":5,"data":{"k":"duplicate"}},
                "not an object"
              ]}}}
            """.trimIndent()
        )
        val extras = BackupContainer.parseSubscriptionExtras(root)!!
        assertEquals(setOf(5L), extras.items.keys)
        assertEquals("v", extras.items.getValue(5L).getString("k"))
        assertEquals(4, extras.skipped)
    }

    @Test
    fun extrasEmptySection_isEmptyMapNotNull() {
        val root = JSONObject(
            """{"version":4,"sections":{"subscriptionExtras":
               {"version":1,"items":[]}}}"""
        )
        val extras = BackupContainer.parseSubscriptionExtras(root)!!
        assertTrue(extras.items.isEmpty())
        assertEquals(0, extras.skipped)
    }

    @Test
    fun anonymousExtras_whitelistEmptyDropsAll() {
        val entries = mapOf(
            7L to JSONObject()
                .put(
                    "mirrorLinks",
                    JSONArray().put("https://example.invalid/sub")
                )
                .put("unsafeFilter", true)
        )
        // 白名单为空：匿名档整段不带，镜像链接绝不外发。
        assertTrue(
            BackupContainer.sanitizeSubscriptionExtras(entries).isEmpty()
        )
    }

    @Test
    fun maskSensitiveJson_masksJsonFormCredentials() {
        val masked = BackupContainer.maskSensitiveJson(
            JSONObject(
                """
                {"name":"node","password":"hunter2",
                 "nested":{"token":"abc","keep":1},
                 "list":[{"Authorization":"Bearer x"},"plain"]}
                """.trimIndent()
            )
        ) as JSONObject
        assertEquals("node", masked.getString("name"))
        assertEquals("***", masked.getString("password"))
        assertEquals("***", masked.getJSONObject("nested").getString("token"))
        assertEquals(1, masked.getJSONObject("nested").getInt("keep"))
        assertEquals(
            "***",
            masked.getJSONArray("list").getJSONObject(0)
                .getString("Authorization")
        )
        assertEquals("plain", masked.getJSONArray("list").getString(1))
    }

    @Test
    fun sectionLoss_allBadOrMajoritySkipped_isSuspicious() {
        // H1：原始 >0 全损坏（解析 0）——覆盖恢复必须中止，
        // 不能 reset 本机后插入空表。
        assertTrue(BackupContainer.sectionLossIsSuspicious(5, 0, 5))
        assertTrue(BackupContainer.sectionLossIsSuspicious(1, 0, 1))
        // 解析后全被过滤/无处可落（跳过 0 但保留 0）同样拦。
        assertTrue(BackupContainer.sectionLossIsSuspicious(3, 0, 0))
        // 跳过比保留多（丢的比留的多）：比例异常，中止。
        assertTrue(BackupContainer.sectionLossIsSuspicious(5, 2, 3))
        assertTrue(BackupContainer.sectionLossIsSuspicious(3, 1, 2))
    }

    @Test
    fun sectionLoss_emptyOrMinoritySkipped_passes() {
        // 原始为空段：备份本身就没有，覆盖清空是勾选本意。
        assertFalse(BackupContainer.sectionLossIsSuspicious(0, 0, 0))
        // 少数损坏：容忍跳过 + 事后计数告知，照常恢复。
        assertFalse(BackupContainer.sectionLossIsSuspicious(10, 9, 1))
        assertFalse(BackupContainer.sectionLossIsSuspicious(4, 2, 2))
        assertFalse(BackupContainer.sectionLossIsSuspicious(2, 1, 1))
        // 全部完好。
        assertFalse(BackupContainer.sectionLossIsSuspicious(7, 7, 0))
    }

    @Test
    fun preserveLocalExtras_settingsOnlyKeepsAll() {
        // H2：只恢复设置（分组未被覆盖，importedGroupIds 为
        // null）时本机旁路全保留，镜像/过滤不被设置 reset 清。
        assertTrue(
            BackupContainer.preserveLocalSubscriptionExtras(7L, null)
        )
        assertTrue(
            BackupContainer.preserveLocalSubscriptionExtras(99L, null)
        )
    }

    @Test
    fun preserveLocalExtras_groupsOverwrittenKeepsImportedOnly() {
        // 分组同时被覆盖：只留导入分组的旁路（随后由旁路段
        // 应用定最终值），已删分组的旁路不留孤儿。
        val imported = setOf(7L, 8L)
        assertTrue(
            BackupContainer.preserveLocalSubscriptionExtras(7L, imported)
        )
        assertFalse(
            BackupContainer.preserveLocalSubscriptionExtras(9L, imported)
        )
        // 导入分组为空集（分组段覆盖为空）：本机旁路全不留。
        assertFalse(
            BackupContainer.preserveLocalSubscriptionExtras(
                7L, emptySet()
            )
        )
    }

    @Test
    fun unrecognizedContainer_rejected() {
        assertFalse(
            BackupContainer.isRecognized(JSONObject("""{"version":4}"""))
        )
        assertFalse(
            BackupContainer.isRecognized(JSONObject("""{"foo":1}"""))
        )
    }
}

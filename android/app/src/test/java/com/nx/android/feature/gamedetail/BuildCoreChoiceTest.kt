package com.nx.android.feature.gamedetail

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * 「重建运行库」弹窗的数据装配（纯 JVM）：main 之外的两组——全局 edge 与本游戏的配置，
 * 别家游戏的不进弹窗；包记录缺失的判定把 edge 算进去（edge 被删同样回落 main）。
 * 装配是纯文件读取（buildCoreChoice 的内部函数），配置文件夹在临时目录里现做。
 */
class BuildCoreChoiceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val tid = "0100AAAA00000000"

    // ---- 工具：现做配置文件夹与数据包 ----

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun configsDir(): File = File(tmp.root, "configs").apply { mkdirs() }

    private fun toolDir(): File = File(tmp.root, "tool").apply { mkdirs() }

    private fun putManifest(folder: File, title: String, files: Map<String, String>,
                            baseRefs: Map<String, String> = emptyMap()) {
        folder.mkdirs()
        val entries = JSONObject()
        for ((rel, body) in files) {
            val f = File(folder, rel)
            f.parentFile?.mkdirs()
            f.writeText(body)
            entries.put(rel, sha256(body))
        }
        val refs = JSONObject()
        for ((path, digest) in baseRefs) refs.put(path, digest)
        File(folder, "manifest.json").writeText(JSONObject()
            .put("schema", "nx2a.config.v2")
            .put("title", title)
            .put("files", entries)
            .put("base_refs", refs)
            .toString())
    }

    private fun aConfig(label: String, title: String, files: Map<String, String>,
                        baseRefs: Map<String, String> = emptyMap()): File {
        val folder = File(configsDir(), "$tid--$label")
        putManifest(folder, title, files, baseRefs)
        return folder
    }

    private fun anEdgeConfig(files: Map<String, String> = mapOf("profile/game.tsv" to "g\n"),
                             baseRefs: Map<String, String> = emptyMap()): File {
        val folder = File(configsDir(), "edge")
        putManifest(folder, "全局修复", files, baseRefs)
        return folder
    }

    private fun aPack(folder: String?): File {
        val pack = tmp.newFolder("pack")
        val man = JSONObject().put("title_id", tid)
        if (folder != null) {
            man.put("built_from", JSONObject().put("kind", "config").put("folder", folder))
        }
        File(pack, "nx2a-data.json").writeText(man.toString())
        return pack
    }

    // ---- 三分组 ----

    @Test
    fun `the choice groups edge apart and keeps other games out`() {
        anEdgeConfig()
        aConfig("20261120-090000", "旧的那版", mapOf("profile/$tid/game.tsv" to "a\n"))
        aConfig("20261201-153000", "攻关", mapOf("profile/$tid/game.tsv" to "b\n"))
        // 别家游戏的配置：不进这个弹窗（管理页才全量可见）
        putManifest(File(configsDir(), "0100BBBB00000000--20261202-000000"), "别家的",
            mapOf("profile/game.tsv" to "x\n"))

        val choice = buildCoreChoice(configsDir(), toolDir(), aPack(null), tid)
        assertEquals(listOf("攻关", "旧的那版"), choice.configs.map { it.title })
        assertEquals("edge", choice.edge?.name)
        assertEquals("全局修复", choice.edge?.title)
    }

    @Test
    fun `no edge folder means no edge group`() {
        aConfig("20261201-153000", "攻关", mapOf("profile/$tid/game.tsv" to "a\n"))
        val choice = buildCoreChoice(configsDir(), toolDir(), aPack(null), tid)
        assertNull(choice.edge)
        assertEquals(listOf("攻关"), choice.configs.map { it.title })
    }

    // ---- 包记录的缺失判定（edge 算进去）----

    @Test
    fun `a recorded edge that exists is a valid selection`() {
        anEdgeConfig()
        val choice = buildCoreChoice(configsDir(), toolDir(), aPack("edge"), tid)
        assertEquals("edge", choice.recorded)
        assertFalse(choice.recordedMissing)
    }

    @Test
    fun `a recorded edge that was deleted is missing and falls back`() {
        aConfig("20261201-153000", "攻关", mapOf("profile/$tid/game.tsv" to "a\n"))
        val choice = buildCoreChoice(configsDir(), toolDir(), aPack("edge"), tid)
        assertEquals("edge", choice.recorded)
        assertTrue(choice.recordedMissing)
    }

    @Test
    fun `a recorded config of this game is still found`() {
        val folder = aConfig("20261201-153000", "攻关", mapOf("profile/$tid/game.tsv" to "a\n"))
        val choice = buildCoreChoice(configsDir(), toolDir(), aPack(folder.name), tid)
        assertEquals(folder.name, choice.recorded)
        assertFalse(choice.recordedMissing)
    }

    @Test
    fun `a recorded config that was deleted is still missing`() {
        anEdgeConfig()
        val choice = buildCoreChoice(configsDir(), toolDir(), aPack("$tid--19990101-000000"), tid)
        assertTrue(choice.recordedMissing)
    }

    // ---- 漂移：本游戏的配置与 edge 都查 ----

    @Test
    fun `drift covers this game's configs and the edge`() {
        val tool = toolDir()
        File(tool, "nxnative/dm/android").mkdirs()
        File(tool, "nxnative/dm/android/gfx.c").writeText("int gfx; // v2\n")
        aConfig("20261201-153000", "没漂的", mapOf("profile/$tid/game.tsv" to "a\n"))
        anEdgeConfig(
            files = mapOf("overlay/nxnative/dm/android/gfx.c" to "int gfx; // fixed\n"),
            baseRefs = mapOf("nxnative/dm/android/gfx.c" to sha256("int gfx; // v1\n")))

        val choice = buildCoreChoice(configsDir(), tool, aPack(null), tid)
        assertEquals(setOf("edge"), choice.drifted)
    }
}

package com.nx.android.data

import java.io.File
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 构建核心选择面的三组组装（纯 JVM）：本游戏配置、全局 edge、漂移集合（edge 也查），
 * 以及选中值的「还在不在」判定（main 总在，edge 算进 known）。重建运行库的弹窗与构建页的
 * 构建包卡共用这一组装；配置文件夹在临时目录里现做。
 */
class CoreChoicesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val tid = "0100AAAA00000000"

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

    // ---- 三组组装 ----

    @Test
    fun `the choices carry the game's configs and the edge apart`() {
        anEdgeConfig()
        aConfig("20261120-090000", "旧的那版", mapOf("profile/$tid/game.tsv" to "a\n"))
        aConfig("20261201-153000", "攻关", mapOf("profile/$tid/game.tsv" to "b\n"))

        val choices = Configs.coreChoices(configsDir(), toolDir(), tid)
        assertEquals(listOf("攻关", "旧的那版"), choices.configs.map { it.title })
        assertEquals("edge", choices.edge?.name)
        assertEquals("全局修复", choices.edge?.title)
    }

    @Test
    fun `no edge folder means no edge group`() {
        aConfig("20261201-153000", "攻关", mapOf("profile/$tid/game.tsv" to "a\n"))
        val choices = Configs.coreChoices(configsDir(), toolDir(), tid)
        assertNull(choices.edge)
        assertEquals(listOf("攻关"), choices.configs.map { it.title })
    }

    @Test
    fun `a blank title id still reads the edge`() {
        anEdgeConfig()
        aConfig("20261201-153000", "攻关", mapOf("profile/$tid/game.tsv" to "a\n"))
        val choices = Configs.coreChoices(configsDir(), toolDir(), "")
        assertTrue(choices.configs.isEmpty())
        assertEquals("edge", choices.edge?.name)
    }

    @Test
    fun `drift covers this game's configs and the edge`() {
        val tool = toolDir()
        File(tool, "nxnative/dm/android").mkdirs()
        File(tool, "nxnative/dm/android/gfx.c").writeText("int gfx; // v2\n")
        aConfig("20261201-153000", "没漂的", mapOf("profile/$tid/game.tsv" to "a\n"))
        anEdgeConfig(
            files = mapOf("overlay/nxnative/dm/android/gfx.c" to "int gfx; // fixed\n"),
            baseRefs = mapOf("nxnative/dm/android/gfx.c" to sha256("int gfx; // v1\n")))

        val choices = Configs.coreChoices(configsDir(), tool, tid)
        assertEquals(setOf("edge"), choices.drifted)
    }

    // ---- 选中值还在不在（回落判定）----

    @Test
    fun `main is always a known core`() {
        assertTrue(Configs.coreKnown("", emptyList(), null))
    }

    @Test
    fun `a config of this game is known, another game's is not`() {
        val mine = aConfig("20261201-153000", "攻关", mapOf("profile/$tid/game.tsv" to "a\n"))
        val configs = Configs.list(configsDir(), tid)
        assertTrue(Configs.coreKnown(mine.name, configs, null))
        assertFalse(Configs.coreKnown("0100BBBB00000000--20261202-000000", configs, null))
    }

    @Test
    fun `the edge counts as known only while it exists`() {
        val edgeFolder = anEdgeConfig()
        val edge = Configs.edgeConfig(configsDir())
        assertTrue(Configs.coreKnown("edge", emptyList(), edge))
        edgeFolder.deleteRecursively()
        assertFalse(Configs.coreKnown("edge", emptyList(), Configs.edgeConfig(configsDir())))
    }
}

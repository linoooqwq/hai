package com.nx.android.agent.runtime

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The analysis cache: valid only while the source's SHA-256 still matches. */
class AgentWorkspaceTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun workspace(): AgentWorkspace {
        val seed = object : AgentSeedSource {
            override fun files(): List<String> = emptyList()
            override fun text(path: String): String? = null
        }
        return AgentWorkspace(folder.newFolder("workspace"), AgentPlanter(seed, folder.newFolder("seed")))
    }

    @Test
    fun `cached analysis is returned while the source hash matches`() {
        val workspace = workspace()
        val source = folder.newFile("spec.md").apply { writeText("first") }
        assertNull(workspace.cachedAnalysis(source))
        workspace.cacheAnalysis(source, "analysis of first")
        assertEquals("analysis of first", workspace.cachedAnalysis(source))
        source.writeText("second")
        assertNull(workspace.cachedAnalysis(source))
        workspace.cacheAnalysis(source, "analysis of second")
        assertEquals("analysis of second", workspace.cachedAnalysis(source))
    }

    @Test
    fun `cached analysis misses for a corrupt stamp or a missing source`() {
        val workspace = workspace()
        val source = folder.newFile("spec.md").apply { writeText("first") }
        workspace.cacheAnalysis(source, "analysis")
        val stamps = File(workspace.root, "analysis").listFiles { file -> file.extension == "sha256" }.orEmpty()
        assertEquals(1, stamps.size)
        stamps.single().writeText("not-the-hash")
        assertNull(workspace.cachedAnalysis(source))
        source.delete()
        assertNull(workspace.cachedAnalysis(source))
    }

    @Test
    fun `two sources with the same name do not share a cache entry`() {
        val workspace = workspace()
        val first = File(folder.newFolder("a"), "spec.md").apply { writeText("first") }
        val second = File(folder.newFolder("b"), "spec.md").apply { writeText("second") }
        workspace.cacheAnalysis(first, "first analysis")
        workspace.cacheAnalysis(second, "second analysis")
        assertEquals("first analysis", workspace.cachedAnalysis(first))
        assertEquals("second analysis", workspace.cachedAnalysis(second))
    }
}

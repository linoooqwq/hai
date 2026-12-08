package com.nx.android.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The re-export merge: the pack's new env wins per key, the player's own rows survive it */
class GameApkExportTest {

    @Test
    fun `the player's own debug rows survive a re-export`() {
        val old = "# player rows\nDM_VK_ROTATE_180=1\nDM_NVN_FRAMES=600\nDM_LANG=en-US\n"
        val new = "DM_LANG=ja\nDM_VK_DRIVER=libvulkan_turnip.so\n"
        val merged = GameApkExport.mergeEnv(new, old)
        assertTrue(merged.contains("DM_VK_ROTATE_180=1"))
        assertTrue(merged.contains("DM_NVN_FRAMES=600"))
        // the new env's language wins, the old row is gone
        assertTrue(merged.contains("DM_LANG=ja"))
        assertFalse(merged.contains("DM_LANG=en-US"))
        assertTrue(merged.contains("DM_VK_DRIVER=libvulkan_turnip.so"))
    }

    @Test
    fun `a new row overrides the old row with the same key`() {
        val merged = GameApkExport.mergeEnv("DM_FPS_LOCKS=60\n", "DM_FPS_LOCKS=30\nDM_VK_ROTATE_180=1\n")
        assertTrue(merged.contains("DM_FPS_LOCKS=60"))
        assertFalse(merged.contains("DM_FPS_LOCKS=30"))
        assertTrue(merged.contains("DM_VK_ROTATE_180=1"))
    }

    @Test
    fun `comments and blank lines survive`() {
        val merged = GameApkExport.mergeEnv("DM_LANG=en-US\n", "# Written by the porter\n\nDM_VK_ROTATE_180=1\n")
        assertTrue(merged.contains("# Written by the porter"))
        assertTrue(merged.contains("\n\n"))
        assertTrue(merged.contains("DM_VK_ROTATE_180=1"))
        // a commented-out row is a comment, not a key
        val commented = GameApkExport.mergeEnv("DM_LANG=en-US\n", "# DM_LANG=ja\nDM_VK_ROTATE_180=1\n")
        assertTrue(commented.contains("# DM_LANG=ja"))
        assertTrue(commented.contains("DM_LANG=en-US"))
    }

    @Test
    fun `an empty old env leaves the new env alone`() {
        assertEquals("DM_LANG=en-US\n", GameApkExport.mergeEnv("DM_LANG=en-US\n", ""))
        assertEquals("DM_LANG=en-US\n", GameApkExport.mergeEnv("DM_LANG=en-US\n", "\n"))
    }

    @Test
    fun `a new key is appended after the old rows`() {
        val merged = GameApkExport.mergeEnv(
            "DM_LANG=en-US\nDM_VK_DRIVER=libvulkan_turnip.so\n", "DM_VK_ROTATE_180=1\n")
        assertTrue(merged.contains("DM_VK_ROTATE_180=1"))
        assertTrue(merged.contains("DM_LANG=en-US"))
        assertTrue(merged.contains("DM_VK_DRIVER=libvulkan_turnip.so"))
        assertTrue(merged.indexOf("DM_VK_ROTATE_180=1") < merged.indexOf("DM_LANG=en-US"))
    }

    @Test
    fun `an exporter-owned key the new env dropped does not linger`() {
        val merged = GameApkExport.mergeEnv(
            "DM_LANG=en-US\n", "DM_VK_DRIVER=libvulkan_turnip.so\nDM_VK_ROTATE_180=1\n")
        assertFalse(merged.contains("DM_VK_DRIVER"))
        assertTrue(merged.contains("DM_VK_ROTATE_180=1"))
        assertTrue(merged.contains("DM_LANG=en-US"))
    }
}

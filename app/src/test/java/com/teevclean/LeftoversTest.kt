package com.teevclean

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Runs the leftover rules on real folders standing in for a storage volume. */
class LeftoversTest {
    @get:Rule
    val volume = TemporaryFolder()

    private fun folders(vararg paths: String) = paths.forEach { File(volume.root, it).mkdirs() }

    private fun find(packages: List<String> = emptyList(), labels: List<String> = emptyList()) =
        LeftoverRules.find(volume.root, KnownApps(packages, labels))
            .associate { (folder, app) -> folder.relativeTo(volume.root).path to app }

    @Test
    fun `finds folders of missing packages and keeps installed ones`() {
        folders("Android/data/com.gone.app", "Android/media/com.here.app", "Android/obb/com.gone.game", "com.gone.app.files")

        assertEquals(
            mapOf(
                "Android/data/com.gone.app" to "com.gone.app",
                "Android/obb/com.gone.game" to "com.gone.game",
                "com.gone.app.files" to "com.gone.app.files",
            ),
            find(packages = listOf("com.Here.app")),
        )
    }

    @Test
    fun `never suggests ordinary folders or files`() {
        folders("Movies", "my.holiday.videos", "Backup.2024", "www.site.com", "Android/data/cache", ".hidden", "ROMs")
        File(volume.root, "com.some.file").writeText("x")

        assertEquals(emptyMap<String, String>(), find())
    }

    @Test
    fun `known app folders stay while any version of the app is installed`() {
        folders("RetroArch", "PSP", "dolphin-emu")

        assertEquals(mapOf("RetroArch" to "RetroArch", "PSP" to "PPSSPP", "dolphin-emu" to "Dolphin Emulator"), find())
        assertEquals(
            mapOf("PSP" to "PPSSPP"),
            find(packages = listOf("com.retroarch.aarch64", "com.fork.emu"), labels = listOf("Some App", "Dolphin MMJR")),
        )
    }

    @Test
    fun `package names outside the Android folder need a usual start and three parts`() {
        assertTrue(LeftoverRules.isPackageName("org.xbmc.kodi", strict = true))
        assertFalse(LeftoverRules.isPackageName("com.kodi", strict = true))
        assertTrue(LeftoverRules.isPackageName("com.kodi", strict = false))
        assertFalse(LeftoverRules.isPackageName("Film.2020.1080p", strict = false))
    }
}

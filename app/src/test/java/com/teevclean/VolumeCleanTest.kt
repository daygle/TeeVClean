package com.teevclean

import android.content.Context
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Runs the volume clean-up on real files standing in for a USB drive. */
class VolumeCleanTest {
    @get:Rule
    val drive = TemporaryFolder()

    private val repository = TeeVRepository(mockk<Context>(relaxed = true))

    private fun file(path: String, daysOld: Int = 2): File = File(drive.root, path).apply {
        parentFile?.mkdirs()
        writeText("12345")
        setLastModified(System.currentTimeMillis() - daysOld * 24L * 60 * 60 * 1000)
    }

    @Test
    fun `sweep removes junk and foreign trash but keeps media apps and fresh files`() {
        val junk = listOf(file("a.tmp"), file("Films/._film.mkv"), file(".Trash-1000/files/old.mkv"))
        val kept = listOf(
            file("Films/film.mkv"),
            file("app.apk"),
            file("fresh.log", daysOld = 0),
            file("Android/data/app/x.tmp"),
            file("Films/.trashed-1735689600-clip.mp4"),
        )
        File(drive.root, "Empty").mkdir()

        assertEquals(CleanupResult(15, 3), repository.cleanVolume(drive.root, sweep = true, trash = false))

        junk.forEach { assertFalse(it.path, it.exists()) }
        kept.forEach { assertTrue(it.path, it.exists()) }
        assertTrue("empty folders stay", File(drive.root, "Empty").exists())
    }

    @Test
    fun `deep scan finds nested files but skips app data hidden and linked folders`() = runBlocking {
        val found = setOf(file("top.mkv"), file("Films/Series/S1/e1.mkv"), file("Films/Android/kept.mkv"))
        file("Android/data/app/x.mkv")
        file(".cache/y.mkv")
        java.nio.file.Files.createSymbolicLink(File(drive.root, "Loop").toPath(), drive.root.toPath())

        assertEquals(found, repository.volumeFiles(drive.root).toSet())
    }

    /** Far enough ahead that folders created by the test count as settled. */
    private val later = System.currentTimeMillis() + 2 * 24L * 60 * 60 * 1000

    @Test
    fun `finds outermost empty folders and leaves anything uncertain`() = runBlocking {
        listOf("Old/a/b", "Mixed/empty", "Movies", "Android/data", "Custom", "Holder/Custom2").forEach { File(drive.root, it).mkdirs() }
        file("Mixed/film.mkv")
        file("Hidden/.nomedia")
        val keep = setOf("Custom", "Holder/Custom2").mapTo(HashSet()) { FileIdentity.ofPath(File(drive.root, it).path) }

        val found = repository.emptyFolders(drive.root, keep, later).map { it.relativeTo(drive.root).path }.toSet()

        assertEquals(setOf("Old", "Mixed/empty"), found)
        assertEquals("just created", emptyList<File>(), repository.emptyFolders(drive.root, emptySet(), System.currentTimeMillis()))
    }

    @Test
    fun `removing an empty folder never deletes a file`() {
        val empty = File(drive.root, "Old/a/b").apply { mkdirs() }
        assertTrue(repository.deleteEmptyFolder(File(drive.root, "Old")))
        assertFalse(empty.exists())

        val arrived = file("Later/sub/new.mkv")
        assertFalse(repository.deleteEmptyFolder(File(drive.root, "Later")))
        assertTrue(arrived.exists())
    }

    @Test
    fun `trash is only emptied when asked for`() {
        val trashed = file("Films/.trashed-1735689600-clip.mp4")
        val junk = file("a.tmp")

        repository.cleanVolume(drive.root, sweep = false, trash = true)

        assertFalse(trashed.exists())
        assertTrue(junk.exists())
    }
}

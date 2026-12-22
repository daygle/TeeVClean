package com.teevclean

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-logic unit tests - no Android framework needed. */
class CleanupLogicTest {

    @Test
    fun `isJunk matches temp log thumbnail and partial downloads`() {
        listOf("a.tmp", "b.TEMP", "c.log", "thumbs.db", ".DS_Store", "x.thumbnails", "d.part", "e.crdownload", "f.download")
            .forEach { assertTrue(it, FileClassifier.isJunk(it)) }
    }

    @Test
    fun `isJunk ignores normal files and null`() {
        assertFalse(FileClassifier.isJunk("movie.mp4"))
        assertFalse(FileClassifier.isJunk("notes.txt"))
        assertFalse(FileClassifier.isJunk(null))
    }

    @Test
    fun `isInstaller matches apk variants case-insensitively`() {
        listOf("app.apk", "APP.APK", "bundle.xapk", "mod.apkm", "data.obb")
            .forEach { assertTrue(it, FileClassifier.isInstaller(it)) }
        assertFalse(FileClassifier.isInstaller("readme.pdf"))
        assertFalse(FileClassifier.isInstaller(null))
    }

    @Test
    fun `formatBytes renders human units`() {
        assertEquals("512 B", formatBytes(512))
        assertEquals("1.0 KB", formatBytes(1024))
        assertEquals("1.5 KB", formatBytes(1536))
        assertEquals("1.0 MB", formatBytes(1024L * 1024))
        assertEquals("2.0 GB", formatBytes(2L * 1024 * 1024 * 1024))
    }

    @Test
    fun `cleanup frequency maps to intervals`() {
        assertEquals(null, CleanupFrequency.OFF.intervalDays)
        assertEquals(1L, CleanupFrequency.DAILY.intervalDays)
        assertEquals(7L, CleanupFrequency.WEEKLY.intervalDays)
        assertEquals(30L, CleanupFrequency.MONTHLY.intervalDays)
    }

    @Test
    fun `storage summary computes free and fraction with clamping`() {
        val half = StorageSummary(used = 50, total = 100)
        assertEquals(50L, half.free)
        assertEquals(0.5f, half.fraction, 0.0001f)

        assertEquals(0f, StorageSummary(used = 10, total = 0).fraction, 0.0001f)
        assertEquals(1f, StorageSummary(used = 200, total = 100).fraction, 0.0001f)
        assertEquals(0L, StorageSummary(used = 200, total = 100).free)
    }

    @Test
    fun `duplicate group reclaimable excludes the kept copy`() {
        fun file(uri: String) = FileSummary("n", "p", 100, 0, uri)
        val group = DuplicateGroup(listOf(file("a"), file("b"), file("c")), sizeEach = 100)
        assertEquals(200L, group.reclaimableBytes)
        assertEquals(0L, DuplicateGroup(listOf(file("only")), sizeEach = 100).reclaimableBytes)
    }

    @Test
    fun `storage breakdown derives used and system-other`() {
        val b = StorageBreakdown(totalBytes = 1000, freeBytes = 400, appsBytes = 350, appCacheBytes = 50, appDataKnown = true)
        assertEquals(600L, b.usedBytes)
        assertEquals(250L, b.systemAndOtherBytes)

        // Apps larger than used (rounding/attribution) never goes negative.
        val odd = StorageBreakdown(totalBytes = 1000, freeBytes = 400, appsBytes = 900, appCacheBytes = 0, appDataKnown = true)
        assertEquals(0L, odd.systemAndOtherBytes)
    }

    @Test
    fun `file filter matches large old or installer files`() {
        val day = 24L * 60 * 60 * 1000
        val now = 100 * day
        val filter = FileFilter(minSize = 1000, minAgeDays = 30, showInstallers = true)

        assertTrue(filter.matches("big.mkv", size = 1000, modified = now, now = now))
        assertTrue(filter.matches("old.txt", size = 1, modified = now - 31 * day, now = now))
        assertTrue(filter.matches("app.apk", size = 1, modified = now, now = now))
        assertFalse(filter.matches("new.txt", size = 1, modified = now - 29 * day, now = now))
        assertFalse("unknown date is not old", filter.matches("new.txt", size = 1, modified = 0, now = now))
        assertFalse(filter.copy(showInstallers = false).matches("app.apk", size = 1, modified = now, now = now))
    }

    @Test
    fun `folder display name decodes the tree id`() {
        assertEquals("Movies/TV", folderDisplayName("content://com.android.externalstorage.documents/tree/primary%3AMovies%2FTV"))
        assertEquals("Download", folderDisplayName("content://com.android.externalstorage.documents/tree/primary%3ADownload"))
        assertEquals("1234-ABCD", folderDisplayName("content://com.android.externalstorage.documents/tree/1234-ABCD%3A"))
        assertEquals("not-a-tree", folderDisplayName("not-a-tree"))
        assertEquals("Movies/TV Shows", folderDisplayName("file:///storage/emulated/0/Movies/TV%20Shows"))
        assertEquals("Internal Storage", folderDisplayName("file:///storage/emulated/0"))
        assertEquals("/storage/1234-ABCD/Films", folderDisplayName("file:///storage/1234-ABCD/Films"))
    }

    @Test
    fun `foreign drive metadata is matched but similar names are not`() {
        listOf("._movie.mp4", "._", "desktop.ini", "Desktop.INI").forEach { assertTrue(it, FileClassifier.isForeignMetadata(it)) }
        listOf("_movie.mp4", ".hidden", "desktop.ini.txt", null).forEach { assertFalse("$it", FileClassifier.isForeignMetadata(it)) }
    }

    @Test
    fun `junk folders cover os index trash and thumbnail caches`() {
        listOf(".thumbnails", ".Spotlight-V100", ".Trashes", ".fseventsd", ".Trash-1000").forEach {
            assertTrue(it, FileClassifier.isJunkFolder(it))
        }
        listOf("Trash", "thumbnails", ".trash", "Movies", null).forEach { assertFalse("$it", FileClassifier.isJunkFolder(it)) }
    }

    @Test
    fun `torrent pieces only count once stale`() {
        val day = 24L * 60 * 60 * 1000
        val now = 100 * day
        assertTrue(FileClassifier.isStaleIncompleteDownload("show.mkv.!qB", now - 8 * day, now))
        assertTrue(FileClassifier.isStaleIncompleteDownload("show.mkv.!ut", now - 8 * day, now))
        assertFalse(FileClassifier.isStaleIncompleteDownload("show.mkv.!qB", now - 1 * day, now))
        assertFalse("unknown date is never stale", FileClassifier.isStaleIncompleteDownload("show.mkv.!qB", 0, now))
        assertFalse(FileClassifier.isStaleIncompleteDownload("show.mkv", now - 8 * day, now))
    }

    @Test
    fun `sweepable files combine all file rules`() {
        val now = 100L * 24 * 60 * 60 * 1000
        assertTrue(FileClassifier.isSweepableFile("a.tmp", now, now))
        assertTrue(FileClassifier.isSweepableFile("._a.jpg", now, now))
        assertFalse(FileClassifier.isSweepableFile("a.jpg", now, now))
    }

    @Test
    fun `partial downloads are only swept once settled`() {
        val hour = 60L * 60 * 1000
        val now = 1000 * hour
        listOf("a.part", "b.partial", "c.crdownload", "d.download").forEach {
            assertFalse("$it still downloading", FileClassifier.isSweepableFile(it, now - hour, now))
            assertFalse("$it unknown date", FileClassifier.isSweepableFile(it, 0, now))
            assertTrue("$it abandoned", FileClassifier.isSweepableFile(it, now - 25 * hour, now))
        }
    }

    @Test
    fun `a file has one identity as a document and as a path`() {
        val root = "/storage/emulated/0"
        val saf = "com.android.externalstorage.documents"
        val path = FileIdentity.ofPath("$root/Movies/Film.mkv")
        assertEquals(path, FileIdentity.ofDocument(saf, "primary:Movies/Film.mkv", root))
        assertEquals(path, FileIdentity.ofDocument("com.android.providers.downloads.documents", "raw:$root/Movies/Film.mkv", root))
        assertEquals(
            FileIdentity.ofPath("/storage/1234-ABCD/Film.mkv"),
            FileIdentity.ofDocument(saf, "1234-ABCD:Film.mkv", root),
        )
        assertFalse(path == FileIdentity.ofDocument(saf, "primary:Movies/Other.mkv", root))
        // Another provider's ids are opaque, so they never collide with a path.
        assertEquals("com.example.docs/primary:a", FileIdentity.ofDocument("com.example.docs", "primary:a", root))
    }

    @Test
    fun `low storage alert shows once and resets only after space is freed`() {
        assertEquals(StorageAlertStep.NOTHING, StorageAlertRule.next(0.85f, alreadyShown = false))
        assertEquals(StorageAlertStep.NOTIFY, StorageAlertRule.next(0.86f, alreadyShown = false))
        assertEquals(StorageAlertStep.NOTHING, StorageAlertRule.next(0.95f, alreadyShown = true))
        assertEquals("just under the limit", StorageAlertStep.NOTHING, StorageAlertRule.next(0.84f, alreadyShown = true))
        assertEquals(StorageAlertStep.CLEAR, StorageAlertRule.next(0.80f, alreadyShown = true))
        assertEquals(StorageAlertStep.NOTHING, StorageAlertRule.next(0.80f, alreadyShown = false))
    }

    @Test
    fun `old captures are known by name or folder and need a known age`() {
        val now = 100 * day
        val old = now - 31 * day
        assertTrue(FileClassifier.isOldCapture("Screenshot_20260101.png", "Pictures", old, now))
        assertTrue(FileClassifier.isOldCapture("screen-recording 1.mp4", "Movies", old, now))
        assertTrue(FileClassifier.isOldCapture("IMG_1.jpg", "Screen Recordings", old, now))
        assertFalse("recent", FileClassifier.isOldCapture("Screenshot_1.png", "Screenshots", now - 29 * day, now))
        assertFalse("unknown date", FileClassifier.isOldCapture("Screenshot_1.png", "Screenshots", 0, now))
        assertFalse("not a picture", FileClassifier.isOldCapture("notes.txt", "Screenshots", old, now))
        assertFalse("own photo", FileClassifier.isOldCapture("holiday.jpg", "Pictures", old, now))
        assertFalse("a film", FileClassifier.isOldCapture("Screen Time.mkv", "Movies", old, now))
    }

    @Test
    fun `volume tells internal storage and each drive apart`() {
        assertEquals("/storage/emulated/0", FileIdentity.volumeOf("/storage/emulated/0/movies/a.mkv"))
        assertEquals("/storage/1234-abcd", FileIdentity.volumeOf("/storage/1234-abcd/movies/a.mkv"))
        assertEquals("com.example.docs", FileIdentity.volumeOf("com.example.docs/primary:a/b"))
    }

    @Test
    fun `deep review skips small files but keeps installers`() {
        val mb = 1024L * 1024
        assertTrue(FileClassifier.isWorthDeepReview("film.mkv", mb))
        assertFalse(FileClassifier.isWorthDeepReview("save.dat", mb - 1))
        assertTrue(FileClassifier.isWorthDeepReview("app.apk", 10))
    }

    @Test
    fun `fingerprint covers small files whole and samples across large ones`() {
        val mb = 1024L * 1024
        assertEquals(listOf(0L to 3 * mb), FingerprintRanges.of(3 * mb))
        listOf(4 * mb + 1, 700 * mb, 40_000 * mb).forEach { size ->
            val ranges = FingerprintRanges.of(size)
            assertEquals(0L, ranges.first().first)
            assertEquals(size, ranges.last().let { it.first + it.second })
            ranges.zipWithNext().forEach { (a, b) ->
                assertTrue("in order, no overlap", b.first >= a.first + a.second)
                assertTrue("no large unsampled gap", b.first - (a.first + a.second) <= size / 30)
            }
        }
    }

    @Test
    fun `preinstalled apps are listed only when they can be opened`() {
        assertTrue(AppSummary.isListed(preinstalled = true, launchable = true, ownPackage = false))
        assertFalse(AppSummary.isListed(preinstalled = true, launchable = false, ownPackage = false))
        assertTrue(AppSummary.isListed(preinstalled = false, launchable = false, ownPackage = false))
        assertFalse(AppSummary.isListed(preinstalled = false, launchable = true, ownPackage = true))
    }

    @Test
    fun `trashed media is matched by android's trash prefix only`() {
        assertTrue(FileClassifier.isTrashed(".trashed-1735689600-IMG_0001.jpg"))
        assertTrue(FileClassifier.isTrashed(".TRASHED-1735689600-clip.mp4"))
        listOf("trashed-1-a.jpg", ".trash-1000", "IMG_0001.jpg", null).forEach { assertFalse("$it", FileClassifier.isTrashed(it)) }
    }

    @Test
    fun `files only count as settled after a day untouched`() {
        val hour = 60L * 60 * 1000
        val now = 1000 * hour
        assertTrue(FileClassifier.hasSettled(now - 25 * hour, now))
        assertFalse("still being written", FileClassifier.hasSettled(now - 1 * hour, now))
        assertFalse("unknown date is never settled", FileClassifier.hasSettled(0, now))
    }

    @Test
    fun `cleanup log survives an encode and decode round trip`() {
        val entries = listOf(
            CleanupLogEntry(2000L, true, listOf(CleanupKind.OWN_CACHE, CleanupKind.SWEEP_DEVICE, CleanupKind.TRASH), 5_000_000L, 12),
            CleanupLogEntry(1000L, false, listOf(CleanupKind.APP_CACHES), 0L, 0),
            CleanupLogEntry(500L, true, emptyList(), 0L, 0, complete = false),
        )
        assertEquals(entries, CleanupLogCodec.decode(CleanupLogCodec.encode(entries)))
        assertEquals(emptyList<CleanupLogEntry>(), CleanupLogCodec.decode(null))
        assertEquals(emptyList<CleanupLogEntry>(), CleanupLogCodec.decode(""))
    }

    @Test
    fun `cleanup log skips malformed lines and unknown kinds`() {
        val decoded = CleanupLogCodec.decode("garbage\n10;1;OWN_CACHE,FUTURE_KIND;50;1\nx;0;TRASH;1;1")
        assertEquals(listOf(CleanupLogEntry(10L, true, listOf(CleanupKind.OWN_CACHE), 50L, 1)), decoded)
        assertFalse("explicit incomplete flag", CleanupLogCodec.decode("10;1;OWN_CACHE;50;1;0").single().complete)
    }

    @Test
    fun `cleanup log keeps the newest entries up to the limit`() {
        fun entry(time: Long) = CleanupLogEntry(time, false, listOf(CleanupKind.FILES), 1L, 1)
        val log = (1L..3L).fold(emptyList<CleanupLogEntry>()) { acc, t -> CleanupLogCodec.prepend(acc, entry(t), limit = 2) }
        assertEquals(listOf(entry(3L), entry(2L)), log)
    }

    private val utc = java.util.TimeZone.getTimeZone("UTC")
    private val hour = 60L * 60 * 1000
    private val day = 24 * hour

    @Test
    fun `first scheduled run is the next time the clock reaches the chosen time`() {
        val midnight = 1000 * day
        // 01:00, time 03:00 -> today at 03:00.
        assertEquals(midnight + 3 * hour, ScheduleTiming.firstRun(midnight + 1 * hour, 180, utc))
        // 05:00, time 03:00 -> tomorrow at 03:00.
        assertEquals(midnight + day + 3 * hour, ScheduleTiming.firstRun(midnight + 5 * hour, 180, utc))
        // Exactly 03:00 -> tomorrow, not now.
        assertEquals(midnight + day + 3 * hour, ScheduleTiming.firstRun(midnight + 3 * hour, 180, utc))
    }

    @Test
    fun `next scheduled run keeps the chosen time and skips runs already missed`() {
        val planned = 1000 * day + 3 * hour
        // Weekly run that started 5 hours late: next is still a week after the planned one, at 03:00.
        assertEquals(planned + 7 * day, ScheduleTiming.nextRun(planned, 7, 180, now = planned + 5 * hour, timeZone = utc))
        // Daily schedule, TV asleep for three days: next is the first 03:00 still ahead.
        assertEquals(planned + 4 * day, ScheduleTiming.nextRun(planned, 1, 180, now = planned + 3 * day + 2 * hour, timeZone = utc))
        // A changed time applies from the next run.
        assertEquals(1001 * day + 22 * hour + 30 * 60 * 1000, ScheduleTiming.nextRun(planned, 1, 22 * 60 + 30, now = planned + hour, timeZone = utc))
    }

    @Test
    fun `next scheduled run keeps the wall-clock time across daylight saving`() {
        val sydney = java.util.TimeZone.getTimeZone("Australia/Sydney")
        // 2026-10-03 03:00 local; clocks go forward on 2026-10-04.
        val planned = java.util.Calendar.getInstance(sydney).apply { clear(); set(2026, 9, 3, 3, 0) }.timeInMillis
        val next = ScheduleTiming.nextRun(planned, 7, 180, now = planned + hour, timeZone = sydney)
        val local = java.util.Calendar.getInstance(sydney).apply { timeInMillis = next }
        assertEquals(10, local.get(java.util.Calendar.DAY_OF_MONTH))
        assertEquals(3, local.get(java.util.Calendar.HOUR_OF_DAY))
        assertEquals(0, local.get(java.util.Calendar.MINUTE))
    }

    @Test
    fun `time picker steps by half an hour and wraps around midnight`() {
        assertEquals(210, ScheduleTiming.step(180, 1))
        assertEquals(150, ScheduleTiming.step(180, -1))
        assertEquals(23 * 60 + 30, ScheduleTiming.step(0, -1))
        assertEquals(0, ScheduleTiming.step(23 * 60 + 30, 1))
    }

    @Test
    fun `installer is redundant only when installed at same or newer version`() {
        assertTrue(FileClassifier.isInstallerRedundant(archiveVersion = 10, installedVersion = 10))
        assertTrue(FileClassifier.isInstallerRedundant(archiveVersion = 10, installedVersion = 12))
        assertFalse("newer installer is an update", FileClassifier.isInstallerRedundant(archiveVersion = 12, installedVersion = 10))
        assertFalse("not installed", FileClassifier.isInstallerRedundant(archiveVersion = 10, installedVersion = null))
        assertTrue(FileClassifier.isApk("App.APK"))
        assertFalse(FileClassifier.isApk("bundle.xapk"))
    }
}

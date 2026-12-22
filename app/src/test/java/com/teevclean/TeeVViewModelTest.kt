package com.teevclean

import android.app.Application
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TeeVViewModelTest {
    private val testDispatcher = StandardTestDispatcher()
    private val application: Application = mockk(relaxed = true)
    private val repository: TeeVRepository = mockk(relaxed = true)

    private val app = AppSummary("Player", "com.example.player", 2048, 0)
    private val file = FileSummary("movie.mkv", "Movies", 4096, 0, "content://docs/movie")

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        every { repository.getCustomFolders() } returns listOf("content://tree/a")
        every { repository.getCleanupFrequency() } returns CleanupFrequency.WEEKLY
        every { repository.getScheduleOptions() } returns ScheduleOptions(sweepFolders = true, installedApks = true)
        every { repository.getCleanupHistory() } returns CleanupHistory(1L, 10L, 1)
        every { repository.getCleanupLog() } returns emptyList()
        every { repository.getLastAutomaticRun() } returns 0L
        every { repository.getScheduleMinuteOfDay() } returns 180
        coEvery { repository.getNextScheduledRun(any()) } returns null
        every { repository.getFileFilter() } returns FileFilter()
        coEvery { repository.readStorage() } returns StorageSummary(used = 40, total = 100)
        coEvery { repository.loadApps() } returns listOf(app)
        coEvery { repository.scanLargeFiles() } returns listOf(file)
        coEvery { repository.unreachableFolders(any()) } returns emptySet()
        coEvery { repository.removableDrives() } returns emptyList()
        every { repository.readAccess() } returns AccessState()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel() = TeeVViewModel(application, repository)

    @Test
    fun `initial state comes from persisted settings`() {
        val vm = viewModel()
        assertEquals(Screen.OVERVIEW, vm.currentScreen)
        assertEquals(CleanupFrequency.WEEKLY, vm.cleanupFrequency)
        assertEquals(ScheduleOptions(sweepFolders = true, installedApks = true), vm.scheduleOptions)
        assertEquals(listOf("content://tree/a"), vm.customFolders)
    }

    @Test
    fun `refresh flags custom folders that cannot be opened`() {
        coEvery { repository.unreachableFolders(listOf("content://tree/a")) } returns setOf("content://tree/a")
        val vm = viewModel()
        vm.refreshData()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(setOf("content://tree/a"), vm.missingFolders)
    }

    @Test
    fun `refreshData loads storage apps and files`() {
        val vm = viewModel()
        vm.refreshData()
        assertTrue(vm.isRefreshing)

        testDispatcher.scheduler.advanceUntilIdle()

        assertFalse(vm.isRefreshing)
        assertEquals(StorageSummary(40, 100), vm.storageSummary)
        assertEquals(listOf(app), vm.apps)
        assertEquals(listOf(file), vm.largeFiles)
    }

    @Test
    fun `a failing source keeps the app running and the others still load`() {
        coEvery { repository.loadApps() } throws IllegalStateException("package manager died")
        val vm = viewModel()
        vm.refreshData()
        testDispatcher.scheduler.advanceUntilIdle()

        assertFalse(vm.isRefreshing)
        assertTrue(vm.apps.isEmpty())
        assertEquals(StorageSummary(40, 100), vm.storageSummary)
        assertEquals(listOf(file), vm.largeFiles)
    }

    @Test
    fun `refresh re-reads granted access`() {
        val vm = viewModel()
        every { repository.readAccess() } returns AccessState(usage = true, allFiles = true, folders = true)

        vm.refreshData()

        assertEquals(AccessState(usage = true, allFiles = true, folders = true), vm.access)
    }

    @Test
    fun `deleting files clears stale duplicate groups and reports the result`() {
        coEvery { repository.scanDuplicates() } returns listOf(DuplicateGroup(listOf(file, file.copy(uri = "content://docs/copy")), 4096))
        coEvery { repository.deleteFiles(any()) } returns CleanupResult(4096, 1)
        val vm = viewModel()
        vm.findDuplicates()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, vm.duplicateGroups.size)

        var reported: CleanupResult? = null
        vm.deleteFiles(listOf(file)) { reported = it }
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(CleanupResult(4096, 1), reported)
        assertTrue(vm.duplicateGroups.isEmpty())
    }

    @Test
    fun `manual clean-ups are logged with their kind`() {
        val group = DuplicateGroup(listOf(file, file.copy(uri = "content://docs/copy")), 4096)
        coEvery { repository.deleteDuplicateExtras(group) } returns CleanupResult(4096, 1)
        val vm = viewModel()

        vm.deleteDuplicates(group) {}
        testDispatcher.scheduler.advanceUntilIdle()

        verify { repository.recordCleanup(listOf(CleanupKind.DUPLICATES), CleanupResult(4096, 1), automatic = false) }
    }

    @Test
    fun `clean now runs the shared clean-up and logs what finished`() {
        val options = ScheduleOptions(sweepDevice = true)
        coEvery { repository.runCleanup(options, any(), any()) } answers {
            secondArg<MutableList<CleanupKind>>().addAll(listOf(CleanupKind.OWN_CACHE, CleanupKind.SWEEP_DEVICE))
            thirdArg<MutableList<CleanupResult>>().addAll(listOf(CleanupResult(100, 2), CleanupResult(900, 3)))
        }
        val vm = viewModel()

        var reported: CleanupResult? = null
        vm.cleanNow(options) { reported = it }
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(CleanupResult(1000, 5), reported)
        verify {
            repository.recordCleanup(
                listOf(CleanupKind.OWN_CACHE, CleanupKind.SWEEP_DEVICE),
                CleanupResult(1000, 5),
                automatic = false,
                complete = true,
            )
        }
    }

    @Test
    fun `clean now records the finished parts when a later part fails`() {
        coEvery { repository.runCleanup(any(), any(), any()) } answers {
            secondArg<MutableList<CleanupKind>>().add(CleanupKind.OWN_CACHE)
            thirdArg<MutableList<CleanupResult>>().add(CleanupResult(100, 2))
            throw IllegalStateException("storage went away")
        }
        val vm = viewModel()

        vm.cleanNow(ScheduleOptions(trash = true)) {}
        testDispatcher.scheduler.advanceUntilIdle()

        verify { repository.recordCleanup(listOf(CleanupKind.OWN_CACHE), CleanupResult(100, 2), automatic = false, complete = false) }
    }

    @Test
    fun `clearing the log empties it`() {
        every { repository.getCleanupLog() } returns listOf(CleanupLogEntry(1L, true, listOf(CleanupKind.TRASH), 10L, 1))
        val vm = viewModel()
        assertEquals(1, vm.cleanupLog.size)

        vm.clearCleanupLog()

        verify { repository.clearCleanupLog() }
        assertTrue(vm.cleanupLog.isEmpty())
    }

    @Test
    fun `duplicate scan is not started twice while one is running`() {
        coEvery { repository.scanDuplicates() } returns emptyList()
        val vm = viewModel()
        vm.findDuplicates()
        vm.findDuplicates()
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify(exactly = 1) { repository.scanDuplicates() }
        assertFalse(vm.isScanningDuplicates)
    }

    @Test
    fun `a duplicate scan overtaken by a deletion never shows its stale groups`() {
        coEvery { repository.scanDuplicates() } coAnswers {
            delay(1_000)
            listOf(DuplicateGroup(listOf(file, file.copy(uri = "content://docs/copy")), 4096))
        }
        coEvery { repository.deleteFiles(any()) } returns CleanupResult(4096, 1)
        val vm = viewModel()
        vm.findDuplicates()
        testDispatcher.scheduler.advanceTimeBy(500)

        vm.deleteFiles(listOf(file)) {}
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.duplicateGroups.isEmpty())
        assertFalse(vm.isScanningDuplicates)
    }

    @Test
    fun `cache clear with an unknown starting point does not count all free space as freed`() {
        every { repository.freeBytes() } returns 5_000_000_000L
        val vm = viewModel()

        vm.onSystemCachesCleared(freeBefore = 0L) {}
        testDispatcher.scheduler.advanceUntilIdle()

        verify(timeout = 5_000) {
            repository.recordCleanup(listOf(CleanupKind.APP_CACHES), CleanupResult(0, 0), automatic = false)
        }
    }

    @Test
    fun `connecting a drive shows it and drops old duplicate groups`() {
        coEvery { repository.scanDuplicates() } returns listOf(DuplicateGroup(listOf(file, file.copy(uri = "content://docs/copy")), 4096))
        val vm = viewModel()
        vm.findDuplicates()
        testDispatcher.scheduler.advanceUntilIdle()
        val drive = DriveSummary("USB Drive", "/storage/1234-ABCD", StorageSummary(used = 1, total = 2))
        coEvery { repository.removableDrives() } returns listOf(drive)

        vm.onDrivesChanged()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf(drive), vm.drives)
        assertTrue(vm.duplicateGroups.isEmpty())
    }

    @Test
    fun `deleting leftovers logs it and scans again`() {
        val folder = LeftoverFolder("RetroArch", "/storage/emulated/0/RetroArch", 100)
        coEvery { repository.scanLeftovers() } returnsMany listOf(listOf(folder), emptyList())
        coEvery { repository.deleteLeftovers(listOf(folder)) } returns CleanupResult(100, 1)
        val vm = viewModel()
        vm.findLeftovers()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf(folder), vm.leftovers)

        vm.deleteLeftovers(listOf(folder)) {}
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.leftovers.isEmpty())
        verify { repository.recordCleanup(listOf(CleanupKind.LEFTOVERS), CleanupResult(100, 1), automatic = false) }
    }

    @Test
    fun `turning the storage alert on saves it and re-reads whether it can show`() {
        every { repository.isStorageAlertOn() } returns false
        val vm = viewModel()
        assertFalse(vm.storageAlertOn)
        every { repository.readAccess() } returns AccessState(notifications = true)

        vm.setStorageAlert(true)

        verify { repository.setStorageAlert(true) }
        assertTrue(vm.storageAlertOn)
        assertTrue(vm.access.notifications)
    }

    @Test
    fun `deleting old items logs it and scans again`() {
        val items = OldItems(listOf(file), listOf("/storage/emulated/0/Empty"))
        coEvery { repository.scanOldItems() } returnsMany listOf(items, OldItems())
        coEvery { repository.deleteOldItems(items) } returns CleanupResult(4096, 2)
        val vm = viewModel()
        vm.findOldItems()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(items, vm.oldItems)

        vm.deleteOldItems(items) {}
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(OldItems(), vm.oldItems)
        verify { repository.recordCleanup(listOf(CleanupKind.OLD_ITEMS), CleanupResult(4096, 2), automatic = false) }
    }

    @Test
    fun `updating the file filter persists it and rescans`() {
        val vm = viewModel()
        val filter = FileFilter(minSize = 1024, minAgeDays = 7, showInstallers = false)

        vm.updateFileFilter(filter)
        testDispatcher.scheduler.advanceUntilIdle()

        verify { repository.setFileFilter(filter) }
        assertEquals(filter, vm.fileFilter)
        coVerify { repository.scanLargeFiles() }
    }
}

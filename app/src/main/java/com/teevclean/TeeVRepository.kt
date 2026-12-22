package com.teevclean

import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.Settings
import android.system.Os
import android.system.OsConstants
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.TimeUnit

data class StorageSummary(val used: Long, val total: Long) {
    val free: Long get() = (total - used).coerceAtLeast(0)
    val fraction: Float get() = if (total == 0L) 0f else (used.toFloat() / total).coerceIn(0f, 1f)
}

/**
 * An installed app. [lastUsed] is 0 when unknown (no usage access, or not used within the
 * usage window); [installedAt] is 0 when unknown.
 */
data class AppSummary(
    val label: String,
    val packageName: String,
    val size: Long,
    val lastUsed: Long,
    val installedAt: Long = 0L,
    /** Came with the TV. Android can clear or disable it, but not fully uninstall it. */
    val preinstalled: Boolean = false,
) {
    companion object {
        /**
         * Whether an installed app is worth showing: everything the user installed, plus
         * preinstalled apps that can be opened, such as streaming apps shipped with the TV.
         * System parts with nothing to open are left out, as there is nothing to do about them.
         */
        fun isListed(preinstalled: Boolean, launchable: Boolean, ownPackage: Boolean): Boolean =
            !ownPackage && (!preinstalled || launchable)
    }
}

/** Old screenshots and screen recordings, and folders with no files in them, for review. */
data class OldItems(val captures: List<FileSummary> = emptyList(), val emptyFolders: List<String> = emptyList())

/** A connected USB or SD drive; [path] is its root folder, e.g. `/storage/1234-ABCD`. */
data class DriveSummary(val name: String, val path: String, val storage: StorageSummary)

/** The special access TeeVClean has been granted, read together so the UI can observe it. */
data class AccessState(
    /** Usage access: last-used dates and per-app storage figures. */
    val usage: Boolean = false,
    /** All-files access (Android 11+) or the legacy read+write pair (Android 7-10). */
    val allFiles: Boolean = false,
    /** At least one folder granted through the system picker, or all-files access. */
    val folders: Boolean = false,
    /** Whether Android lets TeeVClean show notifications, which the low storage alert needs. */
    val notifications: Boolean = false,
)

/**
 * A large or old file discovered during a scan.
 *
 * [uri] is the handle used to remove the file: a `content://` document Uri for entries
 * found through the Storage Access Framework (always deletable), or a `file://` Uri for
 * entries read directly from public storage (best-effort delete).
 */
data class FileSummary(
    val name: String,
    val path: String,
    val size: Long,
    val modified: Long,
    val uri: String,
    /** An installer whose app is already installed at the same or a newer version. */
    val alreadyInstalled: Boolean = false,
)

/**
 * Outcome of a cleanup action, so the UI can report what was actually removed. [itemsFailed]
 * counts files the user chose that could not be deleted.
 */
data class CleanupResult(val freedBytes: Long, val itemsRemoved: Int, val itemsFailed: Int = 0)

/**
 * A set of files that appear to be identical. [files] is ordered newest-first; keeping the
 * first and removing the rest reclaims [reclaimableBytes].
 */
data class DuplicateGroup(val files: List<FileSummary>, val sizeEach: Long) {
    val reclaimableBytes: Long get() = sizeEach * (files.size - 1).coerceAtLeast(0)
}

/** How often the unattended background cleanup runs. [intervalDays] is null when disabled. */
enum class CleanupFrequency(val intervalDays: Long?) {
    OFF(null),
    DAILY(1),
    WEEKLY(7),
    MONTHLY(30),
}

/**
 * When scheduled clean-ups start: at a chosen time of day ([minuteOfDay], minutes after
 * midnight in [timeZone]). Calendar arithmetic keeps the time fixed across daylight-saving
 * changes. Free of Android types so it can be unit-tested.
 */
object ScheduleTiming {
    const val DEFAULT_MINUTE_OF_DAY = 3 * 60

    /** The time picker's step. */
    const val STEP_MINUTES = 30

    /** The first run: the next time the clock reaches [minuteOfDay], today or tomorrow. */
    fun firstRun(now: Long, minuteOfDay: Int, timeZone: TimeZone): Long {
        val calendar = atMinuteOfDay(now, minuteOfDay, timeZone)
        if (calendar.timeInMillis <= now) calendar.add(Calendar.DAY_OF_MONTH, 1)
        return calendar.timeInMillis
    }

    /**
     * The run after the one planned for [previousTarget]: [intervalDays] later at [minuteOfDay].
     * Runs that would already be past (the TV slept through them) are skipped, so the schedule
     * stays on its days instead of drifting by however late the last run was.
     */
    fun nextRun(previousTarget: Long, intervalDays: Int, minuteOfDay: Int, now: Long, timeZone: TimeZone): Long {
        val calendar = atMinuteOfDay(previousTarget, minuteOfDay, timeZone)
        do {
            calendar.add(Calendar.DAY_OF_MONTH, intervalDays)
        } while (calendar.timeInMillis <= now)
        return calendar.timeInMillis
    }

    /** [minuteOfDay] moved by [steps] picker steps, wrapping around midnight. */
    fun step(minuteOfDay: Int, steps: Int): Int = Math.floorMod(minuteOfDay + steps * STEP_MINUTES, 24 * 60)

    private fun atMinuteOfDay(day: Long, minuteOfDay: Int, timeZone: TimeZone): Calendar =
        Calendar.getInstance(timeZone).apply {
            timeInMillis = day
            set(Calendar.HOUR_OF_DAY, minuteOfDay / 60)
            set(Calendar.MINUTE, minuteOfDay % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
}

/** What the background cleanup does besides clearing TeeVClean's own cache, which it always does. */
data class ScheduleOptions(
    /** Application caches (cleared via system prompt on Android 11+). */
    val appCaches: Boolean = false,
    /** Temp/log sweep of the folders added in Settings. */
    val sweepFolders: Boolean = false,
    /** The same sweep across the TV's internal shared storage (needs all-files access). */
    val sweepDevice: Boolean = false,
    /**
     * The same sweep across connected USB and SD drives. Its own choice, never implied by
     * [sweepDevice]: drives are shared with other computers, whose trash folders it empties.
     */
    val sweepDrives: Boolean = false,
    /** Installers for apps already installed at the same or a newer version. */
    val installedApks: Boolean = false,
    /** Media waiting in Android's trash (Android 11+, needs all-files access). */
    val trash: Boolean = false,
)

/** A device-storage breakdown. [systemAndOtherBytes] is what used space isn't attributed to listed apps. */
data class StorageBreakdown(
    val totalBytes: Long,
    val freeBytes: Long,
    val appsBytes: Long,
    val appCacheBytes: Long,
    val appDataKnown: Boolean,
    /** Connected USB and SD drives, separate from the internal figures above. */
    val drives: List<DriveSummary> = emptyList(),
) {
    val usedBytes: Long get() = (totalBytes - freeBytes).coerceAtLeast(0)
    val systemAndOtherBytes: Long get() = (usedBytes - appsBytes).coerceAtLeast(0)
}

/** Running totals for the cleanup-history card. */
data class CleanupHistory(val lastRun: Long, val totalFreedBytes: Long, val totalItems: Int)

/** What a logged clean-up removed. Stored by name, so entries must not be renamed. */
enum class CleanupKind {
    OWN_CACHE,
    APP_CACHES,
    SWEEP_FOLDERS,
    SWEEP_DEVICE,
    SWEEP_DRIVES,
    INSTALLERS,
    TRASH,
    FILES,
    DUPLICATES,
    LEFTOVERS,
    OLD_ITEMS,
}

/**
 * One clean-up in the history log. An automatic run is one entry covering every [kinds] it
 * finished; [complete] is false when the run failed or was stopped part-way.
 */
data class CleanupLogEntry(
    val time: Long,
    val automatic: Boolean,
    val kinds: List<CleanupKind>,
    val freedBytes: Long,
    val itemsRemoved: Int,
    val complete: Boolean = true,
)

/**
 * Line-based storage format for the clean-up log, one entry per line:
 * `time;auto;KIND,KIND;freedBytes;items;complete` (a missing last field means complete). Kept free of Android types so it can be unit-tested.
 * Malformed lines and unknown kinds are skipped rather than failing the whole log.
 */
object CleanupLogCodec {
    fun encode(entries: List<CleanupLogEntry>): String = entries.joinToString("\n") { entry ->
        listOf(
            entry.time,
            if (entry.automatic) 1 else 0,
            entry.kinds.joinToString(",") { it.name },
            entry.freedBytes,
            entry.itemsRemoved,
            if (entry.complete) 1 else 0,
        ).joinToString(";")
    }

    fun decode(text: String?): List<CleanupLogEntry> =
        text.orEmpty().lines().mapNotNull { line ->
            val parts = line.split(';')
            if (parts.size != 5 && parts.size != 6) return@mapNotNull null
            val kinds = parts[2].split(',').mapNotNull { name -> CleanupKind.entries.firstOrNull { it.name == name } }
            CleanupLogEntry(
                time = parts[0].toLongOrNull() ?: return@mapNotNull null,
                automatic = parts[1] == "1",
                kinds = kinds,
                freedBytes = parts[3].toLongOrNull() ?: return@mapNotNull null,
                itemsRemoved = parts[4].toIntOrNull() ?: return@mapNotNull null,
                complete = parts.getOrNull(5) != "0",
            )
        }

    /** Adds [entry] as the newest, keeping at most [limit] entries. */
    fun prepend(entries: List<CleanupLogEntry>, entry: CleanupLogEntry, limit: Int): List<CleanupLogEntry> =
        (listOf(entry) + entries).take(limit)
}

/** Which files the Files screen lists: anything large, old, or (optionally) a leftover installer. */
data class FileFilter(
    val minSize: Long = 500L * 1024 * 1024,
    val minAgeDays: Int = 30,
    val showInstallers: Boolean = true,
) {
    /** Files last modified before this instant count as old. */
    fun ageCutoff(now: Long): Long = now - TimeUnit.DAYS.toMillis(minAgeDays.toLong())

    fun isLarge(size: Long): Boolean = size >= minSize

    /** Only a known date can be old; a provider that reports none must not look ancient. */
    fun isOld(modified: Long, now: Long): Boolean = modified > 0 && modified < ageCutoff(now)

    fun isListedInstaller(name: String?): Boolean = showInstallers && FileClassifier.isInstaller(name)

    fun matches(name: String?, size: Long, modified: Long, now: Long): Boolean =
        isLarge(size) || isOld(modified, now) || isListedInstaller(name)
}

/** Pure filename rules for cleanup, extracted so they can be unit-tested without Android. */
object FileClassifier {
    /** Junk that is always safe to remove: temp/log/thumbnail files and abandoned partial downloads. */
    fun isJunk(name: String?): Boolean {
        val lower = name?.lowercase() ?: return false
        return lower.endsWith(".tmp") || lower.endsWith(".temp") || lower.endsWith(".log") ||
            lower == ".ds_store" || lower == "thumbs.db" || lower.endsWith(".thumbnails") ||
            isPartialDownload(lower)
    }

    /** Partial downloads from browsers and downloaders; only junk once nothing is writing them. */
    fun isPartialDownload(name: String?): Boolean {
        val lower = name?.lowercase() ?: return false
        return lower.endsWith(".part") || lower.endsWith(".partial") ||
            lower.endsWith(".crdownload") || lower.endsWith(".download")
    }

    /**
     * Metadata other computers leave on shared drives: macOS AppleDouble (`._name`) companions
     * and Windows folder settings. Android never reads them.
     */
    fun isForeignMetadata(name: String?): Boolean {
        val lower = name?.lowercase() ?: return false
        return lower.startsWith("._") || lower == "desktop.ini"
    }

    /**
     * Folders that are safe to remove whole: index, trash and thumbnail caches that the OS
     * that made them rebuilds on demand (Android regenerates `.thumbnails` itself).
     */
    fun isJunkFolder(name: String?): Boolean {
        val lower = name?.lowercase() ?: return false
        return lower == ".thumbnails" || lower == ".spotlight-v100" || lower == ".trashes" ||
            lower == ".fseventsd" || lower.startsWith(".trash-")
    }

    /**
     * Unfinished torrent pieces (qBittorrent `.!qB`, uTorrent `.!ut`). Only counted once
     * untouched for [STALE_INCOMPLETE_DAYS], so a download that is still running is left alone.
     * An unknown date (0) never counts as stale.
     */
    fun isStaleIncompleteDownload(name: String?, modified: Long, now: Long): Boolean {
        val lower = name?.lowercase() ?: return false
        if (!lower.endsWith(".!qb") && !lower.endsWith(".!ut")) return false
        return modified > 0 && modified < now - TimeUnit.DAYS.toMillis(STALE_INCOMPLETE_DAYS)
    }

    /** Every file rule the temp-file sweep applies. A partial download must have settled first. */
    fun isSweepableFile(name: String?, modified: Long, now: Long): Boolean =
        (isJunk(name) && (!isPartialDownload(name) || hasSettled(modified, now))) ||
            isForeignMetadata(name) || isStaleIncompleteDownload(name, modified, now)

    /**
     * Media in Android's trash (Android 11+), stored as `.trashed-<expiry>-<name>` until Android
     * purges it after 30 days.
     */
    fun isTrashed(name: String?): Boolean = name?.lowercase()?.startsWith(".trashed-") == true

    /**
     * Untouched for at least [SETTLED_HOURS]. The device-wide sweep only removes settled files,
     * so a download or log still being written by another app is left alone. An unknown date
     * (0) never counts as settled.
     */
    fun hasSettled(modified: Long, now: Long): Boolean =
        modified > 0 && modified < now - TimeUnit.HOURS.toMillis(SETTLED_HOURS)

    /** Leftover app installers, worth reviewing for removal once the app is installed. */
    fun isInstaller(name: String?): Boolean {
        val lower = name?.lowercase() ?: return false
        return lower.endsWith(".apk") || lower.endsWith(".xapk") ||
            lower.endsWith(".apkm") || lower.endsWith(".obb")
    }

    /**
     * Whether a file found deep inside storage is worth reviewing. Being old isn't enough there:
     * apps keep countless small settings, saves and thumbnails in their folders, which would bury
     * the list and be swept up by Select All.
     */
    fun isWorthDeepReview(name: String?, size: Long): Boolean = size >= DEEP_REVIEW_MIN_BYTES || isInstaller(name)

    /** Plain APKs, the only installer format Android can read the package and version from. */
    fun isApk(name: String?): Boolean = name?.lowercase()?.endsWith(".apk") == true

    /** An installer is redundant once the installed app is at least the installer's version. */
    fun isInstallerRedundant(archiveVersion: Long, installedVersion: Long?): Boolean =
        installedVersion != null && installedVersion >= archiveVersion

    /**
     * A screenshot or screen recording, going by its name or the folder it is in, that is more
     * than [OLD_CAPTURE_DAYS] old. An unknown date (0) never counts as old.
     */
    fun isOldCapture(name: String, folder: String, modified: Long, now: Long): Boolean {
        if (name.substringAfterLast('.', "").lowercase() !in CAPTURE_TYPES) return false
        if (modified <= 0 || modified >= now - TimeUnit.DAYS.toMillis(OLD_CAPTURE_DAYS)) return false
        fun simplify(text: String) = text.lowercase().filter { it.isLetterOrDigit() }
        return simplify(folder) in CAPTURE_FOLDERS || CAPTURE_NAMES.any { simplify(name).startsWith(it) }
    }

    /** Folders Android creates at the top of storage and expects to find, even when empty. */
    fun isStandardFolder(name: String): Boolean = name.lowercase() in STANDARD_FOLDERS

    private val CAPTURE_TYPES = setOf("png", "jpg", "jpeg", "webp", "mp4", "mkv", "webm")
    private val CAPTURE_NAMES = listOf("screenshot", "screenrecord")
    private val CAPTURE_FOLDERS =
        setOf("screenshot", "screenshots", "screenrecord", "screenrecords", "screenrecorder", "screenrecording", "screenrecordings")
    private val STANDARD_FOLDERS = setOf(
        "android", "alarms", "audiobooks", "dcim", "documents", "download", "movies", "music",
        "notifications", "pictures", "podcasts", "recordings", "ringtones", "lost.dir",
    )

    const val OLD_CAPTURE_DAYS = 30L
    const val STALE_INCOMPLETE_DAYS = 7L
    const val SETTLED_HOURS = 24L
    const val DEEP_REVIEW_MIN_BYTES = 1L * 1024 * 1024
}

/**
 * One identity per physical file. The same folder can be reached as a system-picker document
 * (`content://`) and as a plain path (`file://`), and a file listed under both would look like
 * its own duplicate - deleting the "extra" would then delete the only copy.
 */
object FileIdentity {
    private const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"
    private const val DOWNLOADS = "com.android.providers.downloads.documents"
    private const val RAW_PREFIX = "raw:"

    /** Identity of a document; [primaryRoot] is the path of internal shared storage. */
    fun ofDocument(authority: String?, documentId: String, primaryRoot: String): String {
        val path = when {
            authority == EXTERNAL_STORAGE && ':' in documentId -> {
                val volume = documentId.substringBefore(':')
                val root = if (volume == "primary") primaryRoot else "/storage/$volume"
                "$root/${documentId.substringAfter(':')}"
            }
            authority == DOWNLOADS && documentId.startsWith(RAW_PREFIX) -> documentId.removePrefix(RAW_PREFIX)
            else -> return "$authority/$documentId"
        }
        return ofPath(path)
    }

    /** Shared storage ignores case, so paths are compared without it. */
    fun ofPath(path: String): String = path.trimEnd('/').lowercase()

    /** The storage volume (internal storage or one drive) that the file with this [identity] is on. */
    fun volumeOf(identity: String): String {
        val parts = identity.split('/')
        return when {
            !identity.startsWith("/storage/") -> parts.first()
            parts[2] == "emulated" -> parts.take(4).joinToString("/")
            else -> parts.take(3).joinToString("/")
        }
    }
}

/** Which parts of a file are hashed to compare content without reading all of it. */
object FingerprintRanges {
    private const val EDGE_BYTES = 1L * 1024 * 1024
    private const val MIDDLE_SAMPLES = 32
    private const val MIDDLE_SAMPLE_BYTES = 64L * 1024

    /**
     * (start, length) pairs: all of a small file, otherwise both ends plus samples spread evenly
     * between them. The ends alone are not enough: a download client reserves the full size and
     * often fetches the first and last pieces first, so a half-finished video would match the
     * finished one.
     */
    fun of(size: Long): List<Pair<Long, Long>> {
        val sampled = 2 * EDGE_BYTES + MIDDLE_SAMPLES * MIDDLE_SAMPLE_BYTES
        if (size <= sampled) return listOf(0L to size)
        val step = (size - 2 * EDGE_BYTES - MIDDLE_SAMPLE_BYTES) / (MIDDLE_SAMPLES - 1)
        return buildList {
            add(0L to EDGE_BYTES)
            repeat(MIDDLE_SAMPLES) { add(EDGE_BYTES + it * step to MIDDLE_SAMPLE_BYTES) }
            add(size - EDGE_BYTES to EDGE_BYTES)
        }
    }
}

class TeeVRepository(private val context: Context) {
    private val prefs = context.getSharedPreferences("teevclean_prefs", Context.MODE_PRIVATE)

    /** Sorted so the Settings list and every scan keep a stable order between loads. */
    fun getCustomFolders(): List<String> =
        prefs.getStringSet(KEY_CUSTOM_FOLDERS, emptySet()).orEmpty().sorted()

    fun addCustomFolder(uri: String) {
        prefs.edit { putStringSet(KEY_CUSTOM_FOLDERS, getCustomFolders().toSet() + uri) }
    }

    /** Forgets a folder and releases its persisted grant, which otherwise counts toward the system cap. */
    fun removeCustomFolder(uri: String) {
        prefs.edit { putStringSet(KEY_CUSTOM_FOLDERS, getCustomFolders().toSet() - uri) }
        try {
            context.contentResolver.releasePersistableUriPermission(
                uri.toUri(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (_: Exception) {
            // The grant was already revoked or never persisted.
        }
    }

    /**
     * The custom folders that can't be opened right now: deleted, on an unplugged drive, or
     * no longer granted. Clean-up just skips them, so Settings flags them for the user.
     */
    suspend fun unreachableFolders(folders: List<String>): Set<String> = withContext(Dispatchers.IO) {
        folders.filterNot { isFolderReachable(it) }.toSet()
    }

    private fun isFolderReachable(folder: String): Boolean = try {
        val uri = folder.toUri()
        if (uri.scheme == "file") {
            uri.path?.let { File(it) }?.let { it.isDirectory && it.canRead() } == true
        } else {
            val rootUri = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
            context.contentResolver.query(rootUri, arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)
                ?.use { it.moveToFirst() } == true
        }
    } catch (_: Exception) {
        // SecurityException once the grant is gone; IllegalArgumentException and the like when
        // the provider no longer knows the document.
        false
    }

    /**
     * True when TeeVClean can both read and delete shared storage without a per-folder grant:
     * all-files access on Android 11+, or the legacy read and write pair on Android 7-10. Android
     * 10 belongs to the legacy group because the manifest sets requestLegacyExternalStorage,
     * which keeps that version on the pre-scoped model where WRITE_EXTERNAL_STORAGE is still
     * grantable; Android 11+ ignores the flag and needs all-files access instead. Requiring the
     * write grant keeps files that could not be deleted out of every listing.
     */
    fun hasFullStorageAccess(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager()
        }
        val readGranted = ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.READ_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED
        val writeGranted = ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED
        return readGranted && writeGranted
    }

    /** Usage access, which Android grants through a special-access settings screen rather than a prompt. */
    fun hasUsageAccess(): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        // checkOpNoThrow was deprecated in API 29 for unsafeCheckOpNoThrow, then restored in API 36
        // (which deprecated unsafeCheckOpNoThrow); it behaves the same on every API level.
        val mode = appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        // MODE_DEFAULT defers to the regular permission check (used by some OEM settings screens).
        return if (mode == AppOpsManager.MODE_DEFAULT) {
            context.checkSelfPermission(android.Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED
        } else {
            mode == AppOpsManager.MODE_ALLOWED
        }
    }

    /** Every kind of access at once; cheap enough to read on each refresh. */
    fun readAccess(): AccessState {
        val allFiles = hasFullStorageAccess()
        val folders = allFiles || try {
            context.contentResolver.persistedUriPermissions.isNotEmpty()
        } catch (_: Exception) {
            false
        }
        return AccessState(
            usage = hasUsageAccess(),
            allFiles = allFiles,
            folders = folders,
            notifications = StorageAlertNotifier(context).isAllowed(),
        )
    }

    /** Total and available bytes of the data partition. */
    private fun dataPartitionSpace(): Pair<Long, Long> {
        val stat = StatFs(Environment.getDataDirectory().path)
        return stat.totalBytes to stat.availableBytes
    }

    /**
     * Connected USB and SD drives TeeVClean can clean. Android 11+ only: all-files access covers
     * them there, while older versions allow direct writes to internal storage alone. Read-only
     * drives are left out, as nothing on them could be deleted.
     */
    suspend fun removableDrives(): List<DriveSummary> = withContext(Dispatchers.IO) { connectedDrives() }

    private fun connectedDrives(): List<DriveSummary> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !hasFullStorageAccess()) return emptyList()
        val volumes = context.getSystemService(StorageManager::class.java)?.storageVolumes.orEmpty()
        return volumes.mapNotNull { volume ->
            val root = volume.directory
            if (volume.isPrimary || volume.state != Environment.MEDIA_MOUNTED || root == null || !root.canRead()) {
                return@mapNotNull null
            }
            try {
                val stat = StatFs(root.path)
                val used = (stat.totalBytes - stat.availableBytes).coerceAtLeast(0L)
                DriveSummary(volume.getDescription(context), root.path, StorageSummary(used, stat.totalBytes))
            } catch (_: IllegalArgumentException) {
                // Unplugged since it was listed.
                null
            }
        }
    }

    suspend fun readStorage(): StorageSummary = withContext(Dispatchers.IO) {
        val (total, free) = dataPartitionSpace()
        StorageSummary((total - free).coerceIn(0L, total), total)
    }

    private fun isPreinstalled(app: ApplicationInfo): Boolean = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0

    /** Packages with an entry on the TV home screen or in a regular launcher. */
    private fun launchablePackages(): Set<String> =
        listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER).flatMapTo(mutableSetOf()) { category ->
            context.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(category), 0)
                .map { it.activityInfo.packageName }
        }

    /** The apps shown in Applications and counted in Storage; see [AppSummary.isListed]. */
    private fun listedApps(): List<ApplicationInfo> {
        val launchable = launchablePackages()
        return context.packageManager.getInstalledApplications(0).filter {
            AppSummary.isListed(isPreinstalled(it), it.packageName in launchable, it.packageName == context.packageName)
        }
    }

    private fun storageStatsManager(): StorageStatsManager? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.getSystemService(StorageStatsManager::class.java)
        } else {
            null
        }

    private class PackageBytes(val total: Long, val cache: Long)

    /**
     * Real footprint of an app (installed code + data, cache included) via StorageStatsManager.
     * Null when unavailable: below API 26, or without usage access for other packages.
     */
    private fun packageBytes(statsManager: StorageStatsManager?, packageName: String): PackageBytes? {
        if (statsManager == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        return try {
            val stats = statsManager.queryStatsForPackage(StorageManager.UUID_DEFAULT, packageName, Process.myUserHandle())
            // dataBytes already includes cacheBytes, so cache is not added on top.
            PackageBytes(stats.appBytes + stats.dataBytes, stats.cacheBytes)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Breaks device storage into app usage (with its cache subtotal) and everything else.
     * App attribution needs usage access + API 26; without it [StorageBreakdown.appDataKnown] is
     * false and only total/free are meaningful.
     */
    suspend fun storageBreakdown(): StorageBreakdown = withContext(Dispatchers.IO) {
        val (total, free) = dataPartitionSpace()
        val statsManager = storageStatsManager()
            ?: return@withContext StorageBreakdown(total, free, 0L, 0L, false, connectedDrives())

        val apps = listedApps()
        val perApp = coroutineScope {
            apps.map { app -> async { packageBytes(statsManager, app.packageName) } }.awaitAll()
        }.filterNotNull()

        StorageBreakdown(
            totalBytes = total,
            freeBytes = free,
            appsBytes = perApp.sumOf { it.total },
            appCacheBytes = perApp.sumOf { it.cache },
            // Every query fails without usage access; report that instead of a misleading 0 B.
            appDataKnown = perApp.isNotEmpty() || apps.isEmpty(),
            drives = connectedDrives(),
        )
    }

    fun getCleanupHistory(): CleanupHistory = CleanupHistory(
        prefs.getLong(KEY_LAST_RUN, 0L),
        prefs.getLong(KEY_TOTAL_FREED, 0L),
        prefs.getInt(KEY_TOTAL_ITEMS, 0),
    )

    /**
     * When the schedule last ran, or 0 if never. Runs from before this was stored fall back to
     * the newest automatic entry in the log.
     */
    fun getLastAutomaticRun(): Long =
        prefs.getLong(KEY_LAST_AUTO_RUN, 0L).takeIf { it > 0 }
            ?: getCleanupLog().firstOrNull { it.automatic }?.time
            ?: 0L

    /**
     * When Android plans to start the next scheduled clean-up, or null when nothing is scheduled
     * or Android hasn't worked out a time (e.g. a run is in progress). It's an estimate: Android
     * may move it to save power, and a TV in deep standby runs it once it wakes.
     */
    suspend fun getNextScheduledRun(waitMillis: Long = 0L): Long? = withContext(Dispatchers.IO) {
        try {
            val times = WorkManager.getInstance(context)
                .getWorkInfosForUniqueWorkFlow(CLEANUP_WORK)
                .map { infos ->
                    infos.firstOrNull { it.state == WorkInfo.State.ENQUEUED }
                        ?.nextScheduleTimeMillis
                        ?.takeIf { it > 0 && it != Long.MAX_VALUE }
                }
            // Right after a schedule change WorkManager may not have stored the new run yet, so
            // a caller can wait briefly for the first known time.
            if (waitMillis > 0) {
                withTimeoutOrNull(waitMillis) { times.filterNotNull().first() }
            } else {
                times.first()
            }
        } catch (_: Exception) {
            null
        }
    }

    /** The clean-up log, newest first. */
    fun getCleanupLog(): List<CleanupLogEntry> = CleanupLogCodec.decode(prefs.getString(KEY_CLEANUP_LOG, null))

    /**
     * Empties the log. The running totals are kept. Locked so a run finishing at the same moment
     * can't write the cleared log back.
     */
    fun clearCleanupLog() = synchronized(LOG_LOCK) {
        prefs.edit { remove(KEY_CLEANUP_LOG) }
    }

    /**
     * Records one clean-up: adds it to the running totals and logs it. The cleanup functions
     * don't record themselves, so a caller running several (the scheduled job) logs them as
     * one entry. The lock is shared by every repository instance: the scheduled worker and
     * the UI each create their own, and both read-modify-write the same totals and log.
     */
    fun recordCleanup(kinds: List<CleanupKind>, result: CleanupResult, automatic: Boolean, complete: Boolean = true) = synchronized(LOG_LOCK) {
        val now = System.currentTimeMillis()
        val entry = CleanupLogEntry(now, automatic, kinds, result.freedBytes, result.itemsRemoved, complete)
        prefs.edit {
            putLong(KEY_LAST_RUN, now)
            if (automatic) putLong(KEY_LAST_AUTO_RUN, now)
            putLong(KEY_TOTAL_FREED, prefs.getLong(KEY_TOTAL_FREED, 0L) + result.freedBytes)
            putInt(KEY_TOTAL_ITEMS, prefs.getInt(KEY_TOTAL_ITEMS, 0) + result.itemsRemoved)
            putString(KEY_CLEANUP_LOG, CleanupLogCodec.encode(CleanupLogCodec.prepend(getCleanupLog(), entry, MAX_LOG_ENTRIES)))
        }
    }

    /** All of TeeVClean's own cache locations. externalCacheDir can be null when no media is mounted. */
    private fun ownCacheDirs(): List<File> =
        listOfNotNull(context.cacheDir, context.codeCacheDir, context.externalCacheDir)

    suspend fun clearOwnCache(): CleanupResult = withContext(Dispatchers.IO) {
        var freed = 0L
        var removed = 0
        ownCacheDirs().forEach { dir ->
            dir.listFiles()?.forEach { entry ->
                val entrySize = treeSize(entry)
                if (deleteTree(entry)) {
                    freed += entrySize
                    removed++
                }
            }
        }
        CleanupResult(freed, removed)
    }

    /**
     * Files directly inside the public storage roots, read directly (works where the app has
     * legacy or all-files access), plus every file in the folders granted through the Storage
     * Access Framework. [deep] adds connected USB and SD drives and, on every volume, the files
     * in all other folders that are worth reviewing.
     */
    private suspend fun scannableFiles(deep: Boolean): List<FileSummary> {
        // Every listed file is offered for deletion, so the shared-storage roots are only walked
        // when the app can really delete there: all-files access, or the legacy read+write pair.
        // With read access alone they used to be listed and their deletion silently failed.
        val publicRoots = if (hasFullStorageAccess()) {
            buildList {
                add(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))
                add(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES))
                add(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES))
                add(Environment.getExternalStorageDirectory())
                if (deep) {
                    connectedDrives().map { File(it.path) }.forEach { drive ->
                        add(File(drive, Environment.DIRECTORY_DOWNLOADS))
                        add(File(drive, Environment.DIRECTORY_MOVIES))
                        add(File(drive, Environment.DIRECTORY_PICTURES))
                        add(drive)
                    }
                }
            }
        } else {
            emptyList()
        }

        val publicFiles = publicRoots.distinct().flatMap { root ->
            root.listFiles().orEmpty().filter { it.isFile }.map { FileIdentity.ofPath(it.path) to summaryOf(it) }
        }
        val deepFiles = if (deep) {
            allVolumeFiles().filter { (_, file) -> FileClassifier.isWorthDeepReview(file.name, file.size) }
        } else {
            emptyList()
        }

        // Folders the user granted through the Storage Access Framework; entries here are deletable.
        val safFiles = grantedSafFiles().map { it.identity to it.toSummary() }

        return (publicFiles + safFiles + deepFiles).distinctBy { it.first }.map { it.second }
    }

    private fun summaryOf(file: File) =
        FileSummary(file.name, file.parent.orEmpty(), file.length(), file.lastModified(), Uri.fromFile(file).toString())

    /**
     * Every file on internal storage and connected drives with its [FileIdentity]; empty without
     * full access, since nothing found could be deleted.
     */
    private suspend fun allVolumeFiles(): List<Pair<String, FileSummary>> {
        return volumeRoots().flatMap { volumeFiles(it) }.map { FileIdentity.ofPath(it.path) to summaryOf(it) }
    }

    /** Internal storage and every connected drive; empty without full access. */
    private fun volumeRoots(): List<File> =
        if (hasFullStorageAccess()) {
            listOf(Environment.getExternalStorageDirectory()) + connectedDrives().map { File(it.path) }
        } else {
            emptyList()
        }

    /**
     * Every app Android has a record of, or null if that can't be trusted. Includes apps installed
     * only for another user of this TV, archived apps, and ones uninstalled with their data kept:
     * their folders are still wanted.
     */
    private fun knownApps(): KnownApps? {
        val pm = context.packageManager
        val apps = pm.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)
        // A list without TeeVClean itself is incomplete, and would make every app look uninstalled.
        if (apps.none { it.packageName == context.packageName }) return null
        return KnownApps(apps.map { it.packageName }, apps.map { it.loadLabel(pm).toString() })
    }

    private fun leftoverFolders(): List<Pair<File, String>> {
        val roots = volumeRoots().ifEmpty { return emptyList() }
        val known = knownApps() ?: return emptyList()
        return roots.flatMap { LeftoverRules.find(it, known) }.filterNot { (folder, _) -> isSymlink(folder) }
    }

    /** Folders left behind by uninstalled apps, largest first. Only ever removed after review. */
    suspend fun scanLeftovers(): List<LeftoverFolder> = withContext(Dispatchers.IO) {
        leftoverFolders().map { (folder, app) ->
            ensureActive()
            LeftoverFolder(app, folder.path, treeSize(folder))
        }.sortedByDescending { it.size }
    }

    /**
     * Deletes the chosen [folders] with everything in them. Each is checked again first, so one
     * whose app has been installed since the scan stays.
     */
    suspend fun deleteLeftovers(folders: List<LeftoverFolder>): CleanupResult = withContext(Dispatchers.IO) {
        val stillLeftover = leftoverFolders().mapTo(HashSet()) { (folder, _) -> folder.path }
        var freed = 0L
        var removed = 0
        for (folder in folders.filter { it.path in stillLeftover }) {
            val file = File(folder.path)
            val before = treeSize(file)
            if (deleteTree(file)) {
                removed++
                freed += before
            } else {
                // Whatever could be deleted is gone, so count it.
                freed += (before - treeSize(file)).coerceAtLeast(0L)
            }
        }
        CleanupResult(freed, removed, itemsFailed = folders.size - removed)
    }

    /** Old captures and empty folders on every volume. Only ever removed after review. */
    suspend fun scanOldItems(): OldItems = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val roots = volumeRoots()
        val captures = roots.flatMap { volumeFiles(it) }
            .filter { FileClassifier.isOldCapture(it.name, it.parentFile?.name.orEmpty(), it.lastModified(), now) }
            .map { summaryOf(it) }
            .sortedByDescending { it.size }
        val keep = getCustomFolders().mapNotNullTo(HashSet()) { folderIdentity(it) }
        OldItems(captures, roots.flatMap { emptyFolders(it, keep, now) }.map { it.path }.sorted())
    }

    /** Deletes the chosen captures and empty folders. A folder that has gained a file stays. */
    suspend fun deleteOldItems(items: OldItems): CleanupResult = withContext(Dispatchers.IO) {
        val files = deleteFiles(items.captures)
        val folders = items.emptyFolders.count { deleteEmptyFolder(File(it)) }
        CleanupResult(
            files.freedBytes,
            files.itemsRemoved + folders,
            itemsFailed = files.itemsFailed + items.emptyFolders.size - folders,
        )
    }

    private fun folderIdentity(folder: String): String? = try {
        val uri = folder.toUri()
        if (uri.scheme == "file") {
            uri.path?.let { FileIdentity.ofPath(it) }
        } else {
            FileIdentity.ofDocument(
                uri.authority,
                DocumentsContract.getTreeDocumentId(uri),
                Environment.getExternalStorageDirectory().path,
            )
        }
    } catch (_: Exception) {
        null
    }

    /**
     * Folders under [root] holding no files at any depth; for nested ones only the outermost is
     * returned. Anything uncertain counts as not empty: hidden entries, links, folders that can't
     * be read or weren't reached, ones changed in the last day, and those in [keep] (identities of
     * the user's custom folders). Android's standard folders always stay.
     */
    internal suspend fun emptyFolders(root: File, keep: Set<String>, now: Long): List<File> {
        val folders = mutableListOf<File>()
        val notEmpty = HashSet<File>()
        val queue = ArrayDeque<File>().apply { add(root) }
        var visited = 0
        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val dir = queue.removeFirst()
            val entries = if (visited < MAX_VOLUME_NODES) dir.listFiles() else null
            visited += entries?.size ?: 0
            if (entries == null || FileIdentity.ofPath(dir.path) in keep || !FileClassifier.hasSettled(dir.lastModified(), now)) {
                notEmpty += dir
            }
            for (entry in entries.orEmpty()) {
                if (!entry.isDirectory || entry.name.startsWith(".") || (dir == root && isAndroidFolder(entry)) || isSymlink(entry)) {
                    notEmpty += dir
                } else {
                    folders += entry
                    queue.add(entry)
                }
            }
        }
        notEmpty += root
        // Breadth-first order reversed visits children before their parent.
        for (folder in folders.asReversed()) {
            if (folder.parentFile == root && FileClassifier.isStandardFolder(folder.name)) notEmpty += folder
            if (folder in notEmpty) folder.parentFile?.let { notEmpty += it }
        }
        return folders.filter { folder -> folder !in notEmpty && folder.parentFile?.let { it in notEmpty } == true }
    }

    /** Deletes [folder] and the empty folders in it. Never deletes a file: one in the way stops it. */
    internal fun deleteEmptyFolder(folder: File): Boolean {
        val entries = folder.listFiles() ?: return false
        if (entries.any { !it.isDirectory || isSymlink(it) }) return false
        return entries.all { deleteEmptyFolder(it) } && folder.delete()
    }

    /**
     * Files anywhere under a volume's [root], nearest first. Left out are `Android/` (other apps'
     * private folders), hidden folders (app state, thumbnails and trash, which the sweep handles)
     * and linked folders. Stops after [MAX_VOLUME_NODES] entries, and as soon as the scan is
     * cancelled, because every return to the app starts a new one.
     */
    internal suspend fun volumeFiles(root: File): List<File> {
        val files = mutableListOf<File>()
        val queue = ArrayDeque<File>().apply { add(root) }
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_VOLUME_NODES) {
            currentCoroutineContext().ensureActive()
            val dir = queue.removeFirst()
            for (entry in dir.listFiles().orEmpty()) {
                if (++visited > MAX_VOLUME_NODES) break
                when {
                    !entry.isDirectory -> files.add(entry)
                    entry.name.startsWith(".") || (dir == root && isAndroidFolder(entry)) || isSymlink(entry) -> Unit
                    else -> queue.add(entry)
                }
            }
        }
        return files
    }

    suspend fun scanLargeFiles(): List<FileSummary> = withContext(Dispatchers.IO) {
        val filter = getFileFilter()
        val now = System.currentTimeMillis()

        scannableFiles(deep = true)
            .mapNotNull { file ->
                // APKs are checked against installed apps even when the filter wouldn't list them,
                // so a redundant installer always shows up under "Already installed".
                val checked = if (FileClassifier.isApk(file.name)) {
                    file.copy(alreadyInstalled = isInstalledApk(file, cached = true))
                } else {
                    file
                }
                checked.takeIf { it.alreadyInstalled || filter.matches(it.name, it.size, it.modified, now) }
            }
            .sortedByDescending { it.size }
    }

    /** Package and version read from an APK. */
    private class ArchiveInfo(val packageName: String, val versionCode: Long)

    /**
     * APK contents by uri, size and date, for the Files listing only. Parsing an APK is slow and
     * every refresh checks every installer, so an unchanged file is only parsed once; null records
     * "not a readable APK". Files without a known date are never cached, since nothing would show
     * that they changed.
     */
    private val archiveCache = HashMap<String, ArchiveInfo?>()

    /**
     * True when the APK [file] belongs to an app that is already installed at the same or a
     * newer version. The installed version is looked up fresh each time, so installing or
     * removing the app is picked up straight away. Any failure means "not known to be installed".
     *
     * [cached] allows answers from [archiveCache]. Deleting must never act on a stale answer (a
     * provider can replace a document while keeping its uri, size and date), so callers that
     * delete pass false and the APK is read again.
     */
    private fun isInstalledApk(file: FileSummary, cached: Boolean): Boolean {
        val key = "${file.uri}|${file.size}|${file.modified}"
        val archive = when {
            !cached || file.modified <= 0 -> readArchive(file.uri)
            else -> synchronized(archiveCache) {
                if (archiveCache.containsKey(key)) {
                    archiveCache[key]
                } else {
                    if (archiveCache.size >= MAX_ARCHIVE_CACHE) archiveCache.clear()
                    readArchive(file.uri).also { archiveCache[key] = it }
                }
            }
        } ?: return false
        val installed = try {
            PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(archive.packageName, 0))
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
        return FileClassifier.isInstallerRedundant(archive.versionCode, installed)
    }

    /**
     * Reads an APK's package and version. SAF documents have no file path, so they are read
     * through their descriptor's /proc path.
     */
    private fun readArchive(uriString: String): ArchiveInfo? = try {
        val uri = uriString.toUri()
        when (uri.scheme) {
            "file" -> uri.path?.let { archiveAt(it) }
            "content" -> context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                archiveAt("/proc/self/fd/${pfd.fd}")
            }
            else -> null
        }
    } catch (_: Exception) {
        null
    }

    private fun archiveAt(path: String): ArchiveInfo? =
        context.packageManager.getPackageArchiveInfo(path, 0)?.let {
            ArchiveInfo(it.packageName, PackageInfoCompat.getLongVersionCode(it))
        }

    /** A document found while walking a granted SAF tree. */
    private class SafEntry(
        val uri: Uri,
        val documentId: String,
        val parentId: String,
        val name: String,
        val parentName: String,
        val mimeType: String?,
        val size: Long,
        val modified: Long,
        /** Same file reached through overlapping folders, or as both document and path, shares this. */
        val identity: String,
    ) {
        val isDirectory: Boolean get() = mimeType == Document.MIME_TYPE_DIR
        val isFile: Boolean get() = !isDirectory && !mimeType.isNullOrEmpty()

        fun toSummary() = FileSummary(name, parentName, size, modified, uri.toString())
    }

    /**
     * Bounded breadth-first walk over a granted SAF tree. Each directory is listed with one
     * DocumentsContract query returning name, type, size and date together, instead of the
     * several IPC round-trips per file that DocumentFile needs. [MAX_SCAN_NODES] keeps a
     * pathological tree from stalling the scan; [completeDirs], when given, receives the ids of
     * directories whose children were all listed.
     */
    private fun walkSafTree(treeUriString: String, completeDirs: MutableSet<String>? = null): List<SafEntry> {
        val treeUri = treeUriString.toUri()
        // Folders added with the built-in browser are plain paths rather than SAF trees, so they
        // are only walked while direct access covers deletion too.
        if (treeUri.scheme == "file") {
            return if (hasFullStorageAccess()) walkFileTree(treeUri, completeDirs) else emptyList()
        }
        val rootId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Exception) {
            return emptyList()
        }

        val resolver = context.contentResolver
        val primaryRoot = Environment.getExternalStorageDirectory().path
        val entries = mutableListOf<SafEntry>()
        val queue = ArrayDeque<Pair<String, String>>()
        queue.add(rootId to documentName(treeUri, rootId).orEmpty())
        while (queue.isNotEmpty() && entries.size < MAX_SCAN_NODES) {
            val (dirId, dirName) = queue.removeFirst()
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirId)
            val listedAll = try {
                resolver.query(childrenUri, SAF_PROJECTION, null, null, null)?.use { cursor ->
                    var complete = true
                    while (cursor.moveToNext()) {
                        if (entries.size >= MAX_SCAN_NODES) {
                            complete = false
                            break
                        }
                        val id = cursor.getString(0) ?: continue
                        val entry = SafEntry(
                            uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id),
                            documentId = id,
                            parentId = dirId,
                            name = cursor.getString(1) ?: "unknown",
                            parentName = dirName,
                            mimeType = cursor.getString(2),
                            size = if (cursor.isNull(3)) 0L else cursor.getLong(3),
                            modified = if (cursor.isNull(4)) 0L else cursor.getLong(4),
                            identity = FileIdentity.ofDocument(treeUri.authority, id, primaryRoot),
                        )
                        entries.add(entry)
                        if (entry.isDirectory) queue.add(id to entry.name)
                    }
                    complete
                } ?: false
            } catch (_: Exception) {
                false
            }
            if (listedAll) completeDirs?.add(dirId)
        }
        return entries
    }

    /**
     * The same walk for a folder picked with TeeVClean's own folder browser, stored as a
     * `file://` Uri (TVs without the system folder picker). Read directly through all-files
     * access; entries use the absolute path as their id.
     */
    private fun walkFileTree(folderUri: Uri, completeDirs: MutableSet<String>?): List<SafEntry> {
        val root = folderUri.path?.let { File(it) } ?: return emptyList()
        val entries = mutableListOf<SafEntry>()
        val queue = ArrayDeque<File>().apply { add(root) }
        while (queue.isNotEmpty() && entries.size < MAX_SCAN_NODES) {
            val dir = queue.removeFirst()
            val children = dir.listFiles() ?: continue
            var listedAll = true
            for (child in children) {
                if (entries.size >= MAX_SCAN_NODES) {
                    listedAll = false
                    break
                }
                val isDir = child.isDirectory
                // Other apps' folders on a whole drive or internal storage: they look empty but are in use.
                if (isDir && dir == root && isStorageRoot(root) && isAndroidFolder(child)) continue
                // A linked folder can lead outside the chosen one (or loop), so it is left out.
                if (isDir && isSymlink(child)) continue
                entries.add(
                    SafEntry(
                        uri = Uri.fromFile(child),
                        documentId = child.path,
                        parentId = dir.path,
                        name = child.name,
                        parentName = dir.name,
                        mimeType = if (isDir) Document.MIME_TYPE_DIR else FILE_MIME_TYPE,
                        size = if (isDir) 0L else child.length(),
                        modified = child.lastModified(),
                        identity = FileIdentity.ofPath(child.path),
                    ),
                )
                if (isDir) queue.add(child)
            }
            if (listedAll) completeDirs?.add(dir.path)
        }
        return entries
    }

    /**
     * Deletes a walked entry. SAF deletes a folder with everything in it; for a `file://` entry
     * [recursive] decides that, so removing a folder believed empty fails safely if it isn't.
     */
    private fun deleteEntry(entry: SafEntry, recursive: Boolean): Boolean {
        if (entry.uri.scheme != "file") return deleteDocument(entry.uri)
        return try {
            val file = File(entry.documentId)
            if (recursive) deleteTree(file) else file.delete()
        } catch (_: Exception) {
            false
        }
    }

    private fun documentName(treeUri: Uri, documentId: String): String? = try {
        context.contentResolver.query(
            DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId),
            arrayOf(Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (_: Exception) {
        null
    }

    /**
     * Every file in the granted folders, each listed once even when the user added both a
     * folder and one of its sub-folders. Without that, the same file would show up twice and
     * be offered as its own "duplicate".
     */
    private fun grantedSafFiles(): List<SafEntry> =
        getCustomFolders()
            .flatMap { walkSafTree(it) }
            .filter { it.isFile }
            .distinctBy { it.identity }

    private fun deleteDocument(uri: Uri): Boolean = try {
        DocumentsContract.deleteDocument(context.contentResolver, uri)
    } catch (_: Exception) {
        false
    }

    /** Deletes a single scanned file by its handle. Content Uris use SAF; file Uris use direct IO. */
    private fun deleteFile(uriString: String): Boolean {
        val uri = try {
            uriString.toUri()
        } catch (_: Exception) {
            return false
        }
        return when (uri.scheme) {
            "content" -> deleteDocument(uri)
            "file" -> try {
                uri.path?.let { File(it).delete() } == true
            } catch (_: Exception) {
                false
            }
            else -> false
        }
    }

    /** Deletes several scanned files, reporting how much was freed. Sizes are captured before deletion. */
    suspend fun deleteFiles(files: List<FileSummary>): CleanupResult = withContext(Dispatchers.IO) {
        var freed = 0L
        var removed = 0
        for (file in files) {
            if (deleteFile(file.uri)) {
                freed += file.size
                removed++
            }
        }
        CleanupResult(freed, removed, itemsFailed = files.size - removed)
    }

    private val duplicateDeletionMutex = Mutex()

    /**
     * Sampling only identifies candidates. Before each confirmed removal, read the kept file
     * and the extra in full, check that neither changed and that both handles still refer to
     * the inspected files. Never delete on uncertainty and never batch pre-verified deletions.
     */
    suspend fun deleteDuplicateExtras(group: DuplicateGroup): CleanupResult = withContext(Dispatchers.IO) {
        duplicateDeletionMutex.withLock {
            val extras = group.files.drop(1)
            val kept = group.files.firstOrNull()
                ?: return@withLock CleanupResult(0, 0, itemsFailed = extras.size)
            var freed = 0L
            var removed = 0
            for (extra in extras) {
                currentCoroutineContext().ensureActive()
                if (kept.size == group.sizeEach && extra.size == group.sizeEach &&
                    verifyAndDeleteExtra(kept, extra)
                ) {
                    freed += extra.size
                    removed++
                }
            }
            CleanupResult(freed, removed, itemsFailed = extras.size - removed)
        }
    }

    private data class DuplicateFileStamp(
        val device: Long,
        val inode: Long,
        val size: Long,
        val modifiedSeconds: Long,
        val modifiedNanos: Long,
        val changedSeconds: Long,
        val changedNanos: Long,
    ) {
        fun sameFile(other: DuplicateFileStamp): Boolean = device == other.device && inode == other.inode
    }

    private fun duplicateFileStamp(fd: FileDescriptor): DuplicateFileStamp? {
        val stat = Os.fstat(fd)
        if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink == 0L || stat.st_ino == 0L) return null
        return DuplicateFileStamp(
            stat.st_dev, stat.st_ino, stat.st_size,
            stat.st_mtime, if (Build.VERSION.SDK_INT >= 27) stat.st_mtim.tv_nsec else 0L,
            stat.st_ctime, if (Build.VERSION.SDK_INT >= 27) stat.st_ctim.tv_nsec else 0L,
        )
    }

    private fun openDuplicate(file: FileSummary): ParcelFileDescriptor? =
        context.contentResolver.openFileDescriptor(file.uri.toUri(), "r")

    private fun currentDuplicateStamp(file: FileSummary): DuplicateFileStamp? =
        openDuplicate(file)?.use { duplicateFileStamp(it.fileDescriptor) }

    private suspend fun verifyAndDeleteExtra(kept: FileSummary, extra: FileSummary): Boolean {
        if (kept.uri == extra.uri || kept.size != extra.size) return false
        val coroutine = currentCoroutineContext()
        return try {
            val keptDescriptor = openDuplicate(kept) ?: return false
            ParcelFileDescriptor.AutoCloseInputStream(keptDescriptor).use { keptStream ->
                val extraDescriptor = openDuplicate(extra) ?: return false
                ParcelFileDescriptor.AutoCloseInputStream(extraDescriptor).use { extraStream ->
                    val keptBefore = duplicateFileStamp(keptStream.fd) ?: return false
                    val extraBefore = duplicateFileStamp(extraStream.fd) ?: return false
                    if (keptBefore.sameFile(extraBefore) || keptBefore.size != kept.size ||
                        extraBefore.size != extra.size
                    ) return false
                    val equal = DuplicateContent.equal(keptStream.channel, extraStream.channel, kept.size) {
                        coroutine.ensureActive()
                    }
                    if (!equal) return false
                    // Reopen both URIs to detect replacement, unlink or a stale provider handle.
                    // Check the original descriptors again as well; metadata is best effort
                    // (there is no atomic compare-and-delete operation in SAF).
                    if (currentDuplicateStamp(kept) != keptBefore ||
                        currentDuplicateStamp(extra) != extraBefore ||
                        duplicateFileStamp(keptStream.fd) != keptBefore ||
                        duplicateFileStamp(extraStream.fd) != extraBefore
                    ) return false
                    coroutine.ensureActive()
                    deleteFile(extra.uri)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Finds groups of files that look identical, in the folders the user granted and, with full
     * access, everywhere on internal storage and connected drives. Copies only count within one
     * volume, so a backup kept on a drive is never offered as an extra of the original.
     * Files are grouped by exact size and then by a content fingerprint (see [fileFingerprint]).
     * Deletion is always user-confirmed.
     */
    suspend fun scanDuplicates(): List<DuplicateGroup> = withContext(Dispatchers.IO) {
        val candidates = (grantedSafFiles().map { it.identity to it.toSummary() } + allVolumeFiles())
            .distinctBy { it.first }
            .filter { (_, file) -> file.size >= MIN_DUPLICATE_BYTES }
        val sameSize = candidates
            .groupBy { (identity, file) -> FileIdentity.volumeOf(identity) to file.size }
            .values
            .filter { it.size > 1 }
            .flatten()

        val fingerprintGate = Semaphore(FINGERPRINT_CONCURRENCY)
        val fingerprinted = coroutineScope {
            sameSize.map { (identity, file) ->
                async {
                    fingerprintGate.withPermit {
                        fileFingerprint(file)?.let { Triple(FileIdentity.volumeOf(identity), file.size, it) to file }
                    }
                }
            }.awaitAll()
        }

        fingerprinted
            .filterNotNull()
            .groupBy({ it.first }, { it.second })
            .values
            .filter { it.size > 1 }
            .map { group -> DuplicateGroup(group.sortedByDescending { it.modified }, group.first().size) }
            .sortedByDescending { it.reclaimableBytes }
    }

    /**
     * SHA-256 over the parts of a file picked by [FingerprintRanges] (the whole file when it is
     * small). Sampling, on top of the exact size match, keeps hashing fast on large videos.
     * Returns null when the file can't be read as reported, which excludes it from duplicate
     * detection rather than risk a false match.
     */
    private fun fileFingerprint(file: FileSummary): String? = try {
        context.contentResolver.openFileDescriptor(file.uri.toUri(), "r")?.let { pfd ->
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { stream ->
                val channel = stream.channel
                val size = channel.size()
                if (size != file.size) return@use null
                val digest = MessageDigest.getInstance("SHA-256")
                for ((start, length) in FingerprintRanges.of(size)) {
                    if (!digestRange(channel, start, length, digest)) return@use null
                }
                digest.digest().joinToString("") { "%02x".format(it) }
            }
        }
    } catch (_: Exception) {
        null
    }

    /** Feeds [length] bytes from [start] into [digest]; false if the file ended early. */
    private fun digestRange(channel: FileChannel, start: Long, length: Long, digest: MessageDigest): Boolean {
        val buffer = ByteBuffer.allocate(64 * 1024)
        val end = start + length
        var position = start
        while (position < end) {
            buffer.clear()
            buffer.limit(minOf(buffer.capacity().toLong(), end - position).toInt())
            val read = channel.read(buffer, position)
            if (read <= 0) return false
            buffer.flip()
            digest.update(buffer)
            position += read
        }
        return true
    }

    /**
     * Removes obvious junk from granted SAF folders: temp/log/thumbnail files, other computers'
     * drive metadata (whole folders such as `.Trashes` included), stale torrent pieces, and
     * folders left empty.
     */
    suspend fun sweepJunk(): CleanupResult = withContext(Dispatchers.IO) {
        var freed = 0L
        var removed = 0
        val now = System.currentTimeMillis()
        getCustomFolders().forEach { treeUriString ->
            val completeDirs = mutableSetOf<String>()
            val entries = walkSafTree(treeUriString, completeDirs)
            val byId = entries.associateBy { it.documentId }
            // Children left in each folder, so a folder emptied by this sweep is removed as well.
            val remaining = entries.groupingBy { it.parentId }.eachCount().toMutableMap()

            // Bytes under each folder, summed children-first (reversed breadth-first order).
            val subtreeBytes = HashMap<String, Long>()
            for (entry in entries.asReversed()) {
                val own = if (entry.isFile) entry.size else subtreeBytes[entry.documentId] ?: 0L
                subtreeBytes[entry.parentId] = (subtreeBytes[entry.parentId] ?: 0L) + own
            }

            // Junk folders go first, top-down, each in one delete with everything inside it.
            val deletedDirs = mutableSetOf<String>()
            fun insideDeleted(entry: SafEntry): Boolean {
                var id: String? = entry.parentId
                while (id != null) {
                    if (id in deletedDirs) return true
                    id = byId[id]?.parentId
                }
                return false
            }
            for (entry in entries) {
                if (!entry.isDirectory || !FileClassifier.isJunkFolder(entry.name) || insideDeleted(entry)) continue
                if (deleteEntry(entry, recursive = true)) {
                    deletedDirs += entry.documentId
                    freed += subtreeBytes[entry.documentId] ?: 0L
                    removed++
                    remaining[entry.parentId] = (remaining[entry.parentId] ?: 1) - 1
                }
            }

            // The walk is breadth-first, so reversed it is deepest-first: children before their folder.
            for (entry in entries.asReversed()) {
                if (entry.documentId in deletedDirs || insideDeleted(entry)) continue
                val deleted = when {
                    entry.isFile && FileClassifier.isSweepableFile(entry.name, entry.modified, now) ->
                        deleteEntry(entry, recursive = false).also { if (it) freed += entry.size }
                    entry.isDirectory && entry.documentId in completeDirs && (remaining[entry.documentId] ?: 0) == 0 ->
                        deleteEntry(entry, recursive = false)
                    else -> false
                }
                if (deleted) {
                    removed++
                    remaining[entry.parentId] = (remaining[entry.parentId] ?: 1) - 1
                }
            }
        }
        CleanupResult(freed, removed)
    }

    private fun isAndroidFolder(file: File): Boolean = file.name.equals("Android", ignoreCase = true)

    /** Whether [file] is the top of internal storage or of a USB or SD drive (`/storage/<id>`). */
    private fun isStorageRoot(file: File): Boolean =
        file == Environment.getExternalStorageDirectory() || file.parent == "/storage"

    /**
     * Walks internal shared storage directly (needs all-files access) and removes the sweep's junk
     * ([sweep]) and media waiting in Android's trash ([trash]). `Android/` (other apps' private
     * folders) is skipped, junk files touched in the last day are left alone so a running
     * download survives, and no folder is removed for being empty: apps expect their folders on
     * shared storage.
     */
    suspend fun cleanDeviceStorage(sweep: Boolean, trash: Boolean): CleanupResult = withContext(Dispatchers.IO) {
        if (!hasFullStorageAccess() || (!sweep && !trash)) return@withContext CleanupResult(0, 0)
        cleanVolume(Environment.getExternalStorageDirectory(), sweep, trash)
    }

    /**
     * The same clean-up on every connected USB and SD drive, or null when none is connected.
     */
    suspend fun cleanDrives(trash: Boolean): CleanupResult? = withContext(Dispatchers.IO) {
        val results = connectedDrives().map { cleanVolume(File(it.path), sweep = true, trash = trash) }
        if (results.isEmpty()) null else CleanupResult(results.sumOf { it.freedBytes }, results.sumOf { it.itemsRemoved })
    }

    /** Cleans one storage volume from its [root] down; see [cleanDeviceStorage] for the rules. */
    internal fun cleanVolume(root: File, sweep: Boolean, trash: Boolean): CleanupResult {
        val rootPath = try {
            root.canonicalPath
        } catch (_: Exception) {
            return CleanupResult(0, 0)
        }
        val now = System.currentTimeMillis()
        var freed = 0L
        var removed = 0
        var visited = 0
        val seenDirs = mutableSetOf<String>()
        val stack = ArrayDeque<File>().apply { add(root) }
        while (stack.isNotEmpty() && visited < MAX_DEVICE_NODES) {
            val dir = stack.removeLast()
            // Canonical paths keep symlinks from looping or leading outside the volume.
            val dirPath = try {
                dir.canonicalPath
            } catch (_: Exception) {
                continue
            }
            val insideRoot = dirPath == rootPath || dirPath.startsWith("$rootPath/")
            if (!insideRoot || !seenDirs.add(dirPath)) continue
            for (entry in dir.listFiles().orEmpty()) {
                if (++visited >= MAX_DEVICE_NODES) break
                if (entry.isDirectory) {
                    when {
                        dir == root && isAndroidFolder(entry) -> Unit
                        sweep && FileClassifier.isJunkFolder(entry.name) -> {
                            val size = treeSize(entry)
                            if (deleteTree(entry)) {
                                freed += size
                                removed++
                            }
                        }
                        else -> stack.add(entry)
                    }
                } else {
                    val modified = entry.lastModified()
                    val remove = (trash && FileClassifier.isTrashed(entry.name)) ||
                        (sweep && FileClassifier.isSweepableFile(entry.name, modified, now) && FileClassifier.hasSettled(modified, now))
                    if (remove) {
                        val size = entry.length()
                        if (entry.delete()) {
                            freed += size
                            removed++
                        }
                    }
                }
            }
        }
        return CleanupResult(freed, removed)
    }

    /**
     * Deletes APK installers whose app is already installed at the same or a newer version,
     * from the granted folders and the top of internal storage, Downloads, Movies and Pictures.
     * Installers deeper down or on USB and SD drives are often kept on purpose, so they are only
     * offered for review in Files.
     */
    suspend fun removeInstalledApks(): CleanupResult = withContext(Dispatchers.IO) {
        val redundant = scannableFiles(deep = false).filter { FileClassifier.isApk(it.name) && isInstalledApk(it, cached = false) }
        deleteFiles(redundant)
    }

    /**
     * The unattended clean-up shared by the schedule and Overview's Review Clean-up: TeeVClean's
     * own cache always, plus the chosen [options]. Each part is added to [kinds] and [results]
     * as soon as it finishes, so a caller can still record what was done if a later part fails.
     */
    suspend fun runCleanup(options: ScheduleOptions, kinds: MutableList<CleanupKind>, results: MutableList<CleanupResult>) {
        results += clearOwnCache()
        kinds += CleanupKind.OWN_CACHE
        if (options.sweepFolders) {
            results += sweepJunk()
            kinds += CleanupKind.SWEEP_FOLDERS
        }
        if (options.sweepDevice || options.trash) {
            results += cleanDeviceStorage(sweep = options.sweepDevice, trash = options.trash)
            if (options.sweepDevice) kinds += CleanupKind.SWEEP_DEVICE
            if (options.trash) kinds += CleanupKind.TRASH
        }
        if (options.sweepDrives) {
            // Only logged when a drive was there to clean.
            cleanDrives(trash = options.trash)?.let {
                results += it
                kinds += CleanupKind.SWEEP_DRIVES
            }
        }
        if (options.installedApks) {
            results += removeInstalledApks()
            kinds += CleanupKind.INSTALLERS
        }
    }

    /** Free bytes on the data partition right now; used to measure what a system cleanup freed. */
    fun freeBytes(): Long = dataPartitionSpace().second

    /** Opens the system "free up space" storage manager so the user can act device-wide. */
    fun openStorageManager() {
        val primary = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            Intent(StorageManager.ACTION_MANAGE_STORAGE)
        } else {
            Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
        }
        if (!startActivitySafely(primary)) {
            startActivitySafely(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS))
        }
    }

    /** Most recent use of each package over the last [LAST_USED_WINDOW_DAYS]; empty without usage access. */
    private fun readLastUsedByPackage(): Map<String, Long> {
        val usage = context.getSystemService(UsageStatsManager::class.java) ?: return emptyMap()
        val now = System.currentTimeMillis()
        return try {
            // Aggregation merges the per-interval buckets and keeps the latest lastTimeUsed per package.
            usage.queryAndAggregateUsageStats(now - TimeUnit.DAYS.toMillis(LAST_USED_WINDOW_DAYS), now)
                .mapValues { it.value.lastTimeUsed }
        } catch (_: SecurityException) {
            emptyMap()
        }
    }

    suspend fun loadApps(): List<AppSummary> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val lastUsed = readLastUsedByPackage()
        val statsManager = storageStatsManager()

        coroutineScope {
            listedApps().map { app ->
                async {
                    // Fall back to the APK size when the full footprint is unavailable.
                    val size = packageBytes(statsManager, app.packageName)?.total
                        ?: app.sourceDir?.let { File(it).length() }
                        ?: 0L
                    val installedAt = try {
                        pm.getPackageInfo(app.packageName, 0).firstInstallTime
                    } catch (_: PackageManager.NameNotFoundException) {
                        0L
                    }
                    AppSummary(
                        app.loadLabel(pm).toString(),
                        app.packageName,
                        size,
                        lastUsed[app.packageName] ?: 0L,
                        installedAt,
                        isPreinstalled(app),
                    )
                }
            }.awaitAll()
        }.sortedByDescending { it.size }
    }

    fun getCleanupFrequency(): CleanupFrequency =
        runCatching {
            CleanupFrequency.valueOf(prefs.getString(KEY_FREQUENCY, null) ?: CleanupFrequency.OFF.name)
        }.getOrDefault(CleanupFrequency.OFF)

    fun getScheduleOptions(): ScheduleOptions = ScheduleOptions(
        sweepFolders = prefs.getBoolean(KEY_INCLUDE_SWEEP, false),
        sweepDevice = prefs.getBoolean(KEY_INCLUDE_DEVICE_SWEEP, false),
        sweepDrives = prefs.getBoolean(KEY_INCLUDE_DRIVE_SWEEP, false),
        installedApks = prefs.getBoolean(KEY_INCLUDE_INSTALLED_APKS, false),
        trash = prefs.getBoolean(KEY_INCLUDE_TRASH, false),
    )

    /** Time of day scheduled clean-ups start, in minutes after midnight. */
    fun getScheduleMinuteOfDay(): Int = prefs.getInt(KEY_SCHEDULE_MINUTE_OF_DAY, ScheduleTiming.DEFAULT_MINUTE_OF_DAY)

    /**
     * Configures the recurring background cleanup. Only unattended-safe actions are ever
     * scheduled: the app's own cache always, plus the opted-in [options] - junk and trash that
     * nothing needs, and installers for apps that are already installed. Other apps' caches and
     * the user's own files are never automated because they need explicit interaction.
     *
     * The first run is set for the next time the clock reaches [minuteOfDay]; each finished run
     * sets the next one ([scheduleNextRun]), so the time doesn't drift.
     */
    fun setCleanupSchedule(frequency: CleanupFrequency, options: ScheduleOptions, minuteOfDay: Int) {
        prefs.edit {
            putString(KEY_FREQUENCY, frequency.name)
            putBoolean(KEY_INCLUDE_SWEEP, options.sweepFolders)
            putBoolean(KEY_INCLUDE_DEVICE_SWEEP, options.sweepDevice)
            putBoolean(KEY_INCLUDE_DRIVE_SWEEP, options.sweepDrives)
            putBoolean(KEY_INCLUDE_INSTALLED_APKS, options.installedApks)
            putBoolean(KEY_INCLUDE_TRASH, options.trash)
            putInt(KEY_SCHEDULE_MINUTE_OF_DAY, minuteOfDay)
        }
        if (frequency.intervalDays == null) {
            prefs.edit { remove(KEY_NEXT_TARGET) }
            WorkManager.getInstance(context).cancelUniqueWork(CLEANUP_WORK)
        } else {
            enqueueSchedule(ScheduleTiming.firstRun(System.currentTimeMillis(), minuteOfDay, TimeZone.getDefault()))
        }
    }

    /**
     * Called by a scheduled run once it has finished: sets the next run to the chosen time,
     * one interval after the run that was planned. Does nothing if the schedule was switched
     * off meanwhile.
     */
    fun scheduleNextRun() {
        val intervalDays = getCleanupFrequency().intervalDays ?: return
        val now = System.currentTimeMillis()
        val planned = prefs.getLong(KEY_NEXT_TARGET, 0L).takeIf { it > 0 } ?: now
        enqueueSchedule(
            ScheduleTiming.nextRun(planned, intervalDays.toInt(), getScheduleMinuteOfDay(), now, TimeZone.getDefault()),
        )
    }

    /**
     * Schedules set before the time option existed have no planned run; line them up with the
     * (default) time once. Cheap to call on every start.
     */
    fun alignLegacySchedule() {
        if (getCleanupFrequency() != CleanupFrequency.OFF && prefs.getLong(KEY_NEXT_TARGET, 0L) == 0L) {
            setCleanupSchedule(getCleanupFrequency(), getScheduleOptions(), getScheduleMinuteOfDay())
        }
    }

    /**
     * (Re)schedules the periodic clean-up with its next run at [target]. UPDATE keeps a run that
     * is in progress going; the override then applies to the following run.
     */
    private fun enqueueSchedule(target: Long) {
        val intervalDays = getCleanupFrequency().intervalDays ?: return
        val options = getScheduleOptions()
        prefs.edit { putLong(KEY_NEXT_TARGET, target) }
        val request = PeriodicWorkRequestBuilder<CleanupWorker>(intervalDays, TimeUnit.DAYS)
            .setNextScheduleTimeOverride(target)
            .setInputData(
                workDataOf(
                    INCLUDE_SWEEP to options.sweepFolders,
                    INCLUDE_DEVICE_SWEEP to options.sweepDevice,
                    INCLUDE_DRIVE_SWEEP to options.sweepDrives,
                    INCLUDE_INSTALLED_APKS to options.installedApks,
                    INCLUDE_TRASH to options.trash,
                ),
            )
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(CLEANUP_WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    fun isStorageAlertOn(): Boolean = prefs.getBoolean(KEY_STORAGE_ALERT, false)

    /** Turns the low storage alert on or off. The first check runs right away. */
    fun setStorageAlert(on: Boolean) {
        prefs.edit {
            putBoolean(KEY_STORAGE_ALERT, on)
            remove(KEY_STORAGE_ALERT_SHOWN)
        }
        val workManager = WorkManager.getInstance(context)
        if (on) {
            workManager.enqueueUniquePeriodicWork(
                STORAGE_ALERT_WORK,
                ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE,
                PeriodicWorkRequestBuilder<StorageAlertWorker>(STORAGE_ALERT_HOURS, TimeUnit.HOURS).build(),
            )
        } else {
            workManager.cancelUniqueWork(STORAGE_ALERT_WORK)
            StorageAlertNotifier(context).clear()
        }
    }

    /** One background check of internal storage; see [StorageAlertRule]. */
    suspend fun checkStorageAlert() {
        if (!isStorageAlertOn()) return
        val storage = readStorage()
        val notifier = StorageAlertNotifier(context)
        when (StorageAlertRule.next(storage.fraction, prefs.getBoolean(KEY_STORAGE_ALERT_SHOWN, false))) {
            // Only counts as shown if it was, so an alert blocked now still comes once allowed.
            StorageAlertStep.NOTIFY -> if (notifier.show(storage.free)) prefs.edit { putBoolean(KEY_STORAGE_ALERT_SHOWN, true) }
            StorageAlertStep.CLEAR -> {
                notifier.clear()
                prefs.edit { remove(KEY_STORAGE_ALERT_SHOWN) }
            }
            StorageAlertStep.NOTHING -> Unit
        }
    }

    fun openNotificationSettings() {
        val opened = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && startActivitySafely(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
        )
        // Many TVs have no such screen; notifications are then on the app info page.
        if (!opened) openAppInfo(context.packageName)
    }

    fun openAppInfo(packageName: String) {
        startActivitySafely(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
    }

    /** Launches the system uninstall prompt for a package. The user confirms the removal. */
    fun uninstallApp(packageName: String) {
        if (!startActivitySafely(Intent(Intent.ACTION_DELETE, "package:$packageName".toUri()))) {
            openAppInfo(packageName)
        }
    }

    private fun startActivitySafely(intent: Intent): Boolean = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Exception) {
        // No activity handles this intent on this device.
        false
    }

    fun getFileFilter(): FileFilter {
        val defaults = FileFilter()
        return FileFilter(
            minSize = prefs.getLong(KEY_MIN_FILE_SIZE, defaults.minSize),
            minAgeDays = prefs.getInt(KEY_MIN_FILE_AGE, defaults.minAgeDays),
            showInstallers = prefs.getBoolean(KEY_SHOW_INSTALLERS, defaults.showInstallers),
        )
    }

    fun setFileFilter(filter: FileFilter) {
        prefs.edit {
            putLong(KEY_MIN_FILE_SIZE, filter.minSize)
            putInt(KEY_MIN_FILE_AGE, filter.minAgeDays)
            putBoolean(KEY_SHOW_INSTALLERS, filter.showInstallers)
        }
    }

    /**
     * True when [file] is itself a symbolic link. Kotlin's walk() and deleteRecursively() follow
     * linked folders, so deleting a junk folder holding a link could empty the link's target;
     * [treeSize] and [deleteTree] stop at links instead. An unreadable path counts as a link.
     */
    private fun isSymlink(file: File): Boolean {
        val parent = file.parentFile ?: return false
        return try {
            val inParent = File(parent.canonicalFile, file.name)
            inParent.canonicalPath != inParent.absolutePath
        } catch (_: IOException) {
            true
        }
    }

    /** Bytes in [root] and everything under it, without following linked folders. */
    private fun treeSize(root: File): Long =
        if (root.isDirectory) {
            if (isSymlink(root)) 0L else root.listFiles().orEmpty().sumOf { treeSize(it) }
        } else {
            root.length()
        }

    /** Deletes [root] with everything under it; a linked folder loses only the link itself. */
    private fun deleteTree(root: File): Boolean {
        if (root.isDirectory && !isSymlink(root)) root.listFiles()?.forEach { deleteTree(it) }
        return root.delete()
    }

    companion object {
        /** Guards the clean-up totals and log across every repository instance in the process. */
        private val LOG_LOCK = Any()

        /** APKs remembered by [archiveCache] before it starts over. */
        private const val MAX_ARCHIVE_CACHE = 512

        /** Unique WorkManager name; the value predates daily/monthly schedules and must stay stable. */
        const val CLEANUP_WORK = "weekly-cache-cleanup"
        private const val STORAGE_ALERT_WORK = "storage-alert"
        private const val STORAGE_ALERT_HOURS = 6L
        const val INCLUDE_SWEEP = "include_sweep"
        const val INCLUDE_DEVICE_SWEEP = "include_device_sweep"
        const val INCLUDE_DRIVE_SWEEP = "include_drive_sweep"
        const val INCLUDE_INSTALLED_APKS = "include_installed_apks"
        const val INCLUDE_TRASH = "include_trash"
        private const val MAX_SCAN_NODES = 5000

        /** Any non-folder type; walked files only need to be told apart from folders. */
        private const val FILE_MIME_TYPE = "application/octet-stream"

        /** Upper bound on entries listed per volume when Files and Duplicates look everywhere. */
        private const val MAX_VOLUME_NODES = 50_000

        /** Upper bound on entries the device-wide clean visits, so a huge drive can't run forever. */
        private const val MAX_DEVICE_NODES = 100_000
        private const val LAST_USED_WINDOW_DAYS = 180L
        private const val KEY_CUSTOM_FOLDERS = "custom_folders"
        private const val KEY_FREQUENCY = "cleanup_frequency"
        private const val KEY_INCLUDE_SWEEP = "cleanup_include_sweep"
        private const val KEY_INCLUDE_DEVICE_SWEEP = "cleanup_include_device_sweep"
        private const val KEY_INCLUDE_DRIVE_SWEEP = "cleanup_include_drive_sweep"
        private const val KEY_INCLUDE_INSTALLED_APKS = "cleanup_include_installed_apks"
        private const val KEY_INCLUDE_TRASH = "cleanup_include_trash"
        private const val KEY_LAST_RUN = "cleanup_last_run"
        private const val KEY_TOTAL_FREED = "cleanup_total_freed"
        private const val KEY_TOTAL_ITEMS = "cleanup_total_items"
        private const val KEY_CLEANUP_LOG = "cleanup_log"
        private const val KEY_LAST_AUTO_RUN = "cleanup_last_auto_run"
        private const val KEY_SCHEDULE_MINUTE_OF_DAY = "cleanup_minute_of_day"

        /** When the next scheduled run is planned for; each run plans the following one from it. */
        private const val KEY_NEXT_TARGET = "cleanup_next_target"

        private const val KEY_STORAGE_ALERT = "storage_alert"
        private const val KEY_STORAGE_ALERT_SHOWN = "storage_alert_shown"

        /** The log keeps only the most recent clean-ups. */
        private const val MAX_LOG_ENTRIES = 50
        private const val KEY_MIN_FILE_SIZE = "min_file_size"
        private const val KEY_MIN_FILE_AGE = "min_file_age"
        private const val KEY_SHOW_INSTALLERS = "show_installers"

        private val SAF_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
        )

        /** Ignore files below this size when hunting duplicates - tiny files aren't worth the churn. */
        private const val MIN_DUPLICATE_BYTES = 1L * 1024 * 1024

        /** Files hashed at once; a large duplicate set must not exhaust the process' file descriptors. */
        private const val FINGERPRINT_CONCURRENCY = 4
    }
}

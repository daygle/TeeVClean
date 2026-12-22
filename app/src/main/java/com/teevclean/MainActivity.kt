package com.teevclean

import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import java.text.DateFormat
import java.util.Calendar
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val viewModel: TeeVViewModel by viewModels()

    /** Offered when the system folder picker is missing or returns nothing on Android 7-10. */
    private val offerOwnBrowser = mutableStateOf(false)

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) {
            // Either the user backed out or this TV's picker is a stub that returns nothing. Offer
            // the in-app browser in the second case, but only while it would be the only way in
            // (no folders yet, no direct access), so ordinary cancellations stay quiet.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R &&
                !viewModel.hasFullStorageAccess() &&
                viewModel.customFolders.isEmpty()
            ) {
                offerOwnBrowser.value = true
            }
            return@registerForActivityResult
        }
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (_: SecurityException) {
            // Some pickers don't offer a persistable grant; the folder would stop working after a restart.
            Toast.makeText(this, R.string.folder_grant_failed, Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        viewModel.addCustomFolder(uri.toString())
    }

    /** Free space just before the clear-all-caches prompt opened, to report what it freed. */
    private var freeBeforeCacheClear = 0L

    /** What runs once the clear-all-caches prompt has closed (Overview's Clean-up continues with its other options). */
    private var afterCacheClear: (() -> Unit)? = null

    private val clearCachesLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val then = afterCacheClear ?: {}
        afterCacheClear = null
        if (result.resultCode == RESULT_OK) {
            // Measured before [then] starts, so space it frees isn't counted as cleared caches.
            viewModel.onSystemCachesCleared(freeBeforeCacheClear) { freed ->
                Toast.makeText(this, getString(R.string.app_caches_cleared, formatBytes(freed)), Toast.LENGTH_LONG).show()
                then()
            }
        } else {
            then()
        }
    }

    /** Whether the legacy storage grant was asked for to reach the built-in folder browser. */
    private var browseAfterGrant = false

    private val storagePermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        val browse = browseAfterGrant
        browseAfterGrant = false
        if (granted.values.any { it }) {
            viewModel.refreshData()
            // On a TV with no system folder picker this grant is the only way into storage, so go
            // straight to the built-in browser instead of asking the user to pick a folder again.
            if (browse && viewModel.hasFullStorageAccess()) {
                viewModel.folderBrowserOpen = true
            }
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        when {
            granted -> viewModel.setStorageAlert(true)
            // Refused just now: leave it at that.
            shouldShowRequestPermissionRationale(android.Manifest.permission.POST_NOTIFICATIONS) -> Unit
            // Refused before, so Android no longer asks and only its settings can allow it.
            else -> openNotificationSettings()
        }
    }

    /** Turns the low storage alert on, first asking for notifications if Android blocks them. */
    private fun enableStorageAlert() {
        when {
            viewModel.areNotificationsAllowed() -> viewModel.setStorageAlert(true)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED ->
                notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            else -> openNotificationSettings()
        }
    }

    private fun openNotificationSettings() {
        Toast.makeText(this, R.string.storage_alert_allow, Toast.LENGTH_LONG).show()
        viewModel.openNotificationSettings()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Android may restart the app while its clear-caches prompt is open.
        freeBeforeCacheClear = savedInstanceState?.getLong(STATE_FREE_BEFORE_CACHE_CLEAR) ?: 0L
        setContent {
            // Dialogs take their colours from the Material theme, so it must be the app's dark one.
            TeeVTheme {
                TeeVCleanApp(
                    viewModel,
                    onRequestStorageAccess = {
                        if (viewModel.hasFullStorageAccess()) {
                            Toast.makeText(this, R.string.storage_full_access_granted, Toast.LENGTH_SHORT).show()
                        } else {
                            // The system picker stays the default; the in-app browser is only offered
                            // when that picker turns out to be missing or to return nothing.
                            pickFolder()
                        }
                    },
                    onRequestFullAccess = ::requestFullStorageAccess,
                    // Duplicate and temp-file scans only cover picked folders, so adding one is always allowed.
                    onAddFolder = ::pickFolder,
                    onEnableStorageAlert = ::enableStorageAlert,
                    onClearAllCaches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) { then -> clearAllAppCaches(then) } else null,
                )
                if (offerOwnBrowser.value) {
                    FolderBrowserFallbackDialog(
                        onDismiss = { offerOwnBrowser.value = false },
                        onUseOwnBrowser = {
                            offerOwnBrowser.value = false
                            requestLegacyStorageAccess(browseAfter = true)
                        },
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(STATE_FREE_BEFORE_CACHE_CLEAR, freeBeforeCacheClear)
    }

    private fun pickFolder() {
        // With all-files access TeeVClean browses shared storage itself. Many Android TVs ship
        // the system folder picker only as a stub that says "You don't have an app that can do
        // this" instead of failing, so it isn't tried first.
        if (viewModel.hasFullStorageAccess()) {
            viewModel.folderBrowserOpen = true
            return
        }
        try {
            folderPicker.launch(null)
        } catch (_: ActivityNotFoundException) {
            // No picker at all. Android 7-10 can use the in-app browser straight away; Android 11+
            // needs all-files access before it will open.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                offerOwnBrowser.value = true
            } else {
                Toast.makeText(this, R.string.folder_picker_needs_access, Toast.LENGTH_LONG).show()
                openAllFilesAccessSettings()
            }
        }
    }

    /**
     * Without all-files access or a folder picker, shared storage is listed and deleted through
     * the legacy permissions, so write access is asked for alongside read. Both are needed:
     * [TeeVRepository.hasFullStorageAccess] refuses to treat a read-only grant as full access, so
     * files that could not be deleted are never offered. Only reached below API 30; Android 11+
     * asks for all-files access instead. [browseAfter] opens the built-in folder browser once
     * granted.
     */
    private fun requestLegacyStorageAccess(browseAfter: Boolean) {
        browseAfterGrant = browseAfter
        storagePermissionLauncher.launch(
            arrayOf(
                android.Manifest.permission.READ_EXTERNAL_STORAGE,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ),
        )
    }

    /**
     * Asks for the access the device-wide clean-ups need: all-files access on Android 11+ (granted
     * in a settings screen), or the legacy read and write permissions on Android 7-10. Picking a
     * folder doesn't grant it, so this never opens the folder picker.
     */
    private fun requestFullStorageAccess() {
        when {
            viewModel.hasFullStorageAccess() ->
                Toast.makeText(this, R.string.storage_full_access_granted, Toast.LENGTH_SHORT).show()
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> openAllFilesAccessSettings()
            else -> requestLegacyStorageAccess(browseAfter = false)
        }
    }

    /**
     * Opens Android's own "clear all app caches" confirmation (Android 11+). Android only offers
     * it to apps holding all-files access, so that is requested first when missing. [then] runs
     * once the prompt has closed (or straight away when it can't open), after what it freed has
     * been measured.
     */
    private fun clearAllAppCaches(then: () -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            then()
            return
        }
        if (!Environment.isExternalStorageManager()) {
            Toast.makeText(this, R.string.clear_caches_needs_access, Toast.LENGTH_LONG).show()
            openAllFilesAccessSettings()
            then()
            return
        }
        // No resolveActivity() pre-check: package visibility (Android 11+) hides the system
        // handler from it, so it reports "missing" even where the prompt exists. The catch
        // below handles devices that really don't have it.
        freeBeforeCacheClear = viewModel.freeBytes()
        afterCacheClear = then
        try {
            clearCachesLauncher.launch(Intent(StorageManager.ACTION_CLEAR_APP_CACHE))
        } catch (_: Exception) {
            // ActivityNotFoundException on TVs without the screen; SecurityException if access was just revoked.
            afterCacheClear = null
            Toast.makeText(this, R.string.clear_caches_unavailable, Toast.LENGTH_LONG).show()
            viewModel.openStorageManager()
            then()
        }
    }

    private fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = "package:$packageName".toUri()
            }
            try {
                startActivity(intent)
            } catch (_: Exception) {
                val genericIntent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                try {
                    startActivity(genericIntent)
                } catch (_: Exception) {
                    Toast.makeText(this, R.string.all_files_settings_unavailable, Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
fun TeeVCleanApp(
    viewModel: TeeVViewModel,
    /** Gives TeeVClean somewhere to scan: a picked folder, or direct access where there is no picker. */
    onRequestStorageAccess: () -> Unit,
    /** Asks for all-files access (Android 11+) or the legacy storage permissions (Android 7-10). */
    onRequestFullAccess: () -> Unit,
    onAddFolder: () -> Unit,
    /** Turns the low storage alert on, asking for notifications first when needed. */
    onEnableStorageAlert: () -> Unit,
    /** Opens Android's clear-all-caches prompt (Android 11+), then runs the given continuation once it closes. */
    onClearAllCaches: ((then: () -> Unit) -> Unit)?,
    /** Wall-clock time source for age-based UI decisions; tests pass a fixed value. */
    now: () -> Long = System::currentTimeMillis,
) {
    var showCleanup by remember { mutableStateOf(false) }
    var showSchedule by remember { mutableStateOf(false) }
    var showSweep by remember { mutableStateOf(false) }
    var cleanupResult by remember { mutableStateOf<CleanupResult?>(null) }
    val context = LocalContext.current
    var lastBackPress by remember { mutableLongStateOf(0L) }
    val lifecycleOwner = LocalLifecycleOwner.current
    val contentFocus = remember { FocusRequester() }
    val cleanupButtonFocus = remember { FocusRequester() }
    // The sidebar item for the current screen; Back and D-pad Left from the content land here.
    val sidebarFocus = remember { FocusRequester() }
    // Whether D-pad focus was last in the content pane (rather than the sidebar).
    val focusWasInContent = remember { mutableStateOf(false) }
    // Whether anything in the app (sidebar or content) currently has focus.
    val appHasFocus = remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // When the focused item disappears (a card that opened another screen, Back, a deleted
    // row), Compose drops focus and the next D-pad press would jump to the top-left menu item.
    // Put focus back into the content instead, once the new content is laid out.
    val restoreContentFocus = {
        scope.launch {
            withFrameNanos { }
            // Moving from the content to the sidebar (D-pad Left, Back) briefly leaves neither
            // with focus. Only restore if focus is still lost a frame later, or it would be
            // pulled straight back out of the sidebar.
            if (!appHasFocus.value && focusWasInContent.value) contentFocus.tryRequestFocus()
        }
    }

    val restoreFocusToContentTop = {
        scope.launch {
            withFrameNanos { }
            contentFocus.tryRequestFocus()
        }
    }

    // Fires on first composition too, which performs the initial load.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshData()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Drives come and go while the app is open, without it being resumed.
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = viewModel.onDrivesChanged()
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }

    BackHandler {
        if (focusWasInContent.value) {
            // Back from the content returns to the menu first, like D-pad Left.
            sidebarFocus.tryRequestFocus()
        } else if (viewModel.currentScreen != Screen.OVERVIEW) {
            viewModel.currentScreen = Screen.OVERVIEW
        } else {
            val now = SystemClock.elapsedRealtime()
            if (lastBackPress != 0L && now - lastBackPress < 2000) {
                (context as? android.app.Activity)?.finish()
            } else {
                lastBackPress = now
                Toast.makeText(context, R.string.back_to_exit, Toast.LENGTH_SHORT).show()
            }
        }
    }

    val access = viewModel.access
    if (showCleanup) {
        ReviewCleanupDialog(
            hasDrives = viewModel.drives.isNotEmpty(),
            hasFolders = viewModel.customFolders.isNotEmpty(),
            hasStorageAccess = access.allFiles,
            onDismiss = { showCleanup = false },
            // The device-wide options need all-files access, which a picked folder doesn't give.
            onRequireStorage = {
                showCleanup = false
                onRequestFullAccess()
            },
        ) { options ->
            // Closed straight away: a device-wide sweep can take a while, and a second press
            // must not start a second run.
            showCleanup = false
            val cleanTheRest = {
                Toast.makeText(context, R.string.cleaning_in_progress, Toast.LENGTH_SHORT).show()
                viewModel.cleanNow(options.copy(appCaches = false)) { result -> cleanupResult = result }
            }
            val clearCaches = onClearAllCaches
            if (options.appCaches && clearCaches != null) {
                // The same flow as Clean-up > Application Caches: Android's own confirmation first,
                // then the other options once it closes, so the two never overlap and the space
                // the caches freed is measured on its own.
                clearCaches(cleanTheRest)
            } else {
                cleanTheRest()
            }
        }
    }
    if (showSweep) {
        SweepDialog(onDismiss = { showSweep = false }) {
            // Closed straight away, like Clean Now: a second press must not start a second sweep.
            showSweep = false
            Toast.makeText(context, R.string.cleaning_in_progress, Toast.LENGTH_SHORT).show()
            viewModel.sweepJunk { result -> cleanupResult = result }
        }
    }
    cleanupResult?.let { result ->
        CleanupResultDialog(result) { cleanupResult = null }
    }
    if (viewModel.folderBrowserOpen) {
        FolderBrowserDialog(
            drives = viewModel.drives,
            onDismiss = { viewModel.folderBrowserOpen = false },
            onPick = { folder ->
                viewModel.folderBrowserOpen = false
                viewModel.addCustomFolder(Uri.fromFile(folder).toString())
            },
        )
    }
    if (showSchedule) {
        ScheduleDialog(
            current = viewModel.cleanupFrequency,
            options = viewModel.scheduleOptions,
            minuteOfDay = viewModel.scheduleMinuteOfDay,
            hasFolders = viewModel.customFolders.isNotEmpty(),
            hasStorageAccess = access.allFiles,
            onDismiss = { showSchedule = false },
            onSave = { frequency, options, minuteOfDay ->
                viewModel.setSchedule(frequency, options, minuteOfDay)
                showSchedule = false
            },
        )
    }

    // The app theme (not Material's defaults), so dialogs read right wherever this is hosted.
    TeeVTheme {
        Surface(Modifier.fillMaxSize(), color = Ink) {
            // Android TV safe area: 48dp left/right and 27dp top/bottom stay clear of overscan.
            Row(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 48.dp, vertical = 27.dp)
                    .onFocusChanged {
                        appHasFocus.value = it.hasFocus
                        if (!it.hasFocus && focusWasInContent.value) restoreContentFocus()
                    }
            ) {
                Box(Modifier.onFocusChanged { if (it.hasFocus) focusWasInContent.value = false }) {
                    Sidebar(viewModel.currentScreen, sidebarFocus) { viewModel.currentScreen = it }
                }
                Spacer(Modifier.width(32.dp))
                Box(
                    Modifier
                        .weight(1f)
                        .onFocusChanged { if (it.hasFocus) focusWasInContent.value = true }
                        .focusRequester(contentFocus)
                        // D-pad Right from the sidebar would land on whatever item is level with
                        // the focused menu entry (e.g. "System Uptime" from "Device Health").
                        // Cancel that move and request the content instead, which enters it at
                        // its first item.
                        .focusProperties {
                            onEnter = {
                                if (requestedFocusDirection == FocusDirection.Right) {
                                    if (viewModel.currentScreen == Screen.OVERVIEW) {
                                        scope.launch {
                                            withFrameNanos { }
                                            cleanupButtonFocus.tryRequestFocus()
                                        }
                                    } else {
                                        restoreFocusToContentTop()
                                    }
                                    cancelFocusChange()
                                }
                            }
                        }
                        .focusGroup()
                ) {
                    when (viewModel.currentScreen) {
                        Screen.OVERVIEW -> Dashboard(viewModel.storageSummary, viewModel.apps, viewModel.largeFiles, viewModel.cleanupHistory, cleanupButtonFocus, { showCleanup = true }) { viewModel.currentScreen = it }
                        Screen.CLEAN -> CleanupScreen(
                            onSweep = {
                                // The sweep only covers added folders; without any it would claim all is clean.
                                if (viewModel.customFolders.isEmpty()) {
                                    Toast.makeText(context, R.string.add_folder_first, Toast.LENGTH_LONG).show()
                                    onAddFolder()
                                } else {
                                    showSweep = true
                                }
                            },
                            onFindLeftovers = { viewModel.currentScreen = Screen.LEFTOVERS },
                            onFindOldItems = { viewModel.currentScreen = Screen.OLD_ITEMS },
                            onFindDuplicates = { viewModel.currentScreen = Screen.DUPLICATES },
                            onFreeUpSpace = { viewModel.openStorageManager() },
                            onClearAllCaches = onClearAllCaches?.let { clear -> { clear {} } },
                            onNavigate = { viewModel.currentScreen = it },
                        )
                        Screen.LARGE -> {
                            if (viewModel.customFolders.isEmpty() && viewModel.largeFiles.isEmpty() && !access.allFiles) {
                                PermissionRationale(
                                    stringResource(R.string.large_files),
                                    stringResource(R.string.storage_access_rationale),
                                    onRequestStorageAccess,
                                    fallbackLabel = stringResource(R.string.settings),
                                    onFallback = { viewModel.currentScreen = Screen.SETTINGS }
                                )
                            } else {
                                LargeFilesScreen(
                                    files = viewModel.largeFiles,
                                    filter = viewModel.fileFilter,
                                    onUpdateFilter = { viewModel.updateFileFilter(it) },
                                    onDeleteMany = { selected -> viewModel.deleteFiles(selected) { result -> cleanupResult = result } },
                                    now = now,
                                )
                            }
                        }
                        Screen.APPS -> ApplicationsScreen(
                            apps = viewModel.apps,
                            hasUsageAccess = access.usage,
                            onEnableUsage = { openUsageAccessSettings(context) },
                            onOpenInfo = { viewModel.openAppInfo(it) },
                            onUninstall = { viewModel.uninstallApp(it) },
                            now = now,
                        )
                        Screen.DUPLICATES -> DuplicatesScreen(
                            groups = viewModel.duplicateGroups,
                            isScanning = viewModel.isScanningDuplicates,
                            canScan = viewModel.customFolders.isNotEmpty() || access.allFiles,
                            onScan = { viewModel.findDuplicates() },
                            onDeleteExtras = { group -> viewModel.deleteDuplicates(group) { result -> cleanupResult = result } },
                        )
                        Screen.LEFTOVERS -> if (access.allFiles) {
                            LeftoversScreen(
                                folders = viewModel.leftovers,
                                isScanning = viewModel.isScanningLeftovers,
                                onScan = { viewModel.findLeftovers() },
                                onDelete = { selected -> viewModel.deleteLeftovers(selected) { result -> cleanupResult = result } },
                            )
                        } else {
                            PermissionRationale(
                                stringResource(R.string.leftovers),
                                stringResource(R.string.leftovers_needs_access),
                                onRequestFullAccess,
                            )
                        }
                        Screen.OLD_ITEMS -> if (access.allFiles) {
                            OldItemsScreen(
                                items = viewModel.oldItems,
                                isScanning = viewModel.isScanningOldItems,
                                onScan = { viewModel.findOldItems() },
                                onDelete = { selected -> viewModel.deleteOldItems(selected) { result -> cleanupResult = result } },
                            )
                        } else {
                            PermissionRationale(
                                stringResource(R.string.old_items),
                                stringResource(R.string.old_items_needs_access),
                                onRequestFullAccess,
                            )
                        }
                        Screen.HEALTH -> HealthScreen(context, viewModel.storageSummary, viewModel.isRefreshing)
                        Screen.HISTORY -> CleanupHistoryScreen(
                            entries = viewModel.cleanupLog,
                            onClear = { viewModel.clearCleanupLog() },
                        )
                        Screen.BREAKDOWN -> StorageBreakdownScreen(
                            breakdown = viewModel.storageBreakdown,
                            isLoading = viewModel.isLoadingBreakdown,
                            onLoad = { viewModel.loadBreakdown() },
                        )
                        Screen.SETTINGS -> SettingsScreen(
                            scheduleSummary = scheduleStatusText(viewModel.cleanupFrequency, viewModel.scheduleMinuteOfDay),
                            scheduleTimes = scheduleTimesText(viewModel.cleanupFrequency, viewModel.lastAutomaticRun, viewModel.nextScheduledRun),
                            customFolders = viewModel.customFolders,
                            missingFolders = viewModel.missingFolders,
                            access = access,
                            appVersion = BuildConfig.VERSION_NAME,
                            storageAlertOn = viewModel.storageAlertOn,
                            onSetStorageAlert = { on -> if (on) onEnableStorageAlert() else viewModel.setStorageAlert(false) },
                            onEditSchedule = { showSchedule = true },
                            onEnableUsage = { openUsageAccessSettings(context) },
                            onEnableStorage = onRequestStorageAccess,
                            onEnableAllFiles = onRequestFullAccess,
                            onAddFolder = onAddFolder,
                            onRemoveFolder = { viewModel.removeCustomFolder(it) },
                        )
                    }
                    // Overlays the top edge so content doesn't shift while refreshing.
                    if (viewModel.isRefreshing) {
                        LoadingOverlay(Modifier.align(Alignment.TopCenter).offset(y = (-12).dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun Dashboard(
    storage: StorageSummary,
    apps: List<AppSummary>,
    files: List<FileSummary>,
    history: CleanupHistory,
    cleanupButtonFocus: FocusRequester,
    onClean: () -> Unit,
    onNavigate: (Screen) -> Unit,
) {
    ScreenScaffold(stringResource(R.string.greeting), stringResource(R.string.sub_greeting)) {
        ScreenList(spacing = 18.dp) {
            item { StorageCard(storage, history, cleanupButtonFocus, onClean) }
            item { Text(stringResource(R.string.safe_tools_title), color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.SemiBold) }
            item {
                FeatureCard(
                    stringResource(R.string.storage_breakdown),
                    stringResource(R.string.storage_breakdown_desc),
                    stringResource(R.string.badge_storage),
                    stringResource(R.string.card_view),
                    Screen.BREAKDOWN.icon
                ) { onNavigate(Screen.BREAKDOWN) }
            }
            item {
                FeatureCard(
                    stringResource(R.string.history_title),
                    stringResource(R.string.history_card_desc),
                    stringResource(R.string.badge_log),
                    stringResource(R.string.card_view),
                    Screen.HISTORY.icon
                ) { onNavigate(Screen.HISTORY) }
            }
            item {
                FeatureCard(
                    stringResource(R.string.large_files),
                    stringResource(R.string.feature_large_files_desc),
                    stringResource(R.string.badge_files),
                    if (files.isEmpty()) stringResource(R.string.card_scan) else formatBytes(files.sumOf { it.size }),
                    Screen.LARGE.icon
                ) { onNavigate(Screen.LARGE) }
            }
            item {
                FeatureCard(
                    stringResource(R.string.apps),
                    pluralStringResource(R.plurals.feature_app_review_desc, apps.size, apps.size),
                    stringResource(R.string.badge_apps),
                    stringResource(R.string.card_guided),
                    Screen.APPS.icon
                ) { onNavigate(Screen.APPS) }
            }
            item {
                FeatureCard(
                    stringResource(R.string.device_health),
                    stringResource(R.string.feature_device_health_desc),
                    stringResource(R.string.badge_health),
                    stringResource(R.string.card_check),
                    Screen.HEALTH.icon
                ) { onNavigate(Screen.HEALTH) }
            }
            item {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Color(0xFF253020)).padding(22.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("✦", color = Lime, fontSize = 28.sp)
                    Spacer(Modifier.width(16.dp))
                    Column {
                        Text(stringResource(R.string.privacy_title), color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                        Text(stringResource(R.string.privacy_desc), color = Color(0xFFC4D1C2), fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun CleanupScreen(
    onSweep: () -> Unit,
    onFindLeftovers: () -> Unit,
    onFindOldItems: () -> Unit,
    onFindDuplicates: () -> Unit,
    onFreeUpSpace: () -> Unit,
    onClearAllCaches: (() -> Unit)?,
    onNavigate: (Screen) -> Unit,
) {
    ScreenScaffold(stringResource(R.string.cleanup), stringResource(R.string.cleanup_desc)) {
        ScreenList(spacing = 14.dp) {
            if (onClearAllCaches != null) {
                item {
                    ActionRow(
                        stringResource(R.string.all_app_caches),
                        stringResource(R.string.all_app_caches_desc),
                        stringResource(R.string.action_clear),
                        onClick = onClearAllCaches,
                    )
                }
            } else {
                // Before Android 11 there is no clear-all screen, so per-app info pages are the
                // only way to clear other apps' caches.
                item {
                    ActionRow(
                        stringResource(R.string.other_app_caches),
                        stringResource(R.string.other_app_caches_desc),
                        stringResource(R.string.action_open),
                    ) { onNavigate(Screen.APPS) }
                }
            }
            item {
                ActionRow(
                    stringResource(R.string.temp_and_logs),
                    stringResource(R.string.temp_and_logs_desc),
                    stringResource(R.string.action_sweep),
                    onClick = onSweep,
                )
            }
            item {
                ActionRow(
                    stringResource(R.string.duplicates),
                    stringResource(R.string.duplicates_desc),
                    stringResource(R.string.action_scan),
                    onClick = onFindDuplicates,
                )
            }
            item {
                ActionRow(
                    stringResource(R.string.leftovers),
                    stringResource(R.string.leftovers_card_desc),
                    stringResource(R.string.action_scan),
                    onClick = onFindLeftovers,
                )
            }
            item {
                ActionRow(
                    stringResource(R.string.old_items),
                    stringResource(R.string.old_items_card_desc),
                    stringResource(R.string.action_scan),
                    onClick = onFindOldItems,
                )
            }
            item {
                ActionRow(
                    stringResource(R.string.free_up_space),
                    stringResource(R.string.free_up_space_desc),
                    stringResource(R.string.action_open),
                    onClick = onFreeUpSpace,
                )
            }
            item {
                ActionRow(
                    stringResource(R.string.history_title),
                    stringResource(R.string.history_card_desc),
                    stringResource(R.string.action_open),
                ) { onNavigate(Screen.HISTORY) }
            }
        }
    }
}

@Composable
private fun LargeFilesScreen(
    files: List<FileSummary>,
    filter: FileFilter,
    onUpdateFilter: (FileFilter) -> Unit,
    onDeleteMany: (List<FileSummary>) -> Unit,
    now: () -> Long = System::currentTimeMillis,
) {
    var activeFilters by remember { mutableStateOf(setOf(0, 1, 2, 3)) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var showConfirm by remember { mutableStateOf(false) }
    var showFilterSettings by remember { mutableStateOf(false) }

    val filteredFiles = remember(files, activeFilters, filter) {
        val nowMillis = now()
        files.filter { file ->
            (0 in activeFilters && filter.isLarge(file.size)) ||
                (1 in activeFilters && filter.isOld(file.modified, nowMillis)) ||
                (2 in activeFilters && filter.isListedInstaller(file.name)) ||
                (3 in activeFilters && file.alreadyInstalled)
        }
    }

    // Selection outside the current chips is ignored, so hidden files are never deleted.
    val selectedFiles = filteredFiles.filter { it.uri in selected }
    val selectedBytes = selectedFiles.sumOf { it.size }
    val allSelected = selectedFiles.size == filteredFiles.size

    if (showFilterSettings) {
        FilterDialog(
            current = filter,
            onDismiss = { showFilterSettings = false },
            onSave = {
                onUpdateFilter(it)
                showFilterSettings = false
            }
        )
    }

    if (showConfirm && selectedFiles.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            title = { Text(stringResource(R.string.confirm_delete_files)) },
            text = { Text(pluralStringResource(R.plurals.confirm_delete_files_desc, selectedFiles.size, selectedFiles.size, formatBytes(selectedBytes))) },
            confirmButton = {
                TvButton(onClick = {
                    onDeleteMany(selectedFiles)
                    selected = emptySet()
                    showConfirm = false
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TvTextButton(modifier = Modifier.focusRequester(rememberInitialFocus()), onClick = { showConfirm = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    ScreenScaffold(
        stringResource(R.string.large_files),
        stringResource(R.string.large_files_desc),
        actions = { TvButton(onClick = { showFilterSettings = true }) { Text(stringResource(R.string.filter_settings)) } },
    ) {
        // Chips scroll sideways (D-pad focus follows) so selection controls always keep their place.
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val gb = 1024L * 1024 * 1024
                val sizeLabel = if (filter.minSize >= gb) {
                    stringResource(R.string.chip_min_size_gb, (filter.minSize / gb).toInt())
                } else {
                    stringResource(R.string.chip_min_size_mb, (filter.minSize / (1024 * 1024)).toInt())
                }
                val filterOptions = mutableListOf(
                    sizeLabel to 0,
                    pluralStringResource(R.plurals.chip_min_age_days, filter.minAgeDays, filter.minAgeDays) to 1,
                )
                if (filter.showInstallers) {
                    filterOptions.add(stringResource(R.string.filter_installers) to 2)
                }
                if (files.any { it.alreadyInstalled }) {
                    filterOptions.add(stringResource(R.string.filter_already_installed) to 3)
                }

                filterOptions.forEach { (label, index) ->
                    SelectableChip(
                        label = label,
                        selected = index in activeFilters,
                        onClick = {
                            activeFilters = if (index in activeFilters) activeFilters - index else activeFilters + index
                        }
                    )
                }
            }
            if (filteredFiles.isNotEmpty()) {
                Spacer(Modifier.width(12.dp))
                TvTextButton(onClick = {
                    selected = if (allSelected) emptySet() else filteredFiles.mapTo(mutableSetOf()) { it.uri }
                }) { Text(stringResource(if (allSelected) R.string.clear_selection else R.string.select_all)) }
            }
            if (selectedFiles.isNotEmpty()) {
                Spacer(Modifier.width(8.dp))
                TvButton(onClick = { showConfirm = true }) {
                    Text(stringResource(R.string.delete_selected, selectedFiles.size))
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        ScreenList(spacing = 10.dp) {
            if (filteredFiles.isEmpty()) {
                item { Text(stringResource(R.string.no_large_files), color = Muted, fontSize = 15.sp) }
            } else {
                items(filteredFiles, key = { it.uri }) { file ->
                    val subtitle = if (file.alreadyInstalled) stringResource(R.string.installed_suffix, file.path) else file.path
                    SelectableFileRow(file.name, subtitle, formatBytes(file.size), file.uri in selected) {
                        selected = if (file.uri in selected) selected - file.uri else selected + file.uri
                    }
                }
            }
            item { Text(stringResource(R.string.folder_access_disclaimer), color = Muted, fontSize = 13.sp) }
        }
    }
}

@Composable
private fun ApplicationsScreen(
    apps: List<AppSummary>,
    hasUsageAccess: Boolean,
    onEnableUsage: () -> Unit,
    onOpenInfo: (String) -> Unit,
    onUninstall: (String) -> Unit,
    now: () -> Long = System::currentTimeMillis,
) {
    val rarelyUsed = remember(apps, hasUsageAccess) {
        val cutoff = now() - TimeUnit.DAYS.toMillis(RARELY_USED_DAYS)
        // Preinstalled apps can't be uninstalled, which is what this section offers.
        apps.filterNot { it.preinstalled }.filter { app ->
            // With usage access, no recorded use means none in the whole usage window, the least
            // used of all; only apps installed before the cutoff count, so new ones aren't flagged.
            app.lastUsed in 1L until cutoff ||
                (hasUsageAccess && app.lastUsed == 0L && app.installedAt in 1L until cutoff)
        }.take(6)
    }

    ScreenScaffold(stringResource(R.string.apps), stringResource(R.string.app_review_desc)) {
        ScreenList(spacing = 10.dp) {
            item { Text(stringResource(R.string.app_review_cache_hint), color = Muted, fontSize = 13.sp) }
            if (!hasUsageAccess) {
                item {
                    ActionRow(
                        stringResource(R.string.usage_hint_title),
                        stringResource(R.string.usage_hint_desc),
                        stringResource(R.string.enable),
                        onClick = onEnableUsage,
                    )
                }
            }
            if (rarelyUsed.isNotEmpty()) {
                item {
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(R.string.rarely_used_title), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.rarely_used_desc), color = Muted, fontSize = 13.sp)
                }
                items(rarelyUsed, key = { "rare:${it.packageName}" }) { app ->
                    AppRow(
                        title = app.label,
                        subtitle = lastUsedText(app.lastUsed, hasUsageAccess),
                        subtitleColor = Warning,
                        size = formatBytes(app.size),
                        action = stringResource(R.string.uninstall),
                        background = Color(0xFF2A211C),
                    ) { onUninstall(app.packageName) }
                }
            }
            item {
                Spacer(Modifier.height(6.dp))
                Text(stringResource(R.string.all_apps_title), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            }
            items(apps, key = { it.packageName }) { app ->
                val details = listOfNotNull(
                    stringResource(R.string.preinstalled).takeIf { app.preinstalled },
                    lastUsedText(app.lastUsed, hasUsageAccess),
                    app.packageName,
                )
                AppRow(
                    title = app.label,
                    subtitle = details.joinToString(" • "),
                    subtitleColor = Muted,
                    size = formatBytes(app.size),
                    action = stringResource(R.string.app_info_btn),
                    background = Panel,
                ) { onOpenInfo(app.packageName) }
            }
        }
    }
}

/**
 * One app in the list. The whole row is a single focus stop that runs [onClick]; a separate
 * button inside a focusable row would make every app take two D-pad presses to pass.
 */
@Composable
private fun AppRow(
    title: String,
    subtitle: String,
    subtitleColor: Color,
    size: String,
    action: String,
    background: Color,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(if (isFocused) PanelLight else background)
            .border(if (isFocused) 2.dp else 0.dp, if (isFocused) Lime else Color.Transparent, RoundedCornerShape(16.dp))
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = subtitleColor, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(16.dp))
        Text(size, color = Lime, fontWeight = FontWeight.Bold)
        Spacer(Modifier.width(16.dp))
        Text(action, color = if (isFocused) Color.White else Muted, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.width(10.dp))
        Text("›", color = Muted, fontSize = 24.sp)
    }
}

@Composable
private fun DuplicatesScreen(
    groups: List<DuplicateGroup>,
    isScanning: Boolean,
    canScan: Boolean,
    onScan: () -> Unit,
    onDeleteExtras: (DuplicateGroup) -> Unit,
) {
    var pending by remember { mutableStateOf<DuplicateGroup?>(null) }
    LaunchedEffect(Unit) { if (groups.isEmpty() && !isScanning) onScan() }

    pending?.let { group ->
        val extras = group.files.drop(1)
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(stringResource(R.string.confirm_delete_dupes)) },
            text = { Text(pluralStringResource(R.plurals.confirm_delete_dupes_desc, extras.size, extras.size, formatBytes(group.reclaimableBytes))) },
            confirmButton = {
                TvButton(onClick = {
                    onDeleteExtras(group)
                    pending = null
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TvTextButton(modifier = Modifier.focusRequester(rememberInitialFocus()), onClick = { pending = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    ScreenScaffold(
        stringResource(R.string.duplicates),
        stringResource(R.string.duplicates_desc),
        actions = { TvButton(onClick = onScan) { Text(stringResource(R.string.rescan)) } },
    ) {
        when {
            isScanning -> Text(stringResource(R.string.scanning), color = Lime, fontSize = 15.sp)
            groups.isEmpty() -> Text(stringResource(if (canScan) R.string.no_duplicates else R.string.duplicates_no_folders), color = Muted, fontSize = 15.sp)
            else -> ScreenList {
                items(groups, key = { it.files.first().uri }) { group ->
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Panel).padding(20.dp)) {
                        Text(
                            pluralStringResource(R.plurals.duplicate_group, group.files.size, group.files.size, formatBytes(group.sizeEach)),
                            color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(8.dp))
                        group.files.forEachIndexed { index, file ->
                            Text(
                                (if (index == 0) "★ " else "• ") + file.name + "  -  " + file.path,
                                color = if (index == 0) Lime else Muted,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        TvButton(onClick = { pending = group }) {
                            Text(pluralStringResource(R.plurals.delete_extras, group.files.size - 1, group.files.size - 1))
                        }
                    }
                }
            }
        }
    }
}

/** Review of folders left by uninstalled apps. Nothing is ticked until the user ticks it. */
@Composable
private fun LeftoversScreen(
    folders: List<LeftoverFolder>,
    isScanning: Boolean,
    onScan: () -> Unit,
    onDelete: (List<LeftoverFolder>) -> Unit,
) {
    var selected by remember { mutableStateOf(setOf<String>()) }
    var showConfirm by remember { mutableStateOf(false) }
    // Scanned on every visit: apps may have been installed or removed since the last one.
    LaunchedEffect(Unit) { onScan() }

    val chosen = folders.filter { it.path in selected }
    if (showConfirm && chosen.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            title = { Text(stringResource(R.string.confirm_delete_leftovers)) },
            text = { Text(pluralStringResource(R.plurals.confirm_delete_leftovers_desc, chosen.size, chosen.size, formatBytes(chosen.sumOf { it.size }))) },
            confirmButton = {
                TvButton(onClick = {
                    onDelete(chosen)
                    selected = emptySet()
                    showConfirm = false
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TvTextButton(modifier = Modifier.focusRequester(rememberInitialFocus()), onClick = { showConfirm = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    ScreenScaffold(
        stringResource(R.string.leftovers),
        stringResource(R.string.leftovers_desc),
        actions = {
            if (chosen.isNotEmpty()) {
                TvButton(onClick = { showConfirm = true }) { Text(stringResource(R.string.delete_selected, chosen.size)) }
            }
            TvButton(onClick = onScan) { Text(stringResource(R.string.rescan)) }
        },
    ) {
        when {
            isScanning -> Text(stringResource(R.string.scanning), color = Lime, fontSize = 15.sp)
            folders.isEmpty() -> Text(stringResource(R.string.no_leftovers), color = Muted, fontSize = 15.sp)
            else -> ScreenList(spacing = 10.dp) {
                items(folders, key = { it.path }) { folder ->
                    SelectableFileRow(folder.app, folder.path, formatBytes(folder.size), folder.path in selected) {
                        selected = if (folder.path in selected) selected - folder.path else selected + folder.path
                    }
                }
            }
        }
    }
}

/** Review of old screenshots and recordings, and of empty folders. Nothing is ticked at first. */
@Composable
private fun OldItemsScreen(
    items: OldItems,
    isScanning: Boolean,
    onScan: () -> Unit,
    onDelete: (OldItems) -> Unit,
) {
    // Capture Uris and folder paths; the two never look alike.
    var selected by remember { mutableStateOf(setOf<String>()) }
    var showConfirm by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { onScan() }

    val chosen = OldItems(items.captures.filter { it.uri in selected }, items.emptyFolders.filter { it in selected })
    val count = chosen.captures.size + chosen.emptyFolders.size
    val toggle = { key: String -> selected = if (key in selected) selected - key else selected + key }
    if (showConfirm && count > 0) {
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            title = { Text(stringResource(R.string.confirm_delete_old_items)) },
            text = {
                Column {
                    if (chosen.captures.isNotEmpty()) {
                        val size = formatBytes(chosen.captures.sumOf { it.size })
                        Text(pluralStringResource(R.plurals.confirm_delete_files_desc, chosen.captures.size, chosen.captures.size, size))
                    }
                    if (chosen.emptyFolders.isNotEmpty()) {
                        Text(pluralStringResource(R.plurals.confirm_delete_empty_folders, chosen.emptyFolders.size, chosen.emptyFolders.size))
                    }
                }
            },
            confirmButton = {
                TvButton(onClick = {
                    onDelete(chosen)
                    selected = emptySet()
                    showConfirm = false
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TvTextButton(modifier = Modifier.focusRequester(rememberInitialFocus()), onClick = { showConfirm = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    ScreenScaffold(
        stringResource(R.string.old_items),
        stringResource(R.string.old_items_desc),
        actions = {
            if (count > 0) {
                TvButton(onClick = { showConfirm = true }) { Text(stringResource(R.string.delete_selected, count)) }
            }
            TvButton(onClick = onScan) { Text(stringResource(R.string.rescan)) }
        },
    ) {
        when {
            isScanning -> Text(stringResource(R.string.scanning), color = Lime, fontSize = 15.sp)
            items.captures.isEmpty() && items.emptyFolders.isEmpty() ->
                Text(stringResource(R.string.no_old_items), color = Muted, fontSize = 15.sp)
            else -> ScreenList(spacing = 10.dp) {
                if (items.captures.isNotEmpty()) {
                    val keys = items.captures.map { it.uri }
                    item(key = "captures") { SelectAllHeader(stringResource(R.string.old_captures), keys, selected) { selected = it } }
                    items(items.captures, key = { it.uri }) { file ->
                        SelectableFileRow(file.name, file.path, formatBytes(file.size), file.uri in selected) { toggle(file.uri) }
                    }
                }
                if (items.emptyFolders.isNotEmpty()) {
                    item(key = "folders") { SelectAllHeader(stringResource(R.string.empty_folders), items.emptyFolders, selected) { selected = it } }
                    items(items.emptyFolders, key = { it }) { path ->
                        SelectableFileRow(path.substringAfterLast('/'), path, stringResource(R.string.empty), path in selected) { toggle(path) }
                    }
                }
            }
        }
    }
}

/** A list section's title, with a button that ticks or unticks everything in that section only. */
@Composable
private fun SelectAllHeader(title: String, keys: List<String>, selected: Set<String>, onChange: (Set<String>) -> Unit) {
    val all = selected.containsAll(keys)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        TvTextButton(onClick = { onChange(if (all) selected - keys.toSet() else selected + keys) }) {
            Text(stringResource(if (all) R.string.clear_selection else R.string.select_all))
        }
    }
}

@Composable
private fun StorageBreakdownScreen(
    breakdown: StorageBreakdown?,
    isLoading: Boolean,
    onLoad: () -> Unit,
) {
    LaunchedEffect(Unit) { if (breakdown == null && !isLoading) onLoad() }

    ScreenScaffold(
        stringResource(R.string.storage_breakdown),
        stringResource(R.string.storage_breakdown_desc),
        actions = { TvButton(onClick = onLoad) { Text(stringResource(R.string.rescan)) } },
    ) {
        if (isLoading || breakdown == null) {
            Text(stringResource(R.string.scanning), color = Lime, fontSize = 15.sp)
        } else {
            ScreenList(spacing = 14.dp) {
                item { BreakdownCard(breakdown) }
                items(breakdown.drives, key = { it.path }) { drive ->
                    val low = drive.storage.fraction > LOW_SPACE_FRACTION
                    ResultRow(
                        drive.name,
                        stringResource(R.string.used_of_total, formatBytes(drive.storage.used), formatBytes(drive.storage.total)),
                        stringResource(R.string.drive_free, formatBytes(drive.storage.free)),
                        safe = !low,
                    )
                }
            }
        }
    }
}

@Composable
private fun BreakdownCard(breakdown: StorageBreakdown) {
    val orange = Warning
    val gray = Color(0xFF303930)
    val total = breakdown.totalBytes.coerceAtLeast(1)
    val appsFrac = breakdown.appsBytes.toFloat() / total
    val sysFrac = breakdown.systemAndOtherBytes.toFloat() / total
    val freeFrac = breakdown.freeBytes.toFloat() / total

    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Panel).padding(22.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(
            stringResource(R.string.used_of_total, formatBytes(breakdown.usedBytes), formatBytes(breakdown.totalBytes)),
            color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
        )
        Row(Modifier.fillMaxWidth().height(18.dp).clip(RoundedCornerShape(6.dp)).background(gray)) {
            if (appsFrac > 0f) Box(Modifier.weight(appsFrac).fillMaxHeight().background(Lime))
            if (sysFrac > 0f) Box(Modifier.weight(sysFrac).fillMaxHeight().background(orange))
            if (freeFrac > 0f) Box(Modifier.weight(freeFrac).fillMaxHeight())
        }
        if (breakdown.appDataKnown) {
            BreakdownRow(stringResource(R.string.breakdown_apps), formatBytes(breakdown.appsBytes), Lime)
            BreakdownRow(stringResource(R.string.breakdown_app_cache), formatBytes(breakdown.appCacheBytes), Muted, indent = true)
        }
        BreakdownRow(stringResource(R.string.breakdown_system_other), formatBytes(breakdown.systemAndOtherBytes), orange)
        BreakdownRow(stringResource(R.string.breakdown_free), formatBytes(breakdown.freeBytes), gray)
        if (!breakdown.appDataKnown) {
            Text(stringResource(R.string.breakdown_needs_usage), color = Muted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun BreakdownRow(label: String, value: String, swatch: Color, indent: Boolean = false) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (indent) Spacer(Modifier.width(20.dp))
        Box(Modifier.size(12.dp).clip(RoundedCornerShape(3.dp)).background(swatch))
        Spacer(Modifier.width(12.dp))
        Text(label, color = if (indent) Muted else Color.White, fontSize = 15.sp, modifier = Modifier.weight(1f))
        Text(value, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun HealthScreen(context: Context, storage: StorageSummary, isRefreshing: Boolean) {
    // Checked again with each refresh, so coming back from network settings shows the new state.
    val network = remember(isRefreshing) { hasInternet(context) }
    val healthy = storage.fraction <= LOW_SPACE_FRACTION
    ScreenScaffold(stringResource(R.string.device_health), stringResource(R.string.device_health_desc)) {
        ScreenList(spacing = 10.dp) {
            item {
                ResultRow(
                    stringResource(R.string.storage_pressure),
                    stringResource(if (healthy) R.string.storage_pressure_healthy else R.string.storage_pressure_low),
                    stringResource(R.string.percent_used, (storage.fraction * 100).toInt()),
                    healthy,
                )
            }
            item { ResultRow(stringResource(R.string.network_label), if (network) stringResource(R.string.network_connected) else stringResource(R.string.network_offline), if (network) stringResource(R.string.connected) else stringResource(R.string.offline), network) }
            item { ResultRow(stringResource(R.string.system_uptime), stringResource(R.string.system_uptime_desc), uptimeText(SystemClock.elapsedRealtime()), true) }
            item { ResultRow(stringResource(R.string.device_model), Build.MANUFACTURER, Build.MODEL, true) }
            item { ResultRow(stringResource(R.string.android_version), stringResource(R.string.android_version_desc), stringResource(R.string.android_release, Build.VERSION.RELEASE), true) }
            item { Text(stringResource(R.string.thermal_disclaimer), color = Muted, fontSize = 13.sp) }
        }
    }
}

/** Whether Android confirmed the active network reaches the internet; false when it can't be read. */
private fun hasInternet(context: Context): Boolean = try {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    // INTERNET alone only means the network is set up for it; VALIDATED means it was reached.
    manager?.getNetworkCapabilities(manager.activeNetwork)?.let {
        it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    } == true
} catch (_: SecurityException) {
    false
}

/** Time since boot as "2 days, 3 hours" (or just the hours under a day). */
@Composable
private fun uptimeText(milliseconds: Long): String {
    val totalHours = TimeUnit.MILLISECONDS.toHours(milliseconds.coerceAtLeast(0L)).toInt()
    val days = totalHours / 24
    val hoursText = pluralStringResource(R.plurals.uptime_hours, totalHours % 24, totalHours % 24)
    return if (days > 0) {
        stringResource(R.string.uptime_days_hours, pluralStringResource(R.plurals.uptime_days, days, days), hoursText)
    } else {
        hoursText
    }
}

@Composable
private fun CleanupHistoryScreen(entries: List<CleanupLogEntry>, onClear: () -> Unit) {
    val dateFormat = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    ScreenScaffold(stringResource(R.string.history_title), stringResource(R.string.history_desc)) {
        ScreenList(spacing = 10.dp) {
            if (entries.isEmpty()) {
                item { Text(stringResource(R.string.history_empty), color = Muted, fontSize = 15.sp) }
            }
            items(entries) { entry ->
                val source = stringResource(if (entry.automatic) R.string.history_automatic else R.string.history_manual)
                val what = entry.kinds.map { stringResource(it.labelRes()) }.joinToString(", ")
                val count = pluralStringResource(R.plurals.history_items, entry.itemsRemoved, entry.itemsRemoved)
                ResultRow(
                    title = dateFormat.format(entry.time),
                    // Android's own cache clear doesn't report a count, so none is shown for it.
                    subtitle = listOfNotNull(
                        source,
                        stringResource(R.string.history_incomplete).takeIf { !entry.complete },
                        what.ifEmpty { null },
                        count.takeIf { CleanupKind.APP_CACHES !in entry.kinds },
                    ).joinToString("  ·  "),
                    amount = formatBytes(entry.freedBytes),
                    safe = true,
                )
            }
            // Last, so landing on the list from the menu can't put focus on it.
            if (entries.isNotEmpty()) {
                item { TvTextButton(onClick = onClear) { Text(stringResource(R.string.history_clear)) } }
            }
        }
    }
}

private fun CleanupKind.labelRes(): Int = when (this) {
    CleanupKind.OWN_CACHE -> R.string.this_app_cache
    CleanupKind.APP_CACHES -> R.string.all_app_caches
    CleanupKind.SWEEP_FOLDERS -> R.string.schedule_clean_sweep
    CleanupKind.SWEEP_DEVICE -> R.string.schedule_clean_device_sweep
    CleanupKind.SWEEP_DRIVES -> R.string.schedule_clean_drive_sweep
    CleanupKind.INSTALLERS -> R.string.schedule_clean_installed_apks
    CleanupKind.TRASH -> R.string.schedule_clean_trash
    CleanupKind.FILES -> R.string.large_files
    CleanupKind.DUPLICATES -> R.string.duplicates
    CleanupKind.LEFTOVERS -> R.string.leftovers
    CleanupKind.OLD_ITEMS -> R.string.old_items
}

/** "Last run: … · Next run: about …" for the Settings card; null while no schedule is set. */
@Composable
private fun scheduleTimesText(frequency: CleanupFrequency, lastRun: Long, nextRun: Long?): String? {
    if (frequency == CleanupFrequency.OFF) return null
    val format = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    val last = if (lastRun > 0) format.format(lastRun) else stringResource(R.string.history_never)
    val next = nextRun?.let { stringResource(R.string.schedule_next_run, format.format(it)) }
        ?: stringResource(R.string.schedule_next_run_unknown)
    return stringResource(R.string.schedule_last_run, last) + "  ·  " + next
}

/** A time of day (minutes after midnight) in the TV's own short format, e.g. "3:00 AM" or "03:00". */
private fun formatMinuteOfDay(minuteOfDay: Int): String {
    val calendar = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, minuteOfDay / 60)
        set(Calendar.MINUTE, minuteOfDay % 60)
    }
    return DateFormat.getTimeInstance(DateFormat.SHORT).format(calendar.time)
}

@Composable
private fun scheduleStatusText(frequency: CleanupFrequency, minuteOfDay: Int): String {
    val time = formatMinuteOfDay(minuteOfDay)
    return when (frequency) {
        CleanupFrequency.OFF -> stringResource(R.string.freq_off)
        CleanupFrequency.DAILY -> stringResource(R.string.schedule_at, stringResource(R.string.freq_daily), time)
        CleanupFrequency.WEEKLY -> stringResource(R.string.schedule_at, stringResource(R.string.freq_weekly), time)
        CleanupFrequency.MONTHLY -> stringResource(R.string.schedule_at, stringResource(R.string.freq_monthly), time)
    }
}

@Composable
private fun ScheduleDialog(
    current: CleanupFrequency,
    options: ScheduleOptions,
    minuteOfDay: Int,
    hasFolders: Boolean,
    hasStorageAccess: Boolean,
    onDismiss: () -> Unit,
    onSave: (CleanupFrequency, ScheduleOptions, Int) -> Unit,
) {
    var frequency by remember { mutableStateOf(current) }
    var time by remember { mutableIntStateOf(minuteOfDay) }
    var selected by remember { mutableStateOf(options) }
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    // The explanation at the bottom has nothing focusable, so D-pad focus alone never scrolls
    // to it; reaching Save brings it into view. (Not Cancel: it takes focus on open, and the
    // dialog should open at the top.)
    val revealBottom = Modifier.onFocusChanged {
        if (it.isFocused) scope.launch { scrollState.animateScrollTo(scrollState.maxValue) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.schedule_title)) },
        text = {
            Column(Modifier.verticalScroll(scrollState)) {
                Text(stringResource(R.string.schedule_frequency_label), color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SelectableChip(stringResource(R.string.freq_off), frequency == CleanupFrequency.OFF) { frequency = CleanupFrequency.OFF }
                    SelectableChip(stringResource(R.string.freq_daily), frequency == CleanupFrequency.DAILY) { frequency = CleanupFrequency.DAILY }
                    SelectableChip(stringResource(R.string.freq_weekly), frequency == CleanupFrequency.WEEKLY) { frequency = CleanupFrequency.WEEKLY }
                    SelectableChip(stringResource(R.string.freq_monthly), frequency == CleanupFrequency.MONTHLY) { frequency = CleanupFrequency.MONTHLY }
                }
                // Time and extras only matter when something is scheduled; hiding them keeps "Off" simple.
                if (frequency != CleanupFrequency.OFF) {
                    Spacer(Modifier.height(20.dp))
                    Text(stringResource(R.string.schedule_time_label), color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    // Steppers rather than a clock-face picker: easy to work with a D-pad.
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SelectableChip("◀", selected = false) { time = ScheduleTiming.step(time, -1) }
                        Text(
                            formatMinuteOfDay(time),
                            color = Color.White,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.widthIn(min = 110.dp),
                        )
                        SelectableChip("▶", selected = false) { time = ScheduleTiming.step(time, 1) }
                    }
                    Spacer(Modifier.height(20.dp))
                    Text(stringResource(R.string.schedule_also_clean), color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    CleanupOptionsList(selected, hasFolders, hasStorageAccess) { selected = it }
                }
                Spacer(Modifier.height(20.dp))
                Text(stringResource(R.string.schedule_footer), color = Muted, fontSize = 13.sp)
            }
        },
        confirmButton = {
            TvButton(
                modifier = revealBottom,
                // Options that can't run (missing folder or access) are saved as off.
                onClick = { onSave(frequency, selected.availableOnly(hasFolders, hasStorageAccess), time) },
            ) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TvTextButton(modifier = Modifier.focusRequester(rememberInitialFocus()), onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/**
 * Overview's Review Clean-up: runs clean-up now with all items selected by default and fully interactive toggles.
 */
@Composable
private fun ReviewCleanupDialog(
    hasDrives: Boolean,
    hasFolders: Boolean,
    hasStorageAccess: Boolean,
    onDismiss: () -> Unit,
    onRequireStorage: () -> Unit,
    onClean: (ScheduleOptions) -> Unit,
) {
    val hasAppCaches = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    var selected by remember {
        mutableStateOf(
            ScheduleOptions(
                appCaches = hasAppCaches,
                // Only pre-ticked once there are folders to sweep, so the default Clean Now
                // doesn't detour into adding one.
                sweepFolders = hasFolders,
                // USB and SD drives stay unticked: they may be shared with other computers.
                sweepDevice = true,
                installedApks = true,
                trash = TRASH_SUPPORTED,
            )
        )
    }
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()
    // As in the schedule dialog: focusing Clean Now scrolls the footer into view.
    val revealBottom = Modifier.onFocusChanged {
        if (it.isFocused) scope.launch { scrollState.animateScrollTo(scrollState.maxValue) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.review_cleanup)) },
        text = {
            Column(Modifier.verticalScroll(scrollState)) {
                CleanupOptionsList(selected, hasFolders, hasStorageAccess, showAppCaches = true, allAvailable = true, showDrives = hasDrives) { selected = it }
                Spacer(Modifier.height(20.dp))
                Text(stringResource(R.string.review_footer), color = Muted, fontSize = 13.sp)
            }
        },
        confirmButton = {
            TvButton(
                modifier = revealBottom,
                onClick = {
                    val needsStorage = selected.sweepDevice || selected.sweepDrives || selected.trash || selected.appCaches ||
                        (selected.installedApks && !hasFolders)
                    if (needsStorage && !hasStorageAccess) {
                        onDismiss()
                        onRequireStorage()
                    } else {
                        onClean(selected.availableOnly(hasFolders, hasStorageAccess, hasAppCaches))
                    }
                },
            ) { Text(stringResource(R.string.clean_now)) }
        },
        // Cancel takes focus on open, so a stray OK press deletes nothing.
        dismissButton = { TvTextButton(modifier = Modifier.focusRequester(rememberInitialFocus()), onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** The cleanup options list, plus a hint when some can't run. */
@Composable
private fun CleanupOptionsList(
    selected: ScheduleOptions,
    hasFolders: Boolean,
    hasStorageAccess: Boolean,
    showAppCaches: Boolean = false,
    allAvailable: Boolean = false,
    /** The schedule always offers drives, since one may simply be unplugged right now. */
    showDrives: Boolean = DRIVES_SUPPORTED,
    onChange: (ScheduleOptions) -> Unit,
) {
    val av = allAvailable || hasStorageAccess
    val avInstallers = allAvailable || hasStorageAccess || hasFolders
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (showAppCaches && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ScheduleToggle(stringResource(R.string.all_app_caches), selected.appCaches, available = av) {
                onChange(selected.copy(appCaches = !selected.appCaches))
            }
        }
        // Only offered once a custom folder has been added (Settings > Add Folder).
        if (hasFolders) {
            ScheduleToggle(stringResource(R.string.schedule_clean_sweep), selected.sweepFolders, available = true) {
                onChange(selected.copy(sweepFolders = !selected.sweepFolders))
            }
        }
        ScheduleToggle(stringResource(R.string.schedule_clean_device_sweep), selected.sweepDevice, available = av) {
            onChange(selected.copy(sweepDevice = !selected.sweepDevice))
        }
        if (showDrives) {
            ScheduleToggle(stringResource(R.string.schedule_clean_drive_sweep), selected.sweepDrives, available = av) {
                onChange(selected.copy(sweepDrives = !selected.sweepDrives))
            }
        }
        ScheduleToggle(stringResource(R.string.schedule_clean_installed_apks), selected.installedApks, available = avInstallers) {
            onChange(selected.copy(installedApks = !selected.installedApks))
        }
        if (TRASH_SUPPORTED) {
            ScheduleToggle(stringResource(R.string.schedule_clean_trash), selected.trash, available = av) {
                onChange(selected.copy(trash = !selected.trash))
            }
        }
    }
    if (showDrives) {
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.drive_sweep_hint), color = Muted, fontSize = 13.sp)
    }
    if (!allAvailable && (!hasStorageAccess || (showAppCaches && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R))) {
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.schedule_unavailable_hint), color = Muted, fontSize = 13.sp)
    }
}

/** Android's trash only exists from Android 11. */
private val TRASH_SUPPORTED = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

/** TeeVClean can only write to USB and SD drives directly from Android 11. */
private val DRIVES_SUPPORTED = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

/** These options with the ones that can't run here turned off. */
private fun ScheduleOptions.availableOnly(hasFolders: Boolean, hasStorageAccess: Boolean, hasAppCaches: Boolean = false) = ScheduleOptions(
    appCaches = appCaches && hasStorageAccess && hasAppCaches,
    sweepFolders = sweepFolders && hasFolders,
    sweepDevice = sweepDevice && hasStorageAccess,
    sweepDrives = sweepDrives && hasStorageAccess && DRIVES_SUPPORTED,
    installedApks = installedApks && (hasStorageAccess || hasFolders),
    trash = trash && hasStorageAccess && TRASH_SUPPORTED,
)

/**
 * Folder picker over shared storage and connected [drives] for TVs without the system one; needs all-files access.
 * Hidden folders and Android/ (other apps' private data) are left out. Focus moves to the first
 * row whenever the folder changes, since the focused row disappears with the old listing.
 */
@Composable
private fun FolderBrowserDialog(drives: List<DriveSummary>, onDismiss: () -> Unit, onPick: (File) -> Unit) {
    val internalRoot = remember { Environment.getExternalStorageDirectory() }
    val internalName = stringResource(R.string.internal_storage)
    val volumes = listOf(internalRoot to internalName) + drives.map { File(it.path) to it.name }
    val roots = volumes.map { it.first }
    // Null is the list of volumes, which only exists while a drive is connected.
    var chosen by remember { mutableStateOf(if (drives.isEmpty()) internalRoot else null) }
    // Back to the start when the drive being browsed is unplugged.
    val current = chosen?.takeIf { folder -> roots.any { folder.startsWith(it) } }
        ?: internalRoot.takeIf { drives.isEmpty() }
    val folders = remember(current, drives) {
        current?.listFiles().orEmpty()
            .filter { it.isDirectory && !it.name.startsWith(".") && !(current in roots && it.name.equals("Android", ignoreCase = true)) }
            .sortedBy { it.name.lowercase() }
            .map { it to it.name }
            .takeIf { current != null } ?: volumes
    }
    val canGoUp = current != null && (current !in roots || drives.isNotEmpty())
    val firstFocus = key(current) { rememberInitialFocus() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.folder_browser_title)) },
        text = {
            Column {
                val location = current?.let { folderDisplayName(Uri.fromFile(it).toString()) } ?: stringResource(R.string.folder_browser_volumes)
                Text(location, color = Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(10.dp))
                LazyColumn(Modifier.heightIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (canGoUp) {
                        item(key = "up") {
                            FolderRow("‹  " + stringResource(R.string.folder_browser_up), Modifier.focusRequester(firstFocus)) {
                                chosen = if (current in roots) null else current.parentFile
                            }
                        }
                    }
                    items(folders, key = { (folder, _) -> folder.path }) { (folder, name) ->
                        val modifier = if (!canGoUp && folder == folders.first().first) Modifier.focusRequester(firstFocus) else Modifier
                        FolderRow(name, modifier) { chosen = folder }
                    }
                    if (folders.isEmpty()) {
                        item(key = "empty") { Text(stringResource(R.string.folder_browser_empty), color = Muted, fontSize = 14.sp) }
                    }
                }
            }
        },
        confirmButton = {
            // The list of volumes isn't a folder, so there is nothing to use yet.
            if (current != null) {
                // With nothing to list at the top level, start on the button instead.
                val modifier = if (!canGoUp && folders.isEmpty()) Modifier.focusRequester(firstFocus) else Modifier
                TvButton(modifier = modifier, onClick = { onPick(current) }) { Text(stringResource(R.string.folder_browser_use)) }
            }
        },
        dismissButton = { TvTextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun FolderRow(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    Text(
        label,
        color = if (focused) Ink else Color.White,
        fontSize = 16.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (focused) Lime else PanelLight)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    )
}

/** An on/off option in a dialog; a tick marks it as on, since chip colour alone is easy to miss. */
@Composable
private fun ScheduleToggle(label: String, on: Boolean, available: Boolean, onFlip: () -> Unit) {
    val active = on && available
    SelectableChip(if (active) "✓  $label" else label, selected = active, enabled = available, onClick = onFlip)
}

/** Offered when a TV's system folder picker is missing or returns nothing on Android 7-10. */
@Composable
private fun FolderBrowserFallbackDialog(onDismiss: () -> Unit, onUseOwnBrowser: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.own_browser_title)) },
        text = { Text(stringResource(R.string.own_browser_desc)) },
        confirmButton = { TvButton(onClick = onUseOwnBrowser) { Text(stringResource(R.string.use_own_browser)) } },
        dismissButton = { TvTextButton(modifier = Modifier.focusRequester(rememberInitialFocus()), onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun SweepDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.temp_and_logs)) },
        text = { Text(stringResource(R.string.confirm_sweep_desc)) },
        confirmButton = { TvButton(onClick = onConfirm) { Text(stringResource(R.string.action_sweep)) } },
        dismissButton = { TvTextButton(modifier = Modifier.focusRequester(rememberInitialFocus()), onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun FilterDialog(
    current: FileFilter,
    onDismiss: () -> Unit,
    onSave: (FileFilter) -> Unit,
) {
    var filter by remember { mutableStateOf(current) }
    val sizeOptions = listOf(
        50L * 1024 * 1024 to stringResource(R.string.filter_size_unit_mb, 50),
        100L * 1024 * 1024 to stringResource(R.string.filter_size_unit_mb, 100),
        500L * 1024 * 1024 to stringResource(R.string.filter_size_unit_mb, 500),
        1L * 1024 * 1024 * 1024 to stringResource(R.string.filter_size_unit_gb, 1),
        2L * 1024 * 1024 * 1024 to stringResource(R.string.filter_size_unit_gb, 2)
    )
    val ageOptions = listOf(
        7 to pluralStringResource(R.plurals.filter_age_unit_days, 7, 7),
        14 to pluralStringResource(R.plurals.filter_age_unit_days, 14, 14),
        30 to pluralStringResource(R.plurals.filter_age_unit_days, 30, 30),
        90 to pluralStringResource(R.plurals.filter_age_unit_days, 90, 90)
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.filter_settings)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.filter_min_size), color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    sizeOptions.forEach { (size, label) ->
                        SelectableChip(label, filter.minSize == size) { filter = filter.copy(minSize = size) }
                    }
                }
                Spacer(Modifier.height(18.dp))
                Text(stringResource(R.string.filter_min_age), color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ageOptions.forEach { (days, label) ->
                        SelectableChip(label, filter.minAgeDays == days) { filter = filter.copy(minAgeDays = days) }
                    }
                }
                Spacer(Modifier.height(18.dp))
                ScheduleToggle(stringResource(R.string.filter_show_installers), filter.showInstallers, available = true) {
                    filter = filter.copy(showInstallers = !filter.showInstallers)
                }
            }
        },
        confirmButton = { TvButton(onClick = { onSave(filter) }) { Text(stringResource(R.string.save)) } },
        dismissButton = { TvTextButton(modifier = Modifier.focusRequester(rememberInitialFocus()), onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun CleanupResultDialog(result: CleanupResult, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            val nothingDeleted = result.itemsRemoved == 0 && result.itemsFailed > 0
            Text(stringResource(if (nothingDeleted) R.string.cleanup_not_deleted else R.string.cleanup_complete))
        },
        text = {
            Column {
                if (result.itemsRemoved > 0) {
                    Text(pluralStringResource(R.plurals.cleanup_freed, result.itemsRemoved, formatBytes(result.freedBytes), result.itemsRemoved))
                } else if (result.itemsFailed == 0) {
                    Text(stringResource(R.string.cleanup_nothing))
                }
                if (result.itemsFailed > 0) {
                    Text(pluralStringResource(R.plurals.cleanup_failed, result.itemsFailed, result.itemsFailed), color = Warning)
                }
            }
        },
        confirmButton = { TvButton(modifier = Modifier.focusRequester(rememberInitialFocus()), onClick = onDismiss) { Text(stringResource(R.string.done)) } },
    )
}

private const val RARELY_USED_DAYS = 90L
private const val STATE_FREE_BEFORE_CACHE_CLEAR = "free_before_cache_clear"

private fun openUsageAccessSettings(context: Context) {
    try {
        context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, R.string.usage_settings_unavailable, Toast.LENGTH_LONG).show()
    }
}

/**
 * When an app was last used. With usage access, no date means no use within the whole usage
 * window rather than "unknown".
 */
@Composable
private fun lastUsedText(timestamp: Long, hasUsageAccess: Boolean): String =
    if (timestamp == 0L) {
        stringResource(if (hasUsageAccess) R.string.not_used_recently else R.string.last_used_unavailable)
    } else {
        stringResource(R.string.last_used_at, DateFormat.getDateInstance(DateFormat.MEDIUM).format(timestamp))
    }


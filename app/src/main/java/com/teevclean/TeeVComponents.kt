package com.teevclean

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.net.URLDecoder
import java.text.DateFormat
import kotlin.math.roundToInt

val Ink = Color(0xFF101311)
val Panel = Color(0xFF191E1A)
val PanelLight = Color(0xFF232B25)
val Lime = Color(0xFFB7F35B)
val Muted = Color(0xFF9BA79C)
val Warning = Color(0xFFFFB74D)

/** Used share of storage above which TeeVClean warns about low space. */
const val LOW_SPACE_FRACTION = 0.85f

/**
 * The app's colours as a Material scheme. Screens set their colours directly, but dialogs take
 * theirs from the theme; without this they use Material's light defaults, where the app's white
 * headings and grey buttons are hard to read.
 */
private val TeeVColors = darkColorScheme(
    primary = Lime,
    onPrimary = Ink,
    background = Ink,
    onBackground = Color.White,
    surface = Panel,
    onSurface = Color.White,
    // Dialog background and body text.
    surfaceContainerHigh = Panel,
    onSurfaceVariant = Muted,
)

@Composable
fun TeeVTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = TeeVColors, content = content)
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
fun Sidebar(selected: Screen, selectedFocus: FocusRequester, onSelect: (Screen) -> Unit) {
    // Sub-screens without their own menu item highlight, and land focus on, the item they are
    // reached from, so the menu always shows where the user is.
    val menuItem = when (selected) {
        Screen.DUPLICATES, Screen.LEFTOVERS, Screen.OLD_ITEMS -> Screen.CLEAN
        Screen.BREAKDOWN, Screen.HISTORY -> Screen.OVERVIEW
        else -> selected
    }
    Column(
        Modifier
            .width(210.dp)
            .fillMaxHeight()
            // D-pad Left from the content lands on the current screen's item rather than
            // whichever item happens to be nearest. Redirecting here, instead of calling
            // requestFocus from onFocusChanged mid-move, keeps the move from being cancelled
            // and focus snapping back into the content.
            .focusProperties { onEnter = { selectedFocus.requestFocus() } }
            .focusGroup()
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(38.dp).clip(RoundedCornerShape(12.dp)).background(Lime), contentAlignment = Alignment.Center) { Text("✓", color = Ink, fontSize = 25.sp, fontWeight = FontWeight.Bold) }
            Spacer(Modifier.width(12.dp)); Text("TeeV", color = Color.White, fontSize = 25.sp, fontWeight = FontWeight.Bold); Text("Clean", color = Lime, fontSize = 25.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(32.dp))
        Screen.entries
            .filter { it != Screen.SETTINGS && it != Screen.DUPLICATES && it != Screen.LEFTOVERS && it != Screen.OLD_ITEMS && it != Screen.BREAKDOWN && it != Screen.HISTORY }
            .forEach { screen -> NavItem(screen, menuItem, onSelect, selectedFocus.takeIf { screen == menuItem }) }
        Spacer(Modifier.weight(1f))
        NavItem(Screen.SETTINGS, menuItem, onSelect, selectedFocus.takeIf { menuItem == Screen.SETTINGS })
        Text(stringResource(R.string.version_footer, BuildConfig.VERSION_NAME), color = Muted, fontSize = 13.sp, letterSpacing = 1.sp, modifier = Modifier.padding(start = 18.dp, top = 12.dp))
    }
}

@Composable
fun NavItem(screen: Screen, selected: Screen, onSelect: (Screen) -> Unit, focusRequester: FocusRequester? = null) {
    val active = screen == selected
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    Row(
        Modifier
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .fillMaxWidth()
            .padding(vertical = 5.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (isFocused) PanelLight.copy(alpha = 0.8f) else if (active) PanelLight else Color.Transparent)
            .border(
                if (isFocused) 2.dp else if (active) 1.dp else 0.dp,
                if (isFocused) Lime else if (active) Lime.copy(alpha = .35f) else Color.Transparent,
                RoundedCornerShape(14.dp)
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = { onSelect(screen) }
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .width(4.dp)
                .height(34.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(if (active) Lime else Color.Transparent)
        )
        Icon(
            imageVector = screen.icon,
            contentDescription = stringResource(screen.labelRes),
            tint = if (isFocused || active) Color.White else Muted,
            modifier = Modifier.padding(start = 14.dp).size(18.dp)
        )
        Text(
            stringResource(screen.labelRes),
            color = if (active || isFocused) Color.White else Muted,
            fontSize = 15.sp,
            fontWeight = if (active || isFocused) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp)
        )
    }
}

@Composable
fun ResultRow(title: String, subtitle: String, amount: String, safe: Boolean) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(if (isFocused) PanelLight else Panel)
            .border(
                if (isFocused) 2.dp else 0.dp,
                if (isFocused) Lime else Color.Transparent,
                RoundedCornerShape(18.dp),
            )
            .focusable(interactionSource = interactionSource)
            .padding(22.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = Muted, fontSize = 15.sp)
        }
        Text(amount, color = if (safe) Lime else Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun ActionRow(title: String, subtitle: String, action: String, onClick: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(if (isFocused) PanelLight else Panel)
            .border(
                if (isFocused) 2.dp else 0.dp,
                if (isFocused) Lime else Color.Transparent,
                RoundedCornerShape(18.dp),
            )
            // Clickable before padding, so the whole card is the click and focus target and
            // D-pad scrolling brings all of it (border included) into view.
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .padding(22.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = Muted, fontSize = 15.sp)
        }
        Text(action, color = Lime, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.width(14.dp))
        Text("›", color = Muted, fontSize = 26.sp)
    }
}

/** The primary shared-storage root, /storage/emulated/<user>, with or without a trailing slash. */
private val INTERNAL_STORAGE_ROOT = Regex("^/storage/emulated/\\d+/?")

@Composable
fun SelectableChip(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val base = Modifier
        .clip(RoundedCornerShape(10.dp))
        .background(if (!enabled) Panel else if (selected) Lime else PanelLight)
        .border(
            if (isFocused) 2.dp else 0.dp,
            if (isFocused) Color.White else Color.Transparent,
            RoundedCornerShape(10.dp),
        )
    val interactive = if (enabled) {
        base.clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
    } else {
        base
    }
    Box(interactive.padding(horizontal = 16.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
        Text(
            label,
            color = if (selected && enabled) Ink else if (enabled) Color.White else Muted,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
fun SelectableFileRow(title: String, subtitle: String, amount: String, selected: Boolean, onToggle: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(if (isFocused) PanelLight else Panel)
            .border(
                if (isFocused || selected) 2.dp else 0.dp,
                if (selected) Lime else if (isFocused) Color.White else Color.Transparent,
                RoundedCornerShape(18.dp),
            )
            .clickable(interactionSource = interactionSource, indication = null, onClick = onToggle)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(26.dp).clip(RoundedCornerShape(7.dp)).background(if (selected) Lime else PanelLight),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) Text("✓", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.width(18.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(amount, color = Lime, fontSize = 16.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun FeatureCard(
    title: String,
    subtitle: String,
    badge: String,
    amount: String,
    icon: ImageVector,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(if (isFocused) PanelLight else Panel)
            .border(
                if (isFocused) 2.dp else 0.dp,
                if (isFocused) Lime else Color.Transparent,
                RoundedCornerShape(18.dp)
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            )
            .padding(20.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(48.dp).clip(RoundedCornerShape(14.dp)).background(Color(0xFF29352A)), contentAlignment = Alignment.Center) { Icon(icon, contentDescription = title, tint = Lime, modifier = Modifier.size(22.dp)) }
        Spacer(Modifier.width(18.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                if (badge.isNotEmpty()) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        badge.uppercase(),
                        color = Ink,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Black,
                        modifier = Modifier.clip(RoundedCornerShape(4.dp)).background(Lime).padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
            Text(subtitle, color = Muted, fontSize = 14.sp)
        }
        Text(amount, color = Lime, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.width(22.dp))
        Text("›", color = Muted, fontSize = 28.sp)
    }
}

@Composable
fun StorageCard(
    storage: StorageSummary,
    history: CleanupHistory,
    cleanupButtonFocus: FocusRequester = remember { FocusRequester() },
    onClean: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Panel).padding(27.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text(stringResource(R.string.storage_health_label), color = Lime, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp); Spacer(Modifier.height(10.dp)); Text(formatBytes(storage.used), color = Color.White, fontSize = 42.sp, fontWeight = FontWeight.Bold); Text(stringResource(R.string.used_of_total, formatBytes(storage.used), formatBytes(storage.total)), color = Muted, fontSize = 15.sp) }
            Column(horizontalAlignment = Alignment.End) {
                Text(formatBytes(storage.free), color = Lime, fontSize = 25.sp, fontWeight = FontWeight.Bold)
                Text(stringResource(R.string.available_space_label), color = Muted, fontSize = 13.sp)
                Spacer(Modifier.height(14.dp))
                TvButton(modifier = Modifier.focusRequester(cleanupButtonFocus), onClick = onClean) { Text(stringResource(R.string.review_cleanup)) }
            }
        }
        Spacer(Modifier.height(20.dp)); Box(Modifier.fillMaxWidth().height(9.dp).clip(RoundedCornerShape(5.dp)).background(Color(0xFF303930))) { Box(Modifier.fillMaxWidth(storage.fraction).fillMaxHeight().background(if (storage.fraction > LOW_SPACE_FRACTION) Warning else Lime)) }

        Spacer(Modifier.height(20.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val lastRun = if (history.lastRun == 0L) {
                stringResource(R.string.history_never)
            } else {
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(history.lastRun)
            }
            Text(
                text = stringResource(R.string.history_last_run, lastRun) + "  •  " +
                    pluralStringResource(R.plurals.history_total_freed, history.totalItems, formatBytes(history.totalFreedBytes), history.totalItems),
                color = Muted,
                fontSize = 14.sp
            )
        }
    }
}

@Composable
fun SettingsScreen(
    scheduleSummary: String,
    /** Last and next automatic run, shown under the summary while a schedule is set. */
    scheduleTimes: String?,
    customFolders: List<String>,
    /** Folders TeeVClean couldn't open; clean-up skips them until they are back. */
    missingFolders: Set<String>,
    access: AccessState,
    appVersion: String,
    storageAlertOn: Boolean,
    onSetStorageAlert: (Boolean) -> Unit,
    onEditSchedule: () -> Unit,
    onEnableUsage: () -> Unit,
    onEnableStorage: () -> Unit,
    onEnableAllFiles: () -> Unit,
    onAddFolder: () -> Unit,
    onRemoveFolder: (String) -> Unit,
) {
    // Removing a folder also gives up its access grant, so it is confirmed like a delete.
    var pendingRemoval by remember { mutableStateOf<String?>(null) }
    pendingRemoval?.let { folder ->
        AlertDialog(
            onDismissRequest = { pendingRemoval = null },
            title = { Text(stringResource(R.string.confirm_remove_folder)) },
            text = { Text(stringResource(R.string.confirm_remove_folder_desc, folderDisplayName(folder))) },
            confirmButton = {
                TvButton(onClick = {
                    pendingRemoval = null
                    onRemoveFolder(folder)
                }) { Text(stringResource(R.string.remove_folder)) }
            },
            dismissButton = {
                TvTextButton(modifier = Modifier.focusRequester(rememberInitialFocus()), onClick = { pendingRemoval = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    ScreenScaffold(stringResource(R.string.settings)) {
        ScreenList(spacing = 18.dp) {
            item {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Panel).padding(20.dp)) {
                    Text(stringResource(R.string.settings_cleanup_schedule), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(scheduleSummary, color = Muted)
                            if (scheduleTimes != null) {
                                Spacer(Modifier.height(4.dp))
                                Text(scheduleTimes, color = Muted, fontSize = 14.sp)
                            }
                        }
                        TvButton(onClick = onEditSchedule) {
                            Text(stringResource(R.string.schedule_change))
                        }
                    }
                }
            }
            item {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Panel).padding(20.dp)) {
                    Text(stringResource(R.string.storage_alert), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(12.dp))
                    // On, but blocked in Android's settings: offer the way back instead of claiming it works.
                    val blocked = storageAlertOn && !access.notifications
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 16.dp)) {
                            Text(
                                stringResource(if (blocked) R.string.storage_alert_blocked else if (storageAlertOn) R.string.storage_alert_on else R.string.freq_off),
                                color = if (blocked) Warning else Muted,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(stringResource(R.string.storage_alert_desc, (LOW_SPACE_FRACTION * 100).roundToInt()), color = Muted, fontSize = 13.sp)
                        }
                        if (blocked) {
                            TvButton(onClick = { onSetStorageAlert(true) }) { Text(stringResource(R.string.storage_alert_allow_btn)) }
                            Spacer(Modifier.width(12.dp))
                        }
                        TvButton(onClick = { onSetStorageAlert(!storageAlertOn) }) {
                            Text(stringResource(if (storageAlertOn) R.string.turn_off else R.string.turn_on))
                        }
                    }
                }
            }
            item {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Panel).padding(20.dp)) {
                    Text(stringResource(R.string.settings_permissions), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(12.dp))
                    PermissionRow(
                        stringResource(R.string.settings_usage_access),
                        stringResource(R.string.settings_usage_access_desc),
                        granted = access.usage,
                        onClick = onEnableUsage,
                    )
                    Spacer(Modifier.height(16.dp))
                    PermissionRow(
                        stringResource(R.string.settings_storage_access),
                        stringResource(R.string.settings_storage_access_desc),
                        granted = access.folders,
                        onClick = onEnableStorage,
                    )
                    Spacer(Modifier.height(16.dp))
                    PermissionRow(
                        stringResource(R.string.settings_all_files_access),
                        stringResource(R.string.settings_all_files_access_desc),
                        granted = access.allFiles,
                        onClick = onEnableAllFiles,
                    )
                }
            }
            item {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Panel).padding(20.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.settings_scanned_folders), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(4.dp))
                            Text(stringResource(R.string.settings_scanned_folders_desc), color = Muted, fontSize = 13.sp)
                        }
                        TvButton(onClick = onAddFolder) {
                            Text(stringResource(R.string.add_folder))
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    if (customFolders.isEmpty()) {
                        Text(stringResource(R.string.settings_no_folders), color = Muted, modifier = Modifier.padding(vertical = 8.dp))
                    } else {
                        customFolders.forEach { folder -> key(folder) {
                            val displayName = folderDisplayName(folder)
                            val interactionSource = remember { MutableInteractionSource() }
                            val isFocused by interactionSource.collectIsFocusedAsState()

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (isFocused) PanelLight else Color.Transparent)
                                    .border(if (isFocused) 2.dp else 0.dp, if (isFocused) Lime else Color.Transparent, RoundedCornerShape(12.dp))
                                    .clickable(interactionSource = interactionSource, indication = null) {
                                        pendingRemoval = folder
                                    }
                                    .padding(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Text("📁 $displayName", color = if (isFocused) Color.White else Muted, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (folder in missingFolders) {
                                    Text(stringResource(R.string.folder_not_found), color = Warning, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    Spacer(Modifier.width(12.dp))
                                }
                                Text(stringResource(R.string.remove_folder), color = Color.Red, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                        } }
                    }
                }
            }
            item {
                val interactionSource = remember { MutableInteractionSource() }
                val isFocused by interactionSource.collectIsFocusedAsState()
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Panel)
                        .border(if (isFocused) 2.dp else 0.dp, if (isFocused) Lime else Color.Transparent, RoundedCornerShape(18.dp))
                        .focusable(interactionSource = interactionSource)
                        .padding(20.dp)
                ) {
                    Text(stringResource(R.string.settings_about), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.about_version, appVersion), color = Muted, fontSize = 14.sp)
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.settings_privacy_policy), color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    Text(stringResource(R.string.privacy_desc), color = Muted, fontSize = 13.sp)
                }
            }
        }
    }
}

/** One special-access permission in Settings: its name and status, a button, then what it is for. */
@Composable
private fun PermissionRow(title: String, description: String, granted: Boolean, onClick: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(title, color = Color.White, fontSize = 15.sp)
            Text(
                stringResource(if (granted) R.string.status_granted else R.string.status_not_granted),
                color = if (granted) Lime else Warning,
                fontSize = 13.sp,
            )
        }
        TvButton(onClick = onClick) {
            Text(stringResource(if (granted) R.string.action_open else R.string.enable))
        }
    }
    Spacer(Modifier.height(8.dp))
    Text(description, color = Muted, fontSize = 13.sp)
}

/**
 * Requests focus, ignoring the cases where Compose can't grant it yet (requester not attached,
 * nothing focusable inside). Losing focus on a TV is recoverable; crashing is not.
 */
fun FocusRequester.tryRequestFocus() {
    try {
        requestFocus()
    } catch (_: IllegalStateException) {
        // Not attached to a focus target yet.
    }
}

/**
 * A [FocusRequester] that takes focus once its target is laid out. Dialogs open with nothing
 * focused on a TV, so without this the first OK press does nothing; put it on the safe choice
 * (Cancel on destructive dialogs) so a stray press can't delete anything.
 */
@Composable
fun rememberInitialFocus(): FocusRequester {
    val requester = remember { FocusRequester() }
    LaunchedEffect(requester) {
        withFrameNanos { }
        requester.tryRequestFocus()
    }
    return requester
}

/**
 * Common frame for every screen: a fixed title bar (with optional [actions] on the right) above
 * [content]. The title stays outside the scrolling list, so it remains visible however far D-pad
 * focus scrolls the list, and every screen starts at the same top edge.
 */
@Composable
fun ScreenScaffold(
    title: String,
    description: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 16.dp)) {
                Text(title, color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (description != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(description, color = Muted, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically, content = actions)
        }
        Spacer(Modifier.height(18.dp))
        content()
    }
}

/** The scrolling body of a [ScreenScaffold]; takes all the height left under the title bar. */
@Composable
fun ColumnScope.ScreenList(spacing: Dp = 12.dp, content: LazyListScope.() -> Unit) {
    LazyColumn(
        Modifier.weight(1f).fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(spacing),
        // Room below the last row so its focus border isn't flush with the screen's safe edge.
        contentPadding = PaddingValues(bottom = 8.dp),
        content = content,
    )
}

/**
 * Readable name for a granted tree Uri, e.g. `content://…/tree/primary%3AMovies%2FTV` -> `Movies/TV`.
 * The tree id is percent-encoded, so it is decoded before taking the path after the volume prefix.
 * Folders picked with TeeVClean's own browser are `file://` Uris and show their path relative to
 * internal storage.
 */
internal fun folderDisplayName(treeUri: String): String {
    if (treeUri.startsWith("file://")) {
        val path = try {
            URLDecoder.decode(treeUri.removePrefix("file://"), "UTF-8")
        } catch (_: IllegalArgumentException) {
            treeUri.removePrefix("file://")
        }
        return path.replace(INTERNAL_STORAGE_ROOT, "").trimEnd('/').ifEmpty { "Internal Storage" }
    }
    val encodedId = treeUri.substringAfter("/tree/", "").substringBefore('/').substringBefore('?')
    // Uri.encode escapes '+', so URLDecoder's '+'-as-space rule never changes a real tree id.
    val treeId = try {
        URLDecoder.decode(encodedId, "UTF-8")
    } catch (_: IllegalArgumentException) {
        encodedId
    }
    // "primary:Movies" -> "Movies"; a volume root such as "1234-ABCD:" keeps its volume name.
    return treeId.substringAfter(':').ifEmpty { treeId.substringBefore(':') }.ifEmpty { treeUri }
}

@Composable
fun LoadingOverlay(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(4.dp)) {
        LinearProgressIndicator(Modifier.fillMaxWidth(), color = Lime, trackColor = Color.Transparent)
    }
}

@Composable
fun PermissionRationale(
    title: String,
    description: String,
    onClick: () -> Unit,
    fallbackLabel: String? = null,
    onFallback: (() -> Unit)? = null
) {
    Column(
        Modifier.fillMaxSize().padding(40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(title, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(16.dp))
        Text(description, color = Muted, fontSize = 16.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(24.dp))
        TvButton(onClick = onClick) { Text(stringResource(R.string.enable)) }
        if (fallbackLabel != null && onFallback != null) {
            Spacer(Modifier.height(12.dp))
            TvTextButton(onClick = onFallback) { Text(fallbackLabel) }
        }
    }
}

@Composable
fun TvButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    Button(
        onClick = onClick,
        interactionSource = interactionSource,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (isFocused) Lime else PanelLight,
            contentColor = if (isFocused) Ink else Color.White
        ),
        modifier = modifier
            .border(
                if (isFocused) 2.dp else 0.dp,
                if (isFocused) Color.White.copy(alpha = 0.5f) else Color.Transparent,
                RoundedCornerShape(8.dp)
            ),
        shape = RoundedCornerShape(8.dp)
    ) {
        content()
    }
}

@Composable
fun TvTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    // Outlined so it reads as a button even unfocused; filled lime when focused, like TvButton.
    TextButton(
        onClick = onClick,
        interactionSource = interactionSource,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(if (isFocused) 2.dp else 1.dp, if (isFocused) Lime else Muted),
        colors = ButtonDefaults.textButtonColors(
            containerColor = if (isFocused) Lime else Color.Transparent,
            contentColor = if (isFocused) Ink else Color.White,
        ),
        modifier = modifier,
    ) {
        content()
    }
}

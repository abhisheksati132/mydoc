package com.abhisheksati.mydoc.ui.cleaner

import com.abhisheksati.mydoc.designsystem.components.AppAlertDialog

import kotlinx.coroutines.Dispatchers
import androidx.compose.runtime.produceState
import androidx.compose.runtime.getValue

import kotlinx.coroutines.withContext
import com.abhisheksati.mydoc.R
import com.abhisheksati.mydoc.util.UserMessages
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.RoundedCornerShape
import com.abhisheksati.mydoc.MyDocApp
import com.abhisheksati.mydoc.designsystem.tokens.AppSpacing
import androidx.compose.foundation.layout.PaddingValues
import com.abhisheksati.mydoc.designsystem.components.AppEmptyState
import com.abhisheksati.mydoc.designsystem.components.AppProgressIndicator
import com.abhisheksati.mydoc.designsystem.components.GlassSurface
import com.abhisheksati.mydoc.designsystem.components.showMessage
import com.abhisheksati.mydoc.designsystem.components.tonalSheen
import com.abhisheksati.mydoc.designsystem.tokens.AppRadius
import com.abhisheksati.mydoc.designsystem.tokens.AppTheme
import com.abhisheksati.mydoc.designsystem.tokens.DocumentFormatColors
import com.abhisheksati.mydoc.designsystem.tokens.LocalIsOled
import com.abhisheksati.mydoc.domain.model.StorageVolume
import com.abhisheksati.mydoc.tools.cleaner.StorageCleanScanResult
import com.abhisheksati.mydoc.tools.cleaner.StorageCleanerManager
import java.io.File
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StorageCleanerScreen(
    rootDir: File,
    onDismiss: () -> Unit,
    onFileClick: (File) -> Unit = {}
) {
    val colors = AppTheme.colors
    val typography = AppTheme.typography
    val coroutineScope = rememberCoroutineScope()
    val cleanerManager = remember { StorageCleanerManager() }
    val app = LocalContext.current.applicationContext as MyDocApp
    val resources = LocalResources.current

    var isScanning by remember { mutableStateOf(true) }
    var scanAttempt by remember { mutableIntStateOf(0) }
    var scanFailed by remember { mutableStateOf(false) }
    var excludedPaths by remember { mutableStateOf(emptySet<String>()) }
    var scannedCount by remember { mutableIntStateOf(0) }
    var currentScannedName by remember { mutableStateOf("") }
    var scanResult by remember { mutableStateOf<StorageCleanScanResult?>(null) }
    var isCleaning by remember { mutableStateOf(false) }
    var showConfirm by remember { mutableStateOf(false) }
    var cleanedBytes by remember { mutableStateOf<Long?>(null) }
    var cleanedCount by remember { mutableIntStateOf(0) }
    var cleanedDirs by remember { mutableIntStateOf(0) }
    var cleanedFoldersOnly by remember { mutableStateOf(false) }

    // Nothing is selected by default: the user has to opt in to every category before
    // anything leaves its original folder, even for a reversible move to Trash.
    var cleanTempFiles by remember { mutableStateOf(false) }
    var cleanApks by remember { mutableStateOf(false) }
    var cleanDuplicates by remember { mutableStateOf(false) }
    var cleanEmptyFolders by remember { mutableStateOf(false) }

    var duplicateKeepers by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(mapOf<String,String>()) }
    var showDuplicateReview by remember { mutableStateOf(false) }

    // Expanded states
    var expandDuplicates by remember { mutableStateOf(false) }
    var expandLargeFiles by remember { mutableStateOf(false) }

    // Start scanning on launch
    LaunchedEffect(rootDir, scanAttempt) {
        isScanning = true
        scanFailed = false
        scanResult = null
        scannedCount = 0
        currentScannedName = ""
        cleanedCount = 0
        cleanedBytes = null
        cleanedDirs = 0
        cleanedFoldersOnly = false
        cleanTempFiles = false
        cleanApks = false
        cleanDuplicates = false
        cleanEmptyFolders = false
        duplicateKeepers = emptyMap()
        excludedPaths = emptySet()
        try {
            scanResult = cleanerManager.scanDirectory(rootDir) { count, name ->
                scannedCount = count
                currentScannedName = name
            }
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            scanFailed = true
        } finally {
            isScanning = false
        }
    }

    val isOled = LocalIsOled.current

    val res = scanResult ?: StorageCleanScanResult()
    val categories = remember(res) { res.dedupedCategories() }
    // Only the extra copies go; the kept original of every duplicate group stays,
    // and queued category lists match the deduped category cards.
    val candidateFiles = remember(categories, res.duplicateGroups, duplicateKeepers, cleanTempFiles, cleanApks, cleanDuplicates) {
        buildList {
            if (cleanTempFiles) addAll(categories.tempFiles)
            if (cleanApks) addAll(categories.apkFiles)
            if (cleanDuplicates) addAll(duplicateCopies(res.duplicateGroups, duplicateKeepers))
        }.distinctBy { it.absolutePath }.filterNot { it.absolutePath in duplicateKeepers.values }
    }
    val candidateEmptyDirs = if (cleanEmptyFolders) res.emptyFolders else emptyList()
    val selectedFiles = candidateFiles.filterNot { it.absolutePath in excludedPaths }
    val selectedEmptyDirs = candidateEmptyDirs.filterNot { it.absolutePath in excludedPaths }
    val fileSizes by produceState(emptyMap<String, Long>(), res, categories) {
        value = withContext(Dispatchers.IO) {
            buildMap {
                (categories.tempFiles + categories.apkFiles + categories.largeFiles + res.duplicateGroups.flatMap { it.duplicates })
                    .forEach { putIfAbsent(it.absolutePath, it.length()) }
            }
        }
    }
    // Computed from pre-indexed sizes off the main thread.
    val selectedBytesToFree = remember(selectedFiles, fileSizes) {
        selectedFiles.sumOf { fileSizes[it.absolutePath] ?: 0L }
    }
    val hasSelection = selectedFiles.isNotEmpty() || selectedEmptyDirs.isNotEmpty()

    androidx.activity.compose.BackHandler(enabled = isCleaning) {}
    if(showDuplicateReview) DuplicateReview(res.duplicateGroups,duplicateKeepers,
        onKeep={checksum,path ->
            duplicateKeepers=if(path==null) duplicateKeepers-checksum else duplicateKeepers+(checksum to path)
            cleanDuplicates=duplicateKeepers.isNotEmpty()
        },onPreview={file ->showDuplicateReview=false;onFileClick(file)},onDismiss={showDuplicateReview=false})

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = colors.background
    ) {
        Column(
            modifier = Modifier.fillMaxSize()
        ) {
            com.abhisheksati.mydoc.designsystem.components.AppTopBar(
                title = stringResource(R.string.cleaner_title),
                subtitle = stringResource(R.string.cleaner_subtitle),
                onBack = { if (!isCleaning) onDismiss() },
                actions = {
                    if (!isScanning && !isCleaning) TextButton(onClick = { scanAttempt++ }) {
                        Text(stringResource(R.string.cleaner_rescan))
                    }
                },
                isGlass = false,
                containerColor = colors.background
            )

            // The bar is full-bleed; the 16 dp screen margin lives on the content below it so
            // the back arrow sits where every other screen puts it.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
            ) {
            Spacer(modifier = Modifier.height(16.dp))

            if (scanFailed) {
                Text(stringResource(R.string.cleaner_scan_failed), color = colors.inkMuted)
            } else if (isScanning) {
                // Scanning animation state
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        AppProgressIndicator(
                            size = 56.dp,
                            strokeWidth = 3.dp
                        )
                        Spacer(modifier = Modifier.height(20.dp))
                        Text(
                            text = stringResource(R.string.cleaner_scanning),
                            style = typography.bodyStrong,
                            color = colors.textPrimary
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = stringResource(R.string.cleaner_files_analyzed, scannedCount),
                            style = typography.label,
                            color = colors.textSecondary
                        )
                        if (currentScannedName.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = currentScannedName,
                                style = typography.micro,
                                color = colors.textSecondary.copy(alpha = 0.7f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 32.dp)
                            )
                        }
                    }
                }
            } else if (cleanedBytes != null) {
                // Cleaned success state
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(72.dp)
                                .clip(CircleShape)
                                .background(colors.accent.copy(alpha = 0.2f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = colors.accent,
                                modifier = Modifier.size(48.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = stringResource(
                                if (cleanedFoldersOnly) R.string.cleaner_removed_empty_folders
                                else R.string.cleaner_moved_to_trash
                            ),
                            style = typography.heading,
                            color = colors.textPrimary
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = if (cleanedFoldersOnly) {
                                pluralStringResource(
                                    R.plurals.cleaner_removed_empty_folders_summary,
                                    cleanedDirs,
                                    cleanedDirs
                                )
                            } else {
                                stringResource(
                                    R.string.cleaner_moved_summary,
                                    cleanedCount,
                                    StorageVolume.formatBytes(cleanedBytes ?: 0L),
                                    stringResource(R.string.cleaner_empty_trash_hint)
                                )
                            },
                            style = typography.body,
                            color = colors.textSecondary,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(24.dp))
                        Button(
                            onClick = onDismiss,
                            colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
                            shape = AppRadius.cardShape
                        ) {
                            Text(stringResource(R.string.action_done), color = colors.onAccent)
                        }
                    }
                }
            } else {
                // Results list
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(bottom = AppSpacing.paddingLarge),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    // Summary card
                    item {
                        val heroShape = AppRadius.xLargeShape
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(heroShape)
                                .background(colors.surface, heroShape)
                                .background(
                                    androidx.compose.ui.graphics.Brush.verticalGradient(
                                        listOf(colors.accent.copy(alpha = 0.15f), colors.accent.copy(alpha = 0.02f))
                                    ),
                                    heroShape
                                )
                                .tonalSheen()
                                .border(1.dp, colors.accent.copy(alpha = 0.18f), heroShape)
                                .padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(42.dp)
                                        .background(colors.accent.copy(alpha = 0.16f), AppRadius.insetShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.AutoAwesome,
                                        contentDescription = null,
                                        tint = colors.accent,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.cleaner_reclaimable),
                                        style = typography.overline,
                                        color = colors.textSecondary
                                    )
                                    Text(
                                        text = StorageVolume.formatBytes(res.totalReclaimableBytes),
                                        style = typography.display.copy(
                                            fontFeatureSettings = "tnum",
                                            letterSpacing = (-1).sp
                                        ),
                                        fontWeight = FontWeight.Bold,
                                        color = colors.accent
                                    )
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Surface(
                                    shape = AppRadius.pillShape,
                                    color = colors.accent.copy(alpha = 0.10f)
                                ) {
                                    Text(
                                        text = stringResource(R.string.cleaner_scan_files_chip, res.totalScannedFiles),
                                        style = typography.label,
                                        color = colors.accent,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                    )
                                }
                                Surface(
                                    shape = AppRadius.pillShape,
                                    color = colors.accent.copy(alpha = 0.10f)
                                ) {
                                    Text(
                                        text = stringResource(R.string.cleaner_scan_folders_chip, res.totalScannedDirectories),
                                        style = typography.label,
                                        color = colors.accent,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                    )
                                }
                            }
                            if (res.truncated) {
                                Text(
                                    text = stringResource(R.string.cleaner_scan_limited),
                                    style = typography.caption,
                                    color = colors.warning
                                )
                            }
                            if (res.duplicateScanSkips.total > 0) {
                                Text(
                                    text = stringResource(
                                        R.string.cleaner_duplicate_check_skipped,
                                        res.duplicateScanSkips.unreadable,
                                        res.duplicateScanSkips.oversized
                                    ),
                                    style = typography.caption,
                                    color = colors.warning
                                )
                            }
                        }
                    }

                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Info,
                                contentDescription = null,
                                tint = colors.textSecondary,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = stringResource(R.string.cleaner_review_explanation),
                                style = typography.caption,
                                color = colors.textSecondary
                            )
                        }
                    }

                    // Junk / Temp files item
                    if (categories.tempFiles.isNotEmpty()) {
                        item {
                            val tempBytes = remember(categories.tempFiles, fileSizes) {
                                categories.tempFiles.sumOf { fileSizes[it.absolutePath] ?: 0L }
                            }
                            CleanerCategoryCard(
                                title = stringResource(R.string.cleaner_cache_temp),
                                subtitle = stringResource(R.string.cleaner_temp_subtitle, categories.tempFiles.size, StorageVolume.formatBytes(tempBytes)),
                                icon = Icons.Outlined.DeleteSweep,
                                checked = cleanTempFiles,
                                onCheckedChange = { cleanTempFiles = it },
                                badgeColor = colors.accent
                            )
                        }
                    }

                    // Obsolete APKs
                    if (categories.apkFiles.isNotEmpty()) {
                        item {
                            val apkBytes = remember(categories.apkFiles, fileSizes) {
                                categories.apkFiles.sumOf { fileSizes[it.absolutePath] ?: 0L }
                            }
                            CleanerCategoryCard(
                                title = stringResource(R.string.cleaner_obsolete_apks),
                                subtitle = stringResource(R.string.cleaner_apk_subtitle, categories.apkFiles.size, StorageVolume.formatBytes(apkBytes)),
                                icon = Icons.Outlined.Android,
                                checked = cleanApks,
                                onCheckedChange = { cleanApks = it },
                                badgeColor = DocumentFormatColors.excelTint
                            )
                        }
                    }

                    // Duplicates
                    if (res.duplicateGroups.isNotEmpty()) {
                        item {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(AppRadius.cardShape)
                                    .background(colors.surface)
                                    .animateContentSize()
                            ) {
                                CleanerCategoryCard(
                                    title = stringResource(R.string.cleaner_duplicates),
                                    subtitle = stringResource(R.string.cleaner_dup_subtitle, res.duplicateGroups.size, StorageVolume.formatBytes(res.duplicateGroups.sumOf { it.wastedBytes })),
                                    icon = Icons.Outlined.CopyAll,
                                    checked = cleanDuplicates,
                                    onCheckedChange = {
                                        if (it && duplicateKeepers.isEmpty()) showDuplicateReview = true
                                        else cleanDuplicates = it
                                    },
                                    badgeColor = colors.warning,
                                    canExpand = true,
                                    isExpanded = expandDuplicates,
                                    onToggleExpand = { expandDuplicates = !expandDuplicates }
                                )

                                if (expandDuplicates) {
                                    Text(stringResource(R.string.cleaner_duplicate_groups_reviewed, duplicateKeepers.size),
                                        modifier=Modifier.padding(horizontal=16.dp),style=typography.caption)
                                    TextButton(onClick={showDuplicateReview=true},modifier=Modifier.padding(horizontal=8.dp)) {
                                        Text(stringResource(R.string.cleaner_review_all_duplicate_groups))
                                    }
                                }
                            }
                        }
                    }

                    // Empty Folders
                    if (res.emptyFolders.isNotEmpty()) {
                        item {
                            CleanerCategoryCard(
                                title = stringResource(R.string.cleaner_empty_dirs),
                                subtitle = stringResource(R.string.cleaner_empty_subtitle, res.emptyFolders.size),
                                icon = Icons.Outlined.FolderOff,
                                checked = cleanEmptyFolders,
                                onCheckedChange = { cleanEmptyFolders = it },
                                badgeColor = colors.textSecondary
                            )
                        }
                    }

                    // Large Files Section
                    if (categories.largeFiles.isNotEmpty()) {
                        item {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(AppRadius.cardShape)
                                    .background(colors.surface)
                                    .animateContentSize()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { expandLargeFiles = !expandLargeFiles }
                                        .padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.SdStorage,
                                        contentDescription = null,
                                        tint = colors.error,
                                        modifier = Modifier.size(24.dp)
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = stringResource(R.string.cleaner_large_files),
                                            style = typography.bodyStrong,
                                            color = colors.textPrimary
                                        )
                                        val largeBytes = remember(categories.largeFiles, fileSizes) {
                                            categories.largeFiles.sumOf { fileSizes[it.absolutePath] ?: 0L }
                                        }
                                        Text(
                                            text = stringResource(R.string.cleaner_large_subtitle, categories.largeFiles.size, StorageVolume.formatBytes(largeBytes)),
                                            style = typography.caption,
                                            color = colors.textSecondary
                                        )
                                    }
                                    Icon(
                                        imageVector = if (expandLargeFiles) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                        contentDescription = null,
                                        tint = colors.textSecondary
                                    )
                                }

                                if (expandLargeFiles) {
                                    Column(modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp)) {
                                        for (file in categories.largeFiles.take(8)) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clickable { onFileClick(file) }
                                                    .padding(vertical = 6.dp),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = file.name,
                                                    style = typography.label,
                                                    color = colors.textPrimary,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                Spacer(modifier = Modifier.width(8.dp))
                                                Text(
                                                    text = StorageVolume.formatBytes(fileSizes[file.absolutePath] ?: 0L),
                                                    style = typography.metadataStrong,
                                                    color = colors.error
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Nothing to clean state
                    if (categories.tempFiles.isEmpty() && categories.apkFiles.isEmpty() && res.duplicateGroups.isEmpty() && res.emptyFolders.isEmpty()) {
                        item {
                            AppEmptyState(
                                title = stringResource(R.string.cleaner_clean_title),
                                message = stringResource(R.string.cleaner_clean_message)
                            )
                        }
                    }

                    item { Spacer(modifier = Modifier.height(20.dp)) }
                }

                // Bottom Action Button
                if (res.tempFiles.isNotEmpty() || res.apkFiles.isNotEmpty() || res.duplicateGroups.isNotEmpty() || res.emptyFolders.isNotEmpty()) {
                    Surface(
                        shape = AppRadius.xLargeShape,
                        color = if (isOled) colors.surfaceContainerHigh else colors.surface,
                        border = androidx.compose.foundation.BorderStroke(1.dp, colors.line),
                        tonalElevation = 8.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 10.dp)
                    ) {
                        Button(
                            onClick = { showConfirm = true },
                            enabled = !isCleaning && hasSelection,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accent,
                                contentColor = colors.onAccent,
                                disabledContainerColor = colors.surfaceMuted,
                                disabledContentColor = colors.textSecondary
                            ),
                            shape = AppRadius.cardShape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp)
                                .height(52.dp)
                        ) {
                            // No explicit colors: the button's own content color is the one
                            // that knows whether this label is live or disabled.
                            if (isCleaning) {
                                CircularProgressIndicator(
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(stringResource(R.string.cleaner_cleaning), style = typography.bodyStrong)
                            } else {
                                Icon(Icons.Outlined.DeleteSweep, contentDescription = null)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = when {
                                        !hasSelection -> stringResource(R.string.cleaner_select_category)
                                        selectedFiles.isEmpty() ->
                                            stringResource(R.string.cleaner_remove_folders, selectedEmptyDirs.size)
                                        else -> stringResource(R.string.cleaner_move_to_trash_size, StorageVolume.formatBytes(selectedBytesToFree))
                                    },
                                    style = typography.bodyStrong
                                )
                            }
                        }
                    }
                }
            }
            }
        }

    if (showConfirm) {
        AppAlertDialog(
            onDismissRequest = { showConfirm = false },
            title = { Text(stringResource(R.string.cleaner_confirm_title)) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 280.dp)
                ) {
                    Text(
                        text = buildString {
                            append(stringResource(R.string.cleaner_confirm_files, selectedFiles.size, StorageVolume.formatBytes(selectedBytesToFree)))
                            if (selectedEmptyDirs.isNotEmpty()) {
                                append(stringResource(R.string.cleaner_confirm_folders, selectedEmptyDirs.size))
                            }
                            append(stringResource(R.string.cleaner_confirm_restore_hint))
                        },
                        style = typography.caption,
                        color = colors.textSecondary
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .clip(AppRadius.smallShape)
                            .background(colors.surfaceContainerHigh)
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        items(candidateFiles, key = { it.absolutePath }) { file ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = file.absolutePath !in excludedPaths,
                                    onCheckedChange = { checked ->
                                        excludedPaths = if (checked) excludedPaths - file.absolutePath
                                            else excludedPaths + file.absolutePath
                                    },
                                    modifier = Modifier.semantics { contentDescription = file.name }
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = file.name,
                                        style = typography.micro,
                                        color = colors.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = file.absolutePath,
                                        style = typography.micro,
                                        color = colors.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = StorageVolume.formatBytes(fileSizes[file.absolutePath] ?: 0L),
                                    style = typography.micro,
                                    color = colors.textSecondary
                                )
                            }
                        }
                        items(candidateEmptyDirs, key = { it.absolutePath }) { dir ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.FolderOff,
                                    contentDescription = null,
                                    modifier = Modifier.size(12.dp),
                                    tint = colors.textSecondary
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Checkbox(
                                    checked = dir.absolutePath !in excludedPaths,
                                    onCheckedChange = { checked ->
                                        excludedPaths = if (checked) excludedPaths - dir.absolutePath
                                            else excludedPaths + dir.absolutePath
                                    },
                                    modifier = Modifier.semantics { contentDescription = dir.name }
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = dir.name,
                                        style = typography.micro,
                                        color = colors.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = dir.absolutePath,
                                        style = typography.micro,
                                        color = colors.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = hasSelection, onClick = {
                    showConfirm = false
                    coroutineScope.launch {
                        isCleaning = true
                        var partialCleanedCount = 0
                        var partialCleanedBytes = 0L
                        val moved: List<com.abhisheksati.mydoc.domain.model.TrashItem> =
                            if (selectedFiles.isEmpty()) {
                                emptyList()
                            } else {
                            val duplicatePaths = duplicateCopies(res.duplicateGroups,duplicateKeepers).map { it.absolutePath }.toSet()
                            val verified = verifiedDuplicateCopies(res.duplicateGroups,duplicateKeepers)
                            val safeFiles = selectedFiles.filter { it.absolutePath !in duplicatePaths || it.absolutePath in verified }
                            app.storageRepository.moveToTrash(safeFiles).fold(
                                onSuccess = { it },
                                onFailure = { error ->
                                    if (error is com.abhisheksati.mydoc.domain.model.PartialStorageOperationException) {
                                        partialCleanedCount = error.completed
                                        partialCleanedBytes = error.completedBytes
                                    }
                                    app.showMessage(
                                        UserMessages.actionFailed(R.string.dialog_move_to_bin, error, "Cleaner")
                                            .resolve(app)
                                    )
                                    emptyList()
                                }
                            )
                        }
                        val deletedDirs = cleanerManager.deleteEmptyDirectories(selectedEmptyDirs, rootDir)
                        val actualMovedCount = if (moved.isNotEmpty()) moved.size else partialCleanedCount
                        cleanedCount = actualMovedCount
                        cleanedDirs = deletedDirs
                        // Only empty folders going away is a success, but nothing moved to Trash:
                        // "Moved to Trash / 0 items (0 B)" claimed the wrong thing happened.
                        cleanedFoldersOnly = actualMovedCount == 0 && deletedDirs > 0
                        // A zero-byte success screen claimed the cleanup worked even when every
                        // move failed. The completion state only appears if something moved or
                        // an empty folder went away; a total failure stays on the results list
                        // with the failure message.
                        cleanedBytes = when {
                            moved.isNotEmpty() -> moved.sumOf { it.sizeBytes }
                            actualMovedCount > 0 || deletedDirs > 0 -> partialCleanedBytes
                            else -> null
                        }

                        val failedFiles = selectedFiles.size - actualMovedCount
                        val failedDirs = selectedEmptyDirs.size - deletedDirs
                        if (failedFiles > 0 || failedDirs > 0) {
                            val msg = buildString {
                                append(resources.getString(R.string.cleaner_result_partial, actualMovedCount, deletedDirs))
                                if (failedFiles > 0) {
                                    append(resources.getString(R.string.cleaner_failed_files, failedFiles))
                                }
                                if (failedDirs > 0) {
                                    append(resources.getString(R.string.cleaner_failed_folders, failedDirs))
                                }
                            }
                            app.showMessage(msg)
                        } else {
                            // The files went to the Bin, which sits on the same volume: nothing is
                            // freed until it is emptied, so the message says "reclaimable" rather
                            // than claiming the space back now.
                            app.showMessage(
                                resources.getString(
                                    R.string.cleaner_result_complete,
                                    moved.size,
                                    deletedDirs,
                                    StorageVolume.formatBytes(cleanedBytes ?: 0L)
                                )
                            )
                        }
                        isCleaning = false
                    }
                }) { Text(stringResource(R.string.dialog_move_to_bin)) }
            },
            dismissButton = {
                TextButton(onClick = { showConfirm = false }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }
}
}

@Composable
private fun CleanerCategoryCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    badgeColor: Color,
    canExpand: Boolean = false,
    isExpanded: Boolean = false,
    onToggleExpand: () -> Unit = {}
) {
    val colors = AppTheme.colors
    val typography = AppTheme.typography

    GlassSurface(
        shape = AppRadius.cardShape,
        elevation = 2.dp,
        backgroundColor = if (checked) colors.accent.copy(alpha = 0.06f) else null,
        modifier = Modifier
            .fillMaxWidth()
            .clip(AppRadius.cardShape)
            .clickable { onCheckedChange(!checked) }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(AppRadius.insetShape)
                .background(badgeColor.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(imageVector = icon, contentDescription = null, tint = badgeColor, modifier = Modifier.size(20.dp))
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = typography.bodyStrong,
                color = colors.textPrimary
            )
            Text(
                text = subtitle,
                style = typography.caption,
                color = colors.textSecondary
            )
        }

        if (canExpand) {
            IconButton(onClick = onToggleExpand) {
                Icon(
                    imageVector = if (isExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = stringResource(R.string.cd_expand),
                    tint = colors.textSecondary
                )
            }
        }

        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = CheckboxDefaults.colors(
                checkedColor = colors.accent,
                uncheckedColor = colors.textSecondary
            )
        )
    }
}
}

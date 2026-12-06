package com.abhisheksati.mydoc.ui.viewer.controls

import com.abhisheksati.mydoc.designsystem.animation.documentHero
import com.abhisheksati.mydoc.designsystem.animation.documentHeroKey
import android.app.Activity
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import dev.chrisbanes.haze.hazeSource
import com.abhisheksati.mydoc.designsystem.components.LocalGlassEffectMode
import com.abhisheksati.mydoc.designsystem.components.LocalGlassEnvironment
import com.abhisheksati.mydoc.designsystem.components.shouldUseLiveGlass
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.abhisheksati.mydoc.data.local.entity.HighlightEntity
import com.abhisheksati.mydoc.designsystem.tokens.DocumentCanvasColors
import com.abhisheksati.mydoc.designsystem.tokens.LocalIsDark
import com.abhisheksati.mydoc.MyDocApp
import com.abhisheksati.mydoc.R
import com.abhisheksati.mydoc.designsystem.tokens.LocalAppColors
import com.abhisheksati.mydoc.domain.model.DocumentFile
import com.abhisheksati.mydoc.designsystem.components.showMessage
import com.abhisheksati.mydoc.util.openFile
import com.abhisheksati.mydoc.domain.model.ReadingMode
import com.abhisheksati.mydoc.domain.model.ReadingPrefs
import com.abhisheksati.mydoc.rendering.engine.OutlineItem
import com.abhisheksati.mydoc.tools.notes.NotesExporter
import com.abhisheksati.mydoc.ui.home.DocumentDetailsDialog
import com.abhisheksati.mydoc.ui.viewer.pdf.ExportNotesDialog
import com.abhisheksati.mydoc.util.shareFile
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Declares capabilities supported by a specific document format viewer.
 */
data class ViewerCapabilities(
    val supportsSearch: Boolean = true,
    val supportsOutline: Boolean = true,
    val supportsPageGrid: Boolean = true,
    val supportsSlideshow: Boolean = false,
    val supportsTts: Boolean = false,
    val supportsZoom: Boolean = true,
    val supportsPdfTools: Boolean = false,
    val supportsOcr: Boolean = false,
    // Default off: a viewer must implement a layout mode before its toggle is shown. The
    // reflow/grid/text viewers persist these prefs but never read them, so claiming support
    // by default put dead controls in the appearance sheet.
    val supportsContinuousScroll: Boolean = false,
    val supportsDualPageView: Boolean = false
)

/**
 * Chrome metrics shared by every viewer. Content areas pad by these instead of re-typing the
 * bar heights, so a viewer cannot drift away from the chrome it floats over.
 */
object ViewerChrome {
    val topBarHeight: Dp
        @Composable get() = with(androidx.compose.ui.platform.LocalDensity.current) {
            maxOf(48.dp, com.abhisheksati.mydoc.designsystem.tokens.AppTheme.typography.bodyStrong.lineHeight.toDp() +
                com.abhisheksati.mydoc.designsystem.tokens.AppTheme.typography.metadata.lineHeight.toDp() + 12.dp) + 12.dp
        }
    val bottomBarHeight: Dp
        @Composable get() = with(androidx.compose.ui.platform.LocalDensity.current) {
            maxOf(56.dp, 24.dp + com.abhisheksati.mydoc.designsystem.tokens.AppTheme.typography.caption.lineHeight.toDp()) + 8.dp
        }
}

/**
 * Standard colors for reading modes, unifying TextViewer, WordViewer, and PdfViewer.
 */
object ViewerThemeTokens {
    fun getBackgroundColor(readingMode: ReadingMode, isDarkTheme: Boolean, baseSurface: Color): Color {
        return when (readingMode) {
            ReadingMode.INVERTED_DARK -> Color.Black
            ReadingMode.SEPIA -> DocumentCanvasColors.sepiaPage
            ReadingMode.EYE_COMFORT -> DocumentCanvasColors.eyeComfortPage
            ReadingMode.NORMAL -> if (isDarkTheme) DocumentCanvasColors.blackPage else baseSurface
        }
    }

    fun getTextColor(readingMode: ReadingMode, defaultPrimary: Color): Color {
        return when (readingMode) {
            ReadingMode.INVERTED_DARK -> Color.White
            ReadingMode.SEPIA -> DocumentCanvasColors.sepiaInk
            ReadingMode.EYE_COMFORT -> DocumentCanvasColors.eyeComfortInk
            ReadingMode.NORMAL -> defaultPrimary
        }
    }

    fun getSecondaryTextColor(readingMode: ReadingMode, defaultSecondary: Color): Color {
        return when (readingMode) {
            ReadingMode.INVERTED_DARK -> DocumentCanvasColors.invertedMuted
            ReadingMode.SEPIA -> DocumentCanvasColors.sepiaMuted
            ReadingMode.EYE_COMFORT -> DocumentCanvasColors.eyeComfortMuted
            ReadingMode.NORMAL -> defaultSecondary
        }
    }
}

/**
 * Unified viewer chrome scaffold applied across ALL formats (PDF, DOCX, XLSX, TXT, etc.).
 * Includes:
 * 1. ViewerTopBar with Back, middle-truncated title, page subtitle, Search, Bookmark, and Overflow menu.
 * 2. SearchOverlay slot.
 * 3. Bottom controls (ViewerBottomBar) with labeled actions.
 * 4. Appearance bottom sheet (ReadingControlsBottomSheet).
 * 5. DocumentDetailsDialog.
 * 6. System bars immersion (transient swipe) with restore on exit.
 * 7. TTS bar and password dialog slots.
 * 8. The fidelity notice, when what is on screen is less than the format promises.
 */
@Composable
fun ViewerScaffold(
    document: DocumentFile,
    onBackClick: () -> Unit,
    onShareClick: () -> Unit,
    modifier: Modifier = Modifier,
    capabilities: ViewerCapabilities = ViewerCapabilities(),
    currentPage: Int = 0,
    pageCount: Int = 1,
    isControlsVisible: Boolean = true,
    isCondensed: Boolean = false,
    onControlsVisibilityChange: ((Boolean) -> Unit)? = null,
    onSearchClick: (() -> Unit)? = null,
    isBookmarked: Boolean = false,
    onToggleBookmark: (() -> Unit)? = null,
    onOutlineClick: (() -> Unit)? = null,
    onPagesClick: (() -> Unit)? = null,
    sheetItems: List<OutlineItem> = emptyList(),
    onSheetSelect: ((Int) -> Unit)? = null,
    readingPrefs: ReadingPrefs = ReadingPrefs(),
    onReadingPrefsChange: ((ReadingPrefs) -> Unit)? = null,
    onToolsClick: (() -> Unit)? = null,
    onOcrClick: (() -> Unit)? = null,
    onTtsClick: (() -> Unit)? = null,
    onSlideshowClick: (() -> Unit)? = null,
    onReflowClick: (() -> Unit)? = null,
    reflowLabel: String? = null,
    // A viewer with its own details surface (e.g. speaker notes) overrides the built-in dialog.
    onDetailsClick: (() -> Unit)? = null,
    documentDetailsLabel: String? = null,
    // A viewer with its own appearance sheet overrides the built-in one.
    onAppearanceClick: (() -> Unit)? = null,
    // Extra dialogs/drawers the format needs (contents, jump, notes, ...).
    overlays: (@Composable BoxScope.() -> Unit)? = null,
    searchOverlay: @Composable (BoxScope.() -> Unit)? = null,
    ttsBar: @Composable (BoxScope.() -> Unit)? = null,
    passwordDialog: @Composable (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit
) {
    val context = LocalContext.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    val app = context.applicationContext as? MyDocApp
    val viewerScope = rememberCoroutineScope()
    val colors = LocalAppColors.current
    val isDark = LocalIsDark.current

    var isAppearanceSheetOpen by remember { mutableStateOf(false) }
    var isDocumentDetailsOpen by remember { mutableStateOf(false) }
    var notesForExport by remember { mutableStateOf<List<HighlightEntity>?>(null) }

    // Notes export is document-level, so every viewer with a scaffold gets it: the saved
    // highlights are read from the shared store rather than the format's text layer.
    val exportNotesClick: () -> Unit = {
        viewerScope.launch {
            val notes = withContext(Dispatchers.IO) {
                runCatching { app?.database?.highlightDao()?.getForDocument(document.uri) }
                    .getOrNull()
            }
            if (notes.isNullOrEmpty()) {
                context.showMessage(resources.getString(R.string.notes_none_saved))
            } else {
                notesForExport = notes
            }
        }
    }

    // When no owner supplies bookmark state, read it from the store and refresh after each toggle.
    // The fallback used to write the bookmark while the icon stayed hollow, so a tap looked lost.
    var storedBookmarks by remember(document.uri) {
        mutableStateOf(app?.settingsRepository?.getBookmarks(document.uri) ?: emptySet())
    }
    val effectiveBookmarked = if (onToggleBookmark == null) {
        storedBookmarks.contains(currentPage)
    } else {
        isBookmarked
    }

    // Reading immersion: hide system bars when controls are hidden
    val activity = context as? Activity
    val window = activity?.window
    val insetsController = remember(window) {
        if (window != null) {
            WindowCompat.getInsetsController(window, window.decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else null
    }

    LaunchedEffect(isControlsVisible, insetsController) {
        if (insetsController != null) {
            if (isControlsVisible) {
                insetsController.show(WindowInsetsCompat.Type.systemBars())
            } else {
                insetsController.hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    DisposableEffect(insetsController) {
        onDispose {
            insetsController?.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    // Keep screen on
    val currentView = LocalView.current
    DisposableEffect(readingPrefs.keepScreenOn) {
        currentView.keepScreenOn = readingPrefs.keepScreenOn
        onDispose {
            currentView.keepScreenOn = false
        }
    }

    // Screen brightness
    DisposableEffect(readingPrefs.brightness) {
        val lp = activity?.window?.attributes
        if (lp != null && readingPrefs.brightness >= 0f) {
            lp.screenBrightness = readingPrefs.brightness
            activity.window.attributes = lp
        }
        onDispose {
            val resetLp = activity?.window?.attributes
            if (resetLp != null) {
                resetLp.screenBrightness = -1f
                activity.window.attributes = resetLp
            }
        }
    }

    val backgroundColor = ViewerThemeTokens.getBackgroundColor(readingPrefs.readingMode, isDark, colors.surface)

    val readerHaze = remember { dev.chrisbanes.haze.HazeState() }
    // Live glass is a material decision, not a motion one: reduced-motion users still get the
    // refraction (its density simply stops animating). AUTO was previously excluded here, which
    // meant every default install rendered flat chrome in the one place glass matters most.
    val liveReaderGlass = isControlsVisible &&
        shouldUseLiveGlass(LocalGlassEffectMode.current, LocalGlassEnvironment.current)
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(backgroundColor)
    ) {
        // Capture the page alone, so controls never refract themselves.
        Box(Modifier.matchParentSize().documentHero(documentHeroKey(document.uri)).then(if (liveReaderGlass) Modifier.hazeSource(readerHaze) else Modifier),
            content = content)

        // Top Bar
        ViewerTopBar(
            title = document.displayName,
            currentPage = currentPage,
            pageCount = pageCount,
            visible = isControlsVisible,
            isCondensed = isCondensed,
            isBookmarked = effectiveBookmarked,
            showSearch = capabilities.supportsSearch,
            onBackClick = onBackClick,
            onSearchClick = { onSearchClick?.invoke() },
            onToggleBookmark = {
                if (onToggleBookmark != null) {
                    onToggleBookmark()
                } else {
                    app?.settingsRepository?.toggleBookmark(document.uri, currentPage)
                    storedBookmarks = app?.settingsRepository?.getBookmarks(document.uri) ?: emptySet()
                }
            },
            onShareClick = onShareClick,
            onToolsClick = if (capabilities.supportsPdfTools) onToolsClick else null,
            onOcrClick = if (capabilities.supportsOcr) onOcrClick else null,
            onTtsClick = if (capabilities.supportsTts) onTtsClick else null,
            onSlideshowClick = if (capabilities.supportsSlideshow) onSlideshowClick else null,
            onReflowClick = onReflowClick,
            reflowLabel = reflowLabel,
            onDocumentDetailsClick = onDetailsClick ?: { isDocumentDetailsOpen = true },
            documentDetailsLabel = documentDetailsLabel,
            onExportNotesClick = exportNotesClick,
            modifier = Modifier.align(Alignment.TopCenter),
            hazeState = readerHaze.takeIf { liveReaderGlass }
        )

        // Search overlay slot
        if (searchOverlay != null) {
            searchOverlay()
        }

        // Bottom Bar
        ViewerBottomBar(
            currentPage = currentPage,
            visible = isControlsVisible,
            // Contents is only live when this viewer both has an outline and a handler for it;
            // several viewers passed an empty lambda, so the enabled button did nothing.
            hasOutline = capabilities.supportsOutline && sheetItems.isNotEmpty() && onOutlineClick != null,
            onOutlineClick = { onOutlineClick?.invoke() },
            onPagesClick = onPagesClick,
            onAppearanceClick = onAppearanceClick ?: { isAppearanceSheetOpen = true },
            onToolsClick = if (capabilities.supportsPdfTools) onToolsClick else null,
            sheetItems = sheetItems,
            onSheetSelect = onSheetSelect,
            modifier = Modifier.align(Alignment.BottomCenter),
            hazeState = readerHaze.takeIf { liveReaderGlass }
        )

        // Floating TTS controller slot
        if (ttsBar != null) {
            ttsBar()
        }

        // Appearance bottom sheet (skipped when the viewer owns its own sheet)
        if (onAppearanceClick == null) {
            ReadingControlsBottomSheet(
            isOpen = isAppearanceSheetOpen,
            onDismiss = { isAppearanceSheetOpen = false },
            readingMode = readingPrefs.readingMode,
            onReadingModeChange = { newMode ->
                val updated = readingPrefs.copy(readingMode = newMode)
                onReadingPrefsChange?.invoke(updated)
                app?.settingsRepository?.updateReadingPrefs { it.copy(readingMode = newMode) }
            },
            isContinuousScroll = readingPrefs.isContinuousScroll,
            onScrollModeChange = { continuous ->
                val updated = readingPrefs.copy(
                    isContinuousScroll = continuous,
                    isDualPageView = if (continuous) false else readingPrefs.isDualPageView
                )
                onReadingPrefsChange?.invoke(updated)
                app?.settingsRepository?.updateReadingPrefs {
                    it.copy(
                        isContinuousScroll = continuous,
                        isDualPageView = if (continuous) false else it.isDualPageView
                    )
                }
            },
            isDualPageView = readingPrefs.isDualPageView,
            onDualPageViewChange = { dual ->
                val updated = readingPrefs.copy(
                    isDualPageView = dual,
                    isContinuousScroll = if (dual) false else readingPrefs.isContinuousScroll
                )
                onReadingPrefsChange?.invoke(updated)
                app?.settingsRepository?.updateReadingPrefs {
                    it.copy(
                        isDualPageView = dual,
                        isContinuousScroll = if (dual) false else it.isContinuousScroll
                    )
                }
            },
            showLayoutControls = capabilities.supportsContinuousScroll || capabilities.supportsDualPageView,
            currentBrightness = readingPrefs.brightness,
            onBrightnessChange = { newBrightness ->
                val updated = readingPrefs.copy(brightness = newBrightness)
                onReadingPrefsChange?.invoke(updated)
                app?.settingsRepository?.updateReadingPrefs { it.copy(brightness = newBrightness) }
                val lp = activity?.window?.attributes
                if (lp != null) {
                    lp.screenBrightness = newBrightness
                    activity.window.attributes = lp
                }
            },
            isKeepScreenOn = readingPrefs.keepScreenOn,
            onKeepScreenOnChange = { keepOn ->
                val updated = readingPrefs.copy(keepScreenOn = keepOn)
                onReadingPrefsChange?.invoke(updated)
                app?.settingsRepository?.updateReadingPrefs { it.copy(keepScreenOn = keepOn) }
            },
            document = document,
            isFitPage = readingPrefs.isFitPage,
            onFitPageChange = { fitPage ->
                val updated = readingPrefs.copy(isFitPage = fitPage)
                onReadingPrefsChange?.invoke(updated)
                app?.settingsRepository?.updateReadingPrefs { it.copy(isFitPage = fitPage) }
            }
        )
        }

        // Document Details Dialog (skipped when the viewer owns its details surface)
        if (isDocumentDetailsOpen && onDetailsClick == null) {
            DocumentDetailsDialog(
                document = document,
                onDismiss = { isDocumentDetailsOpen = false },
                // N-1: both handlers used to be `isDocumentDetailsOpen = false` — two buttons that
                // looked like "Open with…" and "Remove from recents" and did nothing but close the
                // dialog. They do the thing now, and say so when the thing was not possible.
                onOpen = { doc ->
                    isDocumentDetailsOpen = false
                    viewerScope.launch {
                        if (!openFile(context, doc.uri.toUri(), doc.mimeType)) {
                            context.showMessage(resources.getString(R.string.error_no_app_can_open, doc.displayName))
                        }
                    }
                },
                onShare = { onShareClick() },
                onRemove = { doc ->
                    isDocumentDetailsOpen = false
                    viewerScope.launch {
                        app?.documentRepository?.removeFromRecents(doc.uri)
                        context.showMessage(resources.getString(R.string.removed_from_recents, doc.displayName))
                    }
                }
            )
        }

        // Password Dialog slot
        if (passwordDialog != null) {
            passwordDialog()
        }

        notesForExport?.let { notes ->
            val exportNotes: (String, String) -> Unit = { mimeType, extension ->
                notesForExport = null
                viewerScope.launch {
                    val file = withContext(Dispatchers.IO) {
                        runCatching {
                            if (extension == "md") NotesExporter.writeMarkdown(context, document.displayName, notes)
                            else NotesExporter.writePdf(context, document.displayName, notes)
                        }.getOrNull()
                    }
                    val shared = file != null && shareFile(
                        context,
                        Uri.fromFile(file),
                        mimeType,
                        resources.getString(R.string.notes_export_share_title)
                    )
                    if (!shared) context.showMessage(resources.getString(R.string.notes_export_failed))
                }
            }
            ExportNotesDialog(
                highlightCount = notes.size,
                onDismiss = { notesForExport = null },
                onExportMarkdown = { exportNotes("text/markdown", "md") },
                onExportPdf = { exportNotes("application/pdf", "pdf") }
            )
        }

        // Format-specific dialogs and drawers.
        if (overlays != null) {
            overlays()
        }
    }
}

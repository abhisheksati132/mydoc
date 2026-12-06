package com.abhisheksati.mydoc.ui.viewer

import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.abhisheksati.mydoc.MyDocApp
import com.abhisheksati.mydoc.domain.model.DocumentFamily
import com.abhisheksati.mydoc.domain.model.DocumentFile
import com.abhisheksati.mydoc.domain.model.DocumentFormats
import com.abhisheksati.mydoc.domain.model.LoadFailure
import com.abhisheksati.mydoc.domain.model.ViewerKind
import com.abhisheksati.mydoc.tools.model.PdfTool
import com.abhisheksati.mydoc.ui.viewer.pdf.PdfViewerScreen
import com.abhisheksati.mydoc.ui.viewer.presentation.PresentationViewerScreen
import com.abhisheksati.mydoc.ui.viewer.spreadsheet.SpreadsheetViewerScreen
import com.abhisheksati.mydoc.ui.viewer.text.TextViewerScreen
import com.abhisheksati.mydoc.ui.viewer.word.WordViewerScreen
import com.abhisheksati.mydoc.viewmodel.SpreadsheetViewModel
import com.abhisheksati.mydoc.viewmodel.ViewerViewModel

/**
 * Routes a document to the engine that can actually read it.
 *
 * Dispatch comes from [DocumentFormats], not from local extension lists: one table decides the
 * viewer, whether a converter is required, what the thumbnail can show, and what the reader must
 * disclose about fidelity. A format with no engine lands on [DocumentProblemScreen] instead of
 * being handed to a parser that cannot read it.
 *
 * Files whose extension is unknown still go to MuPDF, which reports its own error — a mislabelled
 * PDF should not become "unsupported" merely because nobody declared its extension.
 */
@Composable
fun DocumentViewerScreen(
    document: DocumentFile,
    onBackClick: () -> Unit,
    onShareClick: () -> Unit,
    modifier: Modifier = Modifier,
    onToolsClick: (() -> Unit)? = null,
    onSelectTool: ((PdfTool) -> Unit)? = null,
    onDocumentUpdated: ((DocumentFile) -> Unit)? = null,
    onSwipeToNextDocument: (() -> Unit)? = null,
    onSwipeToPreviousDocument: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val app = context.applicationContext as MyDocApp
    val ext = document.extension.lowercase()
    val descriptor = DocumentFormats.forExtension(ext)
    var officeInstalled by androidx.compose.runtime.remember { mutableStateOf(
        com.abhisheksati.mydoc.rendering.engine.OfficeEngineManager.isInstalled(context)) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) officeInstalled =
                com.abhisheksati.mydoc.rendering.engine.OfficeEngineManager.isInstalled(context)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val declaredFailure = DocumentFormats.failureFor(ext)
    var isSlideshowActive by rememberSaveable(document.uri) { mutableStateOf(false) }
    var isWordReflowActive by rememberSaveable(document.uri) { mutableStateOf(false) }

    var isSpreadsheetGridActive by rememberSaveable(document.uri) { mutableStateOf(false) }

    androidx.activity.compose.BackHandler(enabled = isSpreadsheetGridActive || isSlideshowActive || isWordReflowActive) {
        when {
            isSpreadsheetGridActive -> isSpreadsheetGridActive = false
            isSlideshowActive -> isSlideshowActive = false
            isWordReflowActive -> isWordReflowActive = false
        }
    }

    // Order matters. An explicitly refused format (xlsb, wps) has no descriptor, so checking
    // for a missing descriptor first would send it to MuPDF and report a healthy refusal as
    // "file is damaged".
    val viewer = when {
        declaredFailure != null -> ViewerKind.UNSUPPORTED
        !officeInstalled && descriptor?.family == DocumentFamily.WORD -> ViewerKind.WORD_REFLOW
        !officeInstalled && descriptor?.family == DocumentFamily.SPREADSHEET -> ViewerKind.SPREADSHEET_GRID
        !officeInstalled && descriptor?.family == DocumentFamily.PRESENTATION -> ViewerKind.PRESENTATION_SLIDES
        descriptor == null -> ViewerKind.PDF_PAGES
        else -> descriptor.viewer
    }

    if (viewer == ViewerKind.UNSUPPORTED) {
        DocumentProblemScreen(
            failure = declaredFailure ?: LoadFailure.UNSUPPORTED_FORMAT,
            extension = ext,
            onBackClick = onBackClick,
            modifier = modifier.fillMaxSize().statusBarsPadding()
        )
        return
    }

    when (viewer) {
        ViewerKind.SPREADSHEET_GRID -> {
            // One view model for the viewer, not one per document URI: a keyed instance is kept by
            // the store until the Activity's store is cleared, so every file opened during a
            // session kept its engine and its parsed model alive beside the next one.
            val spreadsheetViewModel: SpreadsheetViewModel = viewModel(
                factory = SpreadsheetViewModel.Factory(context, document)
            )
            LaunchedEffect(document.uri) {
                spreadsheetViewModel.open(document)
            }
            SpreadsheetViewerScreen(
                document = document,
                viewModel = spreadsheetViewModel,
                onBackClick = { if (isSpreadsheetGridActive) isSpreadsheetGridActive = false else onBackClick() },
                onShareClick = onShareClick,
                onSwipeToNextDocument = onSwipeToNextDocument,
                onSwipeToPreviousDocument = onSwipeToPreviousDocument,
                modifier = modifier.fillMaxSize()
            )
        }

        ViewerKind.PRESENTATION_SLIDES -> PresentationViewerScreen(
            document = document,
            onBackClick = onBackClick,
            onShareClick = onShareClick,
            onSwipeToNextDocument = onSwipeToNextDocument,
            onSwipeToPreviousDocument = onSwipeToPreviousDocument,
            modifier = modifier.fillMaxSize()
        )

        ViewerKind.WORD_REFLOW -> WordViewerScreen(
            document = document,
            onBackClick = onBackClick,
            onShareClick = onShareClick,
            onSwipeToNextDocument = onSwipeToNextDocument,
            onSwipeToPreviousDocument = onSwipeToPreviousDocument,
            modifier = modifier.fillMaxSize()
        )

        ViewerKind.TEXT_VIEWER -> TextViewerScreen(
            document = document,
            onBackClick = onBackClick,
            onShareClick = onShareClick,
            onSwipeToNextDocument = onSwipeToNextDocument,
            onSwipeToPreviousDocument = onSwipeToPreviousDocument,
            modifier = modifier.fillMaxSize()
        )

        ViewerKind.CONVERTED_PAGES, ViewerKind.PDF_PAGES -> {
            val viewerViewModel: ViewerViewModel = viewModel(
                factory = ViewerViewModel.Factory(context, app.documentRepository, document)
            )
            androidx.compose.runtime.DisposableEffect(viewerViewModel, document.uri) {
                val lease = viewerViewModel.attachReader(document)
                onDispose { viewerViewModel.detachReader(lease) }
            }
            val viewerState by viewerViewModel.uiState.collectAsStateWithLifecycle()
            val family = descriptor?.family
            val isWord = family == DocumentFamily.WORD
            val isSpreadsheet = family == DocumentFamily.SPREADSHEET
            val isPresentation = family == DocumentFamily.PRESENTATION

            when {
                isWord && (isWordReflowActive || viewerState.needsReflowFallback) -> {
                    WordViewerScreen(
                        document = document,
                        onBackClick = {
                            if (isWordReflowActive && !viewerState.needsReflowFallback) {
                                isWordReflowActive = false
                            } else {
                                onBackClick()
                            }
                        },
                        onShareClick = onShareClick,
                        onSwipeToNextDocument = onSwipeToNextDocument,
                        onSwipeToPreviousDocument = onSwipeToPreviousDocument,
                        modifier = modifier.fillMaxSize()
                    )
                }
                isSpreadsheet && isSpreadsheetGridActive -> {
                    val spreadsheetViewModel: SpreadsheetViewModel = viewModel(
                        factory = SpreadsheetViewModel.Factory(context, document)
                    )
                    LaunchedEffect(document.uri) {
                        spreadsheetViewModel.open(document)
                    }
                    SpreadsheetViewerScreen(
                        document = document,
                        viewModel = spreadsheetViewModel,
                        onBackClick = { isSpreadsheetGridActive = false },
                        onShareClick = onShareClick,
                        onSwipeToNextDocument = onSwipeToNextDocument,
                        onSwipeToPreviousDocument = onSwipeToPreviousDocument,
                        modifier = modifier.fillMaxSize()
                    )
                }
                isPresentation && isSlideshowActive -> {
                    PresentationViewerScreen(
                        document = document,
                        onBackClick = { isSlideshowActive = false },
                        onShareClick = onShareClick,
                        onSwipeToNextDocument = onSwipeToNextDocument,
                        onSwipeToPreviousDocument = onSwipeToPreviousDocument,
                        startInSlideshow = true,
                        modifier = modifier.fillMaxSize()
                    )
                }
                else -> {
                PdfViewerScreen(
                    document = document,
                    viewModel = viewerViewModel,
                    onBackClick = onBackClick,
                    onShareClick = onShareClick,
                    onToolsClick = onToolsClick,
                    onSelectTool = onSelectTool,
                    onDocumentUpdated = onDocumentUpdated,
                    onReflowClick = if (!viewerState.isLoading && !viewerState.isOfficeEncrypted && !viewerState.isPasswordRequired) {
                        when (family) {
                            DocumentFamily.WORD -> { { isWordReflowActive = true } }
                            DocumentFamily.SPREADSHEET -> { { isSpreadsheetGridActive = true } }
                            else -> null
                        }
                    } else null,
                    onSlideshowClick = if (family == DocumentFamily.PRESENTATION && !viewerState.isLoading &&
                        !viewerState.isOfficeEncrypted && !viewerState.isPasswordRequired) {
                        { isSlideshowActive = true }
                    } else {
                        null
                    },
                    onSwipeToNextDocument = onSwipeToNextDocument,
                    onSwipeToPreviousDocument = onSwipeToPreviousDocument,
                    modifier = modifier.fillMaxSize()
                )
            }
        }
    }

    ViewerKind.UNSUPPORTED -> Unit
}
}

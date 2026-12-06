package com.abhisheksati.mydoc.ui.viewer.text

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.stringResource
import com.abhisheksati.mydoc.R
import com.abhisheksati.mydoc.designsystem.components.AppProgressIndicator
import androidx.compose.foundation.layout.statusBarsPadding
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.abhisheksati.mydoc.designsystem.tokens.DocumentCanvasColors
import com.abhisheksati.mydoc.util.UserMessages
import com.abhisheksati.mydoc.MainActivity
import com.abhisheksati.mydoc.MyDocApp
import com.abhisheksati.mydoc.data.local.DocumentStreamResolver
import com.abhisheksati.mydoc.designsystem.tokens.LocalAppColors
import com.abhisheksati.mydoc.domain.model.DocumentFile
import com.abhisheksati.mydoc.domain.model.LoadFailure
import com.abhisheksati.mydoc.domain.model.ReadingPrefs
import com.abhisheksati.mydoc.domain.model.ViewState
import com.abhisheksati.mydoc.tools.tts.DocumentTtsManager
import com.abhisheksati.mydoc.ui.tts.DocumentTtsBar
import com.abhisheksati.mydoc.ui.viewer.DocumentProblemScreen
import com.abhisheksati.mydoc.ui.viewer.controls.SearchOverlay
import com.abhisheksati.mydoc.ui.viewer.controls.edgeFlingToDocument
import com.abhisheksati.mydoc.ui.viewer.controls.ViewerCapabilities
import com.abhisheksati.mydoc.ui.viewer.controls.ZoomableViewport
import com.abhisheksati.mydoc.ui.viewer.controls.rememberZoomState
import com.abhisheksati.mydoc.ui.viewer.controls.ViewerScaffold
import com.abhisheksati.mydoc.ui.viewer.controls.ViewerThemeTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader

private sealed class MdNode {
    abstract val originalIndex: Int
    data class Heading(val level: Int, val raw: String, override val originalIndex: Int) : MdNode()
    data class Paragraph(val raw: String, override val originalIndex: Int) : MdNode()
    data class ListItem(val raw: String, val ordered: Boolean, val marker: String, override val originalIndex: Int) : MdNode()
    data class BlockQuote(val raw: String, override val originalIndex: Int) : MdNode()
    data class Rule(override val originalIndex: Int) : MdNode()
}

private val mdHeadingRegex = Regex("^(#{1,6})\\s+(.*)$")
private val mdOrderedListRegex = Regex("^\\s*(\\d+)[.)]\\s+(.*)$")
private val mdUnorderedListRegex = Regex("^\\s*[-*+]\\s+(.*)$")
private val mdRuleRegex = Regex("^\\s*([-*_])(\\s*\\1){2,}\\s*$")
private val mdInlineRegex = Regex("\\*\\*\\*.+?\\*\\*\\*|\\*\\*.+?\\*\\*|__.+?__|~~.+?~~|\\*[^*\\s].*?\\*|`[^`]+`")

private fun parseMarkdownLine(raw: String, index: Int): MdNode? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    mdHeadingRegex.find(trimmed)?.let { return MdNode.Heading(it.groupValues[1].length, it.groupValues[2], index) }
    if (mdRuleRegex.matches(trimmed)) return MdNode.Rule(index)
    mdOrderedListRegex.find(trimmed)?.let { return MdNode.ListItem(it.groupValues[2], ordered = true, marker = "${it.groupValues[1]}.", index) }
    mdUnorderedListRegex.find(trimmed)?.let { return MdNode.ListItem(it.groupValues[1], ordered = false, marker = "•", index) }
    if (trimmed.startsWith("> ")) return MdNode.BlockQuote(trimmed.substring(2), index)
    return MdNode.Paragraph(trimmed, index)
}

/** Inline `**bold**`, `*italic*`, `` `code` `` and `~~strike~~` spans, with search hits kept on top. */
private fun buildInlineSpan(
    raw: String,
    query: String,
    base: SpanStyle,
    mono: FontFamily,
    highlight: SpanStyle,
): AnnotatedString = buildAnnotatedString {
    var plainFrom = 0
    fun appendHighlighted(segment: String, activeStyle: SpanStyle) {
        var from = 0
        while (from < segment.length) {
            val hit = if (query.isNotBlank()) segment.indexOf(query, from, ignoreCase = true) else -1
            if (hit == -1) {
                withStyle(activeStyle) { append(segment.substring(from)) }
                break
            }
            if (hit > from) withStyle(activeStyle) { append(segment.substring(from, hit)) }
            val end = minOf(hit + query.length, segment.length)
            withStyle(activeStyle.copy(background = highlight.background, color = highlight.color)) {
                append(segment.substring(hit, end))
            }
            from = end
        }
    }
    mdInlineRegex.findAll(raw).forEach { match ->
        if (match.range.first > plainFrom) {
            appendHighlighted(raw.substring(plainFrom, match.range.first), base)
        }
        val token = match.value
        val body = when {
            token.startsWith("***") && token.endsWith("***") && token.length > 6 ->
                Triple(token.substring(3, token.length - 3), true, true)
            token.startsWith("**") && token.endsWith("**") && token.length > 4 ->
                Triple(token.substring(2, token.length - 2), true, false)
            token.startsWith("__") && token.endsWith("__") && token.length > 4 ->
                Triple(token.substring(2, token.length - 2), true, false)
            token.startsWith("~~") && token.endsWith("~~") && token.length > 4 ->
                Triple(token.substring(2, token.length - 2), false, false)
            token.startsWith("`") && token.endsWith("`") && token.length > 2 ->
                Triple(token.substring(1, token.length - 1), false, false)
            else -> Triple(token.substring(1, token.length - 1), false, true)
        }
        val (text, strong, emphasis) = body
        val style = when {
            token.startsWith("`") -> base.copy(fontFamily = mono)
            else -> base.copy(
                fontWeight = if (strong) FontWeight.Bold else base.fontWeight,
                fontStyle = if (emphasis) androidx.compose.ui.text.font.FontStyle.Italic else base.fontStyle,
                textDecoration = if (token.startsWith("~~")) TextDecoration.LineThrough else base.textDecoration,
            )
        }
        appendHighlighted(text, style)
        plainFrom = match.range.last + 1
    }
    if (plainFrom < raw.length) {
        appendHighlighted(raw.substring(plainFrom), base)
    }
}

private fun buildHtmlSpan(
    spans: List<HtmlSpan>,
    query: String,
    base: SpanStyle,
    mono: FontFamily,
    highlight: SpanStyle
): AnnotatedString = buildAnnotatedString {
    val trimmedQuery = query.trim()
    for (span in spans) {
        val style = base.copy(
            fontFamily = if (span.code) mono else base.fontFamily,
            fontWeight = if (span.bold) FontWeight.Bold else base.fontWeight,
            fontStyle = if (span.italic) androidx.compose.ui.text.font.FontStyle.Italic else base.fontStyle,
            textDecoration = if (span.strike) TextDecoration.LineThrough else base.textDecoration
        )
        val raw = span.text
        if (trimmedQuery.isEmpty()) {
            withStyle(style) { append(raw) }
        } else {
            var from = 0
            while (from < raw.length) {
                val hit = raw.indexOf(trimmedQuery, from, ignoreCase = true)
                if (hit == -1) {
                    withStyle(style) { append(raw.substring(from)) }
                    break
                }
                if (hit > from) withStyle(style) { append(raw.substring(from, hit)) }
                val end = minOf(hit + trimmedQuery.length, raw.length)
                withStyle(style.copy(background = highlight.background, color = highlight.color)) {
                    append(raw.substring(hit, end))
                }
                from = end
            }
        }
    }
}

/**
 * Modern plain text and source code viewer wrapped in unified ViewerScaffold.
 * Features line numbering, monospace formatting, in-line search highlighting, TTS read aloud, and smart resume.
 */
@Composable
fun TextViewerScreen(
    document: DocumentFile,
    onBackClick: () -> Unit,
    onShareClick: () -> Unit,
    modifier: Modifier = Modifier,
    onSwipeToNextDocument: (() -> Unit)? = null,
    onSwipeToPreviousDocument: (() -> Unit)? = null
) {
    val zoomState = rememberZoomState(key = document.uri)
    val context = LocalContext.current
    val app = context.applicationContext as? MyDocApp
    val colors = LocalAppColors.current

    var lines by remember(document.uri) { mutableStateOf<List<String>>(emptyList()) }
    var isTruncated by remember(document.uri) { mutableStateOf(false) }
    var isLoading by remember(document.uri) { mutableStateOf(true) }
    var errorMessage by remember(document.uri) { mutableStateOf<String?>(null) }
    var loadFailure by remember(document.uri) { mutableStateOf<LoadFailure?>(null) }

    val defaultPrefs = remember { ReadingPrefs() }
    val readingPrefs by (app?.settingsRepository?.readingPrefs ?: remember { kotlinx.coroutines.flow.MutableStateFlow(defaultPrefs) }).collectAsState()

    var isSearchOpen by remember(document.uri) { mutableStateOf(false) }
    var searchQuery by remember(document.uri) { mutableStateOf("") }
    var currentMatchIndex by remember(document.uri) { mutableIntStateOf(-1) }

    androidx.activity.compose.BackHandler(enabled = isSearchOpen) {
        isSearchOpen = false
        searchQuery = ""
        currentMatchIndex = -1
    }

    val showLineNumbers by remember { mutableStateOf(true) }
    var isTtsVisible by remember(document.uri) { mutableStateOf(false) }
    val ttsManager = remember { DocumentTtsManager(context) }
    DisposableEffect(Unit) {
        onDispose { ttsManager.shutdown() }
    }
    LaunchedEffect(document.uri) {
        ttsManager.stop()
    }

    LaunchedEffect(document.uri) {
        isLoading = true
        errorMessage = null
        loadFailure = null
        val outcome = withContext(Dispatchers.IO) {
            TextViewerModel.load(openStream = {
                DocumentStreamResolver.openStream(context, Uri.parse(document.uri))
            })
        }
        isLoading = false
        when (outcome) {
            is TextLoadOutcome.Loaded -> {
                lines = outcome.lines
                isTruncated = outcome.truncated
            }

            is TextLoadOutcome.Failed -> {
                errorMessage = (outcome.error as? com.abhisheksati.mydoc.domain.model.DocumentLoadException)?.message
                    ?: UserMessages.readFailure(
                        "TextViewer",
                        outcome.error ?: IllegalStateException(TextViewerModel.COULD_NOT_OPEN)
                    ).resolve(context)
                loadFailure = outcome.failure
            }
        }
    }

    val textColor = ViewerThemeTokens.getTextColor(readingPrefs.readingMode, colors.textPrimary)
    val secondaryTextColor = ViewerThemeTokens.getSecondaryTextColor(readingPrefs.readingMode, colors.textSecondary)

    val listState = remember(document.uri) { androidx.compose.foundation.lazy.LazyListState() }

    // Same rule as the PDF reader: past the first screen of text the masthead folds into a pill.
    val isCondensed by remember(listState) {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 80 }
    }
    // Scroll position is a frequently-changing state object; reading it straight in
    // composition subscribes the whole viewer to every frame. Derive the index once.
    val visibleLineIndex by remember { derivedStateOf { listState.firstVisibleItemIndex } }

    var resumeReady by remember(document.uri) { mutableStateOf(false) }

    // Smart Resume: Restore last read position on open before persistence begins
    LaunchedEffect(document.uri, lines.isNotEmpty()) {
        resumeReady = false
        if (lines.isNotEmpty()) {
            val targetIndex = withContext(Dispatchers.IO) {
                val saved = app?.documentRepository?.getViewState(document.uri)
                saved?.lastPage?.coerceIn(0, lines.size - 1) ?: 0
            }
            if (targetIndex > 0) {
                listState.scrollToItem(targetIndex)
            }
            resumeReady = true
        }
    }

    // Smart Resume: Persist reading progress on scroll
    LaunchedEffect(document.uri, resumeReady) {
        if (!resumeReady || lines.isEmpty()) return@LaunchedEffect
        snapshotFlow { listState.firstVisibleItemIndex }
            .distinctUntilChanged()
            .collect { index ->
                withContext(Dispatchers.IO) {
                    app?.documentRepository?.updatePageProgress(document.uri, index, lines.size)
                    app?.documentRepository?.saveViewState(
                        ViewState(
                            uri = document.uri,
                            lastPage = index,
                            readingMode = readingPrefs.readingMode
                        )
                    )
                }
            }
    }

    // Volume key line scrolling
    LaunchedEffect(document.uri, lines.isNotEmpty()) {
        if (lines.isNotEmpty()) {
            MainActivity.pageTurnEvents.collect { isNext ->
                val current = listState.firstVisibleItemIndex
                val target = if (isNext) {
                    (current + 15).coerceAtMost(lines.size - 1)
                } else {
                    (current - 15).coerceAtLeast(0)
                }
                listState.animateScrollToItem(target)
            }
        }
    }

    val ext = document.extension.lowercase(java.util.Locale.ROOT)
    val isMarkdown = ext == "md" || document.mimeType.contains("markdown", ignoreCase = true)
    val isHtml = ext == "html" || ext == "htm" || document.mimeType.contains("html", ignoreCase = true)
    var showRawSource by rememberSaveable(document.uri) { mutableStateOf(false) }
    val renderMarkdown = isMarkdown && !showRawSource
    val renderHtml = isHtml && !showRawSource

    var markdownNodes by remember(document.uri) { mutableStateOf<List<MdNode>>(emptyList()) }
    var htmlNodes by remember(document.uri) { mutableStateOf<List<HtmlNode>>(emptyList()) }
    LaunchedEffect(lines, isMarkdown, isHtml) {
        if (lines.isEmpty()) {
            markdownNodes = emptyList()
            htmlNodes = emptyList()
        } else {
            withContext(Dispatchers.Default) {
                if (isMarkdown) markdownNodes = lines.mapIndexedNotNull { index, raw -> parseMarkdownLine(raw, index) }
                else markdownNodes = emptyList()
                if (isHtml) htmlNodes = HtmlTextParser.parse(lines)
                else htmlNodes = emptyList()
            }
        }
    }

    var matchingLineIndices by remember(document.uri) { mutableStateOf<List<Int>>(emptyList()) }
    LaunchedEffect(searchQuery, lines, renderHtml, htmlNodes) {
        val q = searchQuery
        matchingLineIndices = if (q.isBlank()) {
            emptyList()
        } else {
            withContext(Dispatchers.Default) {
                if (renderHtml) {
                    htmlNodes.mapIndexedNotNull { index, node ->
                        if (node.plainText.contains(q, ignoreCase = true)) index else null
                    }
                } else {
                    TextViewerModel.matchingLines(lines, q)
                }
            }
        }
    }
    // The match the overlay is on: its line is tinted so "3 of 7" has something next to it.
    val activeMatchLine = if (searchQuery.isBlank() || currentMatchIndex < 0) null
    else matchingLineIndices.getOrNull(currentMatchIndex.coerceAtMost((matchingLineIndices.size - 1).coerceAtLeast(0)))

    // Markdown drops blank lines, so a line number is not a list position. Search and the page
    // document selection works in line space; the LazyColumn works in node space.
    val itemIndexForLine = remember(markdownNodes, renderMarkdown) {
        if (!renderMarkdown) emptyMap()
        else markdownNodes.mapIndexed { position, node -> node.originalIndex to position }.toMap()
    }
    fun itemIndexFor(matchValue: Int): Int = when {
        renderMarkdown -> itemIndexForLine[matchValue] ?: 0
        else -> matchValue
    }
    val itemCount = when {
        renderMarkdown -> markdownNodes.size
        renderHtml -> htmlNodes.size
        else -> lines.size
    }

    // The read-aloud string is a second full copy of the document, so it is built only while the
    // reader has the speak bar open.
    val ttsText = remember(lines, htmlNodes, renderHtml, isTtsVisible) {
        if (!isTtsVisible) ""
        else if (renderHtml && htmlNodes.isNotEmpty()) htmlNodes.mapNotNull { it.plainText.takeIf(String::isNotBlank) }.joinToString("\n")
        else lines.joinToString("\n")
    }

    val coroutineScope = rememberCoroutineScope()

    /**
     * Next and previous have to move the reader, not just a number. Advancing the index without
     * scrolling is what made the controls look alive and behave like dead weight.
     */
    fun moveToMatch(index: Int) {
        val target = matchingLineIndices.getOrNull(index) ?: return
        currentMatchIndex = index
        coroutineScope.launch { listState.scrollToItem(itemIndexFor(target)) }
    }

    var showPageJump by remember(document.uri) { mutableStateOf(false) }
    com.abhisheksati.mydoc.ui.viewer.controls.PageJumpDialog(
        isOpen = showPageJump,
        currentPage = visibleLineIndex,
        pageCount = itemCount.coerceAtLeast(1),
        onJump = { page -> coroutineScope.launch { listState.scrollToItem(page) } },
        onDismiss = { showPageJump = false }
    )
    ViewerScaffold(
        document = document,
        capabilities = ViewerCapabilities(
            supportsSearch = true,
            supportsOutline = false,
            supportsPageGrid = false,
            supportsSlideshow = false,
            supportsTts = true,
            supportsZoom = true
        ),
        currentPage = if (itemCount > 0) visibleLineIndex.coerceIn(0, itemCount - 1) else 0,
        pageCount = itemCount.coerceAtLeast(1),
        isCondensed = isCondensed,
        isControlsVisible = !isSearchOpen,
        onBackClick = onBackClick,
        onShareClick = onShareClick,
        onSearchClick = { isSearchOpen = true },
        onTtsClick = { isTtsVisible = true },
        onReflowClick = if (isHtml || isMarkdown) ({ showRawSource = !showRawSource }) else null,
        reflowLabel = if (isHtml || isMarkdown) {
            stringResource(if (showRawSource) R.string.viewer_view_formatted else R.string.viewer_view_source)
        } else null,
        readingPrefs = readingPrefs,
        onPagesClick = if (itemCount > 1) { { showPageJump = true } } else null,
        searchOverlay = {
            SearchOverlay(
                visible = isSearchOpen,
                query = searchQuery,
                matchCount = matchingLineIndices.size,
                currentMatchIndex = if (matchingLineIndices.isEmpty()) -1
                else currentMatchIndex.coerceAtMost(matchingLineIndices.lastIndex),
                onQueryChanged = {
                    searchQuery = it
                    currentMatchIndex = -1
                },
                onNextMatch = {
                    if (matchingLineIndices.isNotEmpty()) {
                        val next = if (currentMatchIndex < 0) 0 else (currentMatchIndex + 1) % matchingLineIndices.size
                        moveToMatch(next)
                    }
                },
                onPreviousMatch = {
                    if (matchingLineIndices.isNotEmpty()) {
                        val prev = if (currentMatchIndex < 0) matchingLineIndices.lastIndex
                        else (currentMatchIndex - 1 + matchingLineIndices.size) % matchingLineIndices.size
                        moveToMatch(prev)
                    }
                },
                onCloseSearch = {
                    isSearchOpen = false
                    searchQuery = ""
                    currentMatchIndex = -1
                },
                modifier = Modifier.align(Alignment.TopCenter)
            )
        },
        ttsBar = {
            DocumentTtsBar(
                ttsManager = ttsManager,
                documentText = ttsText,
                isVisible = isTtsVisible,
                onClose = { isTtsVisible = false },
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        },
        modifier = modifier
    ) {
        if (isLoading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                AppProgressIndicator()
            }
        } else if (errorMessage != null) {
            DocumentProblemScreen(
                failure = loadFailure ?: LoadFailure.CORRUPT_DOCUMENT,
                extension = document.extension,
                onBackClick = onBackClick,
                modifier = Modifier.statusBarsPadding()
            )
        } else {
            ZoomableViewport(
                zoomState = zoomState,
                isContinuous = true,
                isDualPage = false,
                showZoomControls = !isSearchOpen,
                zoomControlsAtTop = isTtsVisible,
                onVerticalScroll = { delta -> listState.dispatchRawDelta(delta) },
                onToggleControls = {}, onPrevPage = {}, onNextPage = {}
            ) {
            Column(modifier = Modifier.fillMaxSize()) {
                if (isTruncated) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .windowInsetsPadding(WindowInsets.statusBars)
                            .padding(top = 56.dp, start = 16.dp, end = 16.dp, bottom = 4.dp)
                            .background(
                                color = colors.warning.copy(alpha = 0.12f),
                                shape = MaterialTheme.shapes.small
                            )
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = TextBudget.noteFor(TextBudget.DEFAULT),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.warning
                        )
                    }
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .weight(1f, fill = false)
                        .edgeFlingToDocument(
                            atFirstPage = { listState.firstVisibleItemIndex == 0 },
                            atLastPage = { !listState.canScrollForward },
                            onPrevious = onSwipeToPreviousDocument,
                            onNext = onSwipeToNextDocument
                        )
                        .padding(horizontal = 16.dp)
                        .then(if (!isTruncated) Modifier.windowInsetsPadding(WindowInsets.statusBars).padding(top = com.abhisheksati.mydoc.ui.viewer.controls.ViewerChrome.topBarHeight) else Modifier)
                        .padding(bottom = com.abhisheksati.mydoc.ui.viewer.controls.ViewerChrome.bottomBarHeight)
                ) {
                if (renderMarkdown) {
                    val scale = readingPrefs.fontScale
                    fun styled(raw: String, size: Float, weight: FontWeight = FontWeight.Normal): Pair<AnnotatedString, TextUnit> =
                        buildInlineSpan(
                            raw = raw,
                            query = searchQuery.trim(),
                            base = SpanStyle(
                                color = textColor,
                                fontSize = (size * scale).sp,
                                fontWeight = weight,
                            ),
                            mono = FontFamily.Monospace,
                            highlight = SpanStyle(background = DocumentCanvasColors.searchHighlight, color = textColor),
                        ) to (size * 1.6f * scale).sp
                    itemsIndexed(markdownNodes) { _, node ->
                        when (node) {
                            is MdNode.Heading -> {
                                val size = when (node.level) {
                                    1 -> 28
                                    2 -> 23
                                    3 -> 20
                                    else -> 17
                                }
                                val (text, lineHeight) = styled(node.raw, size.toFloat(), FontWeight.Bold)
                                Column(modifier = Modifier.padding(top = if (node.level <= 2) 20.dp else 12.dp, bottom = 8.dp)) {
                                    Text(text = text, lineHeight = lineHeight)
                                    if (node.level == 1) {
                                        Box(
                                            modifier = Modifier
                                                .padding(top = 6.dp)
                                                .width(44.dp)
                                                .height(3.dp)
                                                .background(colors.accent)
                                        )
                                    }
                                }
                            }
                            is MdNode.Paragraph -> {
                                val (text, lineHeight) = styled(node.raw, 16f)
                                Text(
                                    text = text,
                                    lineHeight = lineHeight,
                                    modifier = Modifier.padding(bottom = 14.dp),
                                )
                            }
                            is MdNode.ListItem -> {
                                val (text, lineHeight) = styled(node.raw, 16f)
                                Row(modifier = Modifier.padding(bottom = 6.dp)) {
                                    Text(
                                        text = node.marker,
                                        color = colors.accent,
                                        fontSize = (16 * scale).sp,
                                        fontWeight = if (node.ordered) FontWeight.SemiBold else FontWeight.Normal,
                                        modifier = Modifier.width(if (node.ordered) 30.dp else 22.dp),
                                    )
                                    Text(
                                        text = text,
                                        lineHeight = lineHeight,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                            is MdNode.BlockQuote -> {
                                val (text, lineHeight) = styled(node.raw, 16f)
                                Row(modifier = Modifier.padding(bottom = 14.dp)) {
                                    Box(
                                        modifier = Modifier
                                            .padding(end = 12.dp, top = 4.dp)
                                            .width(3.dp)
                                            .height(22.dp)
                                            .background(colors.accent.copy(alpha = 0.6f))
                                    )
                                    Text(
                                        text = text,
                                        color = secondaryTextColor,
                                        lineHeight = lineHeight,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                            is MdNode.Rule -> Box(
                                modifier = Modifier
                                    .padding(vertical = 18.dp)
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(colors.divider)
                            )
                        }
                    }
                } else if (renderHtml) {
                    val scale = readingPrefs.fontScale
                    fun styledHtml(spans: List<HtmlSpan>, size: Float, weight: FontWeight = FontWeight.Normal): Pair<AnnotatedString, TextUnit> =
                        buildHtmlSpan(
                            spans = spans,
                            query = searchQuery,
                            base = SpanStyle(
                                color = textColor,
                                fontSize = (size * scale).sp,
                                fontWeight = weight,
                            ),
                            mono = FontFamily.Monospace,
                            highlight = SpanStyle(background = DocumentCanvasColors.searchHighlight, color = textColor),
                        ) to (size * 1.6f * scale).sp
                    itemsIndexed(htmlNodes) { nodeIndex, node ->
                        val hitBg = if (nodeIndex == activeMatchLine) DocumentCanvasColors.activeHighlight.copy(alpha = 0.25f) else Color.Transparent
                        when (node) {
                            is HtmlNode.Heading -> {
                                val size = when (node.level) {
                                    1 -> 28
                                    2 -> 23
                                    3 -> 20
                                    else -> 17
                                }
                                val (text, lineHeight) = styledHtml(node.spans, size.toFloat(), FontWeight.Bold)
                                Column(modifier = Modifier.fillMaxWidth().background(hitBg).padding(top = if (node.level <= 2) 20.dp else 12.dp, bottom = 8.dp)) {
                                    Text(text = text, lineHeight = lineHeight)
                                    if (node.level == 1) {
                                        Box(
                                            modifier = Modifier
                                                .padding(top = 6.dp)
                                                .width(44.dp)
                                                .height(3.dp)
                                                .background(colors.accent)
                                        )
                                    }
                                }
                            }
                            is HtmlNode.Paragraph -> {
                                val (text, lineHeight) = styledHtml(node.spans, 16f)
                                Text(
                                    text = text,
                                    lineHeight = lineHeight,
                                    modifier = Modifier.fillMaxWidth().background(hitBg).padding(bottom = 14.dp),
                                )
                            }
                            is HtmlNode.ListItem -> {
                                val (text, lineHeight) = styledHtml(node.spans, 16f)
                                Row(modifier = Modifier.fillMaxWidth().background(hitBg).padding(bottom = 6.dp)) {
                                    Text(
                                        text = node.marker,
                                        color = colors.accent,
                                        fontSize = (16 * scale).sp,
                                        fontWeight = if (node.ordered) FontWeight.SemiBold else FontWeight.Normal,
                                        modifier = Modifier.width(if (node.ordered) 30.dp else 22.dp),
                                    )
                                    Text(
                                        text = text,
                                        lineHeight = lineHeight,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                            is HtmlNode.BlockQuote -> {
                                val (text, lineHeight) = styledHtml(node.spans, 16f)
                                Row(modifier = Modifier.fillMaxWidth().background(hitBg).padding(bottom = 14.dp)) {
                                    Box(
                                        modifier = Modifier
                                            .padding(end = 12.dp, top = 4.dp)
                                            .width(3.dp)
                                            .height(22.dp)
                                            .background(colors.accent.copy(alpha = 0.6f))
                                    )
                                    Text(
                                        text = text,
                                        color = secondaryTextColor,
                                        lineHeight = lineHeight,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                            is HtmlNode.Preformatted -> {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(bottom = 14.dp)
                                        .background(colors.surfaceMuted, MaterialTheme.shapes.small)
                                        .horizontalScroll(rememberScrollState())
                                        .padding(12.dp)
                                ) {
                                    Text(
                                        text = node.text,
                                        color = textColor,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = (13.5f * scale).sp,
                                        lineHeight = (20 * scale).sp
                                    )
                                }
                            }
                            is HtmlNode.Rule -> Box(
                                modifier = Modifier
                                    .padding(vertical = 18.dp)
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(colors.divider)
                            )
                        }
                    }
                } else {
                    itemsIndexed(lines) { index, line ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                if (index == activeMatchLine) DocumentCanvasColors.activeHighlight.copy(alpha = 0.3f)
                                else Color.Transparent
                            )
                    ) {
                        if (showLineNumbers) {
                            Text(
                                text = "${index + 1}",
                                color = secondaryTextColor.copy(alpha = 0.5f),
                                fontSize = (12 * readingPrefs.fontScale).sp,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier
                                    .width(36.dp)
                                    .padding(end = 6.dp)
                            )
                        }

                        val annotated = buildAnnotatedString {
                            val query = searchQuery.trim()
                            if (query.isNotEmpty() && line.contains(query, ignoreCase = true)) {
                                var startIndex = 0
                                while (startIndex < line.length) {
                                    val matchIndex = line.indexOf(query, startIndex, ignoreCase = true)
                                    if (matchIndex != -1) {
                                        append(line.substring(startIndex, matchIndex))
                                        withStyle(SpanStyle(background = DocumentCanvasColors.searchHighlight, color = textColor)) {
                                            append(line.substring(matchIndex, matchIndex + query.length))
                                        }
                                        startIndex = matchIndex + query.length
                                    } else {
                                        append(line.substring(startIndex))
                                        break
                                    }
                                }
                            } else {
                                append(line)
                            }
                        }

                        Text(
                            text = annotated,
                            color = textColor,
                            fontSize = (14 * readingPrefs.fontScale).sp,
                            fontFamily = FontFamily.Monospace,
                            lineHeight = (20 * readingPrefs.fontScale).sp
                        )
                    }
                    }
                }
            }
        }
            }
    }
}
}

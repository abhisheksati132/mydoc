package com.abhisheksati.mydoc.ui.viewer.pdf

import com.abhisheksati.mydoc.R
import android.graphics.Bitmap
import android.graphics.RectF
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import com.abhisheksati.mydoc.designsystem.components.AppProgressIndicator
import com.abhisheksati.mydoc.domain.model.ReadingMode
import com.abhisheksati.mydoc.ui.viewer.controls.ZoomTileCache
import com.abhisheksati.mydoc.rendering.engine.SearchMatch
import com.abhisheksati.mydoc.rendering.engine.TextSelectionResult
import com.abhisheksati.mydoc.viewmodel.ViewerViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.abhisheksati.mydoc.designsystem.tokens.DocumentCanvasColors
import com.abhisheksati.mydoc.designsystem.tokens.rememberGatedHaptics

/**
 * High-performance PDF page renderer with debounced progressive rendering,
 * centroid tile sharp-zoom overlays, search match highlights, and text selection quads.
 */
@Composable
internal fun PageItemView(
    pageIndex: Int,
    viewModel: ViewerViewModel,
    readingMode: ReadingMode,
    zoomScale: Float = 1f,
    isFitPage: Boolean = false,
    searchMatches: List<SearchMatch>,
    activeMatch: SearchMatch? = null,
    selection: TextSelectionResult? = null,
    onLongPressPage: ((Int) -> Unit)? = null,
    onLongPressOffset: ((Int, Offset, Size) -> Unit)? = null
) {
    val haptic = rememberGatedHaptics()
    // Reading the cache is free; a cache miss is resolved off the main thread so a page render
    // holding the renderer lock cannot stall this frame.
    var pageSize by remember(pageIndex) { mutableStateOf(viewModel.peekPageSize(pageIndex)) }
    LaunchedEffect(pageIndex) {
        if (pageSize == null) {
            pageSize = withContext(Dispatchers.Default) { viewModel.getPageSize(pageIndex) }
        }
    }
    val (origWidth, origHeight) = pageSize ?: Pair(595f, 842f)
    val rawRatio = if (origHeight > 0f && origWidth > 0f) origWidth / origHeight else 0.707f
    val aspectRatio = if (rawRatio.isFinite() && rawRatio > 0.05f) rawRatio else 0.707f

    // Base bitmap: Two-step load (instant cache hit / low-res preview, then 60ms fling-debounced 1.8x base)
    @Suppress("ProduceStateDoesNotAssignValue")
    val baseBitmap by produceState<Bitmap?>(initialValue = null, pageIndex, readingMode) {
        val cachedHigh = viewModel.getCachedPageBitmap(pageIndex, 1.8f)
        if (cachedHigh != null) {
            value = cachedHigh
            return@produceState
        }

        val lowRes = withContext(Dispatchers.Default) {
            tracePreview("MyDoc PDF preview") { viewModel.renderPageBitmap(pageIndex, 0.35f) }
        }
        if (lowRes != null) {
            value = lowRes
        }

        delay(60)

        val highRes = withContext(Dispatchers.Default) {
            viewModel.renderPageBitmap(pageIndex, 1.8f)
        }
        if (highRes != null) {
            value = highRes
        }
    }

    // High-scale Sharp Zoom Tile state
    var pageLayoutCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var visibleRegion by remember { mutableStateOf<RectF?>(null) }
    var tileBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var tileRegion by remember { mutableStateOf<RectF?>(null) }

    val tileAlpha by animateFloatAsState(
        targetValue = if (tileBitmap != null) 1.0f else 0.0f,
        animationSpec = tween(120),
        label = "tileCrossfade"
    )

    // Debounced region rendering: starts 150ms after gesture settles when zoom > 1.3x
    LaunchedEffect(pageIndex, readingMode, zoomScale, visibleRegion) {
        if (zoomScale > 1.3f && visibleRegion != null) {
            val reg = visibleRegion ?: return@LaunchedEffect
            if (reg.width() > 0.02f && reg.height() > 0.02f) {
                delay(150) // Debounce 150ms
                val docUri = viewModel.documentUri
                val key = ZoomTileCache.makeKey(docUri, pageIndex, reg, zoomScale, readingMode)
                val cached = ZoomTileCache.get(key)
                if (cached != null) {
                    tileBitmap = cached
                    tileRegion = reg
                } else {
                    val coords = pageLayoutCoordinates
                    if (coords != null && coords.isAttached) {
                        val pageW = coords.boundsInWindow().width
                        val overlapW = (reg.width() * pageW).toInt().coerceAtLeast(1)
                        val overlapH = (reg.height() * (pageW / aspectRatio.coerceAtLeast(0.05f))).toInt().coerceAtLeast(1)

                        // Cap to 24 MB and max dimension 4096 px
                        val maxPixels = (24 * 1024 * 1024) / 4
                        var targetW = overlapW.coerceAtMost(4096)
                        var targetH = overlapH.coerceAtMost(4096)
                        if (targetW.toLong() * targetH > maxPixels) {
                            val ratio = kotlin.math.sqrt(maxPixels.toDouble() / (targetW.toLong() * targetH))
                            targetW = (targetW * ratio).toInt().coerceAtLeast(1)
                            targetH = (targetH * ratio).toInt().coerceAtLeast(1)
                        }

                        val rendered = withContext(Dispatchers.Default) {
                            try {
                                viewModel.renderRegionBitmap(
                                    pageIndex = pageIndex,
                                    region = reg,
                                    pageWidthPx = pageW,
                                    outWidth = targetW,
                                    outHeight = targetH
                                )
                            } catch (_: Throwable) {
                                null
                            }
                        }
                        if (rendered != null) {
                            ZoomTileCache.put(key, rendered)
                            tileBitmap = rendered
                            tileRegion = reg
                        }
                    }
                }
            }
        } else {
            tileBitmap = null
            tileRegion = null
        }
    }

    DisposableEffect(pageIndex) {
        onDispose {
            tileBitmap = null
            tileRegion = null
        }
    }

    val itemBg = when (readingMode) {
        ReadingMode.INVERTED_DARK -> DocumentCanvasColors.blackPage // True AMOLED Black
        ReadingMode.SEPIA -> DocumentCanvasColors.sepiaPage
        ReadingMode.EYE_COMFORT -> DocumentCanvasColors.eyeComfortPage
        ReadingMode.NORMAL -> DocumentCanvasColors.pdfPage
    }

    // Bitmaps are already color-transformed at render time by MuPdfRenderer.
    // Setting pageColorFilter = null prevents applying the filter a second time in Compose.
    val pageColorFilter: androidx.compose.ui.graphics.ColorFilter? = null

    Box(
        modifier = (if (isFitPage) {
            Modifier
                .fillMaxHeight()
                .aspectRatio(aspectRatio, matchHeightConstraintsFirst = true)
        } else {
            Modifier
                .fillMaxWidth()
                .aspectRatio(aspectRatio, matchHeightConstraintsFirst = false)
        })
            .background(itemBg)
            .onGloballyPositioned { coordinates ->
                pageLayoutCoordinates = coordinates
                val root = coordinates.findRootCoordinates()
                val pageInRoot = coordinates.boundsInRoot()
                val rootRect = Rect(0f, 0f, root.size.width.toFloat(), root.size.height.toFloat())
                val overlap = pageInRoot.intersect(rootRect)
                if (overlap.width > 0f && overlap.height > 0f && pageInRoot.width > 0f && pageInRoot.height > 0f) {
                    val relL = ((overlap.left - pageInRoot.left) / pageInRoot.width).coerceIn(0f, 1f)
                    val relT = ((overlap.top - pageInRoot.top) / pageInRoot.height).coerceIn(0f, 1f)
                    val relR = ((overlap.right - pageInRoot.left) / pageInRoot.width).coerceIn(0f, 1f)
                    val relB = ((overlap.bottom - pageInRoot.top) / pageInRoot.height).coerceIn(0f, 1f)
                    visibleRegion = RectF(relL, relT, relR, relB)
                } else {
                    visibleRegion = null
                }
            }
            .pointerInput(pageIndex) {
                detectTapGestures(
                    onLongPress = { offset ->
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        if (onLongPressOffset != null) {
                            onLongPressOffset.invoke(pageIndex, offset, Size(size.width.toFloat(), size.height.toFloat()))
                        } else {
                            onLongPressPage?.invoke(pageIndex)
                        }
                    }
                )
            }
    ) {
        val bmp = baseBitmap
        if (bmp != null && !bmp.isRecycled) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = stringResource(R.string.cd_document_page_thumbnail, pageIndex + 1),
                colorFilter = pageColorFilter,
                modifier = Modifier.fillMaxSize()
            )

            val tile = tileBitmap
            val reg = tileRegion
            if (tile != null && !tile.isRecycled && reg != null && tileAlpha > 0f) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val dstLeft = reg.left * size.width
                    val dstTop = reg.top * size.height
                    val dstW = (reg.right - reg.left) * size.width
                    val dstH = (reg.bottom - reg.top) * size.height
                    drawImage(
                        image = tile.asImageBitmap(),
                        dstOffset = androidx.compose.ui.unit.IntOffset(dstLeft.toInt(), dstTop.toInt()),
                        dstSize = androidx.compose.ui.unit.IntSize(dstW.toInt().coerceAtLeast(1), dstH.toInt().coerceAtLeast(1)),
                        alpha = tileAlpha,
                        colorFilter = pageColorFilter
                    )
                }
            }

            if (searchMatches.isNotEmpty()) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val scaleX = size.width / origWidth
                    val scaleY = size.height / origHeight

                    for (match in searchMatches) {
                        val left = match.bounds.left * scaleX
                        val top = match.bounds.top * scaleY
                        val right = match.bounds.right * scaleX
                        val bottom = match.bounds.bottom * scaleY
                        val isCurrent = match == activeMatch

                        if (isCurrent) {
                            drawRect(
                                color = DocumentCanvasColors.annotationOrange,
                                topLeft = Offset(left, top),
                                size = Size(right - left, bottom - top)
                            )
                            drawRect(
                                color = DocumentCanvasColors.annotationRed,
                                topLeft = Offset(left, top),
                                size = Size(right - left, bottom - top),
                                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.dp.toPx())
                            )
                        } else {
                            drawRect(
                                color = DocumentCanvasColors.searchHighlight,
                                topLeft = Offset(left, top),
                                size = Size(right - left, bottom - top)
                            )
                        }
                    }
                }
            }

            val sel = selection
            if (sel != null && sel.highlightRects.isNotEmpty()) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val scaleX = size.width / origWidth
                    val scaleY = size.height / origHeight
                    for (rect in sel.highlightRects) {
                        val left = rect.left * scaleX
                        val top = rect.top * scaleY
                        val right = rect.right * scaleX
                        val bottom = rect.bottom * scaleY
                        drawRect(
                            color = DocumentCanvasColors.annotationAccent,
                            topLeft = Offset(left, top),
                            size = Size((right - left).coerceAtLeast(4f), (bottom - top).coerceAtLeast(4f))
                        )
                    }
                }
            }
        } else {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                AppProgressIndicator()
            }
        }
    }
}


private inline fun <T> tracePreview(section: String, block: () -> T): T {
    android.os.Trace.beginSection(section)
    return try {
        block()
    } finally {
        android.os.Trace.endSection()
    }
}

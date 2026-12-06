package com.abhisheksati.mydoc.rendering.engine
import com.abhisheksati.mydoc.util.SecureLog
import kotlinx.coroutines.CancellationException

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.abhisheksati.mydoc.domain.model.ReadingMode
import com.abhisheksati.mydoc.rendering.cache.TileBitmapCache
import com.abhisheksati.mydoc.tools.pdf.internal.PdfBoxHelper
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Standard Android OS built-in PDF Renderer with PDFBox textual intelligence fallback.
 * Guaranteed to work on all Android devices (API 21+).
 */
class AndroidPdfRenderer(
    private val file: File,
    private val context: Context? = null,
    private val tileCache: TileBitmapCache = TileBitmapCache()
) : DocumentRenderer {

    private val lock = ReentrantLock()
    private var pfd: ParcelFileDescriptor? = null
    private var pdfRenderer: PdfRenderer? = null
    @Volatile private var closed = false

    init {
        lock.withLock {
            try {
                pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                pfd?.let {
                    pdfRenderer = PdfRenderer(it)
                }
            } catch (_: Throwable) {
                try { pfd?.close() } catch (_: Throwable) {}
                pfd = null
                pdfRenderer = null
            }
        }
    }

    private val pageSizeCache = java.util.concurrent.ConcurrentHashMap<Int, Pair<Float, Float>>()

    // PDFBox parses the whole file on every load, so the text and outline paths share one
    // document for the renderer's lifetime instead of re-loading it per page. Callers must
    // already hold `lock`.
    private var pdfBoxDocument: PDDocument? = null

    private fun pdfBoxDocument(): PDDocument? {
        if (closed) return null
        pdfBoxDocument?.let { return it }
        if (context != null) {
            PdfBoxHelper.ensureInitialized(context)
        }
        return runCatching { PDDocument.load(file) }.getOrNull()?.also { pdfBoxDocument = it }
    }

    // The OS renderer refuses an encrypted file at open time and never tells the caller why, so
    // this engine reports no knowledge of protection rather than a false positive: `supports
    // PasswordAuthentication` (default false) is what tells the viewer that a locked document on
    // this path is a capability limit, not a damaged file.
    override val isPasswordProtected: Boolean
        get() = false

    override fun authenticatePassword(password: String): Boolean = false

    override val pageCount: Int
        get() = lock.withLock { pdfRenderer?.pageCount ?: 0 }

    override fun peekPageSize(pageIndex: Int): Pair<Float, Float>? = pageSizeCache[pageIndex]

    override fun getPageSize(pageIndex: Int): Pair<Float, Float> {
        pageSizeCache[pageIndex]?.let { return it }
        return lock.withLock {
            pageSizeCache[pageIndex]?.let { return@withLock it }
            val renderer = pdfRenderer ?: return@withLock Pair(595f, 842f)
            if (pageIndex < 0 || pageIndex >= (pdfRenderer?.pageCount ?: 0)) return@withLock Pair(595f, 842f)
            try {
                val page = renderer.openPage(pageIndex)
                try {
                    val w = page.width.toFloat()
                    val h = page.height.toFloat()
                    val size = Pair(w, h)
                    pageSizeCache[pageIndex] = size
                    size
                } finally {
                    page.close()
                }
            } catch (_: Throwable) {
                Pair(595f, 842f)
            }
        }
    }

    override fun getCachedPage(pageIndex: Int, scale: Float, mode: ReadingMode): Bitmap? {
        val cached = tileCache.get(pageIndex, scale, mode)
        return if (cached != null && !cached.isRecycled) cached else null
    }

    override fun renderPage(pageIndex: Int, scale: Float, mode: ReadingMode): Bitmap? {
        val cached = tileCache.get(pageIndex, scale, mode)
        if (cached != null && !cached.isRecycled) return cached

        return lock.withLock {
            val renderer = pdfRenderer ?: return@withLock null
            if (pageIndex < 0 || pageIndex >= (pdfRenderer?.pageCount ?: 0)) return@withLock null

            var baseBitmap: Bitmap? = null
            try {
                val page = renderer.openPage(pageIndex)
                try {
                    val origWidth = page.width
                    val origHeight = page.height

                    // Same budget as the native engine: a page whose box is huge is rendered
                    // smaller rather than asking for a multi-gigabyte bitmap.
                    val area = origWidth.toDouble() * origHeight.toDouble()
                    val budgetScale =
                        if (area > 0.0) kotlin.math.sqrt(24_000_000.0 / area).toFloat() else scale
                    val effectiveScale =
                        if (scale > budgetScale) budgetScale.coerceAtLeast(0.02f) else scale
                    val scaledWidth = (origWidth * effectiveScale).toInt().coerceAtLeast(1)
                    val scaledHeight = (origHeight * effectiveScale).toInt().coerceAtLeast(1)

                    baseBitmap = Bitmap.createBitmap(scaledWidth, scaledHeight, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(baseBitmap)
                    canvas.drawColor(Color.WHITE)

                    page.render(baseBitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                } finally {
                    page.close()
                }

                val finalBitmap = when (mode) {
                    ReadingMode.INVERTED_DARK -> {
                        val converted = invertBitmapColors(baseBitmap)
                        if (converted !== baseBitmap && !baseBitmap.isRecycled) {
                            baseBitmap.recycle()
                        }
                        converted
                    }
                    ReadingMode.SEPIA -> {
                        val converted = applySepiaFilter(baseBitmap)
                        if (converted !== baseBitmap && !baseBitmap.isRecycled) {
                            baseBitmap.recycle()
                        }
                        converted
                    }
                    ReadingMode.EYE_COMFORT -> {
                        val converted = applyEyeComfortFilter(baseBitmap)
                        if (converted !== baseBitmap && !baseBitmap.isRecycled) {
                            baseBitmap.recycle()
                        }
                        converted
                    }
                    ReadingMode.NORMAL -> baseBitmap
                }

                tileCache.put(pageIndex, scale, mode, finalBitmap)
                finalBitmap
            } catch (_: Throwable) {
                baseBitmap?.recycle()
                null
            }
        }
    }

    override fun renderRegion(
        pageIndex: Int,
        region: android.graphics.RectF,
        pageWidthPx: Float,
        outWidth: Int,
        outHeight: Int,
        mode: ReadingMode
    ): Bitmap? = lock.withLock {
        val renderer = pdfRenderer ?: return@withLock null
        if (pageIndex < 0 || pageIndex >= (pdfRenderer?.pageCount ?: 0) || outWidth <= 0 || outHeight <= 0) return@withLock null

        val page = try {
            renderer.openPage(pageIndex)
        } catch (_: Throwable) {
            return@withLock null
        }

        var baseBitmap: Bitmap? = null
        try {
            try {
                val srcW = page.width.toFloat().coerceAtLeast(1f)
                val srcH = page.height.toFloat().coerceAtLeast(1f)
                val s = pageWidthPx / srcW
                val pageHeightPx = srcH * s

                baseBitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
                baseBitmap.eraseColor(Color.WHITE)

                val matrix = android.graphics.Matrix().apply {
                    postScale(s, s)
                    postTranslate(-region.left * pageWidthPx, -region.top * pageHeightPx)
                }

                page.render(baseBitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            } finally {
                page.close()
            }

            val finalBitmap = when (mode) {
                ReadingMode.INVERTED_DARK -> {
                    val converted = invertBitmapColors(baseBitmap)
                    if (converted !== baseBitmap && !baseBitmap.isRecycled) {
                        baseBitmap.recycle()
                    }
                    converted
                }
                ReadingMode.SEPIA -> {
                    val converted = applySepiaFilter(baseBitmap)
                    if (converted !== baseBitmap && !baseBitmap.isRecycled) {
                        baseBitmap.recycle()
                    }
                    converted
                }
                ReadingMode.EYE_COMFORT -> {
                    val converted = applyEyeComfortFilter(baseBitmap)
                    if (converted !== baseBitmap && !baseBitmap.isRecycled) {
                        baseBitmap.recycle()
                    }
                    converted
                }
                ReadingMode.NORMAL -> baseBitmap
            }
            finalBitmap
        } catch (_: Throwable) {
            baseBitmap?.recycle()
            null
        }
    }

    /** Null means the text layer could not be read; empty means the page has no text. */
    override fun getPageText(pageIndex: Int): String? = lock.withLock {
        if (pageIndex < 0 || pageIndex >= pageCount) return@withLock null
        try {
            val doc = pdfBoxDocument() ?: return@withLock null
            val stripper = PDFTextStripper()
            stripper.startPage = pageIndex + 1
            stripper.endPage = pageIndex + 1
            stripper.getText(doc)?.trim() ?: ""
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            SecureLog.warn("AndroidPdfRenderer", "Page $pageIndex text layer unreadable", e)
            null
        }
    }

    override fun getDocumentText(): String? = lock.withLock {
        try {
            val doc = pdfBoxDocument() ?: return@withLock null
            PDFTextStripper().getText(doc)?.trim() ?: ""
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            SecureLog.warn("AndroidPdfRenderer", "Document text unreadable", e)
            null
        }
    }

    override fun search(query: String, isCancelled: () -> Boolean): List<SearchMatch> {
        if (query.isBlank() || closed) return emptyList()
        val total = pageCount
        val results = mutableListOf<SearchMatch>()
        for (p in 0 until total) {
            if (isCancelled()) return emptyList()
            // One page per lock acquisition: PDFBox and the renderer share this lock, and a whole
            // document scan used to keep page rendering waiting for the entire search.
            val hit = lock.withLock {
                try {
                    val doc = pdfBoxDocument() ?: return emptyList()
                    val stripper = PDFTextStripper()
                    stripper.startPage = p + 1
                    stripper.endPage = p + 1
                    (stripper.getText(doc) ?: "").contains(query, ignoreCase = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    SecureLog.warn("AndroidPdfRenderer", "Search skipped page $p", t)
                    false
                }
            }
            if (hit) {
                val size = getPageSize(p)
                results.add(
                    SearchMatch(
                        pageIndex = p,
                        bounds = android.graphics.RectF(0f, 0f, size.first, size.second),
                        textSnippet = query
                    )
                )
            }
        }
        return results
    }

    override fun getOutline(): List<OutlineItem> = lock.withLock {
        try {
            val doc = pdfBoxDocument() ?: return@withLock emptyList()
            val outline = doc.documentCatalog.documentOutline ?: return@withLock emptyList()
            parsePdfBoxOutline(doc, outline)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun parsePdfBoxOutline(
        doc: PDDocument,
        node: PDOutlineNode,
        currentLevel: Int = 0,
        visited: MutableSet<Any> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
    ): List<OutlineItem> {
        if (currentLevel >= 32) return emptyList()
        val items = mutableListOf<OutlineItem>()
        var current: PDOutlineItem? = node.firstChild
        while (current != null) {
            if (!visited.add(current.cosObject)) break
            val title = current.title ?: ""
            val pageNumber = try {
                val destPage = current.findDestinationPage(doc)
                if (destPage != null) doc.pages.indexOf(destPage).coerceAtLeast(0) else 0
            } catch (_: Throwable) {
                0
            }
            val children = parsePdfBoxOutline(doc, current, currentLevel + 1, visited)
            items.add(
                OutlineItem(
                    title = title,
                    pageIndex = pageNumber,
                    level = currentLevel,
                    children = children
                )
            )
            current = current.nextSibling
        }
        return items
    }

    override fun close() {
        lock.withLock {
            closed = true
            pageSizeCache.clear()
            tileCache.recycleAll()
            try {
                pdfBoxDocument?.close()
            } catch (_: Throwable) {
            }
            pdfBoxDocument = null
            try {
                pdfRenderer?.close()
            } catch (_: Throwable) {
            }
            try {
                pfd?.close()
            } catch (_: Throwable) {
            }
            pdfRenderer = null
            pfd = null
        }
    }

    companion object {
        fun invertBitmapColors(src: Bitmap): Bitmap {
            val width = src.width
            val height = src.height
            val inverted = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(inverted)
            val paint = Paint()
            val colorMatrix = ColorMatrix(floatArrayOf(
                -1.0f, 0f, 0f, 0f, 255f,
                0f, -1.0f, 0f, 0f, 255f,
                0f, 0f, -1.0f, 0f, 255f,
                0f, 0f, 0f, 1.0f, 0f
            ))
            paint.colorFilter = ColorMatrixColorFilter(colorMatrix)
            canvas.drawBitmap(src, 0f, 0f, paint)
            return inverted
        }

        fun applySepiaFilter(src: Bitmap): Bitmap {
            val width = src.width
            val height = src.height
            val sepia = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(sepia)
            val paint = Paint()
            val matrix = ColorMatrix()
            matrix.set(floatArrayOf(
                0.393f, 0.769f, 0.189f, 0f, 0f,
                0.349f, 0.686f, 0.168f, 0f, 0f,
                0.272f, 0.534f, 0.131f, 0f, 0f,
                0f, 0f, 0f, 1.0f, 0f
            ))
            paint.colorFilter = ColorMatrixColorFilter(matrix)
            canvas.drawBitmap(src, 0f, 0f, paint)
            return sepia
        }

        fun applyEyeComfortFilter(src: Bitmap): Bitmap {
            val width = src.width
            val height = src.height
            val filtered = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(filtered)
            val paint = Paint()
            // Gentle warm amber filter reducing blue spectrum while preserving text legibility
            val matrix = ColorMatrix(floatArrayOf(
                1.0f, 0.0f, 0.0f, 0f, 0f,
                0.0f, 0.94f, 0.0f, 0f, 0f,
                0.0f, 0.0f, 0.76f, 0f, 0f,
                0.0f, 0.0f, 0.0f, 1.0f, 0f
            ))
            paint.colorFilter = ColorMatrixColorFilter(matrix)
            canvas.drawBitmap(src, 0f, 0f, paint)
            return filtered
        }
    }
}

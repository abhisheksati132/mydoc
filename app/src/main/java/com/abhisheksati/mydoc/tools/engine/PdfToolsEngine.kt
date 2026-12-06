package com.abhisheksati.mydoc.tools.engine

import com.abhisheksati.mydoc.R
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument as AndroidPdfDocument
import android.net.Uri
import com.abhisheksati.mydoc.rendering.engine.presentation.PptxParser
import com.abhisheksati.mydoc.rendering.engine.spreadsheet.SpreadsheetParser
import com.abhisheksati.mydoc.rendering.engine.word.DocxBlock
import com.abhisheksati.mydoc.rendering.engine.word.DocxParser
import com.abhisheksati.mydoc.tools.model.CompressionLevel
import com.abhisheksati.mydoc.tools.model.PageMargin
import com.abhisheksati.mydoc.tools.model.PageNumberFormat
import com.abhisheksati.mydoc.tools.model.PageNumberPosition
import com.abhisheksati.mydoc.tools.model.PageSizeFormat
import com.abhisheksati.mydoc.tools.model.PdfTool
import com.abhisheksati.mydoc.tools.model.ToolExecutionResult
import com.abhisheksati.mydoc.tools.model.ToolOptions
import com.abhisheksati.mydoc.tools.model.ToolProgress
import com.abhisheksati.mydoc.tools.pdf.pagenumber.PdfPageNumberer
import com.abhisheksati.mydoc.tools.pdf.watermark.PdfWatermarker
import com.abhisheksati.mydoc.ocr.OcrEngine
import com.abhisheksati.mydoc.tools.pdf.internal.PdfBoxHelper
import com.abhisheksati.mydoc.tools.security.SignatureStorage
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.PDDocumentInformation
import com.tom_roush.pdfbox.pdmodel.common.PDMetadata
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDOutputIntent
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import com.artifex.mupdf.fitz.ColorSpace
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.PDFAnnotation
import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.PDFPage
import com.artifex.mupdf.fitz.Rect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Robust, fully offline PDF Toolkit Engine implementing all 24 tools.
 * Strict safety rules:
 * 1. Never modifies original files.
 * 2. Background processing with cooperative cancellation.
 * 3. Page-by-page streaming to avoid OOM.
 * 4. Automatic temporary file cleanup in finally blocks.
 */
internal const val MAX_TOOL_INPUT_BYTES = 256L * 1024 * 1024
private const val MAX_TOOL_TOTAL_BYTES = 512L * 1024 * 1024

/**
 * Copies one provider stream into the staging file. Every iteration checks for cancellation, so
 * Cancel interrupts an indefinitely streaming provider, and the byte cap stops one that never ends
 * from filling the cache partition.
 */
internal suspend fun copyStagedInput(
    input: java.io.InputStream,
    output: java.io.OutputStream,
    maxBytes: Long = MAX_TOOL_INPUT_BYTES
) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        val read = input.read(buffer)
        if (read < 0) break
        total += read
        if (total > maxBytes) {
            throw java.io.IOException(
                "Input exceeds the ${maxBytes / (1024 * 1024)} MiB per-file limit"
            )
        }
        output.write(buffer, 0, read)
    }
}

class PdfToolsEngine(private val context: Context) {

    suspend fun executeTool(
        tool: PdfTool,
        inputUris: List<Uri>,
        options: ToolOptions,
        onProgress: (ToolProgress) -> Unit
    ): ToolExecutionResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        val tempFilesToDelete = mutableListOf<File>()
        var resultFileToClean: File? = null

        try {
            if (inputUris.isEmpty()) {
                return@withContext ToolExecutionResult(
                    success = false,
                    tool = tool,
                    errorMessage = "No input file provided."
                )
            }

            onProgress(ToolProgress(0, 100, 5, "Preparing input files...", false))

            // Copy URIs to temp files safely
            var stagedBytes = 0L
            val inputFiles = inputUris.map { uri ->
                currentCoroutineContext().ensureActive()
                val staged = copyUriToTemp(uri, tempFilesToDelete)
                stagedBytes += staged.length()
                if (stagedBytes > MAX_TOOL_TOTAL_BYTES) {
                    throw java.io.IOException(
                        "Selected files exceed the ${MAX_TOOL_TOTAL_BYTES / (1024 * 1024)} MiB total limit"
                    )
                }
                staged
            }

            val primaryFile = inputFiles.firstOrNull()
            fun requirePrimaryFile(): File = primaryFile
                ?: throw IllegalArgumentException("Primary input file is required for ${context.getString(tool.titleRes)}")

            val initialSizeBytes = inputFiles.sumOf { it.length() }
            val initialPages = primaryFile?.let { countDocumentPages(it) } ?: 0
            var skippedImages: List<String> = emptyList()

            onProgress(ToolProgress(10, 100, 15, "Executing ${context.getString(tool.titleRes)}...", false))

            val resultFile: File = when (tool) {
                // 1. Organize
                PdfTool.MERGE -> mergePdfs(inputFiles, options, onProgress)
                PdfTool.SPLIT -> splitPdf(requirePrimaryFile(), options, onProgress)
                PdfTool.REMOVE_PAGES -> removePages(requirePrimaryFile(), options, onProgress)
                PdfTool.REORDER_PAGES -> reorderPages(requirePrimaryFile(), options, onProgress)
                PdfTool.EXTRACT_PAGES -> extractPages(requirePrimaryFile(), options, onProgress)
                PdfTool.ROTATE -> rotatePdf(requirePrimaryFile(), options, onProgress)
                PdfTool.CROP -> cropPdf(requirePrimaryFile(), options, onProgress)

                // 2. Optimize
                PdfTool.COMPRESS -> compressPdf(requirePrimaryFile(), options, onProgress)
                PdfTool.REPAIR -> repairPdf(requirePrimaryFile(), onProgress)

                // 3. Convert (to PDF)
                PdfTool.IMAGE_TO_PDF -> imagesToPdf(inputFiles, options, onProgress) { indices ->
                    skippedImages = indices.map { resolveUriDisplayName(inputUris[it]) }
                }
                PdfTool.TEXT_TO_PDF -> textOrCsvToPdf(requirePrimaryFile(), onProgress)

                // 4. Convert (from PDF)
                PdfTool.PDF_TO_IMAGES -> pdfToImagesZip(requirePrimaryFile(), options, onProgress)
                PdfTool.PDF_TO_TEXT_MD -> pdfToTextOrMarkdown(requirePrimaryFile(), onProgress)
                PdfTool.PDF_TO_OFFICE -> pdfToOfficeDocument(requirePrimaryFile(), onProgress)
                PdfTool.EXTRACT_ASSETS -> extractAssetsZip(requirePrimaryFile(), onProgress)

                // 5. Edit
                PdfTool.ANNOTATE -> annotatePdf(requirePrimaryFile(), options, onProgress)
                PdfTool.ADD_PAGE_NUMBERS -> addPageNumbers(requirePrimaryFile(), options, onProgress)
                PdfTool.ADD_WATERMARK -> addWatermark(requirePrimaryFile(), options, onProgress)
                PdfTool.SIGN_PDF -> signPdf(requirePrimaryFile(), options, onProgress)

                // 6. Security
                PdfTool.PROTECT -> protectPdf(requirePrimaryFile(), options, onProgress)
                PdfTool.UNLOCK -> unlockPdf(requirePrimaryFile(), options, onProgress)
                PdfTool.REDACT -> redactPdf(requirePrimaryFile(), options, onProgress)
                PdfTool.STRIP_METADATA -> stripMetadata(requirePrimaryFile(), onProgress)

                // 7. Scan
                PdfTool.SCAN_TO_PDF -> imagesToPdf(inputFiles, options, onProgress) { indices ->
                    skippedImages = indices.map { resolveUriDisplayName(inputUris[it]) }
                }
            }
            resultFileToClean = resultFile

            currentCoroutineContext().ensureActive()
            if (!resultFile.exists() || resultFile.length() == 0L) {
                throw IllegalStateException("The tool produced an empty output file.")
            }
            onProgress(ToolProgress(100, 100, 100, "Completed.", false))

            val finalSizeBytes = resultFile.length()
            val finalPages = if (resultFile.extension.equals("pdf", ignoreCase = true)) {
                val pages = countDocumentPages(resultFile)
                if (pages <= 0) {
                    throw IllegalStateException("The tool produced an unreadable or corrupt PDF document.")
                }
                pages
            } else {
                initialPages
            }

            var warningNote: String? = null
            if (tool == PdfTool.COMPRESS) {
                val savingsPercent = if (initialSizeBytes > 0) {
                    ((initialSizeBytes - finalSizeBytes).toFloat() / initialSizeBytes.toFloat()) * 100f
                } else 0f
                if (resultFile.name.contains("raster")) {
                    warningNote = "Strong raster compression converted pages to images. Searchable text, links, and forms were not preserved."
                } else if (savingsPercent <= 0.0f) {
                    warningNote = "Document could not be further compressed. It is already optimally compressed."
                } else if (savingsPercent < 5.0f) {
                    warningNote = "Compression saved only " +
                        "${String.format(java.util.Locale.getDefault(), "%.1f", savingsPercent.coerceAtLeast(0f))}%." +
                        " Images in this document are already optimized."
                }
            } else if (tool == PdfTool.PDF_TO_OFFICE) {
                warningNote = "Best-effort offline conversion. Complex multi-column layouts and vector art will not match the original."
            } else if (tool == PdfTool.REPAIR) {
                if (finalPages < initialPages && initialPages > 0) {
                    val lost = initialPages - finalPages
                    warningNote = "Recovered $finalPages of $initialPages pages. $lost damaged page(s) could not be restored."
                }
            } else if (tool == PdfTool.REDACT) {
                warningNote = context.getString(R.string.pdf_redact_verification_note)
            } else if (skippedImages.isNotEmpty()) {
                warningNote = "${skippedImages.size} of ${inputFiles.size} images could not be read and " +
                    "were left out: ${skippedImages.joinToString(", ")}."
            }

            ToolExecutionResult(
                success = true,
                tool = tool,
                inputSizeBytes = initialSizeBytes,
                outputSizeBytes = finalSizeBytes,
                inputPages = initialPages,
                outputPages = finalPages,
                outputFile = resultFile,
                warningNote = warningNote,
                durationMs = System.currentTimeMillis() - startTime
            )
        } catch (t: Throwable) {
            resultFileToClean?.let { runCatching { if (it.exists()) it.delete() } }
            if (t is CancellationException) throw t
            val msg = if (t is OutOfMemoryError) {
                "Device ran out of memory while processing document. Try a smaller file or close background apps."
            } else {
                t.localizedMessage ?: "Processing error occurred."
            }
            ToolExecutionResult(
                success = false,
                tool = tool,
                errorMessage = msg,
                durationMs = System.currentTimeMillis() - startTime
            )
        } finally {
            // Safe cleanup of temporary input copies
            for (f in tempFilesToDelete) {
                try {
                    if (f.exists()) f.delete()
                } catch (_: Exception) {}
            }
        }
    }

    // -------------------------------------------------------------
    // 1. Organize
    // -------------------------------------------------------------

    private val pageOperationsEngine by lazy { PdfPageOperationsEngine(context) }

    private suspend fun mergePdfs(files: List<File>, options: ToolOptions, onProgress: (ToolProgress) -> Unit): File =
        pageOperationsEngine.mergePdfs(files, options, onProgress)

    private suspend fun splitPdf(file: File, options: ToolOptions, onProgress: (ToolProgress) -> Unit): File =
        pageOperationsEngine.splitPdf(file, options, onProgress)

    private suspend fun removePages(file: File, options: ToolOptions, onProgress: (ToolProgress) -> Unit): File =
        pageOperationsEngine.removePages(file, options, onProgress)

    private suspend fun reorderPages(file: File, options: ToolOptions, onProgress: (ToolProgress) -> Unit): File =
        pageOperationsEngine.reorderPages(file, options, onProgress)

    private suspend fun extractPages(file: File, options: ToolOptions, onProgress: (ToolProgress) -> Unit): File =
        pageOperationsEngine.extractPages(file, options, onProgress)

    private suspend fun rotatePdf(file: File, options: ToolOptions, onProgress: (ToolProgress) -> Unit): File =
        pageOperationsEngine.rotatePdf(file, options, onProgress)

    private suspend fun cropPdf(file: File, options: ToolOptions, onProgress: (ToolProgress) -> Unit): File =
        pageOperationsEngine.cropPdf(file, options, onProgress)

    // -------------------------------------------------------------
    // 2. Optimize
    // -------------------------------------------------------------

    private val optimizationEngine by lazy { PdfOptimizationEngine(context) }

    private suspend fun compressPdf(file: File, options: ToolOptions, onProgress: (ToolProgress) -> Unit): File =
        optimizationEngine.compressPdf(file, options, onProgress)

    private suspend fun repairPdf(file: File, onProgress: (ToolProgress) -> Unit): File =
        optimizationEngine.repairPdf(file, onProgress)

    // -------------------------------------------------------------
    // 3. Convert (to & from PDF)
    // -------------------------------------------------------------

    private val conversionEngine by lazy { PdfConversionEngine(context) }

    private suspend fun imagesToPdf(
        files: List<File>,
        options: ToolOptions,
        onProgress: (ToolProgress) -> Unit,
        onSkippedIndices: (List<Int>) -> Unit
    ): File = conversionEngine.imagesToPdf(files, options, onProgress, onSkippedIndices = onSkippedIndices)

    private fun resolveUriDisplayName(uri: Uri): String {
        val queried = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        if (!queried.isNullOrBlank()) return queried
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "image"
    }

    private suspend fun textOrCsvToPdf(file: File, onProgress: (ToolProgress) -> Unit): File =
        conversionEngine.textOrCsvToPdf(file, onProgress)

    private suspend fun pdfToImagesZip(file: File, options: ToolOptions, onProgress: (ToolProgress) -> Unit): File =
        conversionEngine.pdfToImagesZip(file, options, onProgress)

    private suspend fun pdfToTextOrMarkdown(file: File, onProgress: (ToolProgress) -> Unit): File =
        conversionEngine.pdfToTextOrMarkdown(file, onProgress)

    private suspend fun pdfToOfficeDocument(file: File, onProgress: (ToolProgress) -> Unit): File =
        conversionEngine.pdfToOfficeDocument(file, onProgress)

    private suspend fun extractAssetsZip(file: File, onProgress: (ToolProgress) -> Unit): File =
        conversionEngine.extractAssetsZip(file, onProgress)


    // -------------------------------------------------------------
    // 5. Edit (Non-Destructive)
    // -------------------------------------------------------------

    private val editingEngine by lazy { PdfEditingEngine(context) }

    private suspend fun annotatePdf(file: File, options: ToolOptions, onProgress: (ToolProgress) -> Unit): File =
        editingEngine.annotatePdf(file, options, onProgress)

    private suspend fun addPageNumbers(file: File, options: ToolOptions, onProgress: (ToolProgress) -> Unit): File =
        editingEngine.addPageNumbers(file, options, onProgress)

    private suspend fun addWatermark(file: File, options: ToolOptions, onProgress: (ToolProgress) -> Unit): File =
        editingEngine.addWatermark(file, options, onProgress)

    private suspend fun signPdf(file: File, options: ToolOptions, onProgress: (ToolProgress) -> Unit): File =
        editingEngine.signPdf(file, options, onProgress)

    // -------------------------------------------------------------
    // 6. Security
    // -------------------------------------------------------------

    private val securityEngine by lazy { PdfSecurityEngine(context) }

    private suspend fun protectPdf(file: File, options: ToolOptions, onProgress: (ToolProgress) -> Unit): File =
        securityEngine.protectPdf(file, options, onProgress)

    private suspend fun unlockPdf(file: File, options: ToolOptions, onProgress: (ToolProgress) -> Unit): File =
        securityEngine.unlockPdf(file, options, onProgress)

    private suspend fun redactPdf(file: File, options: ToolOptions, onProgress: (ToolProgress) -> Unit): File =
        securityEngine.redactPdf(file, options, onProgress)

    private suspend fun stripMetadata(file: File, onProgress: (ToolProgress) -> Unit): File =
        securityEngine.stripMetadata(file, onProgress)

    // -------------------------------------------------------------
    // Helper Methods
    // -------------------------------------------------------------


    /**
     * Stages [uri] into an owned temp file. [owned] receives the file before the first byte is
     * read, so a failed or cancelled copy still has its partial output cleaned up by the caller's
     * finally block. The copy is bounded and cancellable: an unbounded stream from a provider can
     * otherwise fill the cache partition before any tool runs.
     */
    private suspend fun copyUriToTemp(uri: Uri, owned: MutableList<File>): File {
        val temp = File.createTempFile("mydoc_tool_in_", ".tmp", context.cacheDir)
        owned.add(temp)
        val stream = com.abhisheksati.mydoc.data.local.DocumentStreamResolver.openStream(context, uri)
            ?: context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Cannot read URI $uri")
        stream.use { input ->
            FileOutputStream(temp).use { output ->
                copyStagedInput(input, output)
            }
        }
        return temp
    }

    private fun createTempOutputFile(prefix: String, ext: String): File {
        val toolsDir = File(context.cacheDir, "tools_output").apply { if (!exists()) mkdirs() }
        return File.createTempFile("mydoc_${prefix}_", ".$ext", toolsDir)
    }

    private fun countDocumentPages(file: File): Int {
        return try {
            val doc = Document.openDocument(file.absolutePath)
            val pages = doc.countPages()
            doc.destroy()
            pages
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            0
        }
    }

    private fun parsePageRanges(rangeStr: String, maxPages: Int): List<Int> =
        PdfToolUtils.parsePageRanges(rangeStr, maxPages)
}

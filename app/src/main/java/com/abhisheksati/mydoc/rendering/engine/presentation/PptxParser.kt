package com.abhisheksati.mydoc.rendering.engine.presentation

import com.abhisheksati.mydoc.util.SecureLog

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.text.style.TextAlign
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import com.abhisheksati.mydoc.rendering.engine.Ole2File
import java.io.InputStream
import java.util.ArrayDeque
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Enterprise presentation engine.
 * Supports:
 * 1. Modern OpenXML PowerPoint (.pptx) with exact tag parsing (isTag), slideLayout and slideMaster
 *    placeholder inheritance, nested group transforms (<p:grpSp>), DrawingML theme palettes (<a:clrScheme>)
 *    and color modifiers (lumMod, lumOff, tint, shade), speaker notes, vector shapes, and embedded media.
 * 2. Legacy binary PowerPoint (PowerPoint 97-2003 OLE2 .ppt) via a native Compound File Binary Format
 *    (CFBF) structured storage stream extractor and PowerPoint Document record parser.
 */
class PptxParser {

    private fun readBoundedInputStream(inputStream: InputStream, maxBytes: Int = 50 * 1024 * 1024): ByteArray {
        val buffer = ByteArray(16384)
        val baos = java.io.ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        var totalRead = 0
        var n: Int
        while (inputStream.read(buffer).also { n = it } != -1) {
            totalRead += n
            if (totalRead > maxBytes) {
                throw java.io.IOException("File size exceeds safety limit of ${maxBytes / (1024 * 1024)} MB.")
            }
            baos.write(buffer, 0, n)
        }
        return baos.toByteArray()
    }

    /** Use the seekable source already staged by the reader for modern PowerPoint files. */
    suspend fun parse(file: File): PptxPresentation = withContext(Dispatchers.IO) {
        if (file.length() > 50L * 1024 * 1024) {
            return@withContext emptyPresentation("File too large")
        }
        val modern = try {
            ZipFile(file).use { zip ->
                if (zip.getEntry("ppt/presentation.xml") != null) parsePptxArchive(zip) else null
            }
        } catch (e: java.io.IOException) {
            null
        } catch (e: SecurityException) {
            null
        }
        if (modern != null && !modern.isEmpty) return@withContext modern
        file.inputStream().use { parse(it) }
    }

    suspend fun parse(inputStream: InputStream, cacheDir: File? = null): PptxPresentation = withContext(Dispatchers.IO) {
        val bytes = try {
            readBoundedInputStream(inputStream, 50 * 1024 * 1024)
        } catch (e: Exception) {
            SecureLog.error("PptxParser", "Error reading presentation", e)
            return@withContext emptyPresentation("File too large or unreadable: ${e.message}")
        }
        com.abhisheksati.mydoc.rendering.engine.rejectEncryptedOfficeSource(bytes)
        if (bytes.isEmpty()) {
            return@withContext emptyPresentation()
        }

        val isZip = bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() // PK..
        val isOle2 = bytes.size >= 8 &&
            bytes[0] == 0xD0.toByte() && bytes[1] == 0xCF.toByte() &&
            bytes[2] == 0x11.toByte() && bytes[3] == 0xE0.toByte() // D0 CF 11 E0
        val isXml = bytes.size >= 5 && (bytes[0] == '<'.code.toByte() || (bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()))

        if (isZip) {
            // 1. Try ODP parser (OpenDocument Presentation)
            val odpPres = parseOdpZip(bytes)
            if (!odpPres.isEmpty) {
                return@withContext odpPres
            }

            // 2. Try PPTX OpenXML parser
            val pres = parsePptxZip(bytes, cacheDir)
            if (pres.slides.isNotEmpty()) {
                return@withContext pres
            }
        }

        if (isXml) {
            // Try flat XML OpenDocument presentation (.fodp)
            val head = String(bytes.copyOf(minOf(bytes.size, 1024)), Charsets.UTF_8)
            if (head.contains("office:document") || head.contains("draw:page") || head.contains("office:presentation")) {
                val fodpPres = parseOdpContentXml(bytes, emptyMap())
                if (!fodpPres.isEmpty) {
                    return@withContext fodpPres
                }
            }
        }

        if (isOle2) {
            // 3. Try legacy binary PPT parser
            val olePres = parseBinaryPpt(bytes)
            if (olePres.slides.isNotEmpty()) {
                return@withContext olePres
            }
        }

        // Nothing else is scraped. Bytes that are neither a ZIP (OOXML/ODP) nor a CFBF container
        // used to be byte-scraped into invented "slides"; a reader is better served by an empty
        // result than by content the file does not contain. A CFBF deck whose record layer yields
        // nothing is still recovered, and marked as recovered, by the viewer.
        return@withContext emptyPresentation()
    }

    /* =========================================================================
     * SECTION 0: OPENDOCUMENT PRESENTATION (.odp) PARSER
     * ========================================================================= */

    private fun parseOdpZip(bytes: ByteArray): PptxPresentation {
        val entryMap = mutableMapOf<String, ByteArray>()
        val picturesMap = mutableMapOf<String, ByteArray>()
        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                var entry: ZipEntry? = zis.nextEntry
                var entryCount = 0
                var totalRead = 0L
                while (entry != null) {
                    entryCount++
                    if (entryCount > 10_000) throw SecurityException("Entry count limit exceeded")
                    if (!entry.isDirectory) {
                        val name = entry.name.replace('\\', '/').trimStart('/')
                        val lower = name.lowercase()
                        if (lower == "content.xml" || lower == "mimetype") {
                            val data = readBoundedEntry(zis, entry, totalRead)
                            totalRead += data.size
                            entryMap[lower] = data
                        } else if (lower.startsWith("pictures/")) {
                            val imgData = readBoundedEntry(zis, entry, totalRead)
                            totalRead += imgData.size
                            picturesMap[name] = imgData
                            picturesMap[lower] = imgData
                        } else {
                            readBoundedStream(zis, entry, totalRead, keep = false) { totalRead += it }
                        }
                    } else {
                        readBoundedStream(zis, entry, totalRead, keep = false) { totalRead += it }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        } catch (e: SecurityException) {
            SecureLog.warn("PptxParser", "Rejected ODP", e)
            return PptxPresentation(emptyList())
        } catch (_: Throwable) {
            return PptxPresentation(emptyList())
        }

        val contentXml = entryMap["content.xml"] ?: return PptxPresentation(emptyList())
        // The old sniff looked for "draw:page" in the first 2048 bytes. Real ODP files put
        // draw:page after office:automatic-styles, which routinely exceeds that window, so
        // genuine decks were rejected and reported as "No slides found". Parse instead, and
        // treat an empty result as the answer rather than guessing from a header.
        return parseOdpContentXml(contentXml, picturesMap)
    }

    private fun parseOdpDimension(value: String?): Float {
        if (value.isNullOrBlank()) return 0f
        val clean = value.trim().lowercase()
        return try {
            when {
                clean.endsWith("cm") -> clean.removeSuffix("cm").toFloat()
                clean.endsWith("mm") -> clean.removeSuffix("mm").toFloat() / 10f
                clean.endsWith("in") || clean.endsWith("inch") -> clean.removeSuffix("inch").removeSuffix("in").toFloat() * 2.54f
                clean.endsWith("pt") -> clean.removeSuffix("pt").toFloat() * (2.54f / 72f)
                clean.endsWith("px") -> clean.removeSuffix("px").toFloat() * (2.54f / 96f)
                else -> clean.toFloat()
            }
        } catch (_: Throwable) {
            0f
        }
    }

    private fun parseOdpContentXml(xmlBytes: ByteArray, picturesMap: Map<String, ByteArray>): PptxPresentation {
        val slides = mutableListOf<PptxSlide>()
        var pageWidthCm = 28.0f
        var pageHeightCm = 15.75f

        try {
            val parser = createPullParser(ByteArrayInputStream(xmlBytes))
            var eventType = parser.eventType

            var inPage = false
            var inNotes = false
            var inFrame = false
            var inTextBox = false
            var inTable = false
            var inP = false
            var inH = false

            var slideNumber = 0
            var slideTitle = ""
            val slideContent = mutableListOf<String>()
            val visualElements = mutableListOf<VisualElement>()
            val notesBuilder = StringBuilder()

            var curFrameBounds: SlideBounds? = null
            var curParagraphRuns = mutableListOf<SlideTextRun>()
            var curParagraphs = mutableListOf<SlideParagraph>()
            var curRunText = StringBuilder()
            var isBold = false
            var isItalic = false
            var isUnderline = false

            val curTableRows = mutableListOf<MutableList<String>>()
            var curTableRow = mutableListOf<String>()
            val curTableCellText = StringBuilder()

            while (eventType != XmlPullParser.END_DOCUMENT) {
                val tagName = parser.name ?: ""

                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        when {
                            isTag(tagName, "page-layout-properties") -> {
                                val wVal = parser.getAttributeValue(null, "fo:page-width") ?: parser.getAttributeValue(null, "page-width")
                                val hVal = parser.getAttributeValue(null, "fo:page-height") ?: parser.getAttributeValue(null, "page-height")
                                val wCm = parseOdpDimension(wVal)
                                val hCm = parseOdpDimension(hVal)
                                if (wCm > 0f && hCm > 0f) {
                                    pageWidthCm = wCm
                                    pageHeightCm = hCm
                                }
                            }

                            isTag(tagName, "page") && (tagName.contains("page", ignoreCase = true)) -> {
                                if (!inNotes) {
                                    inPage = true
                                    slideNumber++
                                    slideTitle = ""
                                    slideContent.clear()
                                    visualElements.clear()
                                    notesBuilder.clear()
                                }
                            }

                            isTag(tagName, "notes") -> {
                                inNotes = true
                            }

                            isTag(tagName, "frame") -> {
                                inFrame = true
                                curParagraphs.clear()
                                val xVal = parser.getAttributeValue(null, "svg:x") ?: parser.getAttributeValue(null, "x")
                                val yVal = parser.getAttributeValue(null, "svg:y") ?: parser.getAttributeValue(null, "y")
                                val wVal = parser.getAttributeValue(null, "svg:width") ?: parser.getAttributeValue(null, "width")
                                val hVal = parser.getAttributeValue(null, "svg:height") ?: parser.getAttributeValue(null, "height")

                                val xCm = parseOdpDimension(xVal)
                                val yCm = parseOdpDimension(yVal)
                                val wCm = parseOdpDimension(wVal)
                                val hCm = parseOdpDimension(hVal)

                                val left = (xCm / pageWidthCm).coerceIn(0f, 0.95f)
                                val top = (yCm / pageHeightCm).coerceIn(0f, 0.95f)
                                val width = if (wCm > 0f) (wCm / pageWidthCm).coerceIn(0.02f, 1f - left) else 0.88f
                                val height = if (hCm > 0f) (hCm / pageHeightCm).coerceIn(0.02f, 1f - top) else 0.20f
                                curFrameBounds = SlideBounds(left, top, width, height)
                            }

                            isTag(tagName, "image") -> {
                                val href = parser.getAttributeValue(null, "xlink:href")
                                    ?: parser.getAttributeValue(null, "href")
                                    ?: ""
                                val cleanHref = href.trimStart('#', '/')
                                val imgBytes = picturesMap[cleanHref]
                                    ?: picturesMap[cleanHref.lowercase()]
                                    ?: picturesMap.entries.firstOrNull { it.key.endsWith(cleanHref.substringAfterLast('/'), ignoreCase = true) }?.value

                                if (imgBytes != null && inPage && !inNotes) {
                                    val bounds = curFrameBounds ?: SlideBounds(0.06f, 0.25f, 0.88f, 0.65f)
                                    visualElements.add(
                                        VisualElement(
                                            type = VisualElementType.IMAGE,
                                            bounds = bounds,
                                            imageBytes = optimizeImageBytes(imgBytes)
                                        )
                                    )
                                }
                            }

                            isTag(tagName, "text-box") -> {
                                inTextBox = true
                            }

                            isTag(tagName, "table") -> {
                                inTable = true
                                curTableRows.clear()
                            }

                            isTag(tagName, "table-row") -> {
                                curTableRow = mutableListOf()
                            }

                            isTag(tagName, "table-cell") -> {
                                curTableCellText.clear()
                            }

                            isTag(tagName, "h") -> {
                                inH = true
                                curParagraphRuns.clear()
                                curRunText.clear()
                                isBold = true
                                isItalic = false
                                isUnderline = false
                            }

                            isTag(tagName, "p") -> {
                                inP = true
                                curParagraphRuns.clear()
                                curRunText.clear()
                                isBold = false
                                isItalic = false
                                isUnderline = false
                            }

                            isTag(tagName, "span") -> {
                                val styleName = parser.getAttributeValue(null, "text:style-name") ?: parser.getAttributeValue(null, "style-name") ?: ""
                                if (styleName.contains("bold", ignoreCase = true)) isBold = true
                                if (styleName.contains("italic", ignoreCase = true)) isItalic = true
                            }
                        }
                    }

                    XmlPullParser.TEXT -> {
                        val text = parser.text ?: ""
                        if (text.isNotEmpty()) {
                            curRunText.append(text)
                            if (inTable) {
                                curTableCellText.append(text)
                            }
                        }
                    }

                    XmlPullParser.END_TAG -> {
                        when {
                            isTag(tagName, "notes") -> {
                                inNotes = false
                            }

                            isTag(tagName, "h") || isTag(tagName, "p") -> {
                                val rawText = curRunText.toString().trim()
                                if (rawText.isNotEmpty()) {
                                    if (inNotes) {
                                        if (notesBuilder.isNotEmpty()) notesBuilder.append("\n")
                                        notesBuilder.append(rawText)
                                    } else if (!inTable) {
                                        val isHeading = inH || ((curFrameBounds?.top ?: 1f) < 0.22f && slideTitle.isEmpty())
                                        if (isHeading && slideTitle.isEmpty()) {
                                            slideTitle = rawText
                                        } else {
                                            slideContent.add(rawText)
                                        }
                                        val run = SlideTextRun(
                                            text = rawText,
                                            fontSizeSp = if (isHeading) 22f else 15f,
                                            isBold = isBold || isHeading,
                                            isItalic = isItalic,
                                            isUnderline = isUnderline
                                        )
                                        curParagraphs.add(
                                            SlideParagraph(
                                                runs = listOf(run),
                                                isBullet = !isHeading
                                            )
                                        )
                                    }
                                }
                                curRunText.clear()
                                inH = false
                                inP = false
                            }

                            isTag(tagName, "text-box") -> {
                                inTextBox = false
                            }

                            isTag(tagName, "table-cell") -> {
                                curTableRow.add(curTableCellText.toString().trim())
                                curTableCellText.clear()
                            }

                            isTag(tagName, "table-row") -> {
                                if (curTableRow.isNotEmpty()) {
                                    curTableRows.add(curTableRow)
                                }
                            }

                            isTag(tagName, "table") -> {
                                inTable = false
                                if (curTableRows.isNotEmpty() && inPage && !inNotes) {
                                    val bounds = curFrameBounds ?: SlideBounds(0.06f, 0.28f, 0.88f, 0.60f)
                                    visualElements.add(
                                        VisualElement(
                                            type = VisualElementType.TABLE,
                                            bounds = bounds,
                                            tableRows = curTableRows.map { it.toList() }
                                        )
                                    )
                                }
                            }

                            isTag(tagName, "frame") -> {
                                inFrame = false
                                if (curParagraphs.isNotEmpty() && inPage && !inNotes) {
                                    val bounds = curFrameBounds ?: SlideBounds(0.06f, 0.28f, 0.88f, 0.60f)
                                    visualElements.add(
                                        VisualElement(
                                            type = VisualElementType.TEXT_BOX,
                                            bounds = bounds,
                                            paragraphs = curParagraphs.toList()
                                        )
                                    )
                                    curParagraphs.clear()
                                }
                            }

                            isTag(tagName, "page") && (tagName.contains("page", ignoreCase = true)) -> {
                                if (inPage && !inNotes) {
                                    val title = if (slideTitle.isNotBlank()) slideTitle
                                    else if (slideContent.isNotEmpty()) slideContent.first()
                                    else "Slide $slideNumber"

                                    val content = if (slideTitle.isBlank() && slideContent.isNotEmpty()) slideContent.drop(1)
                                    else slideContent.toList()

                                    if (visualElements.none { it.type == VisualElementType.TEXT_BOX } && (title.isNotEmpty() || content.isNotEmpty())) {
                                        val tbVisual = VisualElement(
                                            type = VisualElementType.TEXT_BOX,
                                            bounds = SlideBounds(0.06f, 0.08f, 0.88f, 0.82f),
                                            paragraphs = listOf(
                                                SlideParagraph(runs = listOf(SlideTextRun(text = title, fontSizeSp = 22f, isBold = true)))
                                            ) + content.map { SlideParagraph(runs = listOf(SlideTextRun(text = it, fontSizeSp = 15f)), isBullet = true) }
                                        )
                                        visualElements.add(0, tbVisual)
                                    }

                                    slides.add(
                                        PptxSlide(
                                            slideNumber = slideNumber,
                                            title = title,
                                            content = content,
                                            visualElements = visualElements.toList(),
                                            aspectRatio = if (pageHeightCm > 0f) pageWidthCm / pageHeightCm else 16f / 9f,
                                            notes = notesBuilder.toString().trim().ifBlank { null }
                                        )
                                    )
                                    inPage = false
                                }
                            }
                        }
                    }
                }
                eventType = parser.next()
            }
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            SecureLog.warn("PptxParser", "Presentation markup stopped parsing early", e)
            val stoppedAspect = if (pageHeightCm > 0f) pageWidthCm / pageHeightCm else 16f / 9f
            return PptxPresentation(
                slides = slides,
                aspectRatio = stoppedAspect,
                incompleteReason = "Part of this file could not be parsed, so later slides may be missing."
            )
        }

        val aspect = if (pageHeightCm > 0f) pageWidthCm / pageHeightCm else 16f / 9f
        return PptxPresentation(slides = slides, aspectRatio = aspect)
    }

    private fun emptyPresentation(reason: String = "No slides found in this file"): PptxPresentation =
        PptxPresentation(emptyList(), emptyReason = reason)

    /* =========================================================================
     * SECTION 1: MODERN OPENXML (.pptx) PARSER
     * ========================================================================= */

    private fun parsePptxZip(bytes: ByteArray, cacheDir: File?): PptxPresentation {
        if (cacheDir != null && cacheDir.exists()) {
            try {
                val tempFile = File.createTempFile("pptx_view_", ".pptx", cacheDir)
                try {
                    tempFile.writeBytes(bytes)
                    val presentation = ZipFile(tempFile).use(::parsePptxArchive)
                    if (!presentation.isEmpty) return presentation
                } finally {
                    try { tempFile.delete() } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
        }

        return parseZipInMemory(bytes)
    }

    private fun parsePptxArchive(zip: ZipFile): PptxPresentation {
        val entryMap = mutableMapOf<String, ByteArray>()
        val entries = zip.entries()
        var mediaCount = 0
        var currentTotal = 0L
        var entryCount = 0
        var limitReached = false
        // The cached-file route used to carry only the per-entry cap, so a package of
        // many individually legal entries could inflate past the aggregate the
        // in-memory route enforces. Same budgets on both routes now.
        while (entries.hasMoreElements()) {
            // Stopping on a safety cap leaves the entry map short, and the deck built from it
            // then looked complete. The in-memory route already told the reader it stopped.
            if (entryCount >= 2_500 || currentTotal >= MAX_TOTAL_BYTES) {
                limitReached = true
                break
            }
            entryCount++
            val entry = entries.nextElement()
            if (!entry.isDirectory) {
                val norm = entry.name.replace('\\', '/').trimStart('/').lowercase()
                if (norm.startsWith("ppt/media/")) {
                    if (mediaCount >= 40 || entry.size > 2_000_000L) {
                        continue
                    }
                    mediaCount++
                }
                val data = zip.getInputStream(entry).use { readBoundedStream(it, entry, currentTotal) }
                currentTotal += data.size
                entryMap[norm] = data
            }
        }
        val presentation = parseFromEntryMap(entryMap)
        return if (limitReached && presentation.slides.isNotEmpty()) {
            presentation.copy(
                incompleteReason = "This file exceeded the limits MyDoc applies, so only part of it was read."
            )
        } else presentation
    }

    private fun parseZipInMemory(bytes: ByteArray): PptxPresentation {
        val entryMap = mutableMapOf<String, ByteArray>()
        var stoppedEarly: String? = null
        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                var entry: ZipEntry? = zip.nextEntry
                var mediaCount = 0
                var entryCount = 0
                var totalRead = 0L
                while (entry != null) {
                    entryCount++
                    if (entryCount > 10_000) throw SecurityException("Entry count limit exceeded")
                    if (!entry.isDirectory) {
                        val norm = entry.name.replace('\\', '/').trimStart('/').lowercase()
                        if (norm.startsWith("ppt/media/")) {
                            if (mediaCount >= 40) {
                                readBoundedStream(zip, entry, totalRead, keep = false) { totalRead += it }
                                entry = zip.nextEntry
                                continue
                            }
                            mediaCount++
                        }
                        val data = readBoundedEntry(zip, entry, totalRead)
                        totalRead += data.size
                        entryMap[norm] = data
                    } else {
                        readBoundedStream(zip, entry, totalRead, keep = false) { totalRead += it }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
        } catch (e: SecurityException) {
            SecureLog.warn("PptxParser", "Rejected PPTX", e)
            stoppedEarly = "This file exceeded the limits MyDoc applies, so only part of it was read."
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            SecureLog.warn("PptxParser", "PPTX package stopped reading early", e)
            stoppedEarly = "Only part of this package could be read, so some slides may be missing."
        }

        val presentation = parseFromEntryMap(entryMap)
        return if (stoppedEarly != null && presentation.slides.isNotEmpty()) {
            presentation.copy(incompleteReason = stoppedEarly)
        } else presentation
    }

    private val MAX_ENTRY_BYTES = 25L * 1024L * 1024L
    private val MAX_TOTAL_BYTES = 200L * 1024L * 1024L

    private fun readBoundedEntry(zip: ZipInputStream, entry: ZipEntry, currentTotal: Long): ByteArray {
        if (currentTotal >= MAX_TOTAL_BYTES) throw SecurityException("Aggregate decompressed content exceeds ${MAX_TOTAL_BYTES / (1024 * 1024)} MB limit")
        val compressedSize = entry.compressedSize
        if (compressedSize > 0 && entry.size > 0) {
            val ratio = entry.size / compressedSize
            if (ratio > 100L) throw SecurityException("Zip bomb in '${entry.name}': ratio=$ratio")
        }
        return readBoundedStream(zip, entry, currentTotal)
    }

    private fun readBoundedStream(
        input: InputStream,
        entry: ZipEntry,
        currentTotal: Long,
        keep: Boolean = true,
        onRead: (Long) -> Unit = {}
    ): ByteArray {
        val baos = if (keep) ByteArrayOutputStream(16_384) else null
        val buf = ByteArray(16_384)
        var entryRead = 0L
        var n: Int
        while (input.read(buf).also { n = it } != -1) {
            if (entryRead + n > minOf(MAX_ENTRY_BYTES, MAX_TOTAL_BYTES - currentTotal)) {
                throw SecurityException("Entry '${entry.name}' exceeds ${MAX_ENTRY_BYTES / (1024*1024)} MB limit")
            }
            baos?.write(buf, 0, n)
            entryRead += n
        }
        onRead(entryRead)
        return baos?.toByteArray() ?: byteArrayOf()
    }

    private fun optimizeImageBytes(raw: ByteArray): ByteArray {
        if (raw.size < 400_000) return raw
        return try {
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size, opts)
            val maxDim = maxOf(opts.outWidth, opts.outHeight)
            if (maxDim <= 1280) return raw
            var sampleSize = 1
            while (maxDim / sampleSize > 1280) {
                sampleSize *= 2
            }
            val decodeOpts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val bmp = android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size, decodeOpts) ?: return raw
            val baos = java.io.ByteArrayOutputStream()
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, baos)
            bmp.recycle()
            baos.toByteArray()
        } catch (_: Throwable) {
            raw
        }
    }

    private fun formatAutoNumber(type: String, value: Int): String {
        fun alpha(number: Int, base: Char): String {
            var n = number.coerceAtLeast(1)
            val out = StringBuilder()
            while (n > 0) {
                n--
                out.append((base.code + n % 26).toChar())
                n /= 26
            }
            return out.reverse().toString()
        }
        fun roman(number: Int): String {
            var n = number.coerceIn(1, 3999)
            val out = StringBuilder()
            for ((amount, symbol) in listOf(1000 to "M", 900 to "CM", 500 to "D", 400 to "CD", 100 to "C", 90 to "XC", 50 to "L", 40 to "XL", 10 to "X", 9 to "IX", 5 to "V", 4 to "IV", 1 to "I")) {
                while (n >= amount) { out.append(symbol); n -= amount }
            }
            return out.toString()
        }
        val core = when {
            type.startsWith("alphaLc") -> alpha(value, 'a')
            type.startsWith("alphaUc") -> alpha(value, 'A')
            type.startsWith("romanLc") -> roman(value).lowercase()
            type.startsWith("romanUc") -> roman(value)
            else -> value.toString()
        }
        return when {
            type.endsWith("ParenBoth") -> "($core)"
            type.endsWith("ParenR") -> "$core)"
            type.endsWith("Period") -> "$core."
            else -> core
        }
    }

    private fun isMasterTemplateNoise(text: String): Boolean {
        val lower = text.trim().lowercase()
        if (lower.isBlank()) return true
        if (lower.startsWith("click to edit") || lower.startsWith("click to add")) return true
        if (lower in setOf(
            "second level", "third level", "fourth level", "fifth level", "first level",
            "root entry", "slide master", "master slide", "<#>", "â€¹#â€º", "subtitle", "footer", "header"
        )) return true
        return false
    }

    private data class GroupTransform(
        val offX: Long,
        val offY: Long,
        val extX: Long,
        val extY: Long,
        val chOffX: Long,
        val chOffY: Long,
        val chExtX: Long,
        val chExtY: Long
    )

    /** Rewrites the innermost open group. push() leaves it first, and java.util.ArrayDeque
     * has no indexed set, so it is taken off the front and put back updated. */
    private fun updateInnermostGroup(
        stack: java.util.ArrayDeque<GroupTransform>,
        update: (GroupTransform) -> GroupTransform
    ) {
        val top = stack.removeFirst()
        stack.addFirst(update(top))
    }

    private data class PlaceholderLayout(
        val bounds: SlideBounds?,
        val fillColor: Color?,
        val borderColor: Color?,
        val borderWidthDp: Float?,
        val preset: String?,
        val defFont: String?,
        val defSizeSp: Float?,
        val defBold: Boolean?,
        val defItalic: Boolean?,
        val defColor: Color?,
        val defAlign: TextAlign?
    )

    private data class SlideLayoutInfo(
        val placeholders: Map<String, PlaceholderLayout>, // key: "type:idx" or "type" or "idx"
        val backgroundFill: Color?,
        val backgroundShapes: List<VisualElement>
    )

    private data class ThemeInfo(
        val colorScheme: Map<String, Color>,
        val majorFont: String,
        val minorFont: String
    )

    private fun parseFromEntryMap(entryMap: Map<String, ByteArray>): PptxPresentation {
        return try {
            val mediaMap = mutableMapOf<String, ByteArray>()
            val relsMap = mutableMapOf<String, MutableMap<String, String>>()
            val notesMap = mutableMapOf<String, String>()
            var slideWidth = 9144000L
            var slideHeight = 5143500L

        // 1. Parse presentation dimensions and slide ordering from ppt/presentation.xml
        val presXmlBytes = entryMap["ppt/presentation.xml"]
            ?: entryMap.entries.firstOrNull { it.key.endsWith("presentation.xml", ignoreCase = true) }?.value

        val orderedSlideRelIds = mutableListOf<String>()
        if (presXmlBytes != null) {
            val (dims, slideRels) = parsePresentationInfo(presXmlBytes)
            slideWidth = dims.first
            slideHeight = dims.second
            orderedSlideRelIds.addAll(slideRels)
        }

        // 2. Parse Theme (Color Scheme + Major/Minor Fonts)
        val themeBytes = entryMap["ppt/theme/theme1.xml"]
            ?: entryMap.entries.firstOrNull { it.key.contains("theme/theme", ignoreCase = true) }?.value
        val theme = if (themeBytes != null) parseThemeXml(themeBytes) else defaultTheme()

        // 3. Parse presentation relationships (maps rId -> slide path)
        val presRelsBytes = entryMap["ppt/_rels/presentation.xml.rels"]
            ?: entryMap.entries.firstOrNull { it.key.endsWith("presentation.xml.rels", ignoreCase = true) }?.value
        val presRelsMap = if (presRelsBytes != null) {
            parseRelationshipsXml(presRelsBytes)
        } else emptyMap()

        // 4. Extract media files (pictures, photos, diagrams)
        for ((name, data) in entryMap) {
            if (name.contains("ppt/media/")) {
                val optimized = optimizeImageBytes(data)
                mediaMap[name] = optimized
                val shortName = name.removePrefix("ppt/")
                mediaMap[shortName] = optimized
                mediaMap[name.substringAfterLast('/')] = optimized
            }
        }

        // 5. Extract all package relationships
        for ((name, data) in entryMap) {
            if (name.contains("_rels/") && name.endsWith(".rels", ignoreCase = true)) {
                val map = parseRelationshipsXml(data)
                relsMap[name] = map
                val base = name.substringAfterLast('/').removeSuffix(".rels")
                relsMap[base] = map
            }
        }

        // 6. Pre-parse slideLayouts to inherit exact coordinates and placeholder styling
        val layoutCache = mutableMapOf<String, SlideLayoutInfo>()
        for ((name, data) in entryMap) {
            if (name.contains("ppt/slidelayouts/slidelayout", ignoreCase = true) && name.endsWith(".xml", ignoreCase = true)) {
                val layoutInfo = parseSlideLayoutXml(data, slideWidth, slideHeight, theme)
                layoutCache[name] = layoutInfo
                layoutCache[name.removePrefix("ppt/")] = layoutInfo
                layoutCache[name.substringAfterLast('/')] = layoutInfo
            }
        }

        // 7. Extract Speaker Notes (notesSlide*.xml)
        for ((name, data) in entryMap) {
            if (name.contains("notesslide", ignoreCase = true) && name.endsWith(".xml", ignoreCase = true)) {
                val noteText = parseNotesXml(data)
                if (noteText.isNotEmpty()) {
                    notesMap[name] = noteText
                    notesMap[name.removePrefix("ppt/")] = noteText
                    notesMap[name.substringAfterLast('/')] = noteText
                }
            }
        }

        // 8. Determine slide entries in true presentation order
        val slideKeys = mutableListOf<String>()
        if (orderedSlideRelIds.isNotEmpty()) {
            for (relId in orderedSlideRelIds) {
                val target = presRelsMap[relId]
                if (target != null) {
                    val targetNorm = target.trimStart('/').let {
                        if (it.startsWith("slides/")) "ppt/$it"
                        else if (!it.startsWith("ppt/")) "ppt/$it"
                        else it
                    }
                    val foundKey = if (entryMap.containsKey(targetNorm)) targetNorm
                    else if (entryMap.containsKey(targetNorm.lowercase())) targetNorm.lowercase()
                    else entryMap.keys.firstOrNull { it.endsWith(target.substringAfterLast('/'), ignoreCase = true) }

                    if (foundKey != null && !slideKeys.contains(foundKey)) {
                        slideKeys.add(foundKey)
                    }
                }
            }
        }

        // Fallback: If ordered list is empty, scan all slide XML files and sort them numerically
        if (slideKeys.isEmpty()) {
            val candidateSlides = entryMap.keys.filter { key ->
                val n = key.lowercase().replace('\\', '/')
                val base = n.substringAfterLast('/')
                (n.contains("slides/") || base.startsWith("slide")) &&
                    n.endsWith(".xml") &&
                    !n.contains("_rels") &&
                    !base.contains("layout") &&
                    !base.contains("master") &&
                    !base.contains("notes")
            }.distinctBy { it.substringAfterLast('/') }.sortedBy { key ->
                val base = key.substringAfterLast('/')
                val digits = base.filter { it.isDigit() }
                digits.toIntOrNull() ?: 0
            }
            slideKeys.addAll(candidateSlides)
        }

        val presAspectRatio = if (slideHeight > 0) slideWidth.toFloat() / slideHeight.toFloat() else 16f / 9f

        // 9. Parse each slide XML into rich visual elements
        val slidesList = mutableListOf<PptxSlide>()
        for ((index, key) in slideKeys.withIndex()) {
            val slideNum = index + 1
            val slideBase = key.substringAfterLast('/')
            val relsKey = "ppt/slides/_rels/$slideBase.rels"

            val slideRels = relsMap[relsKey]
                ?: relsMap[slideBase]
                ?: relsMap["slide$slideNum.xml"]
                ?: emptyMap()

            // Resolve slide layout reference
            val layoutTarget = slideRels.values.find { it.contains("slideLayout", ignoreCase = true) }
            val slideLayout = if (layoutTarget != null) {
                layoutCache[layoutTarget]
                    ?: layoutCache[layoutTarget.removePrefix("ppt/")]
                    ?: layoutCache[layoutTarget.substringAfterLast('/')]
            } else null

            // Resolve speaker notes reference
            val noteTarget = slideRels.values.find { it.contains("notesSlide", ignoreCase = true) }
            val slideNotes = (if (noteTarget != null) {
                notesMap[noteTarget] ?: notesMap[noteTarget.substringAfterLast('/')]
            } else null)
                ?: notesMap["ppt/notesSlides/notesSlide$slideNum.xml"]
                ?: notesMap["notesSlide$slideNum.xml"]

            val slideBytes = entryMap[key] ?: continue
            try {
                var slide = parseSlideXml(
                    stream = ByteArrayInputStream(slideBytes),
                    slideNum = slideNum,
                    slideWidth = slideWidth,
                    slideHeight = slideHeight,
                    aspectRatio = presAspectRatio,
                    mediaMap = mediaMap,
                    relsMap = slideRels,
                    theme = theme,
                    layoutInfo = slideLayout,
                    notes = slideNotes
                )
                // If standard parser produced an empty placeholder slide with no shapes or paragraphs,
                // check if the resilient extractor can recover text or images from non-standard tags.
                if (slide.visualElements.isEmpty() && slide.content.isEmpty() && slide.title == "Slide $slideNum") {
                    val fallbackSlide = parseResilientSlideXml(
                        slideBytes = slideBytes,
                        slideNum = slideNum,
                        aspectRatio = presAspectRatio,
                        mediaMap = mediaMap,
                        relsMap = slideRels,
                        notes = slideNotes
                    )
                    if (fallbackSlide.title != "Slide $slideNum" || fallbackSlide.content.isNotEmpty() || fallbackSlide.visualElements.any { it.type == VisualElementType.IMAGE }) {
                        slide = fallbackSlide
                    }
                }
                slidesList.add(slide)
            } catch (slideErr: Throwable) {
                SecureLog.warn("PptxParser", "Failed to parse a slide, applying resilient extractor", slideErr)
                val fallbackSlide = parseResilientSlideXml(
                    slideBytes = slideBytes,
                    slideNum = slideNum,
                    aspectRatio = presAspectRatio,
                    mediaMap = mediaMap,
                    relsMap = slideRels,
                    notes = slideNotes
                )
                slidesList.add(fallbackSlide)
            }
        }

        // If no slides were produced via slideKeys, recover via media pictures or any XML text
        if (slidesList.isEmpty()) {
            val mediaSlides = buildSlidesFromMedia(mediaMap, presAspectRatio)
            if (mediaSlides.isNotEmpty()) {
                slidesList.addAll(mediaSlides)
            } else {
                val xmlSlides = buildSlidesFromAnyXml(entryMap, presAspectRatio)
                if (xmlSlides.isNotEmpty()) {
                    slidesList.addAll(xmlSlides)
                }
            }
        }

            if (slidesList.isNotEmpty()) {
                PptxPresentation(slides = slidesList, aspectRatio = presAspectRatio)
            } else {
                emptyPresentation()
            }
        } catch (_: Throwable) {
            // Ultimate fallback on fatal error: check for media slides before declaring empty
            val mediaSlides = buildSlidesFromMedia(emptyMap(), 16f / 9f)
            if (mediaSlides.isNotEmpty()) {
                PptxPresentation(slides = mediaSlides, aspectRatio = 16f / 9f)
            } else {
                emptyPresentation()
            }
        }
    }

    private fun parseResilientSlideXml(
        slideBytes: ByteArray,
        slideNum: Int,
        aspectRatio: Float,
        mediaMap: Map<String, ByteArray>,
        relsMap: Map<String, String>,
        notes: String?
    ): PptxSlide {
        val extractedLines = mutableListOf<String>()
        val extractedPictures = mutableListOf<ByteArray>()

        // 1. Resolve pictures from relationships
        for ((_, target) in relsMap) {
            val key = target.substringAfterLast('/')
            val pic = mediaMap[key] ?: mediaMap[target] ?: mediaMap["ppt/$target"]
            if (pic != null && !extractedPictures.contains(pic)) {
                extractedPictures.add(pic)
            }
        }

        // 2. Parse text runs using basic XmlPullParser
        try {
            val parser = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }.newPullParser()
            parser.setInput(ByteArrayInputStream(slideBytes), "UTF-8")
            var eventType = parser.eventType
            var inTextTag = false
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        val name = parser.name?.lowercase() ?: ""
                        if (name == "t" || name.endsWith(":t")) {
                            inTextTag = true
                        }
                    }
                    XmlPullParser.TEXT -> {
                        if (inTextTag) {
                            val text = parser.text?.trim()
                            if (!text.isNullOrBlank() && !isMasterTemplateNoise(text)) {
                                extractedLines.add(text)
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val name = parser.name?.lowercase() ?: ""
                        if (name == "t" || name.endsWith(":t")) {
                            inTextTag = false
                        }
                    }
                }
                eventType = parser.next()
            }
        } catch (_: Throwable) {
            val textRegex = Regex("<(?:[a-zA-Z0-9]+:)?t[^>]*>(.*?)</(?:[a-zA-Z0-9]+:)?t>", RegexOption.DOT_MATCHES_ALL)
            textRegex.findAll(String(slideBytes, Charsets.UTF_8)).forEach { match ->
                val t = match.groupValues[1].trim()
                if (t.isNotBlank() && !isMasterTemplateNoise(t)) {
                    extractedLines.add(t)
                }
            }
        }

        val title = extractedLines.firstOrNull() ?: "Slide $slideNum"
        val content = if (extractedLines.size > 1) extractedLines.drop(1) else emptyList()
        val visuals = mutableListOf<VisualElement>()

        // Title visual
        visuals.add(
            VisualElement(
                type = VisualElementType.TEXT_BOX,
                bounds = SlideBounds(0.06f, 0.08f, 0.88f, 0.18f),
                paragraphs = listOf(
                    SlideParagraph(runs = listOf(SlideTextRun(text = title, fontSizeSp = 24f, isBold = true)))
                )
            )
        )

        val hasPic = extractedPictures.isNotEmpty()
        val contentWidth = if (hasPic) 0.46f else 0.88f

        if (content.isNotEmpty()) {
            visuals.add(
                VisualElement(
                    type = VisualElementType.TEXT_BOX,
                    bounds = SlideBounds(0.06f, 0.28f, contentWidth, 0.64f),
                    paragraphs = content.map { line ->
                        SlideParagraph(
                            runs = listOf(SlideTextRun(text = line, fontSizeSp = 15f)),
                            isBullet = true
                        )
                    }
                )
            )
        }

        if (hasPic) {
            visuals.add(
                VisualElement(
                    type = VisualElementType.IMAGE,
                    bounds = SlideBounds(0.54f, 0.28f, 0.40f, 0.60f),
                    imageBytes = extractedPictures.first()
                )
            )
        }

        return PptxSlide(
            slideNumber = slideNum,
            title = title,
            content = content,
            visualElements = visuals,
            aspectRatio = aspectRatio,
            notes = notes
        )
    }

    private fun buildSlidesFromMedia(mediaMap: Map<String, ByteArray>, aspectRatio: Float): List<PptxSlide> {
        val imageEntries = mediaMap.entries
            .filter { (name, bytes) ->
                bytes.size > 1024 && (name.endsWith(".png") || name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".webp"))
            }
            .sortedBy { it.key }
            .distinctBy { it.key.substringAfterLast('/') }

        return imageEntries.mapIndexed { idx, entry ->
            val slideNum = idx + 1
            val title = "Slide $slideNum"
            val visual = VisualElement(
                type = VisualElementType.IMAGE,
                bounds = SlideBounds(0f, 0f, 1f, 1f),
                imageBytes = entry.value
            )
            PptxSlide(
                slideNumber = slideNum,
                title = title,
                content = emptyList(),
                visualElements = listOf(visual),
                aspectRatio = aspectRatio
            )
        }
    }

    private fun buildSlidesFromAnyXml(entryMap: Map<String, ByteArray>, aspectRatio: Float): List<PptxSlide> {
        val slides = mutableListOf<PptxSlide>()
        var counter = 1
        for ((name, bytes) in entryMap) {
            val lower = name.lowercase()
            if (lower.endsWith(".xml") && !lower.contains("_rels") && !lower.contains("theme") &&
                !lower.contains("presprops") && !lower.contains("viewprops") && !lower.contains("tablestyles")
            ) {
                val textRuns = mutableListOf<String>()
                val textRegex = Regex("<(?:[a-zA-Z0-9]+:)?t[^>]*>(.*?)</(?:[a-zA-Z0-9]+:)?t>", RegexOption.DOT_MATCHES_ALL)
                textRegex.findAll(String(bytes, Charsets.UTF_8)).forEach { match ->
                    val t = match.groupValues[1].trim()
                    if (t.isNotBlank() && !isMasterTemplateNoise(t)) {
                        textRuns.add(t)
                    }
                }
                if (textRuns.isNotEmpty()) {
                    val title = textRuns.first()
                    val body = if (textRuns.size > 1) textRuns.drop(1) else emptyList()
                    val visuals = mutableListOf<VisualElement>()
                    visuals.add(
                        VisualElement(
                            type = VisualElementType.TEXT_BOX,
                            bounds = SlideBounds(0.06f, 0.08f, 0.88f, 0.18f),
                            paragraphs = listOf(
                                SlideParagraph(runs = listOf(SlideTextRun(text = title, fontSizeSp = 22f, isBold = true)))
                            )
                        )
                    )
                    if (body.isNotEmpty()) {
                        visuals.add(
                            VisualElement(
                                type = VisualElementType.TEXT_BOX,
                                bounds = SlideBounds(0.06f, 0.30f, 0.88f, 0.60f),
                                paragraphs = body.map {
                                    SlideParagraph(runs = listOf(SlideTextRun(text = it, fontSizeSp = 15f)), isBullet = true)
                                }
                            )
                        )
                    }
                    slides.add(
                        PptxSlide(
                            slideNumber = counter++,
                            title = title,
                            content = body,
                            visualElements = visuals,
                            aspectRatio = aspectRatio
                        )
                    )
                }
            }
        }
        return slides
    }

    private fun defaultTheme(): ThemeInfo {
        val colors = mapOf(
            "dk1" to Color(0xFF0F172A),
            "lt1" to Color(0xFFFFFFFF),
            "dk2" to Color(0xFF334155),
            "lt2" to Color(0xFFF8FAFC),
            "accent1" to Color(0xFF2563EB),
            "accent2" to Color(0xFFDC2626),
            "accent3" to Color(0xFF16A34A),
            "accent4" to Color(0xFFD97706),
            "accent5" to Color(0xFF7C3AED),
            "accent6" to Color(0xFF0D9488),
            "hlink" to Color(0xFF1D4ED8),
            "folHlink" to Color(0xFF6D28D9)
        )
        return ThemeInfo(colors, majorFont = "Arial", minorFont = "Calibri")
    }

    private fun parseThemeXml(xmlBytes: ByteArray): ThemeInfo {
        val colors = mutableMapOf<String, Color>()
        var majorFont = "Arial"
        var minorFont = "Calibri"

        try {
            val parser = createPullParser(ByteArrayInputStream(xmlBytes))
            var eventType = parser.eventType
            var inClrScheme = false
            var currentClrTag = ""
            var inMajorFont = false
            var inMinorFont = false

            while (eventType != XmlPullParser.END_DOCUMENT) {
                val tag = parser.name ?: ""
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        when {
                            isTag(tag, "clrScheme") -> inClrScheme = true
                            inClrScheme && (tag in listOf("dk1", "lt1", "dk2", "lt2", "accent1", "accent2", "accent3", "accent4", "accent5", "accent6", "hlink", "folHlink")) -> {
                                currentClrTag = tag
                            }
                            inClrScheme && currentClrTag.isNotEmpty() && isTag(tag, "srgbClr") -> {
                                val hex = parser.getAttributeValue(null, "val")
                                parseHexColor(hex)?.let { colors[currentClrTag] = it }
                            }
                            inClrScheme && currentClrTag.isNotEmpty() && isTag(tag, "sysClr") -> {
                                val hex = parser.getAttributeValue(null, "lastClr")
                                parseHexColor(hex)?.let { colors[currentClrTag] = it }
                            }
                            isTag(tag, "majorFont") -> inMajorFont = true
                            isTag(tag, "minorFont") -> inMinorFont = true
                            (inMajorFont || inMinorFont) && isTag(tag, "latin") -> {
                                val typeface = parser.getAttributeValue(null, "typeface")
                                if (!typeface.isNullOrBlank()) {
                                    if (inMajorFont) majorFont = typeface
                                    if (inMinorFont) minorFont = typeface
                                }
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        when {
                            isTag(tag, "clrScheme") -> inClrScheme = false
                            tag == currentClrTag -> currentClrTag = ""
                            isTag(tag, "majorFont") -> inMajorFont = false
                            isTag(tag, "minorFont") -> inMinorFont = false
                        }
                    }
                }
                eventType = parser.next()
            }
        } catch (e: Exception) {
            SecureLog.warn("PptxParser", "Non-fatal error parsing presentation element", e)
        }

        // Fallback standard colors if missing in theme
        val defaults = defaultTheme().colorScheme
        for ((k, v) in defaults) {
            if (!colors.containsKey(k)) colors[k] = v
        }

        return ThemeInfo(colors, majorFont, minorFont)
    }

    private fun parseSlideLayoutXml(
        xmlBytes: ByteArray,
        slideWidth: Long,
        slideHeight: Long,
        theme: ThemeInfo
    ): SlideLayoutInfo {
        val placeholders = mutableMapOf<String, PlaceholderLayout>()
        var backgroundFill: Color? = null
        val backgroundShapes = mutableListOf<VisualElement>()

        try {
            val parser = createPullParser(ByteArrayInputStream(xmlBytes))
            var eventType = parser.eventType
            var inShape = false
            var inSpPr = false
            var inLn = false
            var inTxBody = false
            var inDefRPr = false
            var inBg = false

            var curPhType: String? = null
            var curPhIdx: String? = null
            var curOffX = 0L; var curOffY = 0L; var curExtX = 0L; var curExtY = 0L
            var curFillColor: Color? = null
            var curBorderColor: Color? = null
            var curBorderWidth = 0f
            var curPreset: String? = null
            var curDefFont: String? = null
            var curDefSizeSp: Float? = null
            var curDefBold: Boolean? = null
            var curDefItalic: Boolean? = null
            var curDefColor: Color? = null
            var curDefAlign: TextAlign? = null

            while (eventType != XmlPullParser.END_DOCUMENT) {
                val tag = parser.name ?: ""
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        when {
                            isTag(tag, "bg") || isTag(tag, "bgPr") -> inBg = true
                            isTag(tag, "sp") -> {
                                inShape = true
                                curPhType = null; curPhIdx = null
                                curOffX = 0L; curOffY = 0L; curExtX = 0L; curExtY = 0L
                                curFillColor = null; curBorderColor = null; curBorderWidth = 0f
                                curPreset = null; curDefFont = null; curDefSizeSp = null
                                curDefBold = null; curDefItalic = null; curDefColor = null; curDefAlign = null
                            }
                            isTag(tag, "spPr") -> inSpPr = true
                            isTag(tag, "ln") -> {
                                inLn = true
                                val w = parser.getAttributeValue(null, "w")?.toFloatOrNull()
                                if (w != null) curBorderWidth = (w / 12700f).coerceIn(0.5f, 10f)
                            }
                            isTag(tag, "txBody") -> inTxBody = true
                            isTag(tag, "defRPr") -> {
                                inDefRPr = true
                                val sz = parser.getAttributeValue(null, "sz")?.toFloatOrNull()
                                if (sz != null) curDefSizeSp = (sz / 100f).coerceIn(8f, 72f)
                                if (parser.getAttributeValue(null, "b") == "1") curDefBold = true
                                if (parser.getAttributeValue(null, "i") == "1") curDefItalic = true
                            }
                            isTag(tag, "pPr") -> {
                                val algn = parser.getAttributeValue(null, "algn")
                                curDefAlign = when (algn) {
                                    "ctr" -> TextAlign.Center
                                    "r" -> TextAlign.End
                                    "just" -> TextAlign.Justify
                                    else -> TextAlign.Start
                                }
                            }
                            isTag(tag, "ph") -> {
                                curPhType = parser.getAttributeValue(null, "type")?.lowercase()
                                curPhIdx = parser.getAttributeValue(null, "idx")
                            }
                            isTag(tag, "off") -> {
                                curOffX = parser.getAttributeValue(null, "x")?.toLongOrNull() ?: 0L
                                curOffY = parser.getAttributeValue(null, "y")?.toLongOrNull() ?: 0L
                            }
                            isTag(tag, "ext") -> {
                                val cx = parser.getAttributeValue(null, "cx")?.toLongOrNull() ?: 0L
                                val cy = parser.getAttributeValue(null, "cy")?.toLongOrNull() ?: 0L
                                if (cx > 0L && cy > 0L) {
                                    curExtX = cx; curExtY = cy
                                }
                            }
                            isTag(tag, "prstGeom") -> {
                                curPreset = parser.getAttributeValue(null, "prst")
                            }
                            isTag(tag, "srgbClr") -> {
                                val hex = parser.getAttributeValue(null, "val")
                                parseHexColor(hex)?.let { c ->
                                    when {
                                        inLn -> curBorderColor = c
                                        inDefRPr -> curDefColor = c
                                        inBg -> backgroundFill = c
                                        inSpPr -> if (curFillColor == null) curFillColor = c
                                    }
                                }
                            }
                            isTag(tag, "schemeClr") -> {
                                val scheme = parser.getAttributeValue(null, "val") ?: ""
                                resolveDrawingSchemeColor(scheme, theme.colorScheme)?.let { c ->
                                    when {
                                        inLn -> curBorderColor = c
                                        inDefRPr -> curDefColor = c
                                        inBg -> backgroundFill = c
                                        inSpPr -> if (curFillColor == null) curFillColor = c
                                    }
                                }
                            }
                            isTag(tag, "latin") -> {
                                val tf = parser.getAttributeValue(null, "typeface")
                                val resolved = when {
                                    tf?.startsWith("+mj") == true -> theme.majorFont
                                    tf?.startsWith("+mn") == true -> theme.minorFont
                                    else -> tf
                                }
                                if (inDefRPr) curDefFont = resolved
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        when {
                            isTag(tag, "bg") || isTag(tag, "bgPr") -> inBg = false
                            isTag(tag, "spPr") -> inSpPr = false
                            isTag(tag, "ln") -> inLn = false
                            isTag(tag, "txBody") -> inTxBody = false
                            isTag(tag, "defRPr") -> inDefRPr = false
                            isTag(tag, "sp") -> {
                                inShape = false
                                val bounds = if (curExtX > 0L && curExtY > 0L) {
                                    calculateRawBounds(curOffX, curOffY, curExtX, curExtY, slideWidth, slideHeight)
                                } else null

                                val layout = PlaceholderLayout(
                                    bounds = bounds,
                                    fillColor = curFillColor,
                                    borderColor = curBorderColor,
                                    borderWidthDp = curBorderWidth,
                                    preset = curPreset,
                                    defFont = curDefFont,
                                    defSizeSp = curDefSizeSp,
                                    defBold = curDefBold,
                                    defItalic = curDefItalic,
                                    defColor = curDefColor,
                                    defAlign = curDefAlign
                                )

                                curPhType?.let { type ->
                                    placeholders[type] = layout
                                    if (curPhIdx != null) placeholders["$type:$curPhIdx"] = layout
                                }
                                curPhIdx?.let { idx ->
                                    placeholders[idx] = layout
                                }
                            }
                        }
                    }
                }
                eventType = parser.next()
            }
        } catch (e: Exception) {
            SecureLog.warn("PptxParser", "Non-fatal error parsing presentation element", e)
        }

        return SlideLayoutInfo(placeholders, backgroundFill, backgroundShapes)
    }

    private fun parsePresentationInfo(xmlBytes: ByteArray): Pair<Pair<Long, Long>, List<String>> {
        var w = 9144000L
        var h = 5143500L
        val relIds = mutableListOf<String>()

        try {
            val parser = createPullParser(ByteArrayInputStream(xmlBytes))
            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                if (eventType == XmlPullParser.START_TAG) {
                    val tag = parser.name ?: ""
                    if (isTag(tag, "sldSz")) {
                        val cx = parser.getAttributeValue(null, "cx")?.toLongOrNull()
                        val cy = parser.getAttributeValue(null, "cy")?.toLongOrNull()
                        if (cx != null && cx > 0L) w = cx
                        if (cy != null && cy > 0L) h = cy
                    } else if (isTag(tag, "sldId")) {
                        var rId = parser.getAttributeValue(null, "r:id")
                            ?: parser.getAttributeValue(null, "id")
                        if (rId == null) {
                            for (i in 0 until parser.attributeCount) {
                                val v = parser.getAttributeValue(i)
                                if (v.startsWith("rId", ignoreCase = true)) {
                                    rId = v
                                    break
                                }
                            }
                        }
                        if (rId != null) relIds.add(rId)
                    }
                }
                eventType = parser.next()
            }
        } catch (e: Exception) {
            SecureLog.warn("PptxParser", "Non-fatal error parsing presentation element", e)
        }

        return Pair(Pair(w, h), relIds)
    }

    private fun parseRelationshipsXml(xmlBytes: ByteArray): MutableMap<String, String> {
        val rels = mutableMapOf<String, String>()
        try {
            val parser = createPullParser(ByteArrayInputStream(xmlBytes))
            var eventType = parser.eventType

            while (eventType != XmlPullParser.END_DOCUMENT) {
                if (eventType == XmlPullParser.START_TAG && isTag(parser.name ?: "", "Relationship")) {
                    val id = parser.getAttributeValue(null, "Id")
                    val target = parser.getAttributeValue(null, "Target")
                    if (id != null && target != null) {
                        val cleanTarget = if (target.startsWith("../")) {
                            "ppt/" + target.removePrefix("../")
                        } else if (target.startsWith("ppt/")) {
                            target
                        } else {
                            "ppt/$target"
                        }
                        rels[id] = cleanTarget
                    }
                }
                eventType = parser.next()
            }
        } catch (_: Exception) {}
        return rels
    }

    private fun parseNotesXml(xmlBytes: ByteArray): String {
        return try {
            val parser = createPullParser(ByteArrayInputStream(xmlBytes))
            var eventType = parser.eventType
            val sb = StringBuilder()
            var currentTag = ""
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> currentTag = parser.name ?: ""
                    XmlPullParser.TEXT -> {
                        if (isTag(currentTag, "t")) {
                            val text = parser.text?.trim()
                            if (!text.isNullOrEmpty() && !text.all { it.isDigit() }) {
                                if (sb.isNotEmpty()) sb.append(" ")
                                sb.append(text)
                            }
                        }
                    }
                }
                eventType = parser.next()
            }
            sb.toString().trim()
        } catch (_: Exception) {
            ""
        }
    }

    private fun parseSlideXml(
        stream: InputStream,
        slideNum: Int,
        slideWidth: Long,
        slideHeight: Long,
        aspectRatio: Float,
        mediaMap: Map<String, ByteArray>,
        relsMap: Map<String, String>,
        theme: ThemeInfo,
        layoutInfo: SlideLayoutInfo?,
        notes: String? = null
    ): PptxSlide {
        val visualElements = mutableListOf<VisualElement>()
        val plainTextParagraphs = mutableListOf<String>()
        var slideBgColor: Color? = layoutInfo?.backgroundFill

        // Group transform stack for nested <p:grpSp>
        val groupTransformStack = ArrayDeque<GroupTransform>()

        try {
            val parser = createPullParser(stream)

            var currentTag = ""
            var inShape = false
            var inSpPr = false
            var inLn = false
            var inTxBody = false
            var inPic = false
            var inGraphicFrame = false
            var inTable = false
            var inBg = false
            var inPPr = false
            var inDefRPr = false
            var inRPr = false
            var shapeCounter = 0

            var curOffX = 0L; var curOffY = 0L; var curExtX = 0L; var curExtY = 0L
            var curFillColor: Color? = null
            var curBorderColor: Color? = null
            var curBorderWidth = 0f
            var curIsRounded = false
            var curIsEllipse = false
            var curShapePreset: String? = null
            var curPlaceholderType: String? = null
            var curPlaceholderIdx: String? = null
            var curBlipEmbed: String? = null

            // Color transform attributes
            var curLumMod = 1.0f
            var curLumOff = 0.0f
            var curTint = 0.0f
            var curShade = 0.0f

            // Paragraph styling defaults
            var paraDefSize: Float? = null
            var paraDefBold = false
            var paraDefItalic = false
            var paraDefUnderline = false
            var paraDefStrike = false
            var paraDefFont: String? = null
            var paraDefColor: Color? = null
            var curBulletChar: String? = null
            var curIndentLvl = 0
            var curParaAlign = TextAlign.Start
            val autoNumberCounters = HashMap<Int, Int>()

            val curParagraphs = mutableListOf<SlideParagraph>()
            val curRuns = mutableListOf<SlideTextRun>()
            val currentRunText = StringBuilder()
            var curRunSize = 14f
            var curRunBold = false
            var curRunItalic = false
            var curRunUnderline = false
            var curRunStrike = false
            var curRunFont: String? = null
            var curRunColor: Color? = null

            val curTableRows = mutableListOf<MutableList<String>>()
            var curTableRow = mutableListOf<String>()
            val curCellText = StringBuilder()

            var eventType = parser.eventType

            while (eventType != XmlPullParser.END_DOCUMENT) {
                val tagName = parser.name ?: ""

                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        currentTag = tagName

                        when {
                            isTag(tagName, "bg") || isTag(tagName, "bgPr") -> inBg = true

                            // Group Shape start
                            isTag(tagName, "grpSp") -> {
                                groupTransformStack.push(
                                    GroupTransform(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L)
                                )
                            }

                            isTag(tagName, "sp") -> {
                                autoNumberCounters.clear()
                                inShape = true
                                inSpPr = false; inLn = false; inTxBody = false; inRPr = false; inDefRPr = false
                                curOffX = 0L; curOffY = 0L; curExtX = 0L; curExtY = 0L
                                curFillColor = null; curBorderColor = null; curBorderWidth = 0f
                                curIsRounded = false; curIsEllipse = false
                                curShapePreset = null
                                curPlaceholderType = null
                                curPlaceholderIdx = null
                                curParagraphs.clear()
                            }

                            isTag(tagName, "spPr") -> inSpPr = true

                            isTag(tagName, "ln") -> {
                                inLn = true
                                val w = parser.getAttributeValue(null, "w")?.toFloatOrNull()
                                if (w != null) {
                                    curBorderWidth = (w / 12700f).coerceIn(0.5f, 10f)
                                }
                            }

                            isTag(tagName, "txBody") -> inTxBody = true

                            isTag(tagName, "noFill") -> {
                                if (inLn) curBorderColor = null
                                else if (inSpPr) curFillColor = Color.Transparent
                            }

                            isTag(tagName, "pic") -> {
                                inPic = true
                                curOffX = 0L; curOffY = 0L; curExtX = 0L; curExtY = 0L
                                curBlipEmbed = null
                            }

                            isTag(tagName, "graphicFrame") -> {
                                inGraphicFrame = true
                                curOffX = 0L; curOffY = 0L; curExtX = 0L; curExtY = 0L
                                curTableRows.clear()
                            }

                            isTag(tagName, "tbl") -> {
                                inTable = true
                                curTableRows.clear()
                            }

                            isTag(tagName, "tr") -> curTableRow = mutableListOf()

                            isTag(tagName, "tc") -> curCellText.clear()

                            isTag(tagName, "ph") -> {
                                val phType = parser.getAttributeValue(null, "type")
                                val phIdx = parser.getAttributeValue(null, "idx")
                                curPlaceholderType = phType?.lowercase()
                                curPlaceholderIdx = phIdx
                            }

                            // Coordinate transforms for shapes & groups
                            isTag(tagName, "off") -> {
                                val x = parser.getAttributeValue(null, "x")?.toLongOrNull() ?: 0L
                                val y = parser.getAttributeValue(null, "y")?.toLongOrNull() ?: 0L
                                // A group's own offset arrives in its grpSpPr before any shape inside
                                // it, so `inShape` is what tells this off apart from a shape's.
                                // Writing it to curOffX left the group at zero extent and every
                                // grouped shape was placed in the group's raw child space.
                                // push() leaves the innermost group at index 0; updating the last
                                // element wrote to the outermost group, so a nested group's xfrm
                                // overwrote its parent's instead of its own.
                                if (!inShape && !inPic && !inGraphicFrame && groupTransformStack.isNotEmpty()) {
                                    updateInnermostGroup(groupTransformStack) { it.copy(offX = x, offY = y) }
                                } else {
                                    curOffX = x; curOffY = y
                                }
                            }

                            isTag(tagName, "ext") -> {
                                val cx = parser.getAttributeValue(null, "cx")?.toLongOrNull() ?: 0L
                                val cy = parser.getAttributeValue(null, "cy")?.toLongOrNull() ?: 0L
                                if (cx > 0L && cy > 0L) {
                                    if (!inShape && !inPic && !inGraphicFrame && groupTransformStack.isNotEmpty()) {
                                        updateInnermostGroup(groupTransformStack) { it.copy(extX = cx, extY = cy) }
                                    } else {
                                        curExtX = cx; curExtY = cy
                                    }
                                }
                            }

                            isTag(tagName, "chOff") -> {
                                if (groupTransformStack.isNotEmpty()) {
                                    val cx = parser.getAttributeValue(null, "x")?.toLongOrNull() ?: 0L
                                    val cy = parser.getAttributeValue(null, "y")?.toLongOrNull() ?: 0L
                                    updateInnermostGroup(groupTransformStack) { it.copy(chOffX = cx, chOffY = cy) }
                                }
                            }

                            isTag(tagName, "chExt") -> {
                                if (groupTransformStack.isNotEmpty()) {
                                    val cx = parser.getAttributeValue(null, "cx")?.toLongOrNull() ?: 0L
                                    val cy = parser.getAttributeValue(null, "cy")?.toLongOrNull() ?: 0L
                                    updateInnermostGroup(groupTransformStack) { it.copy(chExtX = cx, chExtY = cy) }
                                }
                            }

                            isTag(tagName, "prstGeom") -> {
                                val prst = parser.getAttributeValue(null, "prst") ?: ""
                                curShapePreset = prst
                                if (prst.contains("round", ignoreCase = true)) {
                                    curIsRounded = true
                                } else if (prst == "ellipse" || prst == "circle") {
                                    curIsEllipse = true
                                }
                            }

                            // Color modifiers
                            isTag(tagName, "lumMod") -> {
                                curLumMod = (parser.getAttributeValue(null, "val")?.toFloatOrNull() ?: 100000f) / 100000f
                            }
                            isTag(tagName, "lumOff") -> {
                                curLumOff = (parser.getAttributeValue(null, "val")?.toFloatOrNull() ?: 0f) / 100000f
                            }
                            isTag(tagName, "tint") -> {
                                curTint = (parser.getAttributeValue(null, "val")?.toFloatOrNull() ?: 0f) / 100000f
                            }
                            isTag(tagName, "shade") -> {
                                curShade = (parser.getAttributeValue(null, "val")?.toFloatOrNull() ?: 0f) / 100000f
                            }

                            isTag(tagName, "srgbClr") -> {
                                val hex = parser.getAttributeValue(null, "val")
                                val baseColor = parseHexColor(hex)
                                val color = baseColor?.let { applyColorTransforms(it, curLumMod, curLumOff, curTint, curShade) }
                                if (color != null) {
                                    when {
                                        inLn -> curBorderColor = color
                                        inRPr -> curRunColor = color
                                        inDefRPr -> paraDefColor = color
                                        inSpPr -> if (curFillColor == null) curFillColor = color
                                        inBg -> slideBgColor = color
                                        inTxBody -> if (curRunColor == null) curRunColor = color
                                        else -> if (inShape && curFillColor == null) curFillColor = color
                                    }
                                }
                                curLumMod = 1f; curLumOff = 0f; curTint = 0f; curShade = 0f
                            }

                            isTag(tagName, "schemeClr") -> {
                                val scheme = parser.getAttributeValue(null, "val") ?: ""
                                val baseColor = resolveDrawingSchemeColor(scheme, theme.colorScheme)
                                val color = baseColor?.let { applyColorTransforms(it, curLumMod, curLumOff, curTint, curShade) }
                                if (color != null) {
                                    when {
                                        inLn -> curBorderColor = color
                                        inRPr -> curRunColor = color
                                        inDefRPr -> paraDefColor = color
                                        inSpPr -> if (curFillColor == null) curFillColor = color
                                        inBg -> slideBgColor = color
                                        inTxBody -> if (curRunColor == null) curRunColor = color
                                        else -> if (inShape && curFillColor == null) curFillColor = color
                                    }
                                }
                                curLumMod = 1f; curLumOff = 0f; curTint = 0f; curShade = 0f
                            }

                            isTag(tagName, "blip") -> {
                                var embed: String? = null
                                for (i in 0 until parser.attributeCount) {
                                    if (parser.getAttributeName(i).contains("embed", ignoreCase = true)) {
                                        embed = parser.getAttributeValue(i)
                                        break
                                    }
                                }
                                if (embed != null) curBlipEmbed = embed
                            }

                            isTag(tagName, "p") -> {
                                curRuns.clear()
                                currentRunText.clear()
                                curParaAlign = TextAlign.Start
                                inPPr = false
                                inDefRPr = false
                                paraDefSize = null
                                paraDefBold = false
                                paraDefItalic = false
                                paraDefUnderline = false
                                paraDefStrike = false
                                paraDefFont = null
                                paraDefColor = null
                                curBulletChar = null
                                curIndentLvl = 0
                                curRunSize = when (curPlaceholderType) {
                                    "title", "ctrtitle" -> 28f
                                    "subtitle" -> 20f
                                    "body", "obj" -> 15f
                                    "dt", "ftr", "sldnum" -> 10f
                                    else -> 14f
                                }
                                curRunBold = curPlaceholderType in listOf("title", "ctrtitle")
                                curRunItalic = false
                                curRunUnderline = false
                                curRunStrike = false
                                curRunFont = if (curPlaceholderType in listOf("title", "ctrtitle")) theme.majorFont else theme.minorFont
                                curRunColor = null
                            }

                            isTag(tagName, "pPr") -> {
                                inPPr = true
                                val algn = parser.getAttributeValue(null, "algn")
                                curParaAlign = when (algn) {
                                    "ctr" -> TextAlign.Center
                                    "r" -> TextAlign.End
                                    "just" -> TextAlign.Justify
                                    else -> TextAlign.Start
                                }
                                val lvl = parser.getAttributeValue(null, "lvl")?.toIntOrNull()
                                if (lvl != null) curIndentLvl = lvl
                            }

                            isTag(tagName, "buChar") -> {
                                curBulletChar = parser.getAttributeValue(null, "char") ?: "â€¢"
                            }

                            isTag(tagName, "buAutoNum") -> {
                                val start = parser.getAttributeValue(null, "startAt")?.toIntOrNull()?.coerceAtLeast(1)
                                val value = start ?: ((autoNumberCounters[curIndentLvl] ?: 0) + 1)
                                autoNumberCounters[curIndentLvl] = value
                                curBulletChar = formatAutoNumber(
                                    parser.getAttributeValue(null, "type") ?: "arabicPeriod", value
                                )
                            }

                            isTag(tagName, "buNone") -> {
                                curBulletChar = null
                            }

                            isTag(tagName, "defRPr") -> {
                                inDefRPr = true
                                val sz = parser.getAttributeValue(null, "sz")?.toFloatOrNull()
                                if (sz != null) {
                                    paraDefSize = (sz / 100f).coerceIn(8f, 72f)
                                }
                                if (parser.getAttributeValue(null, "b") == "1") paraDefBold = true
                                if (parser.getAttributeValue(null, "i") == "1") paraDefItalic = true
                                val u = parser.getAttributeValue(null, "u")
                                if (u != null && u != "none") paraDefUnderline = true
                                val strike = parser.getAttributeValue(null, "strike")
                                if (strike != null && strike != "noStrike") paraDefStrike = true
                            }

                            isTag(tagName, "r") || isTag(tagName, "fld") -> {
                                currentRunText.clear()
                                val baseSize = paraDefSize ?: when (curPlaceholderType) {
                                    "title", "ctrtitle" -> 28f
                                    "subtitle" -> 20f
                                    "body", "obj" -> 15f
                                    "dt", "ftr", "sldnum" -> 10f
                                    else -> 14f
                                }
                                curRunSize = baseSize
                                curRunBold = paraDefBold || (curPlaceholderType in listOf("title", "ctrtitle"))
                                curRunItalic = paraDefItalic
                                curRunUnderline = paraDefUnderline
                                curRunStrike = paraDefStrike
                                curRunFont = paraDefFont ?: if (curPlaceholderType in listOf("title", "ctrtitle")) theme.majorFont else theme.minorFont
                                curRunColor = paraDefColor
                            }

                            isTag(tagName, "rPr") -> {
                                inRPr = true
                                val sz = parser.getAttributeValue(null, "sz")?.toFloatOrNull()
                                if (sz != null) {
                                    curRunSize = (sz / 100f).coerceIn(8f, 72f)
                                }
                                val b = parser.getAttributeValue(null, "b")
                                if (b != null) curRunBold = b == "1"
                                val i = parser.getAttributeValue(null, "i")
                                if (i != null) curRunItalic = i == "1"
                                val u = parser.getAttributeValue(null, "u")
                                if (u != null) curRunUnderline = u != "none"
                                val strike = parser.getAttributeValue(null, "strike")
                                if (strike != null) curRunStrike = strike != "noStrike"
                            }

                            isTag(tagName, "latin") -> {
                                val tf = parser.getAttributeValue(null, "typeface")
                                val resolved = when {
                                    tf?.startsWith("+mj") == true -> theme.majorFont
                                    tf?.startsWith("+mn") == true -> theme.minorFont
                                    else -> tf
                                }
                                if (inDefRPr) {
                                    paraDefFont = resolved
                                } else {
                                    curRunFont = resolved
                                }
                            }

                            isTag(tagName, "br") -> {
                                currentRunText.append("\n")
                            }
                        }
                    }

                    XmlPullParser.TEXT -> {
                        if (isTag(currentTag, "t")) {
                            val text = parser.text ?: ""
                            if (text.isNotEmpty()) {
                                currentRunText.append(text)
                                if (inTable) {
                                    if (curCellText.isNotEmpty()) curCellText.append(" ")
                                    curCellText.append(text)
                                }
                            }
                        }
                    }

                    XmlPullParser.END_TAG -> {
                        when {
                            isTag(tagName, "bg") || isTag(tagName, "bgPr") -> inBg = false
                            isTag(tagName, "spPr") -> inSpPr = false
                            isTag(tagName, "ln") -> inLn = false
                            isTag(tagName, "txBody") -> inTxBody = false
                            isTag(tagName, "rPr") -> inRPr = false
                            isTag(tagName, "pPr") -> inPPr = false
                            isTag(tagName, "defRPr") -> inDefRPr = false

                            // Group Shape end
                            isTag(tagName, "grpSp") -> {
                                if (!groupTransformStack.isEmpty()) groupTransformStack.pop()
                            }

                            isTag(tagName, "r") || isTag(tagName, "fld") -> {
                                val text = currentRunText.toString()
                                if (text.isNotEmpty()) {
                                    curRuns.add(
                                        SlideTextRun(
                                            text = text,
                                            fontSizeSp = curRunSize,
                                            isBold = curRunBold,
                                            isItalic = curRunItalic,
                                            isUnderline = curRunUnderline,
                                            isStrikeThrough = curRunStrike,
                                            fontFamily = curRunFont,
                                            color = curRunColor
                                        )
                                    )
                                    currentRunText.clear()
                                }
                            }

                            isTag(tagName, "p") -> {
                                if (currentRunText.isNotEmpty()) {
                                    curRuns.add(
                                        SlideTextRun(
                                            text = currentRunText.toString(),
                                            fontSizeSp = curRunSize,
                                            isBold = curRunBold,
                                            isItalic = curRunItalic,
                                            isUnderline = curRunUnderline,
                                            isStrikeThrough = curRunStrike,
                                            fontFamily = curRunFont,
                                            color = curRunColor
                                        )
                                    )
                                    currentRunText.clear()
                                }
                                if (curRuns.isNotEmpty()) {
                                    val runsWithoutNoise = curRuns.filter { !isMasterTemplateNoise(it.text) }
                                    if (runsWithoutNoise.isNotEmpty()) {
                                        val isBullet = curBulletChar != null || curIndentLvl > 0 || (curPlaceholderType in listOf("body", "obj"))
                                        val para = SlideParagraph(
                                            runs = runsWithoutNoise,
                                            alignment = curParaAlign,
                                            isBullet = isBullet,
                                            bulletChar = curBulletChar,
                                            indentLevel = curIndentLvl
                                        )
                                        curParagraphs.add(para)
                                        val plain = para.plainText.trim()
                                        if (plain.isNotEmpty() && !isMasterTemplateNoise(plain)) {
                                            plainTextParagraphs.add(plain)
                                        }
                                    }
                                }
                            }

                            isTag(tagName, "tc") -> {
                                curTableRow.add(curCellText.toString().trim())
                            }

                            isTag(tagName, "tr") -> {
                                if (curTableRow.isNotEmpty()) {
                                    curTableRows.add(curTableRow.toList().toMutableList())
                                }
                            }

                            isTag(tagName, "tbl") -> {
                                inTable = false
                                if (curTableRows.isNotEmpty()) {
                                    val bounds = resolveElementBounds(
                                        curOffX, curOffY, curExtX, curExtY,
                                        slideWidth, slideHeight,
                                        curPlaceholderType, curPlaceholderIdx,
                                        layoutInfo, groupTransformStack, shapeCounter++
                                    )
                                    visualElements.add(
                                        VisualElement(
                                            type = VisualElementType.TABLE,
                                            bounds = bounds,
                                            tableRows = curTableRows.map { it.toList() }
                                        )
                                    )
                                }
                            }

                            isTag(tagName, "graphicFrame") -> {
                                inGraphicFrame = false
                            }

                            isTag(tagName, "sp") -> {
                                inShape = false
                                inSpPr = false; inLn = false; inTxBody = false; inRPr = false; inDefRPr = false

                                if (curParagraphs.isNotEmpty() || curFillColor != null || curBorderColor != null || curShapePreset != null || curBlipEmbed != null) {
                                    val bounds = resolveElementBounds(
                                        curOffX, curOffY, curExtX, curExtY,
                                        slideWidth, slideHeight,
                                        curPlaceholderType, curPlaceholderIdx,
                                        layoutInfo, groupTransformStack, shapeCounter++
                                    )

                                    val embedId = curBlipEmbed
                                    val shapeImageBytes = if (embedId != null) {
                                        val targetPath = relsMap[embedId]
                                        if (targetPath != null) {
                                            mediaMap[targetPath]
                                                ?: mediaMap[targetPath.substringAfterLast('/')]
                                                ?: mediaMap["ppt/" + targetPath.removePrefix("../")]
                                        } else null
                                    } else null

                                    if (shapeImageBytes != null && shapeImageBytes.isNotEmpty()) {
                                        visualElements.add(
                                            VisualElement(
                                                type = VisualElementType.IMAGE,
                                                bounds = bounds,
                                                imageBytes = shapeImageBytes
                                            )
                                        )
                                    }

                                    val cleanParagraphs = curParagraphs.filter { p ->
                                        p.runs.any { r -> r.text.isNotBlank() && !isMasterTemplateNoise(r.text) }
                                    }
                                    val hasVisibleText = cleanParagraphs.isNotEmpty()
                                    val hasVisibleFill = curFillColor != null && curFillColor != Color.Transparent
                                    val hasVisibleBorder = curBorderColor != null && curBorderWidth > 0f
                                    val preset = curShapePreset.orEmpty()
                                    val hasVisiblePreset = preset.isNotEmpty() && (
                                        preset.contains("arrow", ignoreCase = true) ||
                                        preset.contains("triangle", ignoreCase = true) ||
                                        preset.contains("diamond", ignoreCase = true) ||
                                        preset.contains("star", ignoreCase = true) ||
                                        preset.contains("chevron", ignoreCase = true) ||
                                        preset.contains("callout", ignoreCase = true) ||
                                        preset.contains("line", ignoreCase = true)
                                    )

                                    if (hasVisibleText || hasVisibleFill || hasVisibleBorder || hasVisiblePreset) {
                                        // Inherit layout styling if slide shape did not specify explicit colors
                                        val layoutPh = findPlaceholder(layoutInfo, curPlaceholderType, curPlaceholderIdx)
                                        val effectiveFill = curFillColor ?: layoutPh?.fillColor
                                        val effectiveBorder = curBorderColor ?: layoutPh?.borderColor
                                        val effectiveBorderWidth = if (curBorderWidth > 0f) curBorderWidth else (layoutPh?.borderWidthDp ?: 0f)
                                        val effectivePreset = curShapePreset ?: layoutPh?.preset

                                        val type = if (effectiveFill != null || effectiveBorder != null || effectivePreset != null) {
                                            VisualElementType.SHAPE
                                        } else {
                                            VisualElementType.TEXT_BOX
                                        }

                                        visualElements.add(
                                            VisualElement(
                                                type = type,
                                                bounds = bounds,
                                                backgroundColor = if (shapeImageBytes != null) null else effectiveFill,
                                                borderColor = effectiveBorder,
                                                borderWidthDp = effectiveBorderWidth,
                                                isRounded = curIsRounded || effectivePreset?.contains("round", ignoreCase = true) == true,
                                                isEllipse = curIsEllipse || effectivePreset == "ellipse" || effectivePreset == "circle",
                                                shapePreset = effectivePreset,
                                                paragraphs = cleanParagraphs
                                            )
                                        )
                                    }
                                }
                            }

                            isTag(tagName, "pic") -> {
                                inPic = false
                                val embedId = curBlipEmbed
                                if (embedId != null) {
                                    val targetPath = relsMap[embedId]
                                    val imageBytes = if (targetPath != null) {
                                        mediaMap[targetPath]
                                            ?: mediaMap[targetPath.substringAfterLast('/')]
                                            ?: mediaMap["ppt/" + targetPath.removePrefix("../")]
                                    } else null

                                    if (imageBytes != null && imageBytes.isNotEmpty()) {
                                        val bounds = resolveElementBounds(
                                            curOffX, curOffY, curExtX, curExtY,
                                            slideWidth, slideHeight,
                                            curPlaceholderType, curPlaceholderIdx,
                                            layoutInfo, groupTransformStack, shapeCounter++
                                        )
                                        visualElements.add(
                                            VisualElement(
                                                type = VisualElementType.IMAGE,
                                                bounds = bounds,
                                                imageBytes = imageBytes
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                eventType = parser.next()
            }
        } catch (e: Exception) {
            SecureLog.error("PptxParser", "Fatal error parsing slide", e)
            throw e
        }

        val title = plainTextParagraphs.firstOrNull() ?: "Slide $slideNum"
        val content = if (plainTextParagraphs.size > 1) plainTextParagraphs.drop(1) else emptyList()

        val finalVisualElements = if (visualElements.isEmpty() && plainTextParagraphs.isNotEmpty()) {
            val autoVisuals = mutableListOf<VisualElement>()
            autoVisuals.add(
                VisualElement(
                    type = VisualElementType.TEXT_BOX,
                    bounds = SlideBounds(0.06f, 0.08f, 0.88f, 0.18f),
                    paragraphs = listOf(
                        SlideParagraph(
                            runs = listOf(SlideTextRun(text = title, fontSizeSp = 24f, isBold = true))
                        )
                    )
                )
            )
            if (content.isNotEmpty()) {
                autoVisuals.add(
                    VisualElement(
                        type = VisualElementType.TEXT_BOX,
                        bounds = SlideBounds(0.06f, 0.28f, 0.88f, 0.64f),
                        paragraphs = content.map { line ->
                            SlideParagraph(
                                runs = listOf(SlideTextRun(text = line, fontSizeSp = 15f)),
                                isBullet = true
                            )
                        }
                    )
                )
            }
            autoVisuals
        } else {
            visualElements
        }

        return PptxSlide(
            slideNumber = slideNum,
            title = title,
            content = content,
            visualElements = finalVisualElements,
            backgroundColor = slideBgColor,
            aspectRatio = aspectRatio,
            notes = notes
        )
    }

    private fun findPlaceholder(
        layoutInfo: SlideLayoutInfo?,
        type: String?,
        idx: String?
    ): PlaceholderLayout? {
        if (layoutInfo == null) return null
        if (type != null && idx != null) {
            layoutInfo.placeholders["$type:$idx"]?.let { return it }
        }
        if (type != null) {
            layoutInfo.placeholders[type]?.let { return it }
        }
        if (idx != null) {
            layoutInfo.placeholders[idx]?.let { return it }
        }
        return null
    }

    private fun resolveElementBounds(
        offX: Long,
        offY: Long,
        extX: Long,
        extY: Long,
        slideWidth: Long,
        slideHeight: Long,
        phType: String?,
        phIdx: String?,
        layoutInfo: SlideLayoutInfo?,
        groupTransformStack: ArrayDeque<GroupTransform>,
        shapeIndex: Int
    ): SlideBounds {
        // 1. If explicit coordinates are present on the shape:
        if (extX > 0L && extY > 0L) {
            var curX = offX
            var curY = offY
            var curW = extX
            var curH = extY

            // Apply group transforms from top of stack downward
            for (t in groupTransformStack) {
                if (t.chExtX > 0L && t.chExtY > 0L) {
                    val scaleX = t.extX.toDouble() / t.chExtX.toDouble()
                    val scaleY = t.extY.toDouble() / t.chExtY.toDouble()
                    curX = t.offX + ((curX - t.chOffX) * scaleX).toLong()
                    curY = t.offY + ((curY - t.chOffY) * scaleY).toLong()
                    curW = (curW * scaleX).toLong()
                    curH = (curH * scaleY).toLong()
                }
            }

            return calculateRawBounds(curX, curY, curW, curH, slideWidth, slideHeight)
        }

        // 2. Check layout placeholder inheritance (resolves comparison 2-column slides, titles, subtitles)
        val inheritedPh = findPlaceholder(layoutInfo, phType, phIdx)
        if (inheritedPh?.bounds != null) {
            return inheritedPh.bounds
        }

        // 3. Fallback coordinates based on semantic placeholder role
        return when (phType) {
            "title", "ctrtitle" -> SlideBounds(left = 0.06f, top = 0.08f, width = 0.88f, height = 0.18f)
            "subtitle" -> SlideBounds(left = 0.08f, top = 0.28f, width = 0.84f, height = 0.18f)
            "body", "obj" -> {
                if (phIdx == "2" || phIdx == "3") {
                    // Right column on a two-content slide
                    SlideBounds(left = 0.52f, top = 0.30f, width = 0.42f, height = 0.60f)
                } else if (phIdx == "1") {
                    // Left column on a two-content slide
                    SlideBounds(left = 0.06f, top = 0.30f, width = 0.42f, height = 0.60f)
                } else {
                    SlideBounds(left = 0.06f, top = 0.30f, width = 0.88f, height = 0.60f)
                }
            }
            "dt" -> SlideBounds(left = 0.06f, top = 0.92f, width = 0.25f, height = 0.05f)
            "ftr" -> SlideBounds(left = 0.35f, top = 0.92f, width = 0.30f, height = 0.05f)
            "sldnum" -> SlideBounds(left = 0.80f, top = 0.92f, width = 0.14f, height = 0.05f)
            else -> {
                // Arrange unpositioned shapes in a safe vertical cascade without stacking
                val topOffset = (0.08f + (shapeIndex * 0.18f)).coerceIn(0.08f, 0.74f)
                SlideBounds(left = 0.06f, top = topOffset, width = 0.88f, height = 0.16f)
            }
        }
    }

    private fun calculateRawBounds(
        offX: Long,
        offY: Long,
        extX: Long,
        extY: Long,
        slideWidth: Long,
        slideHeight: Long
    ): SlideBounds {
        val w = if (slideWidth > 0) slideWidth.toFloat() else 9144000f
        val h = if (slideHeight > 0) slideHeight.toFloat() else 5143500f
        val left = (offX.toFloat() / w).coerceIn(0f, 0.99f)
        val top = (offY.toFloat() / h).coerceIn(0f, 0.99f)
        val maxW = (1f - left).coerceAtLeast(0.01f)
        val maxH = (1f - top).coerceAtLeast(0.01f)
        val width = (extX.toFloat() / w).coerceIn(0.001f, maxW)
        val height = (extY.toFloat() / h).coerceIn(0.001f, maxH)
        return SlideBounds(left = left, top = top, width = width, height = height)
    }

    private fun parseHexColor(hex: String?): Color? {
        if (hex.isNullOrBlank()) return null
        val cleanHex = hex.trim().removePrefix("#")
        return try {
            if (cleanHex.length == 6) {
                val rgb = cleanHex.toLong(16)
                Color(0xFF000000 or rgb)
            } else if (cleanHex.length == 8) {
                val argb = cleanHex.toLong(16)
                Color(argb)
            } else null
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveDrawingSchemeColor(scheme: String, themeColors: Map<String, Color>): Color? {
        val key = scheme.lowercase().trim()
        val mappedKey = when (key) {
            "tx1" -> "dk1"
            "tx2" -> "dk2"
            "bg1" -> "lt1"
            "bg2" -> "lt2"
            else -> key
        }
        return themeColors[mappedKey] ?: themeColors[key]
    }

    private fun applyColorTransforms(
        baseColor: Color,
        lumMod: Float,
        lumOff: Float,
        tint: Float,
        shade: Float
    ): Color {
        if (!baseColor.isSpecified) return baseColor
        var r = baseColor.red
        var g = baseColor.green
        var b = baseColor.blue

        if (tint > 0f) {
            r += (1f - r) * tint
            g += (1f - g) * tint
            b += (1f - b) * tint
        }

        if (shade > 0f) {
            r *= (1f - shade)
            g *= (1f - shade)
            b *= (1f - shade)
        }

        if (lumMod != 1.0f || lumOff != 0.0f) {
            r = (r * lumMod + lumOff).coerceIn(0f, 1f)
            g = (g * lumMod + lumOff).coerceIn(0f, 1f)
            b = (b * lumMod + lumOff).coerceIn(0f, 1f)
        }

        return Color(red = r.coerceIn(0f, 1f), green = g.coerceIn(0f, 1f), blue = b.coerceIn(0f, 1f), alpha = baseColor.alpha)
    }

    /* =========================================================================
     * SECTION 2: LEGACY BINARY POWERPOINT (.ppt / OLE2) PARSER
     * ========================================================================= */

    /**
     * Pure Kotlin Compound File Binary Format (CFBF / OLE2) stream extractor and
     * PowerPoint Document record parser for legacy .ppt files.
     */
    private fun parseBinaryPpt(bytes: ByteArray): PptxPresentation {
        try {
            val ole2 = Ole2File(bytes)
            val pptDocStream = ole2.getStream("PowerPoint Document")
            val picturesStream = ole2.getStream("Pictures")

            if (pptDocStream != null && pptDocStream.isNotEmpty()) {
                val fromTree = slidesFromRecordTree(pptDocStream, picturesStream)
                if (fromTree.isNotEmpty()) {
                    return PptxPresentation(slides = fromTree, aspectRatio = 4f / 3f)
                }
                val pres = parsePptDocStream(pptDocStream, picturesStream)
                if (pres.slides.isNotEmpty()) return pres
            }
        } catch (_: Throwable) {}

        // Fallback: Resilient raw atom scanner over bytes
        return try {
            parseBinaryPptFallback(bytes)
        } catch (_: Throwable) {
            emptyPresentation()
        }
    }

    /**
     * Builds the deck from the record tree rather than from a scan of the stream, so the master's
     * placeholder text stays out of the slides and each slide keeps its own words.
     */
    private fun slidesFromRecordTree(docBytes: ByteArray, picturesBytes: ByteArray?): List<PptxSlide> {
        val slides = Ppt97Records.slides(docBytes)
        if (slides.isEmpty()) return emptyList()

        val pictures = mutableListOf<ByteArray>()
        if (picturesBytes != null && picturesBytes.size > 32) extractPicturesFromStream(picturesBytes, pictures)

        return slides.mapIndexed { index, slide ->
            val lines = slide.blocks
                .flatMap { block -> block.split('\r', '\n').map { it.trim() } }
                .filter { it.isNotEmpty() && !isFontNoiseText(it) }
            if (lines.isEmpty()) return@mapIndexed null
            val title = lines.first()
            val body = lines.drop(1)
            val visuals = mutableListOf<VisualElement>()
            visuals.add(
                VisualElement(
                    type = VisualElementType.TEXT_BOX,
                    bounds = SlideBounds(0.06f, 0.08f, 0.88f, 0.18f),
                    paragraphs = listOf(
                        SlideParagraph(runs = listOf(SlideTextRun(text = title, fontSizeSp = 24f, isBold = true)))
                    )
                )
            )
            val hasPic = index < pictures.size
            if (body.isNotEmpty()) {
                visuals.add(
                    VisualElement(
                        type = VisualElementType.TEXT_BOX,
                        bounds = SlideBounds(0.06f, 0.28f, if (hasPic) 0.46f else 0.88f, 0.64f),
                        paragraphs = body.map { line ->
                            SlideParagraph(
                                runs = listOf(SlideTextRun(text = line, fontSizeSp = 15f)),
                                isBullet = true
                            )
                        }
                    )
                )
            }
            if (hasPic) {
                visuals.add(
                    VisualElement(
                        type = VisualElementType.IMAGE,
                        bounds = SlideBounds(0.54f, 0.28f, 0.40f, 0.60f),
                        imageBytes = pictures[index]
                    )
                )
            }
            PptxSlide(
                slideNumber = index + 1,
                title = title,
                content = body,
                visualElements = visuals,
                aspectRatio = 4f / 3f
            )
        }.filterNotNull()
    }

    private fun isFontNoiseText(text: String): Boolean {
        val lower = text.trim().lowercase()
        return lower in legacyFontNames || lower.startsWith("_ppt")
    }

    /** Typeface names and internal stream names the binary stream writes where shapes were. */
    private val legacyFontNames = setOf(
        "verdana", "wingdings", "times", "times new roman", "calibri", "arial",
        "courier", "courier new", "tahoma", "symbol", "segoe ui", "cambria",
        "georgia", "helvetica", "garamond", "comic sans ms", "trebuchet ms",
        "ms sans serif"
    )

    /**
     * Parses the assembled PowerPoint Document stream directly.
     */
    private fun parsePptDocStream(docBytes: ByteArray, picturesBytes: ByteArray?): PptxPresentation {
        val slides = mutableListOf<PptxSlide>()
        var slideCounter = 1

        // Extract embedded pictures from Pictures stream (JPEG & PNG signatures)
        val extractedPictures = mutableListOf<ByteArray>()
        if (picturesBytes != null && picturesBytes.size > 32) {
            extractPicturesFromStream(picturesBytes, extractedPictures)
        }

        var i = 0
        val total = docBytes.size
        var currentTitle = ""
        val currentContent = mutableListOf<String>()

        val fontNoiseSet = setOf(
            "verdana", "wingdings", "times", "times new roman", "calibri", "arial",
            "courier", "courier new", "tahoma", "symbol", "segoe ui", "cambria",
            "georgia", "helvetica", "garamond", "comic sans ms", "trebuchet ms",
            "_ppt10", "_ppt9", "_ppt8", "_ppt11", "_ppt12", "ms sans serif"
        )

        fun isFontNoise(text: String): Boolean {
            val lower = text.trim().lowercase()
            return lower in fontNoiseSet || lower.startsWith("_ppt")
        }

        fun flushSlide() {
            val validContent = currentContent.filter { !isFontNoise(it) }
            val validTitle = if (!isFontNoise(currentTitle)) currentTitle else (validContent.firstOrNull() ?: "")
            val finalContent = if (validTitle.isNotEmpty() && validTitle == validContent.firstOrNull()) validContent.drop(1) else validContent

            if (validTitle.isNotBlank() || finalContent.isNotEmpty()) {
                val t = if (validTitle.isNotBlank()) validTitle else "Slide $slideCounter"
                val visuals = mutableListOf<VisualElement>()

                // Title shape
                visuals.add(
                    VisualElement(
                        type = VisualElementType.TEXT_BOX,
                        bounds = SlideBounds(0.06f, 0.08f, 0.88f, 0.18f),
                        paragraphs = listOf(
                            SlideParagraph(
                                runs = listOf(SlideTextRun(text = t, fontSizeSp = 24f, isBold = true))
                            )
                        )
                    )
                )

                // Associate extracted picture if available
                val picIndex = slideCounter - 1
                val hasPic = picIndex < extractedPictures.size
                val bodyWidth = if (hasPic) 0.46f else 0.88f

                // Body content / bullet points
                if (finalContent.isNotEmpty()) {
                    visuals.add(
                        VisualElement(
                            type = VisualElementType.TEXT_BOX,
                            bounds = SlideBounds(0.06f, 0.28f, bodyWidth, 0.64f),
                            paragraphs = finalContent.map { line ->
                                SlideParagraph(
                                    runs = listOf(SlideTextRun(text = line, fontSizeSp = 15f)),
                                    isBullet = true
                                )
                            }
                        )
                    )
                }

                if (hasPic) {
                    val picBytes = extractedPictures[picIndex]
                    visuals.add(
                        VisualElement(
                            type = VisualElementType.IMAGE,
                            bounds = SlideBounds(0.54f, 0.28f, 0.40f, 0.60f),
                            imageBytes = picBytes
                        )
                    )
                }

                slides.add(
                    PptxSlide(
                        slideNumber = slideCounter++,
                        title = t,
                        content = currentContent.toList(),
                        visualElements = visuals,
                        aspectRatio = 4f / 3f
                    )
                )
                currentTitle = ""
                currentContent.clear()
            }
        }

        while (i <= total - 8) {
            val recType = (docBytes[i + 2].toInt() and 0xFF) or ((docBytes[i + 3].toInt() and 0xFF) shl 8)
            val recLen = (docBytes[i + 4].toLong() and 0xFF) or
                ((docBytes[i + 5].toLong() and 0xFF) shl 8) or
                ((docBytes[i + 6].toLong() and 0xFF) shl 16) or
                ((docBytes[i + 7].toLong() and 0xFF) shl 24)

            if (recLen < 0 || recLen > 2_000_000 || i + 8 + recLen > total) {
                i += 2
                continue
            }

            when (recType) {
                0x03EE, 0x03F3 -> { // RT_Slide container or RT_SlidePersistAtom
                    flushSlide()
                }

                0x0F9F -> { // RT_TextBytesAtom (Latin-1 / ANSI)
                    if (recLen > 0) {
                        val text = String(docBytes, i + 8, recLen.toInt(), Charsets.ISO_8859_1).trim()
                        if (text.isNotBlank() && text.any { it.isLetter() }) {
                            val lines = text.split("\r\n", "\r", "\n").map { it.trim() }.filter { it.isNotEmpty() }
                            for (line in lines) {
                                if (currentTitle.isEmpty()) {
                                    currentTitle = line
                                } else {
                                    currentContent.add(line)
                                }
                            }
                        }
                    }
                    i += 8 + recLen.toInt()
                    continue
                }

                0x0F9E -> { // RT_TextCharsAtom (UTF-16LE)
                    if (recLen >= 2) {
                        val text = String(docBytes, i + 8, recLen.toInt(), Charsets.UTF_16LE).trim()
                        if (text.isNotBlank() && text.any { it.isLetter() }) {
                            val lines = text.split("\r\n", "\r", "\n").map { it.trim() }.filter { it.isNotEmpty() }
                            for (line in lines) {
                                if (currentTitle.isEmpty()) {
                                    currentTitle = line
                                } else {
                                    currentContent.add(line)
                                }
                            }
                        }
                    }
                    i += 8 + recLen.toInt()
                    continue
                }
            }

            i += 1
        }
        flushSlide()

        return if (slides.isNotEmpty()) {
            PptxPresentation(slides = slides, aspectRatio = 4f / 3f)
        } else {
            parseBinaryPptFallback(docBytes)
        }
    }

    internal fun extractPicturesFromStream(bytes: ByteArray, output: MutableList<ByteArray>) {
        var idx = 0
        val len = bytes.size
        val maxImageBytes = 5_000_000
        var failedProbes = 0
        val maxFailedProbes = 64
        while (idx < len - 4) {
            if (output.size >= 30 || failedProbes >= maxFailedProbes) break
            // Check JPEG SOI (FF D8 FF)
            if (bytes[idx] == 0xFF.toByte() && bytes[idx + 1] == 0xD8.toByte() && bytes[idx + 2] == 0xFF.toByte()) {
                var end = idx + 3
                val searchLimit = minOf(len - 1, idx + maxImageBytes - 1)
                var found = false
                while (end < searchLimit) {
                    if (bytes[end] == 0xFF.toByte() && bytes[end + 1] == 0xD9.toByte()) { // EOI
                        val size = end + 2 - idx
                        if (size in 1024..maxImageBytes) {
                            output.add(bytes.copyOfRange(idx, end + 2))
                        }
                        idx = end + 2
                        found = true
                        break
                    }
                    end++
                }
                if (!found) failedProbes++
            }
            // Check PNG magic (89 50 4E 47)
            else if (bytes[idx] == 0x89.toByte() && bytes[idx + 1] == 0x50.toByte() && bytes[idx + 2] == 0x4E.toByte() && bytes[idx + 3] == 0x47.toByte()) {
                var end = idx + 4
                val searchLimit = minOf(len - 8, idx + maxImageBytes - 7)
                var found = false
                while (end < searchLimit) {
                    // Search for IEND chunk (49 45 4E 44)
                    if (bytes[end] == 0x49.toByte() && bytes[end + 1] == 0x45.toByte() && bytes[end + 2] == 0x4E.toByte() && bytes[end + 3] == 0x44.toByte()) {
                        val size = end + 8 - idx
                        if (size in 1024..maxImageBytes) {
                            output.add(bytes.copyOfRange(idx, end + 8))
                        }
                        idx = end + 8
                        found = true
                        break
                    }
                    end++
                }
                if (!found) failedProbes++
            }
            idx++
        }
    }

    fun parseBinaryPptFallback(bytes: ByteArray): PptxPresentation {
        val extractedPictures = mutableListOf<ByteArray>()
        extractPicturesFromStream(bytes, extractedPictures)

        val extracted = extractReadableStrings(bytes)
        if (extracted.isEmpty() && extractedPictures.isEmpty()) {
            return emptyPresentation()
        }

        val slides = mutableListOf<PptxSlide>()
        if (extracted.isNotEmpty()) {
            val chunks = extracted.chunked(6)
            for ((idx, chunk) in chunks.withIndex()) {
                val t = chunk.first()
                val c = if (chunk.size > 1) chunk.drop(1) else emptyList()
                val visuals = mutableListOf<VisualElement>()

                val hasPic = idx < extractedPictures.size
                val bodyWidth = if (hasPic) 0.46f else 0.88f

                visuals.add(
                    VisualElement(
                        type = VisualElementType.TEXT_BOX,
                        bounds = SlideBounds(0.06f, 0.08f, 0.88f, 0.18f),
                        paragraphs = listOf(
                            SlideParagraph(
                                runs = listOf(SlideTextRun(text = t, fontSizeSp = 22f, isBold = true))
                            )
                        )
                    )
                )

                if (c.isNotEmpty()) {
                    visuals.add(
                        VisualElement(
                            type = VisualElementType.TEXT_BOX,
                            bounds = SlideBounds(0.06f, 0.30f, bodyWidth, 0.60f),
                            paragraphs = c.map { line ->
                                SlideParagraph(
                                    runs = listOf(SlideTextRun(text = line, fontSizeSp = 15f)),
                                    isBullet = true
                                )
                            }
                        )
                    )
                }

                if (hasPic) {
                    visuals.add(
                        VisualElement(
                            type = VisualElementType.IMAGE,
                            bounds = SlideBounds(0.54f, 0.28f, 0.40f, 0.60f),
                            imageBytes = extractedPictures[idx]
                        )
                    )
                }

                slides.add(
                    PptxSlide(
                        slideNumber = idx + 1,
                        title = t,
                        content = c,
                        visualElements = visuals,
                        aspectRatio = 4f / 3f
                    )
                )
            }
        } else {
            // If only pictures were found, generate slides for each picture
            for ((idx, pic) in extractedPictures.withIndex()) {
                val num = idx + 1
                slides.add(
                    PptxSlide(
                        slideNumber = num,
                        title = "Slide $num",
                        content = emptyList(),
                        visualElements = listOf(
                            VisualElement(
                                type = VisualElementType.IMAGE,
                                bounds = SlideBounds(0f, 0f, 1f, 1f),
                                imageBytes = pic
                            )
                        ),
                        aspectRatio = 4f / 3f
                    )
                )
            }
        }

        return PptxPresentation(slides = slides, aspectRatio = 4f / 3f, recovered = true)
    }

    private fun extractReadableStrings(bytes: ByteArray): List<String> {
        val strings = mutableListOf<String>()
        val seen = mutableSetOf<String>()

        val fontNoiseSet = setOf(
            "verdana", "wingdings", "times", "times new roman", "calibri", "arial",
            "courier", "courier new", "tahoma", "symbol", "segoe ui", "cambria",
            "georgia", "helvetica", "garamond", "comic sans ms", "trebuchet ms",
            "_ppt10", "_ppt9", "_ppt8", "_ppt11", "_ppt12", "ms sans serif"
        )

        fun isMetadataOrGarbage(s: String): Boolean {
            if (s.length < 3 || !s.any { it.isLetter() }) return true
            val lower = s.lowercase().trim()
            if (lower in fontNoiseSet || lower.startsWith("_ppt")) return true
            return lower.contains("root entry") ||
                lower.contains("current user") ||
                lower.contains("powerpoint document") ||
                lower.contains("summaryinformation") ||
                lower.contains("compobj") ||
                lower.startsWith("<?xml") ||
                lower.startsWith("[content_") ||
                lower.contains("schemas.openxmlformats") ||
                lower.contains("vnd.openxmlformats") ||
                lower == "microsoft powerpoint" ||
                lower == "microsoft office" ||
                lower.startsWith("microsoft office powerpoint") ||
                lower.contains("font name")
        }

        fun addCandidate(text: String) {
            val lines = text.split("\r\n", "\r", "\n")
            for (rawLine in lines) {
                val trimmed = rawLine.trim()
                if (!isMetadataOrGarbage(trimmed) && seen.add(trimmed.lowercase())) {
                    strings.add(trimmed)
                }
            }
        }

        // 1. Scan for UTF-16LE character sequences (predominant in binary .ppt files)
        var i = 0
        val sbUtf16 = StringBuilder()
        while (i < bytes.size - 1) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = bytes[i + 1].toInt() and 0xFF
            val ch = (b1 shl 8) or b0
            if (b1 == 0 && (b0 in 32..126 || b0 == 10 || b0 == 13)) {
                sbUtf16.append(b0.toChar())
                i += 2
            } else if (ch in 0x00A0..0x024F || ch in 0x0400..0x04FF || ch in 0x0600..0x06FF || ch in 0x0900..0x097F) {
                sbUtf16.append(ch.toChar())
                i += 2
            } else {
                if (sbUtf16.length >= 3) {
                    addCandidate(sbUtf16.toString())
                }
                sbUtf16.clear()
                i += 2
            }
        }
        if (sbUtf16.length >= 3) {
            addCandidate(sbUtf16.toString())
        }

        // 2. Scan for 1-byte ASCII / Latin-1 sequences
        val sbAscii = StringBuilder()
        for (b in bytes) {
            val c = b.toInt().toChar()
            if (c in ' '..'~' || c == '\n') {
                sbAscii.append(c)
            } else {
                if (sbAscii.length >= 4) {
                    addCandidate(sbAscii.toString())
                }
                sbAscii.clear()
            }
        }
        if (sbAscii.length >= 4) {
            addCandidate(sbAscii.toString())
        }

        return strings.take(500)
    }

    companion object {
        fun isTag(tagName: String, name: String): Boolean {
            val colonIdx = tagName.indexOf(':')
            val local = if (colonIdx >= 0) tagName.substring(colonIdx + 1) else tagName
            return local.equals(name, ignoreCase = true)
        }

        fun createPullParser(inputStream: InputStream): XmlPullParser {
            return com.abhisheksati.mydoc.rendering.engine.EngineXml.newPullParser(inputStream)
        }
    }
}
